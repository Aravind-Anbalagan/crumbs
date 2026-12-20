package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.crumbs.trade.dto.CandleDTO;
import com.crumbs.trade.dto.PriceActionResult;
import com.crumbs.trade.dto.SRLevelDTO;
import com.crumbs.trade.utility.ConditionalLogger;

@Service
public class PriceActionService {

    private static final Logger baseLogger = LoggerFactory.getLogger(PriceActionService.class);
    private final ConditionalLogger log = new ConditionalLogger(baseLogger);

    private static final int    MAX_STRONG_ZONES     = 1;
    private static final int    MIN_CANDLES_REQUIRED = 5;
    private static final ZoneId IST                  = ZoneId.of("Asia/Kolkata");

    private static final Set<String> VOLUME_IGNORED = Set.of("MCX");

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("MMM dd");

    private static class Zone {
        final BigDecimal  level;
        int               touches;
        int               reacted;
        int               broken;
        boolean           volumeConfirmed;
        long              lastTouchEpoch;
        int               firstIndex;
        int               lastTouchIndex;
        final Set<String> timeframes = new LinkedHashSet<>();

        Zone(BigDecimal level, boolean volumeConfirmed, long touchEpoch, int firstIndex, String tf) {
            this.level           = level;
            this.touches         = 1;
            this.reacted         = 1;
            this.broken          = 0;
            this.volumeConfirmed = volumeConfirmed;
            this.lastTouchEpoch  = touchEpoch;
            this.firstIndex      = firstIndex;
            this.lastTouchIndex  = firstIndex;
            this.timeframes.add(tf);
        }
    }

    /**
     * Detects the single strongest Support (from candle Low & Body-Low) and strongest
     * Resistance (from candle High & Body-High) strictly from the supplied timeframes.
     */
    public PriceActionResult analyzeHTF(BigDecimal anchorPrice,
                                        BigDecimal htfRefPrice,
                                        Map<String, List<CandleDTO>> tfCandles,
                                        String exchange,
                                        BigDecimal maxDistance) {
        PriceActionResult result = new PriceActionResult();
        result.setCurrentPrice(htfRefPrice);

        if (anchorPrice == null || anchorPrice.signum() <= 0
                || htfRefPrice == null || htfRefPrice.signum() <= 0
                || tfCandles == null || tfCandles.isEmpty()) {
            result.setSupportLevels(Collections.emptyList());
            result.setResistanceLevels(Collections.emptyList());
            return result;
        }

        BigDecimal rangeLimit = (maxDistance != null && maxDistance.signum() > 0)
                ? maxDistance
                : anchorPrice.multiply(BigDecimal.valueOf(0.005));

        // Collapses nearby S1/S2 traps (~18-22 pts on NIFTY) into one strong level
        BigDecimal mergeTolerance = anchorPrice.multiply(BigDecimal.valueOf(0.0008))
                .max(rangeLimit.multiply(BigDecimal.valueOf(0.14)));

        BigDecimal maxBreachBuffer = rangeLimit.multiply(BigDecimal.valueOf(0.12));

        // Scan each timeframe once using candle High/Body-High and Low/Body-Low pivots
        Map<String, ScanResult> scans = new LinkedHashMap<>();
        for (Map.Entry<String, List<CandleDTO>> entry : tfCandles.entrySet()) {
            String tf = entry.getKey().toUpperCase();
            List<CandleDTO> candles = entry.getValue();
            if (candles == null || candles.size() < MIN_CANDLES_REQUIRED) continue;
            scans.put(tf, scanTimeFrame(tf, candles, anchorPrice, exchange));
        }

        // Pass 1: Strict range + strong defense (reacted >= broken)
        List<Zone> mergedSupports    = collectZones(scans, true,  anchorPrice, htfRefPrice, rangeLimit, maxBreachBuffer, mergeTolerance, true);
        List<Zone> mergedResistances = collectZones(scans, false, anchorPrice, htfRefPrice, rangeLimit, maxBreachBuffer, mergeTolerance, true);

        // Pass 2 (fallback only if a sharp gap left one side empty): expand that side to 1.6x
        BigDecimal expandedLimit = rangeLimit.multiply(BigDecimal.valueOf(1.6));
        if (mergedSupports.isEmpty()) {
            mergedSupports = collectZones(scans, true, anchorPrice, htfRefPrice, expandedLimit, maxBreachBuffer, mergeTolerance, false);
        }
        if (mergedResistances.isEmpty()) {
            mergedResistances = collectZones(scans, false, anchorPrice, htfRefPrice, expandedLimit, maxBreachBuffer, mergeTolerance, false);
        }

        Comparator<Zone> byStrength = Comparator
                .comparingInt(this::calcScore).reversed()
                .thenComparing(Comparator.comparingInt((Zone z) -> z.timeframes.size()).reversed())
                .thenComparing(Comparator.comparingLong((Zone z) -> z.lastTouchEpoch).reversed())
                .thenComparing(z -> z.level);

        List<SRLevelDTO> supportLevels = mergedSupports.stream()
                .sorted(byStrength)
                .limit(MAX_STRONG_ZONES)
                .map(z -> toDTO(z, true))
                .collect(Collectors.toList());

        List<SRLevelDTO> resistanceLevels = mergedResistances.stream()
                .sorted(byStrength)
                .limit(MAX_STRONG_ZONES)
                .map(z -> toDTO(z, false))
                .collect(Collectors.toList());

        result.setSupportLevels(supportLevels);
        result.setResistanceLevels(resistanceLevels);

        log.debug("Strong S/R | anchor={} ref={} limit=+/-{} -> S={} R={}",
                anchorPrice, htfRefPrice, rangeLimit.setScale(1, RoundingMode.HALF_UP),
                supportLevels.isEmpty() ? "-" : supportLevels.get(0).getPrice(),
                resistanceLevels.isEmpty() ? "-" : resistanceLevels.get(0).getPrice());

        return result;
    }

    private List<Zone> collectZones(Map<String, ScanResult> scans, boolean isSupport,
                                    BigDecimal anchorPrice, BigDecimal htfRefPrice,
                                    BigDecimal rangeLimit, BigDecimal maxBreachBuffer,
                                    BigDecimal mergeTolerance, boolean strict) {
        List<Zone> merged = new ArrayList<>();
        for (Map.Entry<String, ScanResult> e : scans.entrySet()) {
            String tf = e.getKey();
            ScanResult scan = e.getValue();
            int minTouches = strict ? minTouchesFor(tf) : Math.max(1, minTouchesFor(tf) - 1);
            BigDecimal breachBuffer = scan.tfTolerance.min(maxBreachBuffer);

            List<Zone> source = isSupport ? scan.supports : scan.resistances;
            List<Zone> valid = source.stream()
                    .filter(z -> z.touches >= minTouches
                            && (!strict || z.reacted >= z.broken)
                            && z.level.subtract(anchorPrice).abs().compareTo(rangeLimit) <= 0
                            && (isSupport
                            ? z.level.compareTo(htfRefPrice.add(breachBuffer)) <= 0
                            : z.level.compareTo(htfRefPrice.subtract(breachBuffer)) >= 0))
                    .map(this::copyZone)
                    .toList();

            mergeInto(merged, valid, mergeTolerance);
        }
        return merged;
    }

    private int minTouchesFor(String tf) {
        return switch (tf) {
            case "ONE_MONTH", "ONE_WEEK", "ONE_DAY" -> 2;
            case "ONE_HOUR", "THIRTY_MINUTE"        -> 2;
            default                                 -> 3; // 15M / 5M must hold 3+ times to qualify as STRONG
        };
    }

    private Zone copyZone(Zone z) {
        String firstTf = z.timeframes.iterator().next();
        Zone c = new Zone(z.level, z.volumeConfirmed, z.lastTouchEpoch, z.firstIndex, firstTf);
        c.touches        = z.touches;
        c.reacted        = z.reacted;
        c.broken         = z.broken;
        c.lastTouchIndex = z.lastTouchIndex;
        c.timeframes.addAll(z.timeframes);
        return c;
    }

    // ==================== HIGH/OPEN & LOW/CLOSE PIVOT SCAN ====================

    private record ScanResult(List<Zone> supports, List<Zone> resistances, BigDecimal tfTolerance) {}

    private ScanResult scanTimeFrame(String tf, List<CandleDTO> candles,
                                     BigDecimal anchorPrice, String exchange) {
        BigDecimal totalVolume = BigDecimal.ZERO;
        int volCount = 0;
        for (CandleDTO c : candles) {
            if (c.getVolume() != null && c.getVolume().signum() > 0) {
                totalVolume = totalVolume.add(c.getVolume());
                volCount++;
            }
        }
        BigDecimal avgVolume = volCount > 0
                ? totalVolume.divide(BigDecimal.valueOf(volCount), 4, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        BigDecimal tfTolerance = atr(candles, 14)
                .multiply(BigDecimal.valueOf(0.28))
                .max(anchorPrice.multiply(BigDecimal.valueOf(0.0005)));

        TreeMap<BigDecimal, Zone> supportMap    = new TreeMap<>();
        TreeMap<BigDecimal, Zone> resistanceMap = new TreeMap<>();

        int last = candles.size() - 1;

        for (int i = 1; i < last; i++) {
            CandleDTO prev = candles.get(i - 1);
            CandleDTO c    = candles.get(i);
            CandleDTO next = candles.get(i + 1);
            if (!hasOHLC(prev) || !hasOHLC(c) || !hasOHLC(next)) continue;

            long epoch = normalizeEpoch(c.getTime());
            boolean heavyVol = isVolumeConfirmed(exchange, c.getVolume(), avgVolume);

            // --- SUPPORT: Candle Low (wick) & Body Bottom (Close on red / Open on green) ---
            if (c.getLow().compareTo(prev.getLow()) < 0
                    && c.getLow().compareTo(next.getLow()) <= 0) {
                addOrUpdate(supportMap, c.getLow(), heavyVol, tfTolerance, epoch, i, tf);
            }
            BigDecimal prevBodyLow = bodyLow(prev);
            BigDecimal currBodyLow = bodyLow(c);
            BigDecimal nextBodyLow = bodyLow(next);
            if (currBodyLow.compareTo(prevBodyLow) <= 0
                    && currBodyLow.compareTo(nextBodyLow) <= 0
                    && (currBodyLow.compareTo(prevBodyLow) < 0 || currBodyLow.compareTo(nextBodyLow) < 0)) {
                addOrUpdate(supportMap, currBodyLow, heavyVol, tfTolerance, epoch, i, tf);
            }

            // --- RESISTANCE: Candle High (wick) & Body Top (Open on red / Close on green) ---
            if (c.getHigh().compareTo(prev.getHigh()) > 0
                    && c.getHigh().compareTo(next.getHigh()) >= 0) {
                addOrUpdate(resistanceMap, c.getHigh(), heavyVol, tfTolerance, epoch, i, tf);
            }
            BigDecimal prevBodyHigh = bodyHigh(prev);
            BigDecimal currBodyHigh = bodyHigh(c);
            BigDecimal nextBodyHigh = bodyHigh(next);
            if (currBodyHigh.compareTo(prevBodyHigh) >= 0
                    && currBodyHigh.compareTo(nextBodyHigh) >= 0
                    && (currBodyHigh.compareTo(prevBodyHigh) > 0 || currBodyHigh.compareTo(nextBodyHigh) > 0)) {
                addOrUpdate(resistanceMap, currBodyHigh, heavyVol, tfTolerance, epoch, i, tf);
            }
        }

        // Count confirmed close-through breaks occurring after each zone was formed
        for (Zone z : supportMap.values()) {
            BigDecimal breakThreshold = z.level.subtract(tfTolerance);
            for (int i = Math.max(1, z.firstIndex + 1); i < candles.size(); i++) {
                BigDecimal pc = candles.get(i - 1).getClose();
                BigDecimal cc = candles.get(i).getClose();
                if (pc != null && cc != null
                        && pc.compareTo(z.level) >= 0
                        && cc.compareTo(breakThreshold) < 0) {
                    z.broken++;
                }
            }
        }

        for (Zone z : resistanceMap.values()) {
            BigDecimal breakThreshold = z.level.add(tfTolerance);
            for (int i = Math.max(1, z.firstIndex + 1); i < candles.size(); i++) {
                BigDecimal pc = candles.get(i - 1).getClose();
                BigDecimal cc = candles.get(i).getClose();
                if (pc != null && cc != null
                        && pc.compareTo(z.level) <= 0
                        && cc.compareTo(breakThreshold) > 0) {
                    z.broken++;
                }
            }
        }

        return new ScanResult(
                new ArrayList<>(supportMap.values()),
                new ArrayList<>(resistanceMap.values()),
                tfTolerance
        );
    }

    private boolean hasOHLC(CandleDTO c) {
        return c != null
                && c.getOpen() != null
                && c.getHigh() != null
                && c.getLow() != null
                && c.getClose() != null;
    }

    private BigDecimal bodyHigh(CandleDTO c) {
        return c.getOpen().max(c.getClose());
    }

    private BigDecimal bodyLow(CandleDTO c) {
        return c.getOpen().min(c.getClose());
    }

    private void addOrUpdate(TreeMap<BigDecimal, Zone> map, BigDecimal level, boolean heavyVol,
                             BigDecimal tolerance, long epoch, int idx, String tf) {
        Zone existing = findZone(map, level, tolerance);
        if (existing != null) {
            // Do not double-count wick + body from the exact same candle
            if (existing.lastTouchIndex == idx) {
                if (heavyVol) existing.volumeConfirmed = true;
                return;
            }
            existing.touches++;
            existing.reacted++;
            existing.lastTouchIndex = idx;
            if (epoch > existing.lastTouchEpoch) existing.lastTouchEpoch = epoch;
            if (heavyVol) existing.volumeConfirmed = true;
        } else {
            map.put(level, new Zone(level, heavyVol, epoch, idx, tf));
        }
    }

    private Zone findZone(TreeMap<BigDecimal, Zone> map, BigDecimal price, BigDecimal tolerance) {
        BigDecimal lo = price.subtract(tolerance);
        BigDecimal hi = price.add(tolerance);

        Map.Entry<BigDecimal, Zone> floor = map.floorEntry(hi);
        if (floor != null && floor.getKey().compareTo(lo) >= 0) return floor.getValue();

        Map.Entry<BigDecimal, Zone> ceil = map.ceilingEntry(lo);
        if (ceil != null && ceil.getKey().compareTo(hi) <= 0) return ceil.getValue();

        return null;
    }

    // ==================== CROSS-TF MERGING ====================

    private void mergeInto(List<Zone> target, List<Zone> incoming, BigDecimal mergeTolerance) {
        for (Zone in : incoming) {
            Zone match = null;
            BigDecimal bestDiff = null;
            for (Zone existing : target) {
                BigDecimal diff = existing.level.subtract(in.level).abs();
                if (diff.compareTo(mergeTolerance) <= 0
                        && (bestDiff == null || diff.compareTo(bestDiff) < 0)) {
                    bestDiff = diff;
                    match = existing;
                }
            }

            if (match != null) {
                match.touches        += in.touches;
                match.reacted        += in.reacted;
                match.broken         += in.broken;
                match.lastTouchEpoch  = Math.max(match.lastTouchEpoch, in.lastTouchEpoch);
                if (in.volumeConfirmed) match.volumeConfirmed = true;
                match.timeframes.addAll(in.timeframes);
            } else {
                target.add(in);
            }
        }
    }

    // ==================== SCORING ====================

    private int calcScore(Zone z) {
        int maxTfWeight = z.timeframes.stream()
                .mapToInt(this::tfWeight)
                .max()
                .orElse(5);

        int confluenceBonus = (z.timeframes.size() - 1) * 15;

        int totalTests = z.reacted + z.broken;
        double holdRatio = totalTests > 0 ? (double) z.reacted / totalTests : 0.5;
        int defenseScore = (int) Math.round((holdRatio - 0.5) * 30.0);

        int touchBonus = Math.min(z.touches, 5) * 4;
        int volBonus   = z.volumeConfirmed ? 10 : 0;

        return maxTfWeight + confluenceBonus + defenseScore + touchBonus + volBonus;
    }

    private int tfWeight(String tf) {
        return switch (tf) {
            case "ONE_MONTH"      -> 35;
            case "ONE_WEEK"       -> 30;
            case "ONE_DAY"        -> 25;
            case "ONE_HOUR"       -> 20;
            case "THIRTY_MINUTE"  -> 16;
            case "FIFTEEN_MINUTE" -> 14;
            case "FIVE_MINUTE"    -> 10;
            default               -> 6;
        };
    }

    // ==================== DTO & HELPERS ====================

    private SRLevelDTO toDTO(Zone z, boolean isSupport) {
        SRLevelDTO dto = new SRLevelDTO();
        dto.setPrice(z.level.setScale(2, RoundingMode.HALF_UP));
        dto.setVisited(z.touches);
        dto.setHeavyVolume(z.volumeConfirmed);
        dto.setLastVisited(formatLastVisited(z.lastTouchEpoch));
        dto.setConfidence("STRONG");

        if (isSupport) {
            dto.setBounce(z.reacted);
            dto.setBreakdown(z.broken);
        } else {
            dto.setRejection(z.reacted);
            dto.setBreakout(z.broken);
        }
        return dto;
    }

    private boolean isVolumeConfirmed(String exchange, BigDecimal volume, BigDecimal avgVolume) {
        if (exchange != null && VOLUME_IGNORED.contains(exchange.toUpperCase())) return true;
        if (avgVolume == null || avgVolume.signum() <= 0) return false;
        return volume != null && volume.compareTo(avgVolume.multiply(BigDecimal.valueOf(1.5))) > 0;
    }

    private BigDecimal atr(List<CandleDTO> candles, int period) {
        int n = candles.size();
        int p = Math.min(period, n - 1);
        if (p <= 0) return BigDecimal.ZERO;

        double sum = 0;
        for (int i = n - p; i < n; i++) {
            double h  = candles.get(i).getHigh().doubleValue();
            double l  = candles.get(i).getLow().doubleValue();
            double pc = candles.get(i - 1).getClose().doubleValue();
            sum += Math.max(h - l, Math.max(Math.abs(h - pc), Math.abs(l - pc)));
        }
        return BigDecimal.valueOf(sum / p);
    }

    private long normalizeEpoch(long t) {
        return t > 10_000_000_000L ? t / 1000L : t;
    }

    private String formatLastVisited(long epochSec) {
        if (epochSec <= 0) return "Unknown";

        LocalDateTime visitedAt = Instant.ofEpochSecond(epochSec).atZone(IST).toLocalDateTime();
        LocalDateTime now       = LocalDateTime.now(IST);
        long minutesAgo         = Math.max(0, ChronoUnit.MINUTES.between(visitedAt, now));

        LocalDate visitedDate = visitedAt.toLocalDate();
        LocalDate today       = now.toLocalDate();

        if (visitedDate.equals(today)) {
            if (minutesAgo < 60) return minutesAgo + " mins ago (" + visitedAt.format(TIME_FMT) + ")";
            return (minutesAgo / 60) + " hours ago (" + visitedAt.format(TIME_FMT) + ")";
        }
        if (visitedDate.equals(today.minusDays(1))) {
            return "Yesterday (" + visitedAt.format(TIME_FMT) + ")";
        }
        long daysAgo = ChronoUnit.DAYS.between(visitedDate, today);
        return daysAgo + " days ago (" + visitedAt.format(DATE_FMT) + ")";
    }
}
