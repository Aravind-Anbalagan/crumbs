package com.crumbs.trade.scheduler;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.Schedules;
import org.springframework.stereotype.Component;

import com.crumbs.trade.service.StraddleExecutionService;

@Component
public class StraddleScheduler {

    private static final Logger logger = LoggerFactory.getLogger(StraddleScheduler.class);

    private static final List<String> EQUITY_INDICES = List.of("NIFTY", "BANKNIFTY", "SENSEX");
    private static final List<String> MCX_COMMODITIES = List.of("CRUDEOIL", "GOLDM", "SILVERM", "NATURALGAS");

    private static final long SYMBOL_TIMEOUT_SECONDS = 45;

    private final StraddleExecutionService executionService;
    private final Executor tradeExecutor;

    public StraddleScheduler(
            StraddleExecutionService executionService,
            @Qualifier("tradeExecutor") Executor tradeExecutor) {
        this.executionService = executionService;
        this.tradeExecutor = tradeExecutor;
    }

    // ==================== REGULAR INTRADAY (9:15 AM - 3:30 PM) ====================
    @Schedules({
            @Scheduled(cron = "0 15-59 9 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "0 * 10-14 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "0 0-30 15 * * MON-FRI", zone = "Asia/Kolkata")
    })
    public void straddleNifty() {
        runInParallel(EQUITY_INDICES);
    }

    // ==================== MCX (09:00:30 - 23:55:30, staggered 30s from NSE) ====================
    @Schedules({
            @Scheduled(cron = "30 * 9-22 * * MON-FRI", zone = "Asia/Kolkata"),
            @Scheduled(cron = "30 0-55 23 * * MON-FRI", zone = "Asia/Kolkata")
    })
    public void straddleCrude() {
        runInParallel(MCX_COMMODITIES);
    }

    private void runInParallel(List<String> symbols) {
        CompletableFuture<?>[] futures = symbols.stream()
                .map(symbol -> CompletableFuture
                        .runAsync(() -> executionService.execute(symbol), tradeExecutor)
                        .orTimeout(SYMBOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .exceptionally(ex -> {
                            logger.error("⏱️ Straddle fetch failed or timed out for {}: {}", symbol, ex.getMessage(), ex);
                            return null;
                        }))
                .toArray(CompletableFuture[]::new);

        CompletableFuture.allOf(futures).join();
    }
}
