package com.crumbs.trade.scheduler;

import java.util.List;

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

    private static final List<String> EQUITY_INDICES = List.of("NIFTY", "BANKNIFTY", "SENSEX");
    private static final List<String> MCX_COMMODITIES = List.of("CRUDEOIL", "GOLDM", "SILVERM", "NATURALGAS");

    private final ShortStraddleService shortStraddleService;
    private final StrategyRepo strategyRepo;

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
     * Checks master strategy status once per tick, then evaluates each symbol independently
     * so an error in one instrument never blocks the others.
     */
    private void evaluateAllIfActive(List<String> symbols) {
        if (!isActive(STRATEGY_NAME)) {
            return;
        }
        for (String symbol : symbols) {
            try {
                shortStraddleService.evaluate(symbol);
            } catch (Exception e) {
                logger.error("❌ Unexpected error evaluating short straddle for {}", symbol, e);
            }
        }
    }

    private boolean isActive(String strategyName) {
        Strategy strategy = strategyRepo.findByName(strategyName);
        return strategy != null && "Y".equalsIgnoreCase(strategy.getActive());
    }
}
