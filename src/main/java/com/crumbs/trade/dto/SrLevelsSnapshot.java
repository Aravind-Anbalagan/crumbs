package com.crumbs.trade.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Collection;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;

public record SrLevelsSnapshot(
        String symbol,
        String exchange,
        BigDecimal refSpot,
        BigDecimal atr14,                                 // 5m ATR14 for instrument-agnostic buffers
        NavigableMap<BigDecimal, MergedWall> supports,    // Unmodifiable ascending TreeMap
        NavigableMap<BigDecimal, MergedWall> resistances, // Unmodifiable ascending TreeMap
        Instant updatedAt,
        boolean degraded
) {
    private static final BigDecimal WALL_TRAP_ATR_MULT  = new BigDecimal("0.75");
    private static final BigDecimal WALL_TRAP_MIN_PCT   = new BigDecimal("0.0015"); // 0.15%
    private static final BigDecimal MAX_CHASE_ATR_MULT  = new BigDecimal("3.00");
    private static final BigDecimal MAX_CHASE_MIN_PCT   = new BigDecimal("0.0060"); // 0.60%
    private static final BigDecimal SL_BUF_ATR_MULT     = new BigDecimal("0.25");
    private static final BigDecimal SL_BUF_MIN_PCT      = new BigDecimal("0.0005"); // 0.05%
    private static final BigDecimal SL_BUF_MAX_PCT      = new BigDecimal("0.0040"); // 0.40%
    private static final BigDecimal FALLBACK_SL_ATR     = new BigDecimal("1.50");
    private static final BigDecimal FALLBACK_SL_MIN_PCT = new BigDecimal("0.0025"); // 0.25%
    private static final BigDecimal MIN_ROOM_TO_RISK    = new BigDecimal("1.50");

    public record MergedWall(
            BigDecimal price,
            Set<String> timeFrames, // e.g., ["15m", "1H", "1D"]
            boolean majorWall       // true if 15m+ TF present or >= 2 TFs merged
    ) {
        public String label() {
            return price.setScale(2, RoundingMode.HALF_UP).toPlainString()
                    + " [" + String.join(",", timeFrames) + "]";
        }
    }

    public enum LocationStatus {
        GOOD_REGION,
        BLOCKED_NEAR_WALL,
        OVEREXTENDED,
        POOR_ROOM_TO_RISK,
        WARMING_UP,
        INVALID_INPUT
    }

    public record LocationCheck(
            LocationStatus status,
            boolean approved,
            MergedWall anchorWall,       // Behind-you Support (BULL) or Resistance (BEAR)
            MergedWall opposingWall,     // Ahead Resistance (BULL) or Support (BEAR)
            BigDecimal spotInvalidation, // Tight frozen Spot SL behind anchorWall
            BigDecimal spotTarget,       // Opposing wall price (null if open sky)
            BigDecimal slBuffer,
            BigDecimal roomToRiskRatio,
            String reason
    ) {
        public static LocationCheck rejected(LocationStatus status, MergedWall anchor, MergedWall opposing,
                                             BigDecimal rr, String reason) {
            return new LocationCheck(status, false, anchor, opposing, null,
                    opposing != null ? opposing.price() : null, null, rr, reason);
        }
    }

    public Optional<MergedWall> nearestResistanceAbove(BigDecimal spot, boolean majorOnly) {
        return findFirst(resistances.tailMap(spot, false).values(), majorOnly);
    }

    public Optional<MergedWall> nearestSupportBelow(BigDecimal spot, boolean majorOnly) {
        return findFirst(supports.headMap(spot, false).descendingMap().values(), majorOnly);
    }

    public Optional<MergedWall> nearestSupportAtOrBelow(BigDecimal spot, boolean majorOnly) {
        return findFirst(supports.headMap(spot, true).descendingMap().values(), majorOnly);
    }

    public Optional<MergedWall> nearestResistanceAtOrAbove(BigDecimal spot, boolean majorOnly) {
        return findFirst(resistances.tailMap(spot, true).values(), majorOnly);
    }

    private Optional<MergedWall> findFirst(Collection<MergedWall> ordered, boolean majorOnly) {
        return ordered.stream().filter(w -> !majorOnly || w.majorWall()).findFirst();
    }

    /**
     * Pure S/R location evaluator for a directional VWAP signal.
     * isBullish = true  -> SELL PE (needs clearance below Resistance, Support behind Spot)
     * isBullish = false -> SELL CE (needs clearance above Support, Resistance behind Spot)
     */
    public LocationCheck evaluateSellRegion(BigDecimal spot, boolean isBullish) {
        if (spot == null || spot.signum() <= 0) {
            return LocationCheck.rejected(LocationStatus.INVALID_INPUT, null, null, null, "Invalid spot");
        }

        BigDecimal safeAtr = (atr14 != null && atr14.signum() > 0) ? atr14 : BigDecimal.ZERO;
        BigDecimal wallTrapBuf = safeAtr.multiply(WALL_TRAP_ATR_MULT)
                .max(spot.multiply(WALL_TRAP_MIN_PCT)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal maxChaseDist = safeAtr.multiply(MAX_CHASE_ATR_MULT)
                .max(spot.multiply(MAX_CHASE_MIN_PCT)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal slBuf = safeAtr.multiply(SL_BUF_ATR_MULT)
                .max(spot.multiply(SL_BUF_MIN_PCT))
                .min(spot.multiply(SL_BUF_MAX_PCT)).setScale(2, RoundingMode.HALF_UP);

        MergedWall opposing = isBullish
                ? nearestResistanceAbove(spot, true).orElse(null)
                : nearestSupportBelow(spot, true).orElse(null);

        MergedWall anchor = isBullish
                ? nearestSupportAtOrBelow(spot, true)
                .or(() -> nearestSupportAtOrBelow(spot, false)).orElse(null)
                : nearestResistanceAtOrAbove(spot, true)
                .or(() -> nearestResistanceAtOrAbove(spot, false)).orElse(null);

        BigDecimal roomAhead = null;
        if (opposing != null) {
            roomAhead = isBullish ? opposing.price().subtract(spot) : spot.subtract(opposing.price());
            // Gate 1: Opposing major wall right in front of Spot
            if (roomAhead.compareTo(wallTrapBuf) < 0) {
                return LocationCheck.rejected(LocationStatus.BLOCKED_NEAR_WALL, anchor, opposing, null,
                        String.format("Spot %s too close to opposing %s (room=%s < buf=%s)",
                                fmt(spot), opposing.label(), fmt(roomAhead), fmt(wallTrapBuf)));
            }
        }

        BigDecimal riskBehind = null;
        if (anchor != null) {
            riskBehind = isBullish ? spot.subtract(anchor.price()) : anchor.price().subtract(spot);
            // Gate 2: Overextended / huge gap away from behind-you S/R anchor
            if (riskBehind.compareTo(maxChaseDist) > 0) {
                return LocationCheck.rejected(LocationStatus.OVEREXTENDED, anchor, opposing, null,
                        String.format("Spot %s overextended from anchor %s (dist=%s > max=%s)",
                                fmt(spot), anchor.label(), fmt(riskBehind), fmt(maxChaseDist)));
            }
        }

        // Gate 3: Minimum 1.5:1 Room-to-Risk when bounded by both walls
        BigDecimal rr = null;
        if (roomAhead != null && riskBehind != null) {
            BigDecimal effectiveRisk = riskBehind.add(slBuf);
            if (effectiveRisk.signum() > 0) {
                rr = roomAhead.divide(effectiveRisk, 2, RoundingMode.HALF_UP);
                if (rr.compareTo(MIN_ROOM_TO_RISK) < 0) {
                    return LocationCheck.rejected(LocationStatus.POOR_ROOM_TO_RISK, anchor, opposing, rr,
                            String.format("Poor S/R room-to-risk %s (< %s) | Anchor=%s | Opposing=%s",
                                    rr, MIN_ROOM_TO_RISK, anchor.label(), opposing.label()));
                }
            }
        }

        // Compute tight frozen Spot invalidation
        BigDecimal spotInvalidation;
        if (anchor != null) {
            spotInvalidation = isBullish
                    ? anchor.price().subtract(slBuf)
                    : anchor.price().add(slBuf);
        } else {
            BigDecimal fallbackDist = safeAtr.multiply(FALLBACK_SL_ATR)
                    .max(spot.multiply(FALLBACK_SL_MIN_PCT)).setScale(2, RoundingMode.HALF_UP);
            spotInvalidation = isBullish ? spot.subtract(fallbackDist) : spot.add(fallbackDist);
        }

        String summary = String.format("GOOD S/R REGION | Anchor=%s | Opposing=%s | SpotSL=%s | RR=%s",
                anchor != null ? anchor.label() : "NONE",
                opposing != null ? opposing.label() : "OPEN_SKY",
                fmt(spotInvalidation),
                rr != null ? rr.toPlainString() : "OPEN");

        return new LocationCheck(LocationStatus.GOOD_REGION, true, anchor, opposing,
                spotInvalidation, opposing != null ? opposing.price() : null, slBuf, rr, summary);
    }

    private static String fmt(BigDecimal v) {
        return v == null ? "-" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
