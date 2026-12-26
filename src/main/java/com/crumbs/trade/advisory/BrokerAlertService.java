package com.crumbs.trade.advisory;

import com.crumbs.trade.advisory.BrokerPositionMonitorService.MonitorSettings;
import com.crumbs.trade.advisory.BrokerPositionMonitorService.Severity;
import com.crumbs.trade.advisory.BrokerRiskEvaluator.RuleFinding;
import com.crumbs.trade.service.TelegramService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.crumbs.trade.advisory.BrokerMonitorUtils.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class BrokerAlertService {

    private final TelegramService telegramService;
    private volatile LocalDate lastZerodhaReminderDate;

    public boolean evaluateAndSendSingleLegAlert(AdvisoryLedger pos, List<RuleFinding> findings,
                                                 LocalDateTime now, MonitorSettings cfg) {
        Severity worst = BrokerRiskEvaluator.worstSeverity(findings);
        BigDecimal effectivePnl = pos.getUnrealizedPnl();

        if (shouldSendAlert(pos, worst, findings, effectivePnl, cfg)) {
            String alertKey = buildAlertKey(worst, findings);
            String alertMsg = formatTelegramAlert(pos, findings, null, List.of(pos));
            if (safeTelegram(alertMsg)) {
                pos.setLastAlertKey(alertKey);
                pos.setLastNotifiedPnl(effectivePnl);
                pos.setLastNotifiedAt(now);
                return true;
            }
        } else if (worst != Severity.CRITICAL) {
            pos.setLastAlertKey(null);
            pos.setLastNotifiedPnl(null);
        }
        return false;
    }

    public boolean evaluateAndSendGroupAlert(List<AdvisoryLedger> groupLegs,
                                             List<AdvisoryLedger> evaluatedLegs,
                                             Map<AdvisoryLedger, List<RuleFinding>> findingsByLeg,
                                             BigDecimal groupNetPnl,
                                             LocalDateTime now, MonitorSettings cfg) {
        List<RuleFinding> combinedFindings = BrokerRiskEvaluator.deduplicateFindings(
                findingsByLeg.values().stream().flatMap(Collection::stream).toList());
        Severity groupWorst = BrokerRiskEvaluator.worstSeverity(combinedFindings);

        boolean groupShouldAlert = evaluatedLegs.stream()
                .anyMatch(l -> shouldSendAlert(l, groupWorst, combinedFindings, groupNetPnl, cfg));

        if (groupShouldAlert) {
            AdvisoryLedger primaryLeg = BrokerRiskEvaluator.selectPrimaryLeg(evaluatedLegs, findingsByLeg);
            String alertKey = buildAlertKey(groupWorst, combinedFindings);
            String alertMsg = formatTelegramAlert(primaryLeg, combinedFindings, groupNetPnl, groupLegs);
            if (safeTelegram(alertMsg)) {
                for (AdvisoryLedger leg : evaluatedLegs) {
                    leg.setLastAlertKey(alertKey);
                    leg.setLastNotifiedPnl(groupNetPnl);
                    leg.setLastNotifiedAt(now);
                }
                return true;
            }
        } else if (groupWorst != Severity.CRITICAL) {
            for (AdvisoryLedger leg : evaluatedLegs) {
                leg.setLastAlertKey(null);
                leg.setLastNotifiedPnl(null);
            }
        }
        return false;
    }

    public void sendZerodhaLoginReminderOnce(LocalDate today) {
        if (!today.equals(lastZerodhaReminderDate)) {
            if (safeTelegram("🔑 Zerodha login pending — /api/zerodha/login\nAngel One tracking continues.")) {
                lastZerodhaReminderDate = today;
            }
        }
    }

    private boolean shouldSendAlert(AdvisoryLedger pos, Severity worst, List<RuleFinding> findings,
                                    BigDecimal effectivePnl, MonitorSettings cfg) {
        if (worst != Severity.CRITICAL) return false;

        String newKey = buildAlertKey(worst, findings);
        if (!newKey.equals(pos.getLastAlertKey())) {
            return true;
        }

        boolean trackStep = findings.stream()
                .anyMatch(f -> f.severity() == Severity.CRITICAL && f.trackLossStep());
        if (trackStep && pos.getLastNotifiedPnl() != null && effectivePnl != null) {
            double deepened = pos.getLastNotifiedPnl().subtract(effectivePnl).doubleValue();
            return deepened >= cfg.getLossStepAlert();
        }
        return false;
    }

    private static String buildAlertKey(Severity worst, List<RuleFinding> findings) {
        String ids = findings.stream()
                .filter(f -> f.severity() == Severity.CRITICAL)
                .map(RuleFinding::ruleId)
                .distinct()
                .sorted()
                .collect(Collectors.joining(","));
        return worst.name() + ":" + ids;
    }

    private String formatTelegramAlert(AdvisoryLedger pos, List<RuleFinding> findings,
                                       BigDecimal groupNetPnl, List<AdvisoryLedger> groupLegs) {
        boolean isMulti = groupLegs != null && groupLegs.size() > 1 && groupNetPnl != null;
        String brokerShort = BROKER_ANGEL.equalsIgnoreCase(pos.getBroker()) ? "ANGEL" : pos.getBroker();

        String symbolDisplay;
        if (isMulti) {
            String strat = pos.getStrategyLabel() != null ? pos.getStrategyLabel().replace("_", " ") : "MULTI-LEG";
            symbolDisplay = pos.getSymbol() + " " + strat;
        } else if (pos.getRecommendedStrike() != null && pos.getOptionType() != null) {
            symbolDisplay = pos.getSymbol() + " " + fmtNum(pos.getRecommendedStrike()) + " " + pos.getOptionType();
        } else {
            symbolDisplay = pos.getTradingsymbol();
        }

        String pnlDisplay = isMulti ? ("Net " + formatSignedInr(groupNetPnl)) : formatSignedInr(pos.getUnrealizedPnl());

        StringBuilder sb = new StringBuilder();
        sb.append("🚨 CRITICAL | ").append(symbolDisplay)
                .append(" | ").append(brokerShort)
                .append(" | ").append(pnlDisplay).append("\n");

        List<String> meta = new ArrayList<>();
        if (isMulti) {
            String legSplit = groupLegs.stream()
                    .map(l -> shortLegTag(l) + " " + formatSignedInr(l.getUnrealizedPnl()))
                    .collect(Collectors.joining(" | "));
            meta.add(legSplit);
        } else {
            meta.add(Boolean.TRUE.equals(pos.getHedged()) ? "HEDGED" : "NAKED");
        }
        if (pos.getSpotPrice() != null) {
            meta.add("Spot " + fmtNum(pos.getSpotPrice()));
        }
        if (pos.getConsecutiveBleedCount() != null && pos.getConsecutiveBleedCount() >= 2) {
            meta.add("Bleed ×" + pos.getConsecutiveBleedCount());
        }
        sb.append(String.join(" • ", meta)).append("\n\n");

        List<RuleFinding> ordered = findings.stream()
                .filter(f -> f.severity() == Severity.CRITICAL || f.severity() == Severity.WARNING)
                .sorted(Comparator.comparingInt((RuleFinding f) -> f.severity().ordinal()).reversed())
                .limit(3)
                .toList();

        for (RuleFinding f : ordered) {
            sb.append("• ").append(f.message()).append("\n");
        }

        String actionLine = ordered.stream()
                .filter(f -> f.severity() == Severity.CRITICAL)
                .map(RuleFinding::action)
                .distinct()
                .limit(2)
                .collect(Collectors.joining(" / "));

        if (!actionLine.isBlank()) {
            sb.append("\n→ ").append(actionLine);
        }
        return sb.toString();
    }

    private boolean safeTelegram(String msg) {
        try {
            telegramService.sendMessage(msg);
            return true;
        } catch (Exception e) {
            log.warn("Telegram alert failed: {}", e.getMessage());
            return false;
        }
    }

    private static String shortLegTag(AdvisoryLedger leg) {
        if (leg.getRecommendedStrike() != null && leg.getOptionType() != null) {
            return fmtNum(leg.getRecommendedStrike()) + leg.getOptionType();
        }
        return leg.getTradingsymbol() != null ? leg.getTradingsymbol() : leg.getSymbol();
    }
}
