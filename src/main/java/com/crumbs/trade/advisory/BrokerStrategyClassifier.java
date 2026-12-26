package com.crumbs.trade.advisory;

import com.crumbs.trade.advisory.BrokerPositionMonitorService.MonitorSettings;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class BrokerStrategyClassifier {

    public String strategyGroupKey(AdvisoryLedger p, MonitorSettings cfg) {
        String base = p.getSymbol() + "|" + (p.getExpiryDate() != null ? p.getExpiryDate() : "SPOT");
        return cfg.isCrossBrokerGrouping() ? base : p.getBroker() + "|" + base;
    }

    public String underlyingScopeKey(AdvisoryLedger p, MonitorSettings cfg) {
        return cfg.isCrossBrokerGrouping() ? p.getSymbol() : p.getBroker() + "|" + p.getSymbol();
    }

    public void classifyStrategies(List<AdvisoryLedger> openRows, MonitorSettings cfg) {
        // Cross-expiry underlying totals to detect calendars/diagonals and equity-backed covered calls
        Map<String, List<AdvisoryLedger>> byUnderlying = openRows.stream()
                .collect(Collectors.groupingBy(p -> underlyingScopeKey(p, cfg)));
        Map<String, Integer> ulLongCe = new HashMap<>();
        Map<String, Integer> ulShortCe = new HashMap<>();
        Map<String, Integer> ulLongPe = new HashMap<>();
        Map<String, Integer> ulShortPe = new HashMap<>();
        Map<String, Integer> ulLongEq = new HashMap<>();

        for (Map.Entry<String, List<AdvisoryLedger>> e : byUnderlying.entrySet()) {
            ulLongCe.put(e.getKey(), sumAbsQty(e.getValue(), "CE", "BUY"));
            ulShortCe.put(e.getKey(), sumAbsQty(e.getValue(), "CE", "SELL"));
            ulLongPe.put(e.getKey(), sumAbsQty(e.getValue(), "PE", "BUY"));
            ulShortPe.put(e.getKey(), sumAbsQty(e.getValue(), "PE", "SELL"));
            ulLongEq.put(e.getKey(), sumAbsQty(e.getValue(), "EQ", "BUY"));
        }

        Map<String, List<AdvisoryLedger>> groups = openRows.stream()
                .collect(Collectors.groupingBy(p -> strategyGroupKey(p, cfg)));

        for (List<AdvisoryLedger> legs : groups.values()) {
            int longCe = sumAbsQty(legs, "CE", "BUY");
            int shortCe = sumAbsQty(legs, "CE", "SELL");
            int longPe = sumAbsQty(legs, "PE", "BUY");
            int shortPe = sumAbsQty(legs, "PE", "SELL");
            int longFut = sumAbsQty(legs, "FUT", "BUY");
            int shortFut = sumAbsQty(legs, "FUT", "SELL");

            boolean bothShort = shortCe > 0 && shortPe > 0;
            boolean bothLong = longCe > 0 && longPe > 0 && shortCe == 0 && shortPe == 0;
            boolean bothLongCovered = longCe >= shortCe && longPe >= shortPe;

            boolean sameShortStrike = bothShort && legs.stream()
                    .filter(p -> "SELL".equalsIgnoreCase(p.getSide()) && p.getRecommendedStrike() != null)
                    .map(p -> p.getRecommendedStrike().stripTrailingZeros())
                    .distinct().count() == 1;
            boolean sameLongStrike = bothLong && legs.stream()
                    .filter(p -> "BUY".equalsIgnoreCase(p.getSide()) && p.getRecommendedStrike() != null)
                    .map(p -> p.getRecommendedStrike().stripTrailingZeros())
                    .distinct().count() == 1;

            String shortPairLabel = sameShortStrike ? "SHORT_STRADDLE" : "SHORT_STRANGLE";
            String longPairLabel = sameLongStrike ? "LONG_STRADDLE" : "LONG_STRANGLE";

            for (AdvisoryLedger p : legs) {
                String t = p.getInstrumentType();
                String side = p.getSide();
                String ulKey = underlyingScopeKey(p, cfg);
                int totalLongCe = ulLongCe.getOrDefault(ulKey, 0);
                int totalShortCe = ulShortCe.getOrDefault(ulKey, 0);
                int totalLongPe = ulLongPe.getOrDefault(ulKey, 0);
                int totalShortPe = ulShortPe.getOrDefault(ulKey, 0);
                int totalLongEq = ulLongEq.getOrDefault(ulKey, 0);

                if ("EQ".equals(t)) {
                    p.setHedged("BUY".equals(side));
                    p.setStrategyLabel("BUY".equals(side) ? "EQUITY_LONG" : "EQUITY_SHORT");
                } else if ("BUY".equals(side) && "CE".equals(t)) {
                    p.setHedged(true);
                    if (bothShort && bothLongCovered) {
                        p.setStrategyLabel("IRON_CONDOR_OR_FLY");
                    } else if (shortCe > 0 && longCe >= shortCe) {
                        p.setStrategyLabel("CREDIT_SPREAD_CE");
                    } else if (shortFut > 0 && longCe >= shortFut) {
                        p.setStrategyLabel("HEDGED_SHORT_FUT");
                    } else {
                        p.setStrategyLabel(bothLong ? longPairLabel : "LONG_OPTION");
                    }
                } else if ("BUY".equals(side) && "PE".equals(t)) {
                    p.setHedged(true);
                    if (bothShort && bothLongCovered) {
                        p.setStrategyLabel("IRON_CONDOR_OR_FLY");
                    } else if (shortPe > 0 && longPe >= shortPe) {
                        p.setStrategyLabel("CREDIT_SPREAD_PE");
                    } else if (longFut > 0 && longPe >= longFut) {
                        p.setStrategyLabel("HEDGED_LONG_FUT");
                    } else {
                        p.setStrategyLabel(bothLong ? longPairLabel : "LONG_OPTION");
                    }
                } else if ("SELL".equals(side) && "CE".equals(t)) {
                    if (bothShort && bothLongCovered) {
                        p.setHedged(true);
                        p.setStrategyLabel("IRON_CONDOR_OR_FLY");
                    } else if (longCe >= shortCe || longFut >= shortCe) {
                        p.setHedged(true);
                        p.setStrategyLabel(longFut >= shortCe ? "COVERED_CALL" : "CREDIT_SPREAD_CE");
                    } else if (totalLongEq >= totalShortCe && totalShortCe > 0) {
                        p.setHedged(true);
                        p.setStrategyLabel("COVERED_CALL");
                    } else if (totalLongCe >= totalShortCe && totalShortCe > 0) {
                        p.setHedged(true);
                        p.setStrategyLabel("CALENDAR_SPREAD_CE");
                    } else {
                        p.setHedged(false);
                        p.setStrategyLabel(bothShort ? shortPairLabel : "NAKED_SHORT_CE");
                    }
                } else if ("SELL".equals(side) && "PE".equals(t)) {
                    if (bothShort && bothLongCovered) {
                        p.setHedged(true);
                        p.setStrategyLabel("IRON_CONDOR_OR_FLY");
                    } else if (longPe >= shortPe || shortFut >= shortPe) {
                        p.setHedged(true);
                        p.setStrategyLabel(shortFut >= shortPe ? "HEDGED_SHORT_FUT_PE" : "CREDIT_SPREAD_PE");
                    } else if (totalLongPe >= totalShortPe && totalShortPe > 0) {
                        p.setHedged(true);
                        p.setStrategyLabel("CALENDAR_SPREAD_PE");
                    } else {
                        p.setHedged(false);
                        p.setStrategyLabel(bothShort ? shortPairLabel : "NAKED_SHORT_PE");
                    }
                } else if ("FUT".equals(t) && "BUY".equals(side)) {
                    boolean hedged = longPe >= longFut;
                    p.setHedged(hedged);
                    p.setStrategyLabel(hedged ? "HEDGED_LONG_FUT" : "NAKED_LONG_FUT");
                } else if ("FUT".equals(t) && "SELL".equals(side)) {
                    boolean hedged = longCe >= shortFut;
                    p.setHedged(hedged);
                    p.setStrategyLabel(hedged ? "HEDGED_SHORT_FUT" : "NAKED_SHORT_FUT");
                } else {
                    p.setHedged(false);
                    p.setStrategyLabel("UNKNOWN");
                }
            }
        }
    }

    private static int sumAbsQty(List<AdvisoryLedger> legs, String type, String side) {
        return legs.stream()
                .filter(p -> type.equalsIgnoreCase(p.getInstrumentType()) && side.equalsIgnoreCase(p.getSide()))
                .mapToInt(p -> p.getQuantity() != null ? Math.abs(p.getQuantity()) : 0)
                .sum();
    }
}
