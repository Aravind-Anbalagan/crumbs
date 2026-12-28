package com.crumbs.trade.scheduler;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.service.FuturesStrategyService;
import com.crumbs.trade.utility.NSEWorkingDays;

@Component
public class FuturesStrategyScheduler {

    private static final Logger logger = LogManager.getLogger(FuturesStrategyScheduler.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // Exact NSE Equity timings
    private static final LocalTime MARKET_START = LocalTime.of(9, 15);
    private static final LocalTime MARKET_END   = LocalTime.of(15, 30);

    // Prevents concurrent multi-index scans from colliding on Angel One rate limits
    private final AtomicBoolean scanRunning = new AtomicBoolean(false);

    @Autowired
    private FuturesStrategyService futuresStrategyService;

    @Autowired
    private StrategyRepo strategyRepo;

    /**
     * Pre-Cache Initialization Step
     * Runs at 8:45 AM IST on NSE working days across all active indexes.
     */
    @Scheduled(cron = "0 45 8 * * MON-FRI", zone = "Asia/Kolkata")
    public void runMorningStructureInitialization() {
        if (!isActive("FUTURE") || !isTradingDay()) {
            return;
        }
        try {
            logger.info("🌅 Beginning morning pre-cache initialization scheduler...");
            futuresStrategyService.initializeDailyExpiryStructure();
            logger.info("🌅 Morning initialization setup complete.");
        } catch (Exception | SmartAPIException e) {
            logger.error("🛑 Critical exception during morning structure initialization", e);
        }
    }

    /**
     * Hourly NSE Execution (9:16, 10:16, 11:16, 12:16, 13:16, 14:16, 15:16 IST)
     * Shifted to minute 16 so the prior 1-hour candle has closed on Angel One.
     */
    @Scheduled(cron = "0 16 9-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void schedulerHourlyNse() {
        if (!isActive("FUTURE") || !isTradingDay()) {
            return;
        }
        executeIfMarketOpen();
    }

    /**
     * Final EOD Execution at 3:31 PM IST
     * Runs 1 minute after close with bypassMarketHours=true so closing ticks
     * and the final 1H candle are settled and not rejected by the 15:30 cutoff.
     */
    @Scheduled(cron = "0 31 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void schedulerEOD() {
        if (!isActive("FUTURE") || !isTradingDay()) {
            return;
        }

        // 1. Run closing scan + position/SL tracking across all active indexes
        executeScan(true);

        // 2. Send the EOD active positions report
        try {
            futuresStrategyService.sendEODReport();
        } catch (Exception e) {
            logger.error("Failed to send EOD report", e);
        }
    }

    /**
     * Lightweight BOS recheck — runs every 15 min using WebSocket LTPs (no broker REST calls).
     */
    @Scheduled(cron = "0 */15 9-15 * * MON-FRI", zone = "Asia/Kolkata")
    public void schedulerBosRecheck() {
        if (!isActive("FUTURE") || !isTradingDay()) {
            return;
        }
        LocalTime now = LocalTime.now(IST);
        if (now.isBefore(MARKET_START) || now.isAfter(MARKET_END)) {
            return;
        }
        try {
            //futuresStrategyService.recheckAllBosOnly();
        } catch (Exception e) {
            logger.error("BOS recheck failed", e);
        }
    }

    private void executeIfMarketOpen() {
        LocalTime now = LocalTime.now(IST);

        if (now.isBefore(MARKET_START) || now.isAfter(MARKET_END)) {
            logger.info("Market Closed - skipping execution (Current Time: {})", now);
            return;
        }

        executeScan(false);
    }

    private void executeScan(boolean bypassMarketHours) {
        if (!scanRunning.compareAndSet(false, true)) {
            logger.warn("⏳ Skipping scheduled futures scan — a previous scan is still running");
            return;
        }

        try {
            logger.info("Scheduled futures strategy execution started (bypassMarketHours={})", bypassMarketHours);
            futuresStrategyService.executeAll(bypassMarketHours);
        } catch (Exception | SmartAPIException e) {
            logger.error("Scheduled execution failed", e);
        } finally {
            scanRunning.set(false);
        }
    }

    private boolean isTradingDay() {
        LocalDate today = LocalDate.now(IST);
        if (!NSEWorkingDays.isNSEWorkingDay(today)) {
            logger.debug("NSE holiday ({}) - skipping futures scheduler", today);
            return false;
        }
        return true;
    }

    private boolean isActive(String strategy) {
        var config = strategyRepo.findByName(strategy);
        return config != null && "Y".equalsIgnoreCase(config.getActive());
    }
}