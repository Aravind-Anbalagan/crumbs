package com.crumbs.trade.scheduler;

import java.time.LocalTime;
import java.time.ZoneId;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.crumbs.trade.service.TrendVwapOrderService;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class TrendVwapScheduler {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalTime MONITOR_END = LocalTime.of(23, 30);

    private final TrendVwapOrderService trendVwapOrderService;

    /**
     * Background S/R plan refresher at :05s past every minute (09:00–23:30 IST).
     * Runs on a separate refresher thread so candle HTTP calls never block risk exits.
     */
    @Scheduled(cron = "5 * 9-23 * * MON-FRI", zone = "Asia/Kolkata")
    public void refreshSrPlans() {
        if (LocalTime.now(IST).isAfter(MONITOR_END)) {
            return;
        }
        trendVwapOrderService.triggerSrRefresh();
    }

    /**
     * Fast 2-second risk monitor covering NSE (09:15–15:30) and MCX (09:00–23:30) IST.
     * Skips idle DB polling when no legs are open (synced every 60s).
     */
    @Scheduled(cron = "*/2 * 9-23 * * MON-FRI", zone = "Asia/Kolkata")
    public void monitorRisk() {
        if (LocalTime.now(IST).isAfter(MONITOR_END)) {
            return;
        }
        trendVwapOrderService.triggerRiskMonitor();
    }

    /**
     * Guaranteed EOD auto square-off for NSE at 15:20 IST.
     */
    @Scheduled(cron = "0 20 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void eodSquareOffNse() {
        trendVwapOrderService.eodSquareOffNse();
    }

    /**
     * Guaranteed EOD auto square-off for MCX at 23:20 IST (10 mins before 23:30 close).
     */
    @Scheduled(cron = "0 20 23 * * MON-FRI", zone = "Asia/Kolkata")
    public void eodSquareOffMcx() {
        trendVwapOrderService.eodSquareOffMcx();
    }
}
