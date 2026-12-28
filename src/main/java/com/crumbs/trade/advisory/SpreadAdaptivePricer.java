package com.crumbs.trade.advisory;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

@Component
public class SpreadAdaptivePricer {

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final BigDecimal TWO = BigDecimal.valueOf(2);
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    public record PriceDecision(
            BigDecimal targetPrice,
            BigDecimal limitCap,
            BigDecimal slippageBuffer,
            double effectiveSlippagePct,
            boolean autoSlippage,
            String tier,        // TIGHT | MODERATE | WIDE | LTP_FALLBACK
            String rationale
    ) {}

    public BigDecimal resolveTickSize(String exchange, String underlying,
                                      List<BrokerOrderGateway.DepthLevel> levels) {
        String exch = exchange != null ? exchange.toUpperCase() : "";
        String und = underlying != null ? underlying.toUpperCase() : "";

        if (levels != null && !levels.isEmpty()) {
            List<BigDecimal> sortedPrices = levels.stream()
                    .map(BrokerOrderGateway.DepthLevel::price)
                    .filter(p -> p != null && p.compareTo(ZERO) > 0)
                    .distinct()
                    .sorted()
                    .toList();

            boolean hasNonMultipleOf5Paise = sortedPrices.stream().anyMatch(p -> !isMultipleOf(p, "0.05"));
            boolean hasNonMultipleOf10Paise = sortedPrices.stream().anyMatch(p -> !isMultipleOf(p, "0.10"));
            boolean hasNonMultipleOf100Paise = sortedPrices.stream().anyMatch(p -> !isMultipleOf(p, "1.00"));

            BigDecimal minStep = null;
            for (int i = 1; i < sortedPrices.size(); i++) {
                BigDecimal diff = sortedPrices.get(i).subtract(sortedPrices.get(i - 1));
                if (diff.compareTo(ZERO) > 0 && (minStep == null || diff.compareTo(minStep) < 0)) {
                    minStep = diff;
                }
            }

            if (exch.contains("MCX")) {
                if (hasNonMultipleOf10Paise) return new BigDecimal("0.05");
                if (hasNonMultipleOf100Paise) return new BigDecimal("0.10");
                return (und.contains("NATURALGAS") || und.contains("NATGAS"))
                        ? new BigDecimal("0.10")
                        : BigDecimal.ONE;
            }

            // NSE / BSE / NFO / BFO (supports ₹0.01, ₹0.05, ₹0.10, ₹0.20, ₹0.50, ₹1.00)
            if (hasNonMultipleOf5Paise) return new BigDecimal("0.01");
            if (hasNonMultipleOf10Paise) return new BigDecimal("0.05");

            BigDecimal refPx = sortedPrices.get(sortedPrices.size() / 2);
            if (minStep != null) {
                if (refPx.compareTo(new BigDecimal("30000")) > 0
                        && sortedPrices.stream().allMatch(p -> isMultipleOf(p, "0.20"))
                        && minStep.compareTo(new BigDecimal("0.20")) == 0) {
                    return new BigDecimal("0.20");
                }
                if (refPx.compareTo(new BigDecimal("10000")) >= 0
                        && sortedPrices.stream().allMatch(p -> isMultipleOf(p, "1.00"))
                        && minStep.compareTo(BigDecimal.ONE) == 0) {
                    return BigDecimal.ONE;
                }
                if (refPx.compareTo(new BigDecimal("5000")) >= 0
                        && sortedPrices.stream().allMatch(p -> isMultipleOf(p, "0.50"))
                        && minStep.compareTo(new BigDecimal("0.50")) == 0) {
                    return new BigDecimal("0.50");
                }
                if (refPx.compareTo(new BigDecimal("1000")) >= 0
                        && minStep.compareTo(new BigDecimal("0.10")) == 0) {
                    return new BigDecimal("0.10");
                }
            }
            return new BigDecimal("0.05");
        }

        if (exch.contains("MCX")) {
            return (und.contains("NATURALGAS") || und.contains("NATGAS"))
                    ? new BigDecimal("0.10")
                    : BigDecimal.ONE;
        }
        return new BigDecimal("0.05");
    }

    public BigDecimal computeReferencePrice(BrokerOrderGateway.MarketDepth depth) {
        BigDecimal tick = safeTick(depth);
        if (hasValidBook(depth)) {
            BigDecimal mid = depth.bestBid().add(depth.bestAsk())
                    .divide(TWO, 4, RoundingMode.HALF_UP);
            return roundToTick(mid, tick, RoundingMode.HALF_UP);
        }
        return depth.ltp() != null && depth.ltp().compareTo(ZERO) > 0
                ? roundToTick(depth.ltp(), tick, RoundingMode.HALF_UP)
                : tick;
    }

    /**
     * Computes the adaptive limit price and hard slippage cap.
     * When {@code maxSlippagePct} is null or <= 0, the cap is automatically derived from the live 5-level Bid/Ask book.
     */
    public PriceDecision computeTargetPrice(String side,
                                            BrokerOrderGateway.MarketDepth depth,
                                            int qty,
                                            int attempt,
                                            BigDecimal initialRef,
                                            Double maxSlippagePct) {
        boolean isBuy = "BUY".equalsIgnoreCase(side);
        BigDecimal tick = safeTick(depth);
        BigDecimal ref = (initialRef != null && initialRef.compareTo(ZERO) > 0)
                ? initialRef
                : computeReferencePrice(depth);

        boolean validBook = hasValidBook(depth);
        double spreadPct = validBook && ref.compareTo(ZERO) > 0
                ? depth.spread().divide(ref, 6, RoundingMode.HALF_UP).multiply(HUNDRED).doubleValue()
                : -1.0;

        String tier;
        if (!validBook) {
            tier = "LTP_FALLBACK";
        } else if (spreadPct <= 0.30) {
            tier = "TIGHT";
        } else if (spreadPct <= 1.50) {
            tier = "MODERATE";
        } else {
            tier = "WIDE";
        }

        boolean isAuto = (maxSlippagePct == null || maxSlippagePct <= 0.0);
        BigDecimal capBuffer = isAuto
                ? computeAutoDepthBuffer(isBuy, depth, qty, ref, tick, tier)
                : computeManualBuffer(ref, tick, maxSlippagePct);

        BigDecimal limitCap = isBuy
                ? roundToTick(ref.add(capBuffer), tick, RoundingMode.CEILING)
                : roundToTick(ref.subtract(capBuffer), tick, RoundingMode.FLOOR).max(tick);

        BigDecimal actualBuffer = limitCap.subtract(ref).abs();
        double effectivePct = ref.compareTo(ZERO) > 0
                ? actualBuffer.divide(ref, 6, RoundingMode.HALF_UP).multiply(HUNDRED)
                .setScale(2, RoundingMode.HALF_UP).doubleValue()
                : 0.0;

        BigDecimal rawTarget;
        String stepNote;

        if (!validBook) {
            BigDecimal step = tick.multiply(BigDecimal.valueOf(Math.max(1, attempt * 2L)));
            rawTarget = isBuy ? ref.add(step) : ref.subtract(step);
            stepNote = "No depth — LTP fallback";
        } else if ("TIGHT".equals(tier)) {
            BigDecimal sweep = computeSweepPrice(isBuy, depth, qty, ref);
            BigDecimal nudge = tick.multiply(BigDecimal.valueOf(attempt));
            rawTarget = isBuy ? sweep.add(nudge) : sweep.subtract(nudge);
            stepNote = attempt == 0
                    ? "Tight book — crossing directly at " + (isBuy ? "Ask" : "Bid")
                    : "Tight chase +" + attempt + " tick(s)";
        } else if ("MODERATE".equals(tier)) {
            BigDecimal mid = depth.bestBid().add(depth.bestAsk()).divide(TWO, 4, RoundingMode.HALF_UP);
            if (attempt == 0) {
                rawTarget = mid;
                stepNote = "Moderate spread — starting at Mid";
            } else if (attempt == 1) {
                BigDecimal quarter = depth.spread().multiply(new BigDecimal("0.25"));
                rawTarget = isBuy ? mid.add(quarter) : mid.subtract(quarter);
                stepNote = "Stepping 75% across spread";
            } else {
                BigDecimal sweep = computeSweepPrice(isBuy, depth, qty, ref);
                BigDecimal nudge = tick.multiply(BigDecimal.valueOf(attempt - 2L));
                rawTarget = isBuy ? sweep.add(nudge) : sweep.subtract(nudge);
                stepNote = "Crossing to " + (isBuy ? "Ask" : "Bid") + " (attempt " + attempt + ")";
            }
        } else {
            BigDecimal quarter = depth.spread().multiply(new BigDecimal("0.25"));
            BigDecimal mid = depth.bestBid().add(depth.bestAsk()).divide(TWO, 4, RoundingMode.HALF_UP);
            if (attempt == 0) {
                rawTarget = isBuy ? depth.bestBid().add(quarter) : depth.bestAsk().subtract(quarter);
                stepNote = "Wide spread — passive +25% to avoid slippage";
            } else if (attempt == 1) {
                rawTarget = mid;
                stepNote = "Wide spread — stepping to Mid";
            } else if (attempt == 2) {
                rawTarget = isBuy ? mid.add(quarter) : mid.subtract(quarter);
                stepNote = "Wide spread — stepping 75% across book";
            } else {
                BigDecimal sweep = computeSweepPrice(isBuy, depth, qty, ref);
                BigDecimal nudge = tick.multiply(BigDecimal.valueOf(attempt - 3L));
                rawTarget = isBuy ? sweep.add(nudge) : sweep.subtract(nudge);
                stepNote = "Wide chase near " + (isBuy ? "Ask" : "Bid");
            }
        }

        BigDecimal rounded = isBuy
                ? roundToTick(rawTarget, tick, RoundingMode.CEILING)
                : roundToTick(rawTarget, tick, RoundingMode.FLOOR).max(tick);

        boolean clamped = isBuy ? rounded.compareTo(limitCap) > 0 : rounded.compareTo(limitCap) < 0;
        BigDecimal finalTarget = clamped ? limitCap : rounded;

        String capTag = isAuto
                ? String.format("Auto cap ±₹%s (%.2f%%)", actualBuffer.stripTrailingZeros().toPlainString(), effectivePct)
                : String.format("Manual cap %.2f%%", effectivePct);

        String rationale = clamped
                ? "Held at " + capTag + " — " + stepNote
                : stepNote + " · " + capTag;

        return new PriceDecision(finalTarget, limitCap, actualBuffer, effectivePct, isAuto, tier, rationale);
    }

    private BigDecimal computeAutoDepthBuffer(boolean isBuy,
                                              BrokerOrderGateway.MarketDepth depth,
                                              int qty,
                                              BigDecimal ref,
                                              BigDecimal tick,
                                              String tier) {
        if (!hasValidBook(depth)) {
            double fallbackPct;
            if (ref.compareTo(new BigDecimal("5000")) >= 0) fallbackPct = 0.25;
            else if (ref.compareTo(new BigDecimal("500")) >= 0) fallbackPct = 0.50;
            else if (ref.compareTo(new BigDecimal("50")) >= 0) fallbackPct = 1.50;
            else fallbackPct = 5.0;
            BigDecimal pctBuf = ref.multiply(BigDecimal.valueOf(fallbackPct / 100.0));
            return pctBuf.max(tick.multiply(BigDecimal.valueOf(5)));
        }

        BigDecimal sweepPrice = computeSweepPrice(isBuy, depth, qty, ref);
        BigDecimal sweepGap = sweepPrice.subtract(ref).abs();

        BigDecimal tickFloor = tick.multiply(BigDecimal.valueOf(3));
        BigDecimal spread = depth.spread();
        BigDecimal cushion;

        if ("TIGHT".equals(tier)) {
            cushion = spread.multiply(TWO).max(tickFloor);
        } else if ("MODERATE".equals(tier)) {
            cushion = spread.max(tickFloor);
        } else {
            BigDecimal halfSpread = spread.multiply(new BigDecimal("0.5")).max(tickFloor);
            BigDecimal maxWideCushion = ref.multiply(new BigDecimal("0.015"))
                    .max(tick.multiply(BigDecimal.valueOf(5)));
            cushion = halfSpread.min(maxWideCushion);
        }

        return sweepGap.add(cushion).max(tickFloor);
    }

    private BigDecimal computeManualBuffer(BigDecimal ref, BigDecimal tick, double pct) {
        return ref.multiply(BigDecimal.valueOf(pct / 100.0)).max(tick);
    }

    private BigDecimal computeSweepPrice(boolean isBuy, BrokerOrderGateway.MarketDepth depth,
                                         int qty, BigDecimal fallback) {
        List<BrokerOrderGateway.DepthLevel> book = isBuy ? depth.asks() : depth.bids();
        if (book == null || book.isEmpty()) {
            BigDecimal top = isBuy ? depth.bestAsk() : depth.bestBid();
            return top != null && top.compareTo(ZERO) > 0 ? top : fallback;
        }
        int needed = Math.max(1, qty);
        int cum = 0;
        BigDecimal lastPx = book.get(0).price();
        for (BrokerOrderGateway.DepthLevel lvl : book) {
            lastPx = lvl.price();
            cum += Math.max(0, lvl.quantity());
            if (cum >= needed) {
                return lastPx;
            }
        }
        return lastPx;
    }

    private static boolean isMultipleOf(BigDecimal price, String step) {
        return price.remainder(new BigDecimal(step)).compareTo(ZERO) == 0;
    }

    private static boolean hasValidBook(BrokerOrderGateway.MarketDepth d) {
        return d != null
                && d.bestBid() != null && d.bestBid().compareTo(ZERO) > 0
                && d.bestAsk() != null && d.bestAsk().compareTo(ZERO) > 0
                && d.bestAsk().compareTo(d.bestBid()) >= 0;
    }

    private static BigDecimal safeTick(BrokerOrderGateway.MarketDepth d) {
        return (d != null && d.tickSize() != null && d.tickSize().compareTo(ZERO) > 0)
                ? d.tickSize()
                : new BigDecimal("0.05");
    }

    private static BigDecimal roundToTick(BigDecimal value, BigDecimal tick, RoundingMode mode) {
        if (value == null || tick == null || tick.compareTo(ZERO) <= 0) return ZERO;
        BigDecimal ticks = value.divide(tick, 0, mode);
        return ticks.multiply(tick).setScale(2, RoundingMode.HALF_UP);
    }
}
