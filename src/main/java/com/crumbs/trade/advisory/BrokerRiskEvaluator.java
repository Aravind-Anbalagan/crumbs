package com.crumbs.trade.advisory;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

import com.crumbs.trade.advisory.BrokerPositionMonitorService.*;
import static com.crumbs.trade.advisory.BrokerMonitorUtils.*;



@Component
public class BrokerRiskEvaluator {

    private static final Set<String> GROUP_SCOPED_RULES = Set.of("UNHEDGED_BLEED", "PROFIT_GIVEBACK");

    public record RuleFinding(String ruleId, Severity severity, String message, String action, boolean trackLossStep) {}

    public List<RuleFinding> evaluateRules(AdvisoryLedger pos, BigDecimal prevPnl,
                                           BigDecimal groupNetPnl, BigDecimal groupPrevPnl,
                                           BigDecimal groupPeakPnl, int groupLegCount,
                                           boolean allowBleedTrack,
                                           AdvisoryOiService.AdvisoryOiData oiData,
                                           AdvisoryOiService.StrikeDetails heldStrike,
                                           TechContext tech, MonitorSettings cfg) {
        List<RuleFinding> out = new ArrayList<>();
        boolean isMultiLeg = groupLegCount > 1 && groupNetPnl != null;
        BigDecimal evalPnlBd = isMultiLeg ? groupNetPnl : pos.getUnrealizedPnl();
        BigDecimal evalPrevBd = isMultiLeg ? groupPrevPnl : prevPnl;
        double evalPnl = evalPnlBd != null ? evalPnlBd.doubleValue() : 0.0;
        boolean isSell = "SELL".equalsIgnoreCase(pos.getSide());
        String optType = pos.getOptionType();
        BigDecimal spot = (tech != null) ? tech.spotPrice() : null;

        // Consecutive bleed tracks NET group P&L for multi-leg strategies, leg P&L for single legs
        if (allowBleedTrack) {
            if (evalPrevBd != null && evalPnlBd != null && evalPnlBd.compareTo(evalPrevBd) < 0 && evalPnl < 0) {
                pos.setConsecutiveBleedCount((pos.getConsecutiveBleedCount() != null ? pos.getConsecutiveBleedCount() : 0) + 1);
            } else if (evalPnl >= 0 || (evalPrevBd != null && evalPnlBd != null && evalPnlBd.compareTo(evalPrevBd) > 0)) {
                pos.setConsecutiveBleedCount(0);
            }
        }
        int bleedCount = pos.getConsecutiveBleedCount() != null ? pos.getConsecutiveBleedCount() : 0;

        // Rule 1: OI Wall Alignment
        if (isSell && pos.getRecommendedStrike() != null && oiData != null && heldStrike != null) {
            BigDecimal strike = pos.getRecommendedStrike();
            if ("PE".equalsIgnoreCase(optType) && oiData.putWall() != null
                    && oiData.putWall().strike() != null
                    && oiData.putWall().strike().compareTo(strike) < 0 && oiData.putWall().openInterest() > 0) {
                double ratio = (double) heldStrike.openInterest() / oiData.putWall().openInterest();
                if (ratio < cfg.getOiWallWeakRatio()) {
                    Severity sev = (spot != null && spot.compareTo(strike) <= 0) ? Severity.CRITICAL : Severity.WARNING;
                    out.add(new RuleFinding("OI_WALL_ALIGNMENT", sev,
                            String.format(Locale.US, "Wall: %s PE above wall %s (%.0f%%)",
                                    fmtNum(strike), fmtNum(oiData.putWall().strike()), ratio * 100),
                            String.format(Locale.US, "Roll to %s PE or buy protective PE", fmtNum(oiData.putWall().strike())),
                            false));
                }
            } else if ("CE".equalsIgnoreCase(optType) && oiData.callWall() != null
                    && oiData.callWall().strike() != null
                    && oiData.callWall().strike().compareTo(strike) > 0 && oiData.callWall().openInterest() > 0) {
                double ratio = (double) heldStrike.openInterest() / oiData.callWall().openInterest();
                if (ratio < cfg.getOiWallWeakRatio()) {
                    Severity sev = (spot != null && spot.compareTo(strike) >= 0) ? Severity.CRITICAL : Severity.WARNING;
                    out.add(new RuleFinding("OI_WALL_ALIGNMENT", sev,
                            String.format(Locale.US, "Wall: %s CE below wall %s (%.0f%%)",
                                    fmtNum(strike), fmtNum(oiData.callWall().strike()), ratio * 100),
                            String.format(Locale.US, "Roll to %s CE or buy protective CE", fmtNum(oiData.callWall().strike())),
                            false));
                }
            }
        }

        // Rule 2: Entry-Thesis OI Unwind Drift
        if (isSell && pos.getOiChangePctVsEntry() != null) {
            double dropPct = -pos.getOiChangePctVsEntry().doubleValue();
            if (dropPct >= cfg.getOiUnwindWatchPct()) {
                Severity sev = dropPct >= cfg.getOiUnwindWarnPct() ? Severity.WARNING : Severity.WATCH;
                out.add(new RuleFinding("OI_UNWIND_DRIFT", sev,
                        String.format(Locale.US, "OI: -%.0f%% from entry (%s → %s)",
                                dropPct, formatCompactOi(pos.getEntryStrikeOi()), formatCompactOi(pos.getCurrentStrikeOi())),
                        sev == Severity.WARNING ? "Tighten SL, book profit, or roll" : "Watch next cycle",
                        false));
            }
        }

        // Rule 3: Unhedged Loss & Bleed Velocity (evaluated on NET group P&L for multi-leg setups)
        if (Boolean.FALSE.equals(pos.getHedged()) && evalPnl < 0) {
            double loss = Math.abs(evalPnl);
            boolean bleeding = bleedCount >= 2;
            if (loss >= cfg.getUnhedgedLossWarn() || bleeding) {
                Severity sev = (loss >= cfg.getUnhedgedLossCritical() || (loss >= cfg.getUnhedgedLossWarn() && bleeding))
                        ? Severity.CRITICAL : (loss >= cfg.getUnhedgedLossWarn() ? Severity.WARNING : Severity.WATCH);
                String bleedTxt = bleeding ? String.format(Locale.US, " (Bleed ×%d)", bleedCount) : "";
                String prefix = isMultiLeg ? "Net " : "";
                out.add(new RuleFinding("UNHEDGED_BLEED", sev,
                        String.format(Locale.US, "Loss: %s-₹%,.0f%s", prefix, loss, bleedTxt),
                        isMultiLeg ? "Cut losing leg or add hedge" : "Set hard SL or buy hedge",
                        true));
            }
        }

        // Rule 4: Peak MTM Profit Giveback (uses net group peak/P&L for multi-leg setups)
        double peak = isMultiLeg
                ? (groupPeakPnl != null ? groupPeakPnl.doubleValue() : 0.0)
                : (pos.getPeakPnl() != null ? pos.getPeakPnl().doubleValue() : 0.0);
        if (peak >= cfg.getProfitGivebackMinPeak() && evalPnl < peak) {
            double givebackPct = ((peak - evalPnl) / peak) * 100.0;
            if (givebackPct >= cfg.getProfitGivebackPct()) {
                Severity sev = (evalPnl < 0 && Boolean.FALSE.equals(pos.getHedged())) ? Severity.WARNING : Severity.WATCH;
                String prefix = isMultiLeg ? "Net Peak: " : "Peak: ";
                out.add(new RuleFinding("PROFIT_GIVEBACK", sev,
                        String.format(Locale.US, "%s₹%,.0f → %s (-%.0f%%)",
                                prefix, peak, formatSignedInr(BigDecimal.valueOf(evalPnl)), givebackPct),
                        "Trail SL or book partial",
                        false));
            }
        }

        // Rule 5: ATR Proximity & Trend Failure
        if (spot != null) {
            if (isSell && pos.getRecommendedStrike() != null && tech.atr14() != null) {
                BigDecimal buffer = tech.atr14().multiply(new BigDecimal("1.25"));
                boolean nearCe = "CE".equalsIgnoreCase(optType) && spot.compareTo(pos.getRecommendedStrike().subtract(buffer)) >= 0;
                boolean nearPe = "PE".equalsIgnoreCase(optType) && spot.compareTo(pos.getRecommendedStrike().add(buffer)) <= 0;
                if (nearCe || nearPe) {
                    out.add(new RuleFinding("ATR_PROXIMITY", Severity.WARNING,
                            String.format(Locale.US, "ATR: Spot %s inside 1.25× buffer (ATR %s)",
                                    fmtNum(spot), fmtNum(tech.atr14())),
                            "Watch closely or roll/hedge",
                            false));
                }
            }
            if ("PE".equalsIgnoreCase(optType) && isSell && isBearishTrend(tech, pos.getExpiryLowAnchor())) {
                out.add(new RuleFinding("TREND_REVERSAL", Severity.WARNING,
                        String.format(Locale.US, "Trend: Spot %s < 20MA %s / 50MA %s",
                                fmtNum(spot), fmtNum(tech.ma20()), fmtNum(tech.ma50())),
                        "Convert to spread or trim qty",
                        false));
            } else if ("CE".equalsIgnoreCase(optType) && isSell && isBullishTrend(tech, pos.getExpiryHighAnchor())) {
                out.add(new RuleFinding("TREND_REVERSAL", Severity.WARNING,
                        String.format(Locale.US, "Trend: Spot %s > 20MA %s / 50MA %s",
                                fmtNum(spot), fmtNum(tech.ma20()), fmtNum(tech.ma50())),
                        "Convert to spread or hedge upside",
                        false));
            }
        }

        // Rule 6: Delta Surge & Low-DTE Gamma Trap
        if (isSell && heldStrike != null) {
            double absDelta = Math.abs(heldStrike.delta());
            if (absDelta >= cfg.getDeltaWarnThreshold()) {
                out.add(new RuleFinding("DELTA_SURGE", Severity.WARNING,
                        String.format(Locale.US, "Delta: |Δ| %.2f (limit %.2f)", absDelta, cfg.getDeltaWarnThreshold()),
                        "Roll out or cut risk",
                        false));
            }
            Integer dte = computeDte(pos.getExpiryDate());
            if (dte != null && dte >= 0 && dte <= cfg.getGammaDteThreshold()
                    && spot != null && pos.getRecommendedStrike() != null && spot.compareTo(BigDecimal.ZERO) > 0) {
                double distPct = pos.getRecommendedStrike().subtract(spot).abs()
                        .multiply(new BigDecimal("100"))
                        .divide(spot, 2, RoundingMode.HALF_UP).doubleValue();
                if (distPct <= 1.5) {
                    out.add(new RuleFinding("GAMMA_DTE_RISK", Severity.CRITICAL,
                            String.format(Locale.US, "Gamma: %d DTE, spot %.1f%% from %s",
                                    dte, distPct, fmtNum(pos.getRecommendedStrike())),
                            "Tight SL or exit before close",
                            false));
                }
            }
        }

        return out;
    }

    public static Severity worstSeverity(List<RuleFinding> findings) {
        Severity worst = Severity.OK;
        if (findings == null) return worst;
        for (RuleFinding f : findings) {
            if (f.severity().ordinal() > worst.ordinal()) worst = f.severity();
        }
        return worst;
    }

    public static List<RuleFinding> deduplicateFindings(List<RuleFinding> findings) {
        Map<String, RuleFinding> unique = new LinkedHashMap<>();
        if (findings == null) return new ArrayList<>();
        for (RuleFinding f : findings) {
            String key = GROUP_SCOPED_RULES.contains(f.ruleId())
                    ? f.ruleId()
                    : f.ruleId() + "|" + f.message();
            unique.merge(key, f, (a, b) -> b.severity().ordinal() > a.severity().ordinal() ? b : a);
        }
        return new ArrayList<>(unique.values());
    }

    public static AdvisoryLedger selectPrimaryLeg(List<AdvisoryLedger> legs,
                                                  Map<AdvisoryLedger, List<RuleFinding>> findingsByLeg) {
        if (legs == null || legs.isEmpty()) return null;
        return legs.stream()
                .max(Comparator
                        .comparingInt((AdvisoryLedger l) -> worstSeverity(findingsByLeg.getOrDefault(l, List.of())).ordinal())
                        .thenComparingInt(l -> "SELL".equalsIgnoreCase(l.getSide()) ? 1 : 0)
                        .thenComparing(
                                l -> l.getUnrealizedPnl() != null ? l.getUnrealizedPnl() : BigDecimal.ZERO,
                                Comparator.reverseOrder()))
                .orElse(null);
    }

    private static boolean isBearishTrend(TechContext t, BigDecimal anchorLow) {
        boolean belowMas = t.ma20() != null && t.spotPrice().compareTo(t.ma20()) < 0
                && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) < 0);
        if (!belowMas) return false;
        return anchorLow == null || t.spotPrice().compareTo(anchorLow) < 0;
    }

    private static boolean isBullishTrend(TechContext t, BigDecimal anchorHigh) {
        boolean aboveMas = t.ma20() != null && t.spotPrice().compareTo(t.ma20()) > 0
                && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) > 0);
        if (!aboveMas) return false;
        return anchorHigh == null || t.spotPrice().compareTo(anchorHigh) > 0;
    }

    private static Integer computeDte(String expiryStr) {
        if (expiryStr == null || !expiryStr.matches("^\\d{4}-\\d{2}-\\d{2}$")) return null;
        return (int) ChronoUnit.DAYS.between(LocalDate.now(IST), LocalDate.parse(expiryStr));
    }
}
