package com.crumbs.trade.scheduler;

import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.service.LevelService;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.time.ZoneId;

@Component
@RequiredArgsConstructor
public class LevelScheduler {

    private final LevelService levelService;
    private final StrategyRepo strategyRepo;

    private static final ZoneId IST            = ZoneId.of("Asia/Kolkata");
    private static final String SYMBOL_NIFTY   = "NIFTY";
    private static final String SYMBOL_CRUDE   = "CRUDEOIL";
    private static final String STRATEGY_LEVEL = "LEVEL";
    private static final String ACTIVE_STATUS  = "Y";

    /**
     * 15-min -> Refresh Strong HTF S/R & Trend context.
     */
    @Scheduled(cron = "0 0/15 * * * MON-FRI", zone = "Asia/Kolkata")
    public void runLevelGeneration() {
        if (!isActive(STRATEGY_LEVEL)) return;

        LocalTime now = LocalTime.now(IST);
        if (isNiftyTime(now)) {
            levelService.generateLevels(SYMBOL_NIFTY);
        }
        if (isCrudeTime(now)) {
            levelService.generateLevels(SYMBOL_CRUDE);
        }
    }

    /**
     * 1-min -> Alert & Trade Engine.
     * Covers Nifty (09:15-15:30) and Crude (16:00-23:30).
     */
    @Scheduled(cron = "0 15-59 9 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "0 * 10-14 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "0 0-30 15 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "0 * 16-22 * * MON-FRI", zone = "Asia/Kolkata")
    @Scheduled(cron = "0 0-30 23 * * MON-FRI", zone = "Asia/Kolkata")
    public void runTradeEngine() {
        if (!isActive(STRATEGY_LEVEL)) return;

        LocalTime now = LocalTime.now(IST);
        levelService.processSymbol(SYMBOL_NIFTY, isNiftyTime(now));
        levelService.processSymbol(SYMBOL_CRUDE, isCrudeTime(now));
    }

    // -------------------------------------------------------------------------
    // Helper Methods
    // -------------------------------------------------------------------------

    private boolean isNiftyTime(LocalTime now) {
        return !now.isBefore(LocalTime.of(9, 15)) && !now.isAfter(LocalTime.of(15, 15));
    }

    private boolean isCrudeTime(LocalTime now) {
        return !now.isBefore(LocalTime.of(16, 0)) && !now.isAfter(LocalTime.of(23, 30));
    }

    private boolean isActive(String strategyName) {
        Strategy s = strategyRepo.findByName(strategyName);
        return s != null && ACTIVE_STATUS.equalsIgnoreCase(s.getActive());
    }
}
