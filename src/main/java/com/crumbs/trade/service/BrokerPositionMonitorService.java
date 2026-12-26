package com.crumbs.trade.advisory;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import static com.crumbs.trade.advisory.BrokerMonitorUtils.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class BrokerPositionMonitorService {

    private final AdvisoryLedgerRepository ledgerRepo;
    private final BrokerPositionSyncService syncService;
    private final BrokerStrategyClassifier strategyClassifier;
    private final BrokerMarketEnricher marketEnricher;
    private final BrokerRiskEvaluator riskEvaluator;
    private final BrokerAlertService alertService;

    @Value("${broker.monitor.enabled:true}")
    private boolean defaultEnabled;

    @Value("${broker.monitor.interval-minutes:15}")
    private int defaultIntervalMinutes;

    @Value("${broker.monitor.critical-interval-minutes:3}")
    private int defaultCriticalIntervalMinutes;

    @Data
    public static class MonitorSettings {
        private boolean enabled = true;
        private int intervalMinutes = 15;
        private int criticalIntervalMinutes = 3;
        private boolean crossBrokerGrouping = false;
        private boolean bypassMarketHours = false;
        private double oiUnwindWatchPct = 30.0;
        private double oiUnwindWarnPct = 45.0;
        private double oiWallWeakRatio = 0.70;
        private double unhedgedLossWarn = 5000.0;
        private double unhedgedLossCritical = 10000.0;
        private double lossStepAlert = 3000.0;
        private double profitGivebackPct = 40.0;
        private double profitGivebackMinPeak = 3000.0;
        private double deltaWarnThreshold = 0.40;
        private int gammaDteThreshold = 2;
        private String nseStart = "09:15";
        private String nseEnd = "15:30";
        private String mcxStart = "09:00";
        private String mcxEnd = "23:55";
    }

    public enum Severity { OK, WATCH, WARNING, CRITICAL }

    public record RawBrokerPos(
            String broker,
            String exchange,
            String tradingsymbol,
            String underlying,
            String product,
            String expiryDate,      // yyyy-MM-dd or yyyy-MM
            BigDecimal strike,
            String instrumentType,  // CE, PE, FUT, EQ
            int lotSize,
            int netQty,             // signed: >0 BUY, <0 SELL, 0 closed intraday
            BigDecimal avgPrice,
            BigDecimal ltp,
            BigDecimal pnl
    ) {
        String rowKey() {
            return broker + "|" + tradingsymbol + "|" + product;
        }
    }

    public record TechContext(BigDecimal spotPrice, BigDecimal ma20, BigDecimal ma50,
                              BigDecimal atr14, BigDecimal expiryHigh, BigDecimal expiryLow) {}

    public record MonitorRunResult(boolean executed, String message, int openPositions, int alertsSent, boolean anyCritical) {}

    private final AtomicReference<MonitorSettings> settingsRef = new AtomicReference<>(new MonitorSettings());
    private final ReentrantLock runLock = new ReentrantLock();
    private final Map<String, BigDecimal> groupPeakPnlMap = new ConcurrentHashMap<>();
    private ThreadPoolTaskScheduler scheduler;
    private ScheduledFuture<?> nextTask;
    private long scheduleGeneration = 0L;

    @PostConstruct
    public synchronized void init() {
        MonitorSettings s = new MonitorSettings();
        s.setEnabled(defaultEnabled);
        s.setIntervalMinutes(Math.max(1, defaultIntervalMinutes));
        s.setCriticalIntervalMinutes(Math.max(1, defaultCriticalIntervalMinutes));
        settingsRef.set(s);

        scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("broker-monitor-");
        scheduler.initialize();
        scheduleNext(30); // initial check 30s after startup
    }

    @PreDestroy
    public synchronized void shutdown() {
        scheduleGeneration++;
        if (nextTask != null) nextTask.cancel(false);
        if (scheduler != null) scheduler.shutdown();
    }

    public MonitorSettings getSettings() {
        return settingsRef.get();
    }

    public synchronized MonitorSettings updateSettings(MonitorSettings updated) {
        MonitorSettings current = settingsRef.get();
        if (updated == null) return current;

        MonitorSettings sanitized = new MonitorSettings();
        sanitized.setEnabled(updated.isEnabled());
        sanitized.setIntervalMinutes(Math.max(1, updated.getIntervalMinutes()));
        sanitized.setCriticalIntervalMinutes(Math.max(1, updated.getCriticalIntervalMinutes()));
        sanitized.setCrossBrokerGrouping(updated.isCrossBrokerGrouping());
        sanitized.setBypassMarketHours(updated.isBypassMarketHours());
        sanitized.setOiUnwindWatchPct(Math.max(0.0, updated.getOiUnwindWatchPct()));
        sanitized.setOiUnwindWarnPct(Math.max(sanitized.getOiUnwindWatchPct(), updated.getOiUnwindWarnPct()));
        sanitized.setOiWallWeakRatio(Math.max(0.0, Math.min(1.0, updated.getOiWallWeakRatio())));
        sanitized.setUnhedgedLossWarn(Math.max(0.0, updated.getUnhedgedLossWarn()));
        sanitized.setUnhedgedLossCritical(Math.max(sanitized.getUnhedgedLossWarn(), updated.getUnhedgedLossCritical()));
        sanitized.setLossStepAlert(Math.max(100.0, updated.getLossStepAlert()));
        sanitized.setProfitGivebackPct(Math.max(0.0, Math.min(100.0, updated.getProfitGivebackPct())));
        sanitized.setProfitGivebackMinPeak(Math.max(0.0, updated.getProfitGivebackMinPeak()));
        sanitized.setDeltaWarnThreshold(Math.max(0.0, Math.min(1.0, updated.getDeltaWarnThreshold())));
        sanitized.setGammaDteThreshold(Math.max(0, updated.getGammaDteThreshold()));
        sanitized.setNseStart(validTimeOrFallback(updated.getNseStart(), current.getNseStart()));
        sanitized.setNseEnd(validTimeOrFallback(updated.getNseEnd(), current.getNseEnd()));
        sanitized.setMcxStart(validTimeOrFallback(updated.getMcxStart(), current.getMcxStart()));
        sanitized.setMcxEnd(validTimeOrFallback(updated.getMcxEnd(), current.getMcxEnd()));

        settingsRef.set(sanitized);
        long delaySec = Math.max(60L, sanitized.getIntervalMinutes() * 60L);
        scheduleNext(delaySec);
        log.info("Broker monitor rescheduled: interval={}m, critical={}m, enabled={}",
                sanitized.getIntervalMinutes(), sanitized.getCriticalIntervalMinutes(), sanitized.isEnabled());
        return sanitized;
    }

    public List<AdvisoryLedger> getOpenBrokerPositions() {
        return ledgerRepo.findBySourceAndStatusOrderByEntryDateDesc(SOURCE_BROKER, STATUS_OPEN);
    }

    public List<AdvisoryLedger> getClosedBrokerPositions() {
        return ledgerRepo.findBySourceAndStatusOrderByEntryDateDesc(SOURCE_BROKER, STATUS_CLOSED);
    }

    private synchronized void scheduleNext(long delaySeconds) {
        if (scheduler == null) return;
        if (nextTask != null && !nextTask.isDone()) {
            nextTask.cancel(false);
        }
        long gen = ++scheduleGeneration;
        nextTask = scheduler.schedule(() -> tick(gen), Instant.now().plusSeconds(delaySeconds));
    }

    private void tick(long gen) {
        boolean anyCritical = false;
        try {
            MonitorRunResult res = runCycle(false);
            anyCritical = res.anyCritical();
            log.info("Broker monitor tick: executed={} | {} | open={} | alerts={}",
                    res.executed(), res.message(), res.openPositions(), res.alertsSent());
        } catch (Exception e) {
            log.error("Broker monitor tick failed: {}", e.getMessage(), e);
        } finally {
            synchronized (this) {
                if (gen == scheduleGeneration) {
                    MonitorSettings cfg = settingsRef.get();
                    int mins = anyCritical ? cfg.getCriticalIntervalMinutes() : cfg.getIntervalMinutes();
                    scheduleNext(Math.max(60L, mins * 60L));
                }
            }
        }
    }

    public MonitorRunResult runCycle(boolean ignoreHours) {
        if (!runLock.tryLock()) {
            return new MonitorRunResult(false, "Monitor cycle already running", 0, 0, false);
        }
        try {
            MonitorSettings cfg = settingsRef.get();
            if (!cfg.isEnabled() && !ignoreHours) {
                return new MonitorRunResult(false, "Broker monitor disabled", 0, 0, false);
            }

            boolean nseActualOpen = isWindowOpen(cfg.getNseStart(), cfg.getNseEnd());
            boolean mcxActualOpen = isWindowOpen(cfg.getMcxStart(), cfg.getMcxEnd());
            boolean nseOpen = ignoreHours || cfg.isBypassMarketHours() || nseActualOpen;
            boolean mcxOpen = ignoreHours || cfg.isBypassMarketHours() || mcxActualOpen;
            if (!nseOpen && !mcxOpen) {
                return new MonitorRunResult(false, "Outside NSE and MCX hours", 0, 0, false);
            }

            // Never auto-close vanished rows on manual off-hours/bypass runs
            boolean allowAutoCloseVanished = !ignoreHours && !cfg.isBypassMarketHours();
            LocalDateTime now = LocalDateTime.now(IST);

            // 1. Sync Angel One & Zerodha positions into AdvisoryLedger
            BrokerPositionSyncService.SyncOutcome sync = syncService.syncAllBrokers(
                    now, nseActualOpen, mcxActualOpen, allowAutoCloseVanished, ignoreHours);

            List<AdvisoryLedger> openRows = getOpenBrokerPositions();
            if (openRows.isEmpty()) {
                groupPeakPnlMap.clear();
                return new MonitorRunResult(true, "No open broker positions", 0, 0, false);
            }

            // 2. Normalize yyyy-MM expiries before grouping so multi-leg trades match cleanly
            for (AdvisoryLedger pos : openRows) {
                String fnoExch = resolveFnoExchange(pos.getExchange());
                String resolvedExpiry = marketEnricher.resolveExactExpiry(pos.getSymbol(), fnoExch, pos.getExpiryDate());
                if (resolvedExpiry != null && !resolvedExpiry.isBlank()) {
                    pos.setExpiryDate(resolvedExpiry);
                }
            }

            // 3. Classify hedges & strategy labels
            strategyClassifier.classifyStrategies(openRows, cfg);

            // Compute combined group net P&L & peak P&L for multi-leg setups
            Map<String, List<AdvisoryLedger>> strategyGroups = openRows.stream()
                    .collect(Collectors.groupingBy(
                            p -> strategyClassifier.strategyGroupKey(p, cfg),
                            LinkedHashMap::new, Collectors.toList()));
            groupPeakPnlMap.keySet().retainAll(strategyGroups.keySet());

            Map<String, BigDecimal> groupNetPnlMap = new HashMap<>();
            Map<String, BigDecimal> groupPrevPnlMap = new HashMap<>();

            for (Map.Entry<String, List<AdvisoryLedger>> entry : strategyGroups.entrySet()) {
                String grpKey = entry.getKey();
                List<AdvisoryLedger> legs = entry.getValue();

                BigDecimal netNow = legs.stream()
                        .map(r -> r.getUnrealizedPnl() != null ? r.getUnrealizedPnl() : BigDecimal.ZERO)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                groupNetPnlMap.put(grpKey, netNow);
                groupPeakPnlMap.merge(grpKey, netNow.max(BigDecimal.ZERO), BigDecimal::max);

                if (legs.stream().allMatch(r -> r.getPrevPnl() != null)) {
                    BigDecimal netPrev = legs.stream()
                            .map(AdvisoryLedger::getPrevPnl)
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
                    groupPrevPnlMap.put(grpKey, netPrev);
                }
            }

            // 4. Per-cycle enrichment, rule evaluation, and consolidated alerting
            Map<String, AdvisoryOiService.AdvisoryOiData> oiCache = new ConcurrentHashMap<>();
            Map<String, TechContext> techCache = new ConcurrentHashMap<>();
            List<AdvisoryLedger> rowsToSave = new ArrayList<>();

            int alertsSent = 0;
            boolean anyCritical = false;

            for (Map.Entry<String, List<AdvisoryLedger>> entry : strategyGroups.entrySet()) {
                String grpKey = entry.getKey();
                List<AdvisoryLedger> groupLegs = entry.getValue();
                int grpLegCount = groupLegs.size();
                BigDecimal grpNetPnl = groupNetPnlMap.get(grpKey);
                BigDecimal grpPrevPnl = groupPrevPnlMap.get(grpKey);
                BigDecimal grpPeakPnl = groupPeakPnlMap.get(grpKey);

                List<AdvisoryLedger> evaluatedLegs = new ArrayList<>();
                Map<AdvisoryLedger, List<BrokerRiskEvaluator.RuleFinding>> findingsByLeg = new LinkedHashMap<>();

                for (AdvisoryLedger pos : groupLegs) {
                    if (!sync.syncedBrokers().contains(pos.getBroker())) continue;
                    if (!isExchangeOpen(pos.getExchange(), nseOpen, mcxOpen)) continue;

                    String fnoExchange = resolveFnoExchange(pos.getExchange());
                    AdvisoryOiService.AdvisoryOiData oiData =
                            marketEnricher.fetchCachedOi(oiCache, pos.getSymbol(), fnoExchange, pos.getExpiryDate());
                    TechContext tech =
                            marketEnricher.fetchCachedTech(techCache, pos.getSymbol(), fnoExchange);

                    AdvisoryOiService.StrikeDetails heldStrike =
                            marketEnricher.findHeldStrike(oiData, pos.getOptionType(), pos.getRecommendedStrike());
                    marketEnricher.enrichMarketFields(pos, oiData, heldStrike, tech);

                    boolean allowBleedTrack = sync.bleedEligibleByKey().getOrDefault(rowKey(pos), true);

                    List<BrokerRiskEvaluator.RuleFinding> findings = riskEvaluator.evaluateRules(
                            pos, pos.getPrevPnl(), grpNetPnl, grpPrevPnl, grpPeakPnl, grpLegCount,
                            allowBleedTrack, oiData, heldStrike, tech, cfg);

                    Severity worst = BrokerRiskEvaluator.worstSeverity(findings);
                    if (worst == Severity.CRITICAL) anyCritical = true;

                    if (Boolean.FALSE.equals(pos.getHedged())
                            && "SELL".equalsIgnoreCase(pos.getSide())
                            && ("PE".equalsIgnoreCase(pos.getOptionType()) || "CE".equalsIgnoreCase(pos.getOptionType()))
                            && oiData != null && worst.ordinal() >= Severity.WARNING.ordinal()) {
                        marketEnricher.attachSpreadSuggestion(pos, oiData, heldStrike);
                    }

                    pos.setHealthStatus(worst.name());
                    pos.setTimestamp(now);
                    pos.setDaysInPosition(pos.getEntryDate() != null
                            ? (int) ChronoUnit.DAYS.between(pos.getEntryDate().toLocalDate(), now.toLocalDate()) + 1
                            : 1);
                    pos.setReasoning(findings.isEmpty()
                            ? "Healthy — thesis and hedge intact."
                            : findings.stream().map(BrokerRiskEvaluator.RuleFinding::message).collect(Collectors.joining(" | ")));

                    evaluatedLegs.add(pos);
                    findingsByLeg.put(pos, findings);
                }

                if (evaluatedLegs.isEmpty()) continue;

                boolean sent = (grpLegCount <= 1)
                        ? alertService.evaluateAndSendSingleLegAlert(
                        evaluatedLegs.get(0), findingsByLeg.get(evaluatedLegs.get(0)), now, cfg)
                        : alertService.evaluateAndSendGroupAlert(
                        groupLegs, evaluatedLegs, findingsByLeg, grpNetPnl, now, cfg);
                if (sent) alertsSent++;

                rowsToSave.addAll(evaluatedLegs);
            }

            if (!rowsToSave.isEmpty()) {
                ledgerRepo.saveAll(rowsToSave);
            }

            return new MonitorRunResult(true, "Synced brokers: " + sync.syncedBrokers(),
                    openRows.size(), alertsSent, anyCritical);
        } finally {
            runLock.unlock();
        }
    }
}
