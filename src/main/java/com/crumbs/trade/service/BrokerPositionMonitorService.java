package com.crumbs.trade.advisory;

import com.crumbs.trade.broker.Zerodha;
import com.crumbs.trade.dto.CandleRequestDto;
import com.crumbs.trade.entity.Futures;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.entity.PricesIndex;
import com.crumbs.trade.repo.FuturesRepo;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.service.AngelOneService;
import com.crumbs.trade.service.SRService;
import com.crumbs.trade.service.TelegramService;
import com.crumbs.trade.utility.CycleUtils;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class BrokerPositionMonitorService {

    private static final String SOURCE_BROKER = "BROKER";
    private static final String STATUS_OPEN   = "OPEN";
    private static final String STATUS_CLOSED = "CLOSED";
    private static final String BROKER_ANGEL  = "ANGELONE";
    private static final String BROKER_KITE   = "ZERODHA";
    private static final ZoneId IST           = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DD_MMM_YYYY =
            DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.ENGLISH);

    private static final Pattern ZERODHA_MONTHLY_OPT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(\\d+(?:\\.\\d+)?)(CE|PE)$");
    private static final Pattern ZERODHA_MONTHLY_FUT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(FUT)$");
    private static final Pattern ZERODHA_WEEKLY_OPT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([1-9OND])(\\d{2})(\\d+(?:\\.\\d+)?)(CE|PE)$");

    private static final Map<String, String> MONTHS = Map.ofEntries(
            Map.entry("JAN", "01"), Map.entry("FEB", "02"), Map.entry("MAR", "03"),
            Map.entry("APR", "04"), Map.entry("MAY", "05"), Map.entry("JUN", "06"),
            Map.entry("JUL", "07"), Map.entry("AUG", "08"), Map.entry("SEP", "09"),
            Map.entry("OCT", "10"), Map.entry("NOV", "11"), Map.entry("DEC", "12")
    );

    private final AngelOneService angelOneService;
    private final Zerodha zerodha;
    private final AdvisoryLedgerRepository ledgerRepo;
    private final AdvisoryOiService oiService;
    private final SpreadSuggestionService spreadSuggestionService;
    private final IndexesRepo indexesRepo;
    private final FuturesRepo futuresRepo;
    private final SRService srService;
    private final TelegramService telegramService;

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

    private record RuleFinding(String ruleId, Severity severity, String message, String action, boolean trackLossStep) {}

    public record TechContext(BigDecimal spotPrice, BigDecimal ma20, BigDecimal ma50,
                              BigDecimal atr14, BigDecimal expiryHigh, BigDecimal expiryLow) {}

    public record MonitorRunResult(boolean executed, String message, int openPositions, int alertsSent, boolean anyCritical) {}

    private final AtomicReference<MonitorSettings> settingsRef = new AtomicReference<>(new MonitorSettings());
    private final ReentrantLock runLock = new ReentrantLock();
    private ThreadPoolTaskScheduler scheduler;
    private ScheduledFuture<?> nextTask;
    private volatile LocalDate lastZerodhaReminderDate;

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
        if (nextTask != null) nextTask.cancel(false);
        if (scheduler != null) scheduler.shutdown();
    }

    public MonitorSettings getSettings() {
        return settingsRef.get();
    }

    public synchronized MonitorSettings updateSettings(MonitorSettings updated) {
        if (updated.getIntervalMinutes() < 1) updated.setIntervalMinutes(1);
        if (updated.getCriticalIntervalMinutes() < 1) updated.setCriticalIntervalMinutes(1);
        settingsRef.set(updated);
        if (nextTask != null) nextTask.cancel(false);
        long delaySec = Math.max(60L, updated.getIntervalMinutes() * 60L);
        scheduleNext(delaySec);
        log.info("Broker monitor rescheduled: interval={}m, critical={}m, enabled={}",
                updated.getIntervalMinutes(), updated.getCriticalIntervalMinutes(), updated.isEnabled());
        return updated;
    }

    public List<AdvisoryLedger> getOpenBrokerPositions() {
        return ledgerRepo.findBySourceAndStatusOrderByEntryDateDesc(SOURCE_BROKER, STATUS_OPEN);
    }

    public List<AdvisoryLedger> getClosedBrokerPositions() {
        return ledgerRepo.findBySourceAndStatusOrderByEntryDateDesc(SOURCE_BROKER, STATUS_CLOSED);
    }

    private void scheduleNext(long delaySeconds) {
        nextTask = scheduler.schedule(this::tick, Instant.now().plusSeconds(delaySeconds));
    }

    private void tick() {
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
                MonitorSettings cfg = settingsRef.get();
                int mins = anyCritical ? cfg.getCriticalIntervalMinutes() : cfg.getIntervalMinutes();
                scheduleNext(Math.max(60L, mins * 60L));
            }
        }
    }

    // =========================================================================
    // MAIN SYNC & EVALUATION PIPELINE
    // =========================================================================
    public MonitorRunResult runCycle(boolean ignoreHours) {
        if (!runLock.tryLock()) {
            return new MonitorRunResult(false, "Monitor cycle already running", 0, 0, false);
        }
        try {
            MonitorSettings cfg = settingsRef.get();
            if (!cfg.isEnabled() && !ignoreHours) {
                return new MonitorRunResult(false, "Broker monitor disabled", 0, 0, false);
            }

            boolean nseOpen = ignoreHours || cfg.isBypassMarketHours() || isWindowOpen(cfg.getNseStart(), cfg.getNseEnd());
            boolean mcxOpen = ignoreHours || cfg.isBypassMarketHours() || isWindowOpen(cfg.getMcxStart(), cfg.getMcxEnd());
            if (!nseOpen && !mcxOpen) {
                return new MonitorRunResult(false, "Outside NSE and MCX hours", 0, 0, false);
            }

            LocalDateTime now = LocalDateTime.now(IST);
            Set<String> syncedBrokers = new HashSet<>();

            // 1. Sync Angel One
            try {
                List<RawBrokerPos> angelRows = fetchAngelOneNetPositions();
                if (angelRows != null) {
                    syncBroker(BROKER_ANGEL, angelRows, now, nseOpen, mcxOpen);
                    syncedBrokers.add(BROKER_ANGEL);
                }
            } catch (Exception e) {
                log.error("Angel One position sync failed (existing rows kept): {}", e.getMessage());
            }

            // 2. Sync Zerodha (isolated so Angel One continues if daily login is pending)
            try {
                if (!zerodha.isSessionValid()) {
                    sendZerodhaLoginReminderOnce(now.toLocalDate());
                } else {
                    List<RawBrokerPos> kiteRows = fetchZerodhaNetPositions();
                    syncBroker(BROKER_KITE, kiteRows, now, nseOpen, mcxOpen);
                    syncedBrokers.add(BROKER_KITE);
                }
            } catch (Exception e) {
                log.error("Zerodha position sync failed (existing rows kept): {}", e.getMessage());
            }

            List<AdvisoryLedger> openRows = getOpenBrokerPositions();
            if (openRows.isEmpty()) {
                return new MonitorRunResult(true, "No open broker positions", 0, 0, false);
            }

            // 3. Classify hedges & strategy labels
            classifyStrategies(openRows, cfg);

            // 4. Per-cycle caches (prevents repeated Samco / candle API calls for multi-leg spreads)
            Map<String, AdvisoryOiService.AdvisoryOiData> oiCache = new ConcurrentHashMap<>();
            Map<String, TechContext> techCache = new ConcurrentHashMap<>();

            int alertsSent = 0;
            boolean anyCritical = false;

            for (AdvisoryLedger pos : openRows) {
                if (!syncedBrokers.contains(pos.getBroker())) continue;
                if (!isExchangeOpen(pos.getExchange(), nseOpen, mcxOpen)) continue;

                String fnoExchange = isMcx(pos.getExchange()) ? "MCX" : "NFO";
                String resolvedExpiry = resolveExactExpiry(pos.getSymbol(), fnoExchange, pos.getExpiryDate());
                if (resolvedExpiry != null && !resolvedExpiry.isBlank()) {
                    pos.setExpiryDate(resolvedExpiry);
                }

                AdvisoryOiService.AdvisoryOiData oiData = fetchCachedOi(oiCache, pos.getSymbol(), fnoExchange, resolvedExpiry);
                TechContext tech = fetchCachedTech(techCache, pos.getSymbol(), fnoExchange);

                // Resolve exact strike OI, Greeks, and freeze entry baseline once
                AdvisoryOiService.StrikeDetails heldStrike = findHeldStrike(oiData, pos.getOptionType(), pos.getRecommendedStrike());
                enrichMarketFields(pos, oiData, heldStrike, tech);

                // Evaluate all 6 risk rules using prevPnl captured before this cycle's P&L update
                List<RuleFinding> findings = evaluateRules(pos, pos.getPrevPnl(), oiData, heldStrike, tech, cfg);

                Severity worst = Severity.OK;
                for (RuleFinding f : findings) {
                    if (f.severity().ordinal() > worst.ordinal()) worst = f.severity();
                }
                if (worst == Severity.CRITICAL) anyCritical = true;

                // Auto-attach concrete hedge suggestion via SpreadSuggestionService for risky naked short options
                if (Boolean.FALSE.equals(pos.getHedged())
                        && "SELL".equalsIgnoreCase(pos.getSide())
                        && ("PE".equalsIgnoreCase(pos.getOptionType()) || "CE".equalsIgnoreCase(pos.getOptionType()))
                        && oiData != null && worst.ordinal() >= Severity.WARNING.ordinal()) {
                    attachSpreadSuggestion(pos, oiData, heldStrike);
                }

                pos.setHealthStatus(worst.name());
                pos.setTimestamp(now);
                pos.setDaysInPosition(pos.getEntryDate() != null
                        ? (int) ChronoUnit.DAYS.between(pos.getEntryDate().toLocalDate(), now.toLocalDate()) + 1
                        : 1);
                pos.setReasoning(findings.isEmpty()
                        ? "Healthy — thesis and hedge structure intact."
                        : findings.stream().map(RuleFinding::message).collect(Collectors.joining(" | ")));

                // Anti-spam Telegram alerting
                if (shouldSendAlert(pos, worst, findings, cfg)) {
                    String alertMsg = formatTelegramAlert(pos, worst, findings);
                    safeTelegram(alertMsg);
                    pos.setLastAlertKey(buildAlertKey(worst, findings));
                    pos.setLastNotifiedPnl(pos.getUnrealizedPnl());
                    pos.setLastNotifiedAt(now);
                    alertsSent++;
                } else if (worst == Severity.OK || worst == Severity.WATCH) {
                    pos.setLastAlertKey(null);
                    pos.setLastNotifiedPnl(null);
                }

                ledgerRepo.save(pos);
            }

            return new MonitorRunResult(true, "Synced brokers: " + syncedBrokers,
                    openRows.size(), alertsSent, anyCritical);
        } finally {
            runLock.unlock();
        }
    }

    // =========================================================================
    // BROKER FETCHING & NORMALIZATION
    // =========================================================================
    private List<RawBrokerPos> fetchAngelOneNetPositions() {
        JSONObject raw = angelOneService.getRawPositions();
        if (raw == null) return null; // null = API failure; preserve existing DB rows

        JSONArray data = raw.optJSONArray("data");
        List<RawBrokerPos> rows = new ArrayList<>();
        if (data == null) return rows;

        for (int i = 0; i < data.length(); i++) {
            JSONObject o = data.getJSONObject(i);
            String exch = o.optString("exchange", "").toUpperCase();
            String sym = o.optString("tradingsymbol", "").toUpperCase();
            String underlying = o.optString("symbolname", "").toUpperCase();
            if (underlying.isBlank()) underlying = sym.replace("-EQ", "");
            String prod = o.optString("producttype", "NRML").toUpperCase();
            String optType = o.optString("optiontype", "").toUpperCase();
            String inst = o.optString("instrumenttype", "").toUpperCase();

            String normType;
            if ("CE".equals(optType) || "PE".equals(optType)) {
                normType = optType;
            } else if (inst.contains("FUT") || sym.endsWith("FUT")) {
                normType = "FUT";
            } else {
                normType = "EQ";
            }

            BigDecimal strike = null;
            BigDecimal parsedStrike = parseBd(o.optString("strikeprice", "-1"));
            if (("CE".equals(normType) || "PE".equals(normType)) && parsedStrike.compareTo(BigDecimal.ZERO) > 0) {
                strike = parsedStrike.stripTrailingZeros();
            }

            int netQty = parseInt(o.optString("netqty", "0"));
            BigDecimal avg = parseBd(o.optString("avgnetprice", "0"));
            if (avg.compareTo(BigDecimal.ZERO) == 0 && netQty != 0) {
                avg = parseBd(netQty > 0 ? o.optString("buyavgprice", "0") : o.optString("sellavgprice", "0"));
            }
            BigDecimal ltp = parseBd(o.optString("ltp", "0"));
            String pnlStr = o.optString("pnl", "");
            BigDecimal pnl = pnlStr.isBlank() ? parseBd(o.optString("unrealised", "0")) : parseBd(pnlStr);
            int lotSize = Math.max(1, parseInt(o.optString("lotsize", "1")));
            String expiry = normalizeExpiry(o.optString("expirydate", ""));

            rows.add(new RawBrokerPos(BROKER_ANGEL, exch, sym, underlying, prod,
                    expiry, strike, normType, lotSize, netQty, avg, ltp, pnl));
        }
        return rows;
    }

    private List<RawBrokerPos> fetchZerodhaNetPositions() {
        List<Zerodha.Position> net = zerodha.getNetPositions();
        List<RawBrokerPos> rows = new ArrayList<>();
        for (Zerodha.Position p : net) {
            String exch = p.exchange() != null ? p.exchange().toUpperCase() : "";
            String sym = p.tradingsymbol() != null ? p.tradingsymbol().toUpperCase() : "";
            String prod = p.product() != null ? p.product().toUpperCase() : "NRML";

            String underlying = sym.replace("-EQ", "");
            String expiry = "";
            BigDecimal strike = null;
            String normType = (exch.equals("NSE") || exch.equals("BSE")) ? "EQ" : "FUT";

            Matcher m = ZERODHA_MONTHLY_OPT.matcher(sym);
            if (m.matches() && MONTHS.containsKey(m.group(3))) {
                underlying = m.group(1);
                expiry = "20" + m.group(2) + "-" + MONTHS.get(m.group(3));
                strike = new BigDecimal(m.group(4)).stripTrailingZeros();
                normType = m.group(5);
            } else {
                m = ZERODHA_MONTHLY_FUT.matcher(sym);
                if (m.matches() && MONTHS.containsKey(m.group(3))) {
                    underlying = m.group(1);
                    expiry = "20" + m.group(2) + "-" + MONTHS.get(m.group(3));
                    normType = "FUT";
                } else {
                    m = ZERODHA_WEEKLY_OPT.matcher(sym);
                    if (m.matches()) {
                        underlying = m.group(1);
                        expiry = "20" + m.group(2) + "-" + weeklyMonthCode(m.group(3)) + "-" + m.group(4);
                        strike = new BigDecimal(m.group(5)).stripTrailingZeros();
                        normType = m.group(6);
                    }
                }
            }

            rows.add(new RawBrokerPos(
                    BROKER_KITE, exch, sym, underlying, prod, expiry, strike, normType,
                    1, p.quantity(),
                    BigDecimal.valueOf(p.averagePrice()).setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(p.lastPrice()).setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(p.pnl()).setScale(2, RoundingMode.HALF_UP)
            ));
        }
        return rows;
    }

    private void syncBroker(String broker, List<RawBrokerPos> netRows, LocalDateTime now,
                            boolean nseOpen, boolean mcxOpen) {
        List<AdvisoryLedger> dbOpen = ledgerRepo.findByBrokerAndSourceAndStatus(broker, SOURCE_BROKER, STATUS_OPEN);
        Map<String, AdvisoryLedger> dbByKey = dbOpen.stream()
                .collect(Collectors.toMap(
                        r -> r.getBroker() + "|" + r.getTradingsymbol() + "|" + r.getProduct(),
                        r -> r, (a, b) -> a));

        Map<String, RawBrokerPos> netByKey = netRows.stream()
                .collect(Collectors.toMap(RawBrokerPos::rowKey, r -> r, (a, b) -> b));

        // Upsert open positions (netQty != 0)
        for (RawBrokerPos rp : netRows) {
            if (rp.netQty() == 0) continue;

            AdvisoryLedger row = dbByKey.get(rp.rowKey());
            if (row == null) {
                CycleUtils.CycleBoundary cycle = CycleUtils.getCurrentCycleBoundary(now.toLocalDate());
                row = AdvisoryLedger.builder()
                        .source(SOURCE_BROKER)
                        .broker(broker)
                        .exchange(rp.exchange())
                        .tradingsymbol(rp.tradingsymbol())
                        .symbol(rp.underlying())
                        .product(rp.product())
                        .expiryDate(rp.expiryDate())
                        .recommendedStrike(rp.strike())
                        .optionType(("CE".equals(rp.instrumentType()) || "PE".equals(rp.instrumentType())) ? rp.instrumentType() : null)
                        .instrumentType(rp.instrumentType())
                        .lotSize(rp.lotSize())
                        .status(STATUS_OPEN)
                        .actionTaken("NEW_ENTRY")
                        .entryDate(now)
                        .timestamp(now)
                        .cycleStartDate(cycle.startDate())
                        .cycleEndDate(cycle.endDate())
                        .entryPremium(rp.avgPrice())
                        .peakPnl(rp.pnl().max(BigDecimal.ZERO))
                        .worstPnl(rp.pnl().min(BigDecimal.ZERO))
                        .prevPnl(null)
                        .consecutiveBleedCount(0)
                        .healthStatus(Severity.OK.name())
                        .isNewDay(true)
                        .build();
                log.info("Tracking new {} position: {} ({} {})", broker, rp.tradingsymbol(),
                        rp.netQty() > 0 ? "BUY" : "SELL", rp.netQty());
            } else {
                // Preserve prior cycle's P&L BEFORE updating to current P&L
                row.setPrevPnl(row.getUnrealizedPnl());
                row.setActionTaken("MAINTAIN");
                row.setEntryPremium(rp.avgPrice());
                if (row.getPeakPnl() == null || rp.pnl().compareTo(row.getPeakPnl()) > 0) row.setPeakPnl(rp.pnl());
                if (row.getWorstPnl() == null || rp.pnl().compareTo(row.getWorstPnl()) < 0) row.setWorstPnl(rp.pnl());
            }

            row.setSide(rp.netQty() > 0 ? "BUY" : "SELL");
            row.setQuantity(rp.netQty());
            row.setCurrentPremium(rp.ltp());
            row.setUnrealizedPnl(rp.pnl());
            row.setTimestamp(now);
            ledgerRepo.save(row);
        }

        // Mark CLOSED once broker netQty == 0 or contract vanishes during open market hours
        for (AdvisoryLedger dbRow : dbOpen) {
            String key = dbRow.getBroker() + "|" + dbRow.getTradingsymbol() + "|" + dbRow.getProduct();
            RawBrokerPos netMatch = netByKey.get(key);
            boolean closedToday = (netMatch != null && netMatch.netQty() == 0);
            boolean vanished = (netMatch == null && isExchangeOpen(dbRow.getExchange(), nseOpen, mcxOpen));

            if (closedToday || vanished) {
                BigDecimal finalPnl = closedToday ? netMatch.pnl() : dbRow.getUnrealizedPnl();
                BigDecimal exitLtp = closedToday ? netMatch.ltp() : dbRow.getCurrentPremium();
                dbRow.setStatus(STATUS_CLOSED);
                dbRow.setActionTaken("BROKER_EXIT");
                dbRow.setQuantity(0);
                dbRow.setExitPremium(exitLtp);
                dbRow.setRealizedPnl(finalPnl);
                dbRow.setTimestamp(now);
                dbRow.setHealthStatus(Severity.OK.name());
                dbRow.setReasoning("Position closed at broker. Final P&L: ₹" + finalPnl);
                ledgerRepo.save(dbRow);
                log.info("Closed {} position: {} | Final P&L ₹{}", broker, dbRow.getTradingsymbol(), finalPnl);
            }
        }
    }

    // =========================================================================
    // STRATEGY & HEDGE GROUPING
    // =========================================================================
    private void classifyStrategies(List<AdvisoryLedger> openRows, MonitorSettings cfg) {
        Map<String, List<AdvisoryLedger>> groups = openRows.stream().collect(Collectors.groupingBy(p -> {
            String base = p.getSymbol() + "|" + (p.getExpiryDate() != null ? p.getExpiryDate() : "SPOT");
            return cfg.isCrossBrokerGrouping() ? base : p.getBroker() + "|" + base;
        }));

        for (List<AdvisoryLedger> legs : groups.values()) {
            int longCe = sumAbsQty(legs, "CE", "BUY");
            int shortCe = sumAbsQty(legs, "CE", "SELL");
            int longPe = sumAbsQty(legs, "PE", "BUY");
            int shortPe = sumAbsQty(legs, "PE", "SELL");
            int longFut = sumAbsQty(legs, "FUT", "BUY");
            int shortFut = sumAbsQty(legs, "FUT", "SELL");

            boolean bothShort = shortCe > 0 && shortPe > 0;
            boolean bothLongCovered = longCe >= shortCe && longPe >= shortPe;

            for (AdvisoryLedger p : legs) {
                String t = p.getInstrumentType();
                String side = p.getSide();
                if ("EQ".equals(t)) {
                    p.setHedged("BUY".equals(side));
                    p.setStrategyLabel("BUY".equals(side) ? "EQUITY_LONG" : "EQUITY_SHORT");
                } else if ("BUY".equals(side) && ("CE".equals(t) || "PE".equals(t))) {
                    p.setHedged(true);
                    p.setStrategyLabel("LONG_OPTION");
                } else if ("SELL".equals(side) && "CE".equals(t)) {
                    if (bothShort && bothLongCovered) {
                        p.setHedged(true);
                        p.setStrategyLabel("IRON_CONDOR_OR_FLY");
                    } else if (longCe >= shortCe || longFut >= shortCe) {
                        p.setHedged(true);
                        p.setStrategyLabel(longFut >= shortCe ? "COVERED_CALL" : "CREDIT_SPREAD_CE");
                    } else {
                        p.setHedged(false);
                        p.setStrategyLabel(bothShort ? "NAKED_STRADDLE_STRANGLE" : "NAKED_SHORT_CE");
                    }
                } else if ("SELL".equals(side) && "PE".equals(t)) {
                    if (bothShort && bothLongCovered) {
                        p.setHedged(true);
                        p.setStrategyLabel("IRON_CONDOR_OR_FLY");
                    } else if (longPe >= shortPe || shortFut >= shortPe) {
                        p.setHedged(true);
                        p.setStrategyLabel(shortFut >= shortPe ? "HEDGED_SHORT_FUT_PE" : "CREDIT_SPREAD_PE");
                    } else {
                        p.setHedged(false);
                        p.setStrategyLabel(bothShort ? "NAKED_STRADDLE_STRANGLE" : "NAKED_SHORT_PE");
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

    // =========================================================================
    // ENRICHMENT (IndexesRepo first, FuturesRepo optional, Cached Samco OI)
    // =========================================================================
    private AdvisoryOiService.AdvisoryOiData fetchCachedOi(
            Map<String, AdvisoryOiService.AdvisoryOiData> cache, String symbol, String fnoExchange, String expiry) {
        String key = fnoExchange + "|" + symbol + "|" + (expiry != null ? expiry : "NEAREST");
        return cache.computeIfAbsent(key, k -> {
            try {
                String queryExp = (expiry != null && expiry.matches("^\\d{4}-\\d{2}-\\d{2}$")) ? expiry : null;
                return oiService.fetchLiveOiAndGreeks(symbol, fnoExchange, queryExp);
            } catch (Exception e) {
                log.warn("Samco OI fetch failed for {}: {}", symbol, e.getMessage());
                return null;
            }
        });
    }

    private TechContext fetchCachedTech(Map<String, TechContext> cache, String symbol, String fnoExchange) {
        return cache.computeIfAbsent(symbol, k -> {
            try {
                Indexes spotIdx = resolveSpotIndex(symbol, fnoExchange);
                if (spotIdx == null) return null;

                CandleRequestDto req = srService.getCandleTiming("ONE_DAY", spotIdx.getExchange());
                List<PricesIndex> candles = srService.getCandleData(req, symbol, spotIdx.getSymbol());
                if (candles == null || candles.size() < 20) return null;

                BigDecimal spot = candles.get(candles.size() - 1).getClose();
                BigDecimal ma20 = avgClose(candles, 20);
                BigDecimal ma50 = candles.size() >= 50 ? avgClose(candles, 50) : null;
                BigDecimal atr = calculateAtr(candles, 14);

                Futures fut = futuresRepo.findFirstByName(symbol); // optional enrichment
                BigDecimal expHigh = fut != null ? fut.getExpiryHigh() : null;
                BigDecimal expLow = fut != null ? fut.getExpiryLow() : null;

                return new TechContext(spot, ma20, ma50, atr, expHigh, expLow);
            } catch (Exception e) {
                log.warn("Tech/ATR fetch failed for {}: {}", symbol, e.getMessage());
                return null;
            }
        });
    }

    private Indexes resolveSpotIndex(String symbol, String fnoExchange) {
        if ("MCX".equalsIgnoreCase(fnoExchange)) {
            List<Indexes> futs = indexesRepo.findByNameAndSymbolContaining(symbol, "FUT");
            if (futs != null && !futs.isEmpty()) return futs.get(0);
        }
        try {
            Indexes eq = indexesRepo.findByNameAndExchange(symbol, "NSE");
            if (eq != null) return eq;
        } catch (Exception ignored) {
            // Fall through to findByName if multiple -EQ rows exist
        }

        List<Indexes> all = indexesRepo.findByName(symbol);
        if (all != null && !all.isEmpty()) {
            return all.stream()
                    .filter(i -> i.getSymbol() != null && !i.getSymbol().endsWith("CE") && !i.getSymbol().endsWith("PE"))
                    .findFirst()
                    .orElse(all.get(0));
        }
        return null;
    }

    private String resolveExactExpiry(String underlying, String fnoExchange, String currentExpiry) {
        if (currentExpiry == null || currentExpiry.isBlank()) return currentExpiry;
        if (currentExpiry.matches("^\\d{4}-\\d{2}-\\d{2}$")) return currentExpiry;
        if (!currentExpiry.matches("^\\d{4}-\\d{2}$")) return currentExpiry;

        try {
            List<String> expiries = indexesRepo.findDistinctExpiriesByNameAndExchangeIn(
                    underlying, List.of(fnoExchange));
            for (String raw : expiries) {
                String norm = normalizeExpiry(raw);
                if (norm.startsWith(currentExpiry)) return norm;
            }
        } catch (Exception e) {
            log.debug("Could not resolve monthly expiry day for {} {}: {}", underlying, currentExpiry, e.getMessage());
        }
        return currentExpiry;
    }

    private void enrichMarketFields(AdvisoryLedger pos, AdvisoryOiService.AdvisoryOiData oiData,
                                    AdvisoryOiService.StrikeDetails heldStrike, TechContext tech) {
        if (tech != null) {
            pos.setSpotPrice(tech.spotPrice());
            pos.setAtr14(tech.atr14());
            if (pos.getEntrySpotPrice() == null) pos.setEntrySpotPrice(tech.spotPrice());
            if (pos.getExpiryHighAnchor() == null && tech.expiryHigh() != null) pos.setExpiryHighAnchor(tech.expiryHigh());
            if (pos.getExpiryLowAnchor() == null && tech.expiryLow() != null) pos.setExpiryLowAnchor(tech.expiryLow());
            pos.setDailyTrend(deriveTrend(tech));
        }
        if (oiData != null) {
            if (oiData.putWall() != null) {
                pos.setPutWallStrike(oiData.putWall().strike());
                pos.setPutWallOi(BigDecimal.valueOf(oiData.putWall().openInterest()));
            }
            if (oiData.callWall() != null) {
                pos.setCallWallStrike(oiData.callWall().strike());
                pos.setCallWallOi(BigDecimal.valueOf(oiData.callWall().openInterest()));
            }
        }
        if (heldStrike != null) {
            BigDecimal currentOi = BigDecimal.valueOf(heldStrike.openInterest());
            pos.setCurrentStrikeOi(currentOi);
            if (pos.getEntryStrikeOi() == null && heldStrike.openInterest() > 0) {
                pos.setEntryStrikeOi(currentOi);
            }
            if (pos.getEntryDelta() == null) pos.setEntryDelta(BigDecimal.valueOf(heldStrike.delta()));
            if (pos.getEntryIv() == null) pos.setEntryIv(BigDecimal.valueOf(heldStrike.iv()));
            if (pos.getEntryStrikeOi() != null && pos.getEntryStrikeOi().compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal pct = currentOi.subtract(pos.getEntryStrikeOi())
                        .multiply(new BigDecimal("100"))
                        .divide(pos.getEntryStrikeOi(), 2, RoundingMode.HALF_UP);
                pos.setOiChangePctVsEntry(pct);
            }
        }
    }

    // =========================================================================
    // 6 INTELLIGENCE RULES
    // =========================================================================
    private List<RuleFinding> evaluateRules(AdvisoryLedger pos, BigDecimal prevPnl,
                                            AdvisoryOiService.AdvisoryOiData oiData,
                                            AdvisoryOiService.StrikeDetails heldStrike,
                                            TechContext tech, MonitorSettings cfg) {
        List<RuleFinding> out = new ArrayList<>();
        double pnl = pos.getUnrealizedPnl() != null ? pos.getUnrealizedPnl().doubleValue() : 0.0;
        boolean isSell = "SELL".equalsIgnoreCase(pos.getSide());
        String optType = pos.getOptionType();

        // Update consecutive bleed counter in place
        if (prevPnl != null && pos.getUnrealizedPnl() != null && pos.getUnrealizedPnl().compareTo(prevPnl) < 0 && pnl < 0) {
            pos.setConsecutiveBleedCount((pos.getConsecutiveBleedCount() != null ? pos.getConsecutiveBleedCount() : 0) + 1);
        } else if (pnl >= 0 || (prevPnl != null && pos.getUnrealizedPnl() != null && pos.getUnrealizedPnl().compareTo(prevPnl) > 0)) {
            pos.setConsecutiveBleedCount(0);
        }
        int bleedCount = pos.getConsecutiveBleedCount() != null ? pos.getConsecutiveBleedCount() : 0;

        // Rule 1: OI Wall Alignment (short strike exposed outside max PE/CE OI wall)
        if (isSell && pos.getRecommendedStrike() != null && oiData != null && heldStrike != null) {
            BigDecimal strike = pos.getRecommendedStrike();
            if ("PE".equalsIgnoreCase(optType) && oiData.putWall() != null
                    && oiData.putWall().strike().compareTo(strike) < 0 && oiData.putWall().openInterest() > 0) {
                double ratio = (double) heldStrike.openInterest() / oiData.putWall().openInterest();
                if (ratio < cfg.getOiWallWeakRatio()) {
                    Severity sev = (tech != null && tech.spotPrice().compareTo(strike) <= 0) ? Severity.CRITICAL : Severity.WARNING;
                    out.add(new RuleFinding("OI_WALL_ALIGNMENT", sev,
                            String.format("Sold %s PE above strong PE wall %s (strike OI is %.0f%% of max wall).",
                                    strike, oiData.putWall().strike(), ratio * 100),
                            String.format("Roll down toward %s PE or buy a lower protective PE hedge.", oiData.putWall().strike()),
                            false));
                }
            } else if ("CE".equalsIgnoreCase(optType) && oiData.callWall() != null
                    && oiData.callWall().strike().compareTo(strike) > 0 && oiData.callWall().openInterest() > 0) {
                double ratio = (double) heldStrike.openInterest() / oiData.callWall().openInterest();
                if (ratio < cfg.getOiWallWeakRatio()) {
                    Severity sev = (tech != null && tech.spotPrice().compareTo(strike) >= 0) ? Severity.CRITICAL : Severity.WARNING;
                    out.add(new RuleFinding("OI_WALL_ALIGNMENT", sev,
                            String.format("Sold %s CE below strong CE wall %s (strike OI is %.0f%% of max wall).",
                                    strike, oiData.callWall().strike(), ratio * 100),
                            String.format("Roll up toward %s CE or buy a higher protective CE hedge.", oiData.callWall().strike()),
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
                        String.format("Strike OI unwound %.1f%% since entry (%s -> %s).",
                                dropPct, pos.getEntryStrikeOi().toPlainString(), pos.getCurrentStrikeOi().toPlainString()),
                        sev == Severity.WARNING ? "Writer support fading — tighten SL, book profit, or roll strike." : "Keep watching next cycle.",
                        false));
            }
        }

        // Rule 3: Unhedged Loss & Bleed Velocity
        if (Boolean.FALSE.equals(pos.getHedged()) && pnl < 0) {
            double loss = Math.abs(pnl);
            boolean bleeding = bleedCount >= 2;
            if (loss >= cfg.getUnhedgedLossWarn() || bleeding) {
                Severity sev = (loss >= cfg.getUnhedgedLossCritical() || (loss >= cfg.getUnhedgedLossWarn() && bleeding))
                        ? Severity.CRITICAL : (loss >= cfg.getUnhedgedLossWarn() ? Severity.WARNING : Severity.WATCH);
                String bleedTxt = bleeding ? String.format(" (worsened %d checks in a row)", bleedCount) : "";
                out.add(new RuleFinding("UNHEDGED_BLEED", sev,
                        String.format("Unhedged %s (%s) losing ₹%.0f%s.",
                                pos.getTradingsymbol(), pos.getStrategyLabel(), loss, bleedTxt),
                        "Set a hard exit level or add a protective option leg to cap downside.",
                        true));
            }
        }

        // Rule 4: Peak MTM Profit Giveback
        double peak = pos.getPeakPnl() != null ? pos.getPeakPnl().doubleValue() : 0.0;
        if (peak >= cfg.getProfitGivebackMinPeak() && pnl < peak) {
            double givebackPct = ((peak - pnl) / peak) * 100.0;
            if (givebackPct >= cfg.getProfitGivebackPct()) {
                Severity sev = (pnl < 0 && Boolean.FALSE.equals(pos.getHedged())) ? Severity.WARNING : Severity.WATCH;
                out.add(new RuleFinding("PROFIT_GIVEBACK", sev,
                        String.format("Profit eroded %.0f%% from peak MTM (₹%.0f -> ₹%.0f).", givebackPct, peak, pnl),
                        "Trail stop-loss or lock partial profits.",
                        false));
            }
        }

        // Rule 5: ATR Proximity & Trend Failure (3-pillar if Futures available, 2-pillar fallback)
        if (tech != null && tech.spotPrice() != null) {
            BigDecimal spot = tech.spotPrice();
            if (isSell && pos.getRecommendedStrike() != null && tech.atr14() != null) {
                BigDecimal buffer = tech.atr14().multiply(new BigDecimal("1.25"));
                boolean nearCe = "CE".equalsIgnoreCase(optType) && spot.compareTo(pos.getRecommendedStrike().subtract(buffer)) >= 0;
                boolean nearPe = "PE".equalsIgnoreCase(optType) && spot.compareTo(pos.getRecommendedStrike().add(buffer)) <= 0;
                if (nearCe || nearPe) {
                    out.add(new RuleFinding("ATR_PROXIMITY", Severity.WARNING,
                            String.format("Spot ₹%s breached 1.25x ATR buffer (ATR ₹%s) near short %s %s.",
                                    spot, tech.atr14(), pos.getRecommendedStrike(), optType),
                            "Monitor closely for reversal or prepare to roll/hedge.",
                            false));
                }
            }
            if ("PE".equalsIgnoreCase(optType) && isSell && isBearishTrend(tech, pos.getExpiryHighAnchor())) {
                out.add(new RuleFinding("TREND_REVERSAL", Severity.WARNING,
                        String.format("Trend turned against short PE: Spot ₹%s below moving averages (20MA ₹%s / 50MA ₹%s).",
                                spot, tech.ma20(), tech.ma50()),
                        "Bias shifted bearish — reduce short put exposure or convert to a defined-risk spread.",
                        false));
            } else if ("CE".equalsIgnoreCase(optType) && isSell && isBullishTrend(tech, pos.getExpiryLowAnchor())) {
                out.add(new RuleFinding("TREND_REVERSAL", Severity.WARNING,
                        String.format("Trend turned against short CE: Spot ₹%s above moving averages (20MA ₹%s / 50MA ₹%s).",
                                spot, tech.ma20(), tech.ma50()),
                        "Bias shifted bullish — reduce short call exposure or hedge upside.",
                        false));
            }
        }

        // Rule 6: Delta Surge & Low-DTE Gamma Trap
        if (isSell && heldStrike != null) {
            double absDelta = Math.abs(heldStrike.delta());
            if (absDelta >= cfg.getDeltaWarnThreshold()) {
                out.add(new RuleFinding("DELTA_SURGE", Severity.WARNING,
                        String.format("Short strike |Delta| reached %.2f (threshold %.2f).", absDelta, cfg.getDeltaWarnThreshold()),
                        "Strike is nearing ATM/ITM — consider rolling out or cutting risk.",
                        false));
            }
            Integer dte = computeDte(pos.getExpiryDate());
            if (dte != null && dte >= 0 && dte <= cfg.getGammaDteThreshold()
                    && tech != null && pos.getRecommendedStrike() != null && tech.spotPrice().compareTo(BigDecimal.ZERO) > 0) {
                double distPct = pos.getRecommendedStrike().subtract(tech.spotPrice()).abs()
                        .multiply(new BigDecimal("100"))
                        .divide(tech.spotPrice(), 2, RoundingMode.HALF_UP).doubleValue();
                if (distPct <= 1.5) {
                    out.add(new RuleFinding("GAMMA_DTE_RISK", Severity.CRITICAL,
                            String.format("Only %d DTE and spot is %.2f%% from short strike %s.", dte, distPct, pos.getRecommendedStrike()),
                            "High gamma risk near expiry — tighten stop or exit before sharp swings.",
                            false));
                }
            }
        }

        return out;
    }

    private void attachSpreadSuggestion(AdvisoryLedger pos, AdvisoryOiService.AdvisoryOiData oiData,
                                        AdvisoryOiService.StrikeDetails heldStrike) {
        try {
            List<AdvisoryOiService.StrikeDetails> chain =
                    "PE".equalsIgnoreCase(pos.getOptionType()) ? oiData.allPuts() : oiData.allCalls();
            AdvisoryOiService.StrikeDetails sellLeg = heldStrike != null ? heldStrike
                    : new AdvisoryOiService.StrikeDetails(
                    pos.getRecommendedStrike(), 0L,
                    pos.getCurrentPremium() != null ? pos.getCurrentPremium() : BigDecimal.ZERO,
                    0.0, 0.0, 0.0);
            int totalQty = pos.getQuantity() != null ? Math.abs(pos.getQuantity()) : (pos.getLotSize() != null ? pos.getLotSize() : 1);
            // Uses SpreadSuggestionService's existing ₹6,000 max-loss cap
            String json = spreadSuggestionService.buildSpreadSuggestionJson(
                    pos.getOptionType(), sellLeg, chain, totalQty, pos.getExpiryDate());
            if (json != null) {
                pos.setSuggestion(json);
            }
        } catch (Exception e) {
            log.debug("Spread suggestion skipped for {}: {}", pos.getTradingsymbol(), e.getMessage());
        }
    }

    // =========================================================================
    // ALERT DEDUPLICATION & TELEGRAM
    // =========================================================================
    private boolean shouldSendAlert(AdvisoryLedger pos, Severity worst, List<RuleFinding> findings, MonitorSettings cfg) {
        if (worst != Severity.WARNING && worst != Severity.CRITICAL) return false;

        String newKey = buildAlertKey(worst, findings);
        if (!newKey.equals(pos.getLastAlertKey())) {
            return true;
        }

        boolean trackStep = findings.stream().anyMatch(RuleFinding::trackLossStep);
        if (trackStep && pos.getLastNotifiedPnl() != null && pos.getUnrealizedPnl() != null) {
            double deepened = pos.getLastNotifiedPnl().subtract(pos.getUnrealizedPnl()).doubleValue();
            return deepened >= cfg.getLossStepAlert();
        }
        return false;
    }

    private static String buildAlertKey(Severity worst, List<RuleFinding> findings) {
        String ids = findings.stream()
                .filter(f -> f.severity() == Severity.WARNING || f.severity() == Severity.CRITICAL)
                .map(RuleFinding::ruleId)
                .sorted()
                .collect(Collectors.joining(","));
        return worst.name() + ":" + ids;
    }

    private String formatTelegramAlert(AdvisoryLedger pos, Severity worst, List<RuleFinding> findings) {
        String icon = worst == Severity.CRITICAL ? "🚨" : "⚠️";
        StringBuilder sb = new StringBuilder();
        sb.append(icon).append(" ").append(worst.name()).append(" | ")
                .append(pos.getBroker()).append(" | ").append(pos.getTradingsymbol()).append("\n")
                .append("Strategy: ").append(pos.getStrategyLabel())
                .append(" | Hedged: ").append(Boolean.TRUE.equals(pos.getHedged()) ? "YES" : "NO").append("\n")
                .append("Live P&L: ₹").append(pos.getUnrealizedPnl())
                .append(" | Spot: ₹").append(pos.getSpotPrice() != null ? pos.getSpotPrice() : "N/A").append("\n");
        for (RuleFinding f : findings) {
            if (f.severity() == Severity.WARNING || f.severity() == Severity.CRITICAL) {
                sb.append("• ").append(f.message()).append("\n  Action: ").append(f.action()).append("\n");
            }
        }
        return sb.toString();
    }

    private void sendZerodhaLoginReminderOnce(LocalDate today) {
        if (!today.equals(lastZerodhaReminderDate)) {
            lastZerodhaReminderDate = today;
            safeTelegram("🔑 Zerodha session not active yet — complete daily login at /api/zerodha/login. Angel One monitoring continues.");
        }
    }

    private void safeTelegram(String msg) {
        try {
            telegramService.sendMessage(msg);
        } catch (Exception e) {
            log.warn("Telegram alert failed: {}", e.getMessage());
        }
    }

    // =========================================================================
    // HELPERS
    // =========================================================================
    private static AdvisoryOiService.StrikeDetails findHeldStrike(
            AdvisoryOiService.AdvisoryOiData oiData, String optType, BigDecimal strike) {
        if (oiData == null || strike == null || optType == null) return null;
        List<AdvisoryOiService.StrikeDetails> list =
                "PE".equalsIgnoreCase(optType) ? oiData.allPuts() : ("CE".equalsIgnoreCase(optType) ? oiData.allCalls() : List.of());
        for (AdvisoryOiService.StrikeDetails s : list) {
            if (s.strike() != null && s.strike().compareTo(strike) == 0) return s;
        }
        return null;
    }

    private static String deriveTrend(TechContext t) {
        if (t.ma20() == null || t.spotPrice() == null) return "UNKNOWN";
        boolean aboveMa = t.spotPrice().compareTo(t.ma20()) > 0 && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) > 0);
        boolean belowMa = t.spotPrice().compareTo(t.ma20()) < 0 && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) < 0);
        if (aboveMa && (t.expiryHigh() == null || t.spotPrice().compareTo(t.expiryHigh()) > 0)) return "BULLISH";
        if (belowMa && (t.expiryLow() == null || t.spotPrice().compareTo(t.expiryLow()) < 0)) return "BEARISH";
        return "CHOP";
    }

    private static boolean isBearishTrend(TechContext t, BigDecimal anchorHigh) {
        boolean belowMas = t.ma20() != null && t.spotPrice().compareTo(t.ma20()) < 0
                && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) < 0);
        if (!belowMas) return false;
        return anchorHigh == null || t.spotPrice().compareTo(anchorHigh) < 0;
    }

    private static boolean isBullishTrend(TechContext t, BigDecimal anchorLow) {
        boolean aboveMas = t.ma20() != null && t.spotPrice().compareTo(t.ma20()) > 0
                && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) > 0);
        if (!aboveMas) return false;
        return anchorLow == null || t.spotPrice().compareTo(anchorLow) > 0;
    }

    private static BigDecimal avgClose(List<PricesIndex> candles, int period) {
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = candles.size() - period; i < candles.size(); i++) {
            sum = sum.add(candles.get(i).getClose());
        }
        return sum.divide(BigDecimal.valueOf(period), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal calculateAtr(List<PricesIndex> candles, int period) {
        if (candles.size() <= period) return null;
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (int i = candles.size() - period; i < candles.size(); i++) {
            PricesIndex cur = candles.get(i);
            PricesIndex prev = candles.get(i - 1);
            if (cur.getHigh() == null || cur.getLow() == null || prev.getClose() == null) continue;
            BigDecimal tr = cur.getHigh().subtract(cur.getLow())
                    .max(cur.getHigh().subtract(prev.getClose()).abs())
                    .max(cur.getLow().subtract(prev.getClose()).abs());
            sum = sum.add(tr);
            count++;
        }
        return count > 0 ? sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP) : null;
    }

    private static int sumAbsQty(List<AdvisoryLedger> legs, String type, String side) {
        return legs.stream()
                .filter(p -> type.equalsIgnoreCase(p.getInstrumentType()) && side.equalsIgnoreCase(p.getSide()))
                .mapToInt(p -> p.getQuantity() != null ? Math.abs(p.getQuantity()) : 0)
                .sum();
    }

    private static Integer computeDte(String expiryStr) {
        if (expiryStr == null || !expiryStr.matches("^\\d{4}-\\d{2}-\\d{2}$")) return null;
        return (int) ChronoUnit.DAYS.between(LocalDate.now(IST), LocalDate.parse(expiryStr));
    }

    private static String normalizeExpiry(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim().toUpperCase();
        if (t.matches("^\\d{4}-\\d{2}-\\d{2}$")) return t;
        try {
            return LocalDate.parse(t, DD_MMM_YYYY).toString();
        } catch (Exception ignored) {
            return t;
        }
    }

    private static String weeklyMonthCode(String code) {
        return switch (code) {
            case "O" -> "10";
            case "N" -> "11";
            case "D" -> "12";
            default -> "0" + code;
        };
    }

    private static boolean isMcx(String exchange) {
        return exchange != null && exchange.toUpperCase().contains("MCX");
    }

    private static boolean isExchangeOpen(String exchange, boolean nseOpen, boolean mcxOpen) {
        return isMcx(exchange) ? mcxOpen : nseOpen;
    }

    private static boolean isWindowOpen(String startStr, String endStr) {
        ZonedDateTime now = ZonedDateTime.now(IST);
        return switch (now.getDayOfWeek()) {
            case SATURDAY, SUNDAY -> false;
            default -> {
                LocalTime t = now.toLocalTime();
                yield !t.isBefore(LocalTime.parse(startStr)) && !t.isAfter(LocalTime.parse(endStr));
            }
        };
    }

    private static BigDecimal parseBd(String s) {
        try {
            return (s == null || s.isBlank()) ? BigDecimal.ZERO : new BigDecimal(s.trim());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    private static int parseInt(String s) {
        try {
            return (s == null || s.isBlank()) ? 0 : (int) Double.parseDouble(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
