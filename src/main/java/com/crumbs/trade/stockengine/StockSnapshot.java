package com.crumbs.trade.stockengine;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record StockSnapshot(
        String symbol,
        String tradingSymbol,
        String token,
        String exchange,
        String sector,
        boolean fno,

        // Live Quote (from SmartAPI FULL batch)
        BigDecimal ltp,
        BigDecimal open,
        BigDecimal high,
        BigDecimal low,
        BigDecimal prevClose,
        long tradeVolume,

        // Expiry Anchors (from Futures table)
        BigDecimal expiryHigh,
        BigDecimal expiryLow,
        BigDecimal expiryClose,

        // Core Moving Averages, Volatility & 3-Pillar Signal
        BigDecimal ma20,
        BigDecimal ma50,
        BigDecimal atr14,
        String trendSignal,       // BULLISH | BEARISH | CHOP

        // Supporting Technical Indicators
        BigDecimal rsi14,
        BigDecimal pivot,
        BigDecimal cprBc,
        BigDecimal cprTc,
        BigDecimal r1,
        BigDecimal s1,
        String cprSignal,         // ABOVE_CPR | INSIDE_CPR | BELOW_CPR
        BigDecimal superTrend,
        String superTrendSignal,  // BUY | SELL
        BigDecimal vwap,
        String vwapSignal,        // ABOVE | BELOW

        LocalDateTime capturedAt
) {}
