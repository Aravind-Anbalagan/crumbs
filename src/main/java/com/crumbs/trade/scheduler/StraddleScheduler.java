package com.crumbs.trade.scheduler;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.stereotype.Component;

import com.crumbs.trade.service.StraddleExecutionService;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class StraddleScheduler {

    private static final List<String> EQUITY_INDICES = List.of("NIFTY", "BANKNIFTY", "SENSEX");
    private static final List<String> MCX_COMMODITIES = List.of("CRUDEOIL", "GOLDM", "SILVERM", "NATURALGAS");

    private final StraddleExecutionService executionService;

    // ==================== REGULAR INTRADAY (9:15+ onwards) ====================
    @Schedules({
            @Scheduled(cron = "0 15-59 9 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "0 * 10-14 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "0 0-30 15 * * MON-FRI", zone = "Asia/Kolkata")
    })
    public void straddleNifty() {
        runInParallel(EQUITY_INDICES);
    }

    // ==================== MCX (16:00 - 23:45) ====================
    @Schedules({
            @Scheduled(cron = "0 * 16-22 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "0 0-45 23 * * MON-FRI", zone = "Asia/Kolkata")
    })
    public void straddleCrude() {
        runInParallel(MCX_COMMODITIES);
    }

    private void runInParallel(List<String> symbols) {
        CompletableFuture<?>[] futures = symbols.stream()
                .map(symbol -> CompletableFuture.runAsync(() -> executionService.execute(symbol)))
                .toArray(CompletableFuture[]::new);

        CompletableFuture.allOf(futures).join();
    }
}
