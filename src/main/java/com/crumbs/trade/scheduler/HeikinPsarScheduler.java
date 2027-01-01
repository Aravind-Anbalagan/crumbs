package com.crumbs.trade.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.stereotype.Component;

import com.crumbs.trade.repo.StrategyRepo; // adjust package if different
import com.crumbs.trade.service.HeikinPsarExecutionService;

@Component
public class HeikinPsarScheduler {

    private static final Logger logger = LogManager.getLogger(HeikinPsarScheduler.class);
    private static final DateTimeFormatter timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss");

    // ================= CONFIGURATION CONSTANTS =================
    private static final String ZONE = "Asia/Kolkata";
    private static final String STRATEGY_NAME = "HEIKIN_ACHI";
    private static final Duration CACHE_TTL = Duration.ofSeconds(10);

    // Execution Tags (for logging)
    private static final String TAG_NIFTY_EXEC = "NIFTY-EXEC";
    private static final String TAG_CRUDE_EXEC = "CRUDEOIL-EXEC";
    private static final String TAG_SCALP_MONITOR = "SCALP-MONITOR";
    private static final String TAG_RETRACEMENT_MONITOR = "RETRACEMENT-MONITOR";

    private volatile boolean stateRestored = false;
    private final AtomicReference<CachedStatus> statusCache =
            new AtomicReference<>(new CachedStatus(false, Instant.EPOCH));

    @Autowired
    private StrategyRepo strategyRepo;

    @Autowired
    private HeikinPsarExecutionService executionService;

    // ------------------- NIFTY (5-Min Candle Generation & Entry/Exit) -------------------
    @Schedules({
            @Scheduled(cron = "5 20-59/5 9 * * MON-FRI", zone = ZONE),
            @Scheduled(cron = "5 */5 10-14 * * MON-FRI", zone = ZONE),
            @Scheduled(cron = "5 0-25/5 15 * * MON-FRI", zone = ZONE)
    })
    public void runNifty() {
        runIfEnabled(TAG_NIFTY_EXEC, () -> executionService.commonExecutionNifty());
    }

    // ------------------- CRUDEOILM (5-Min Candle Generation & Entry/Exit) -------------------
    @Schedules({
            @Scheduled(cron = "5 */5 16-22 * * MON-FRI", zone = ZONE),
            @Scheduled(cron = "5 0-30/5 23 * * MON-FRI", zone = ZONE)
    })
    public void runCrudeOilM() {
        runIfEnabled(TAG_CRUDE_EXEC, () -> executionService.commonExecutionMcx());
    }

    // ------------------- FAST-LOOP SCALPING MONITOR -------------------
    @Scheduled(fixedDelay = 10000, zone = ZONE)
    public void monitorScalpPositions() {
        runIfEnabled(TAG_SCALP_MONITOR, () -> executionService.monitorActiveScalpTrades());
    }

    // ------------------- FAST-LOOP RETRACEMENT MONITOR -------------------
    @Scheduled(fixedDelay = 1000, zone = ZONE)
    public void monitorRetracements() {
        runIfEnabled(TAG_RETRACEMENT_MONITOR, () -> executionService.monitorPendingRetracements());
    }

    // ------------------- HEARTBEAT -------------------
    @Schedules({
            @Scheduled(cron = "0 */5 9-22 * * MON-FRI", zone = ZONE),
            @Scheduled(cron = "0 0-30/5 23 * * MON-FRI", zone = ZONE)
    })
    public void heartbeat() {
        logger.info("Scheduler OK @ {} ({} active={})",
                LocalDateTime.now().format(timeFormat), STRATEGY_NAME, isStrategyEnabled());
    }

    // ------------------- STATE RESTORATION -------------------
    @Scheduled(initialDelay = 30000, fixedDelay = 60000)
    public void restoreState() {
        if (stateRestored) {
            return;
        }
        executionService.restoreStateOnStartup();
        stateRestored = true;
    }

    // ------------------- HELPERS -------------------
    private boolean isStrategyEnabled() {
        CachedStatus cached = statusCache.get();
        Instant now = Instant.now();
        if (Duration.between(cached.fetchedAt(), now).compareTo(CACHE_TTL) < 0) {
            return cached.enabled();
        }

        boolean enabled = false;
        try {
            enabled = Optional.ofNullable(strategyRepo.findByName(STRATEGY_NAME))
                    .map(s -> "Y".equalsIgnoreCase(s.getActive())
                            && "Y".equalsIgnoreCase(s.getExecute()))
                    .orElse(false);
        } catch (Exception e) {
            logger.error("Failed to fetch strategy status for name={}", STRATEGY_NAME, e);
        }

        statusCache.set(new CachedStatus(enabled, now));
        return enabled;
    }

    private void runIfEnabled(String name, Runnable r) {
        if (!isStrategyEnabled()) {
            return;
        }
        runSafely(name, r);
    }

    private void runSafely(String name, Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            logger.error("{} failed", name, e);
        }
    }

    private record CachedStatus(boolean enabled, Instant fetchedAt) {}
}
