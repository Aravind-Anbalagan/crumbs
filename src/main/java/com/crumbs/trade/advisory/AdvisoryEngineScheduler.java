package com.crumbs.trade.advisory;

import com.crumbs.trade.entity.Nifty;
import com.crumbs.trade.repo.NiftyRepo;
import com.crumbs.trade.stockengine.StockMarketDataEngine;
import com.crumbs.trade.utility.NSEWorkingDays;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Slf4j
@Component
@RequiredArgsConstructor
public class AdvisoryEngineScheduler {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    // 2 workers saturate Samco's 1.2s global throttle without queuing threads or pressuring HikariCP
    private static final int WORKER_THREADS = 2;
    private static final Duration SNAPSHOT_MAX_AGE = Duration.ofMinutes(3);

    private final AdvisoryEngineService engineService;
    private final NiftyRepo niftyRepo;
    private final StockMarketDataEngine stockEngine;

    private final AtomicBoolean running = new AtomicBoolean(false);

    // =========================================================================
    // PHASE 1: MORNING SCAN (9:20 AM — 1 min after UnifiedStockScheduler 09:19)
    // =========================================================================
    @Scheduled(cron = "0 20 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void runMorningScan() {
        if (!isTradingDay()) return;
        log.info("🌅 PHASE 1: Starting 9:20 AM Morning Advisory Scan...");
        executeScanTask("MORNING_SCAN");
    }

    // =========================================================================
    // PHASE 2: PRE-CLOSE SCAN (3:15 PM — 1 min after UnifiedStockScheduler 15:14)
    // =========================================================================
    @Scheduled(cron = "0 15 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void runPreCloseScan() {
        if (!isTradingDay()) return;
        log.info("🌇 PHASE 2: Starting 3:15 PM Pre-Close Advisory Scan...");
        executeScanTask("PRE_CLOSE_SCAN");
    }

    // =========================================================================
    // PHASE 3: EOD MTM SETTLEMENT (3:35 PM — after UnifiedStockScheduler 15:31)
    // =========================================================================
    @Scheduled(cron = "0 35 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void runEodPnlSettlement() {
        if (!isTradingDay()) return;
        log.info("📊 PHASE 3: Starting 3:35 PM EOD PnL Settlement...");
        executeScanTask("EOD_SETTLEMENT");
    }

    private void executeScanTask(String taskType) {
        if (!running.compareAndSet(false, true)) {
            log.warn("⏳ [ADVISORY SCHEDULER] Skipping {} — a previous advisory run is still active.", taskType);
            return;
        }

        ExecutorService executor = null;
        try {
            // Reuse fresh snapshots from UnifiedStockScheduler (0 API calls) or self-heal if stale/cold
            if ("MORNING_SCAN".equals(taskType) || "PRE_CLOSE_SCAN".equals(taskType)) {
                stockEngine.ensureFreshSnapshots(SNAPSHOT_MAX_AGE);
            }

            List<Nifty> activeStocks = niftyRepo.findByIsActiveTrueAndTokenIsNotNull();

            Map<String, List<Nifty>> bySymbol = activeStocks.stream()
                    .filter(s -> s.getName() != null)
                    .collect(Collectors.groupingBy(Nifty::getName));

            List<Nifty> dedupedStocks = new ArrayList<>();
            for (Map.Entry<String, List<Nifty>> entry : bySymbol.entrySet()) {
                List<Nifty> rows = entry.getValue();
                if (rows.size() > 1) {
                    String tokens = rows.stream().map(Nifty::getToken).collect(Collectors.joining(", "));
                    log.error("⚠️ DUPLICATE ACTIVE ENTRIES for symbol '{}' (tokens: {}). Skipping extras.", entry.getKey(), tokens);
                    rows.stream().min(Comparator.comparing(Nifty::getToken)).ifPresent(dedupedStocks::add);
                } else {
                    dedupedStocks.add(rows.get(0));
                }
            }

            if (dedupedStocks.isEmpty()) {
                log.warn("⚠️ [ADVISORY SCHEDULER] No active symbols found for {}.", taskType);
                return;
            }

            executor = Executors.newFixedThreadPool(Math.min(WORKER_THREADS, dedupedStocks.size()));
            List<CompletableFuture<Void>> futures = new ArrayList<>(dedupedStocks.size());

            AtomicInteger actionableCount = new AtomicInteger(0);
            AtomicInteger noTradeCount = new AtomicInteger(0);
            AtomicInteger errorCount = new AtomicInteger(0);

            for (Nifty stock : dedupedStocks) {
                CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                    int maxRetries = 3;

                    for (int attempt = 1; attempt <= maxRetries; attempt++) {
                        try {
                            if ("MORNING_SCAN".equals(taskType) || "PRE_CLOSE_SCAN".equals(taskType)) {
                                OptionRecommendation rec = engineService.processAdvisory(
                                        stock.getName(), stock.getToken(), taskType);

                                if (rec != null) {
                                    if ("NO_TRADE".equals(rec.getAction())) {
                                        noTradeCount.incrementAndGet();
                                    } else {
                                        actionableCount.incrementAndGet();
                                    }
                                } else {
                                    errorCount.incrementAndGet();
                                }
                            } else if ("EOD_SETTLEMENT".equals(taskType)) {
                                engineService.processEodPnl(stock.getName(), stock.getToken());
                                actionableCount.incrementAndGet();
                            } else {
                                log.warn("⚠️ Unknown taskType received: {}", taskType);
                            }
                            break;

                        } catch (Exception e) {
                            String msg = e.getMessage() != null ? e.getMessage() : "";
                            String causeMsg = (e.getCause() != null && e.getCause().getMessage() != null)
                                    ? e.getCause().getMessage() : "";
                            String errorLog = msg + " " + causeMsg;

                            if (errorLog.contains("429") && attempt < maxRetries) {
                                log.warn("⏳ 429 Rate Limit hit for {} during {} (Attempt {}/{}). Cooling down...",
                                        stock.getName(), taskType, attempt, maxRetries);
                                try {
                                    Thread.sleep(3000L * attempt);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    return;
                                }
                                continue;
                            }

                            log.error("❌ Failed {} for {}: {}", taskType, stock.getName(), e.getMessage());
                            if (attempt == maxRetries) {
                                errorCount.incrementAndGet();
                            }
                            break;
                        }
                    }
                }, executor);
                futures.add(future);
            }

            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();

            log.info("======================================================");
            log.info("✅ {} SUMMARY REPORT", taskType);
            log.info("======================================================");
            log.info("Total Unique Symbols Scanned : {}", dedupedStocks.size());
            log.info("Actionable (Entry/Hold/Exit) : {}", actionableCount.get());
            log.info("No Trade (Rejected by logic) : {}", noTradeCount.get());
            log.info("Errors (API Fails/Skips)     : {}", errorCount.get());
            log.info("======================================================");

        } finally {
            if (executor != null) {
                executor.shutdown();
            }
            running.set(false);
        }
    }

    private boolean isTradingDay() {
        LocalDate today = LocalDate.now(IST);
        if (!NSEWorkingDays.isNSEWorkingDay(today)) {
            log.debug("NSE holiday ({}) - skipping advisory scheduler", today);
            return false;
        }
        return true;
    }
}
