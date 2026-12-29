package com.crumbs.trade.scheduler;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.stereotype.Component;

import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.service.ShortStraddleService;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class ShortStraddleScheduler {

    private static final Logger logger = LoggerFactory.getLogger(ShortStraddleScheduler.class);
    private static final String STRATEGY_NAME = "SHORT_STRADDLE";
    private static final long ACTIVE_CACHE_TTL_MS = 15_000L;

    private static final List<String> EQUITY_INDICES = List.of("NIFTY", "BANKNIFTY", "SENSEX");
    private static final List<String> MCX_COMMODITIES = List.of("CRUDEOIL", "GOLDM", "SILVERM", "NATURALGAS");

    private final ShortStraddleService shortStraddleService;
    private final StrategyRepo strategyRepo;

    private final Map<String, AtomicBoolean> inProgress = new ConcurrentHashMap<>();
    private final Object activeCheckLock = new Object();
    private volatile boolean cachedActive = false;
    private volatile long lastActiveCheckMs = 0L;

    // ==================== EQUITY INDICES (9:20:00 AM - 3:30:59 PM) ====================
    @Schedules({
            @Scheduled(cron = "* 20-59 9 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "* * 10-14 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "* 0-30 15 * * MON-FRI", zone = "Asia/Kolkata")
    })
    public void straddleIndices() {
        evaluateAllIfActive(EQUITY_INDICES);
    }

    // ==================== MCX COMMODITIES (4:00:00 PM - 11:31:59 PM) ====================
    @Schedules({
            @Scheduled(cron = "* * 16-22 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "* 0-31 23 * * MON-FRI", zone = "Asia/Kolkata")
    })
    public void straddleCrude() {
        evaluateAllIfActive(MCX_COMMODITIES);
    }

    /**
     * Checks cached master strategy status, then evaluates each symbol independently
     * while guarding against overlapping executions for the same symbol.
     */
    private void evaluateAllIfActive(List<String> symbols) {
        if (!isActive(STRATEGY_NAME)) {
            return;
        }
        for (String symbol : symbols) {
            AtomicBoolean running = inProgress.computeIfAbsent(symbol, k -> new AtomicBoolean(false));
            if (!running.compareAndSet(false, true)) {
                continue;
            }
            try {
                shortStraddleService.evaluate(symbol);
            } catch (Exception e) {
                logger.error("❌ Unexpected error evaluating short straddle for {}", symbol, e);
            } finally {
                running.set(false);
            }
        }
    }

    private boolean isActive(String strategyName) {
        long now = System.currentTimeMillis();
        if (now - lastActiveCheckMs < ACTIVE_CACHE_TTL_MS) {
            return cachedActive;
        }
        synchronized (activeCheckLock) {
            now = System.currentTimeMillis();
            if (now - lastActiveCheckMs < ACTIVE_CACHE_TTL_MS) {
                return cachedActive;
            }
            try {
                Strategy strategy = strategyRepo.findByName(strategyName);
                cachedActive = strategy != null && "Y".equalsIgnoreCase(strategy.getActive());
                lastActiveCheckMs = now;
            } catch (Exception e) {
                logger.error("❌ Failed to refresh strategy active flag for {}", strategyName, e);
            }
            return cachedActive;
        }
    }
}
