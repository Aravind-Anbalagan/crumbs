package com.crumbs.trade.dto;

import java.math.BigDecimal;
import java.time.Instant;

public record SrActionPlan(
        String symbol,
        String exchange,
        Action action,
        String allowedSide,          // BUY | SELL | NONE
        BigDecimal currentPrice,     // Last closed 5m candle close
        long candleEpochSec,         // Last closed 5m candle open epoch (for deduplication)
        BigDecimal strongSupport,
        BigDecimal strongResistance,
        BigDecimal zoneBuffer,
        BigDecimal atr14,
        BigDecimal spotInvalidation, // Frozen Spot SL level for the trade
        BigDecimal spotTarget,       // Opposing S/R wall (null on open-ended breakout)
        BigDecimal roomToRiskRatio,  // For RECLAIM/REJECT: |target - px| / |px - invalidation|
        boolean candleQualityOk,     // No climax spike (>2.5x ATR) & no >40% opposing wick
        String reason,
        Instant evaluatedAt
) {
    public enum Action {
        RECLAIM_BUY,
        BREAKOUT_BUY,
        REJECT_SELL,
        BREAKDOWN_SELL,
        ARMED_BUY,
        ARMED_SELL,
        WAIT,
        EXTENDED,
        INVALIDATED,
        SIDEWAYS
    }

    public boolean isEntrySignal() {
        return action == Action.RECLAIM_BUY
                || action == Action.BREAKOUT_BUY
                || action == Action.REJECT_SELL
                || action == Action.BREAKDOWN_SELL;
    }

    public boolean isBuySetup() {
        return action == Action.RECLAIM_BUY || action == Action.BREAKOUT_BUY;
    }

    public boolean isSellSetup() {
        return action == Action.REJECT_SELL || action == Action.BREAKDOWN_SELL;
    }
}
