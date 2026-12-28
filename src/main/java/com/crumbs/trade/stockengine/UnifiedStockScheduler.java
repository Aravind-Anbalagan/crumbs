package com.crumbs.trade.stockengine;

import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.service.FuturesStrategyService;
import com.crumbs.trade.utility.NSEWorkingDays;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
@RequiredArgsConstructor
public class UnifiedStockScheduler {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime MARKET_START = LocalTime.of(9, 15);
    private static final LocalTime MARKET_END   = LocalTime.of(15, 30);

    private final StockMarketDataEngine stockEngine;
    private final FuturesStrategyService futuresStrategyService;
    private final StrategyRepo strategyRepo;
    private final AtomicBoolean running = new AtomicBoolean(false);

    /**
     * 08:45 AM: Pre-market setup.
     * 1. Expiry OHLC cache in `futures` (0 calls unless expiry cycle rolled over).
     * 2. Missing/stale baselines in `stock_daily_state` (0 calls on normal trading days).
     */
    @Scheduled(cron = "0 45 8 * * MON-FRI", zone = "Asia/Kolkata")
    public void runPreMarketSetup() {
        if (!isTradingDay() || (!isActive("FUTURE") && !isActive("STOCK"))) return;

        runGuarded("PRE_MARKET_SETUP", () -> {
            try {
                futuresStrategyService.initializeDailyExpiryStructure();
            } catch (Exception | com.angelbroking.smartapi.http.exceptions.SmartAPIException e) {
                log.error("🛑 Expiry pre-cache failed: {}", e.getMessage(), e);
            }
            if (isActive("STOCK")) {
                stockEngine.seedMissingOrStaleBaselines();
            }
        });
    }

    /**
     * 09:20 AM: Opening snapshot for NIFTY 500 `indicator` screener (quote-only, ~4 sec).
     * Does NOT trigger Futures 1H breakout scan since the first 1H candle hasn't closed yet.
     */
    @Scheduled(cron = "0 20 9 * * MON-FRI", zone = "Asia/Kolkata")
    public void runOpeningScreenerSnapshot() {
        if (!isTradingDay() || !isActive("STOCK")) return;
        runGuarded("OPEN_SCREENER", () -> stockEngine.refreshUnified(true, false));
    }

    /**
     * 10:16, 11:16, 12:16, 13:16, 14:16, 15:16 IST:
     * Single unified hourly run -> 1 batch quote fetch -> Indicator upsert + Fast Futures breakout scan.
     */
    @Scheduled(cron = "0 16 10-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void runHourlyUnifiedScan() {
        if (!isTradingDay()) return;
        boolean futureActive = isActive("FUTURE");
        boolean stockActive  = isActive("STOCK");
        if (!futureActive && !stockActive) return;

        LocalTime now = LocalTime.now(IST);
        if (now.isBefore(MARKET_START) || now.isAfter(MARKET_END)) return;

        runGuarded("HOURLY_UNIFIED", () -> executePipeline(stockActive, futureActive, false));
    }

    /**
     * 15:31 PM IST: Final EOD settlement.
     * Refreshes closing quotes, rolls `stock_daily_state` forward for tomorrow,
     * settles `futures_break_event`, and sends the Telegram EOD report.
     */
    @Scheduled(cron = "0 31 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void runEodUnifiedSettlement() {
        if (!isTradingDay()) return;
        boolean futureActive = isActive("FUTURE");
        boolean stockActive  = isActive("STOCK");
        if (!futureActive && !stockActive) return;

        runGuarded("EOD_UNIFIED", () -> {
            executePipeline(stockActive, futureActive, true);
            if (futureActive) {
                futuresStrategyService.sendEODReport();
            }
        });
    }

    private void executePipeline(boolean stockActive, boolean futureActive, boolean isEod) {
        long startMs = System.currentTimeMillis();

        // Step 1: Single shared batch FULL quote fetch (+ indicator upsert + optional EOD roll)
        StockMarketDataEngine.RefreshResult refresh = stockEngine.refreshUnified(stockActive, isEod);

        // Step 2: Hand in-memory quotes + shared SmartConnect session straight to FuturesStrategy
        if (futureActive && refresh.session() != null && !refresh.snapshots().isEmpty()) {
            futuresStrategyService.processFromSnapshots(
                    refresh.session(),
                    refresh.snapshots(),
                    refresh.indexByName(),
                    isEod
            );
        }

        log.info("✅ [UNIFIED PIPELINE] Completed (isEod={}) in {} ms", isEod, System.currentTimeMillis() - startMs);
    }

    private void runGuarded(String label, Runnable task) {
        if (!running.compareAndSet(false, true)) {
            log.warn("⏳ [UNIFIED SCHEDULER] Skipping {} — previous run still active.", label);
            return;
        }
        try {
            task.run();
        } catch (Exception e) {
            log.error("❌ [UNIFIED SCHEDULER] {} failed: {}", label, e.getMessage(), e);
        } finally {
            running.set(false);
        }
    }

    private boolean isTradingDay() {
        return NSEWorkingDays.isNSEWorkingDay(LocalDate.now(IST));
    }

    private boolean isActive(String strategyName) {
        var cfg = strategyRepo.findByName(strategyName);
        return cfg != null && "Y".equalsIgnoreCase(cfg.getActive());
    }
}
