package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.FuturesConfigDto;
import com.crumbs.trade.entity.Futures;
import com.crumbs.trade.entity.FuturesBreakEvent;
import com.crumbs.trade.entity.FuturesConfig;
import com.crumbs.trade.entity.FuturesFilter;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.repo.FuturesBreakEventRepo;
import com.crumbs.trade.repo.FuturesConfigRepo;
import com.crumbs.trade.repo.FuturesFilterRepo;
import com.crumbs.trade.repo.FuturesRepo;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.stockengine.StockMarketDataEngine;
import com.crumbs.trade.stockengine.StockSnapshot;
import com.crumbs.trade.utility.NSEWorkingDays;

@Service
public class FuturesStrategyService {

    @Autowired @Lazy private FuturesStrategyService self;
    @Autowired @Lazy private StockMarketDataEngine stockEngine;

    private static final Logger logger = LogManager.getLogger(FuturesStrategyService.class);
    private static final String EXCHANGE = "NSE";
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static final List<String> INDEX_PRIORITY = List.of(
            "NIFTY_50", "NIFTY_NEXT_50", "NIFTY_100", "NIFTY_200", "NIFTY_500"
    );

    // Paced safely under Angel One SmartAPI 120 req/min historical cap
    private static final int OHLC_FETCH_DELAY_MS    = 520;
    private static final int RETRY_BASE_DELAY_MS    = 2500;
    private static final int RATE_LIMIT_SLEEP_MS    = 5000;
    private static final int TELEGRAM_SEND_DELAY_MS = 300;

    private final Object candleRateLimitLock = new Object();
    private long nextCandleFetchAllowedAt = 0L;

    @Autowired private FuturesRepo futuresRepo;
    @Autowired private FuturesConfigRepo configRepo;
    @Autowired private FuturesFilterRepo filterRepo;
    @Autowired private IndexesRepo indexesRepo;
    @Autowired private AngelOne angelOne;
    @Autowired private TelegramService telegramService;
    @Autowired private FuturesBreakEventRepo futuresBreakEventRepo;

    public static class ExpiryOHLC {
        BigDecimal open, high, low, close;

        public ExpiryOHLC(BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close) {
            this.open = open;
            this.high = high;
            this.low = low;
            this.close = close;
        }

        public BigDecimal calculateRangePercent() {
            if (low == null || low.compareTo(BigDecimal.ZERO) == 0 || high == null) {
                return BigDecimal.ZERO;
            }
            return high.subtract(low).divide(low, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));
        }
    }

    // ─────────────────────────────────────────────
    //  Backward-Compatible Manual Entry Points
    // ─────────────────────────────────────────────

    public void executeAll() throws SmartAPIException {
        executeAll(false);
    }

    public void executeAll(boolean bypassMarketHours) throws SmartAPIException {
        StockMarketDataEngine.RefreshResult refresh = stockEngine.refreshUnified(false, false);
        if (refresh.session() != null && !refresh.snapshots().isEmpty()) {
            processFromSnapshots(refresh.session(), refresh.snapshots(), refresh.indexByName(), bypassMarketHours);
        }
    }

    // ─────────────────────────────────────────────
    //  Primary Entry Point: Consumes Shared Snapshots (Zero Duplicate Quote Fetch)
    // ─────────────────────────────────────────────

    public void processFromSnapshots(SmartConnect sharedSession,
                                     Map<String, StockSnapshot> snapshots,
                                     Map<String, Indexes> indexByName,
                                     boolean bypassMarketHours) {
        List<FuturesConfig> activeConfigs = configRepo.findByActive("Y");
        if (activeConfigs.isEmpty()) {
            logger.warn("No active FuturesConfig entries found. Skipping Futures evaluation.");
            return;
        }

        Map<String, FuturesConfig> configMap = activeConfigs.stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));
        Set<String> activeIndexTypes = configMap.keySet();

        List<Futures> futuresList = futuresRepo.findAll().stream()
                .filter(f -> !resolveActiveIndexTypes(f, activeIndexTypes).isEmpty())
                .toList();

        if (futuresList.isEmpty()) {
            logger.warn("No Futures stocks matched active indexes: {}", activeIndexTypes);
            return;
        }

        // 1. Refresh `futures_filter` per active index using already-fetched live LTPs
        Map<String, List<FuturesFilter>> bucket = new HashMap<>();
        for (Futures f : futuresList) {
            StockSnapshot snap = snapshots.get(f.getName());
            if (snap == null || snap.ltp() == null) continue;

            if (f.getExpiryClose() == null || f.getExpiryHigh() == null || f.getExpiryLow() == null
                    || f.getExpiryClose().signum() == 0) {
                continue;
            }

            BigDecimal todayPrice = snap.ltp();
            ExpiryOHLC ohlc = new ExpiryOHLC(BigDecimal.ZERO, f.getExpiryHigh(), f.getExpiryLow(), f.getExpiryClose());
            BigDecimal percentMove = todayPrice.subtract(ohlc.close)
                    .divide(ohlc.close, 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));
            BigDecimal rangePercent = ohlc.calculateRangePercent();

            for (String indexType : resolveActiveIndexTypes(f, activeIndexTypes)) {
                FuturesConfig cfg = configMap.get(indexType);
                if (cfg == null) continue;
                LocalDate expiryDate = resolveExecutionDate(cfg);
                FuturesFilter ff = buildFilter(f.getName(), indexType, todayPrice, ohlc,
                        percentMove, rangePercent, expiryDate, cfg);
                bucket.computeIfAbsent(indexType, k -> new ArrayList<>()).add(ff);
            }
        }

        for (Map.Entry<String, FuturesConfig> entry : configMap.entrySet()) {
            self.updateFilters(entry.getValue(), bucket.getOrDefault(entry.getKey(), Collections.emptyList()));
        }

        // 2. Run fast LTP-prefiltered breakout & SL scan
        runBreakoutScan(sharedSession, snapshots, indexByName, configMap, futuresList, bypassMarketHours);
    }

    // ─────────────────────────────────────────────
    //  Fast Breakout Scan (Zero SMC, LTP Pre-Filter -> ~5-25 1H Calls Only)
    // ─────────────────────────────────────────────

    private void runBreakoutScan(SmartConnect smartConnect,
                                 Map<String, StockSnapshot> snapshots,
                                 Map<String, Indexes> indexByName,
                                 Map<String, FuturesConfig> configMap,
                                 List<Futures> futuresList,
                                 boolean bypassMarketHours) {

        logger.info("========== FAST BREAKOUT SCAN STARTED (bypassMarketHours={}) ==========", bypassMarketHours);

        LocalDate currentExpiryDate = resolveCurrentNiftyExpiryDate();
        List<FuturesBreakEvent> slHits = self.trackExistingPositions(snapshots, currentExpiryDate);
        if (!slHits.isEmpty()) {
            sendTelegramBatch("❌ *SL HIT ALERT (CURRENT CYCLE)*", slHits);
        }

        List<FuturesFilter> activeFilters = filterRepo.findAll().stream()
                .filter(f -> configMap.containsKey(f.getIndexType()))
                .toList();

        if (activeFilters.isEmpty() || smartConnect == null) return;

        Map<String, Futures> futuresMap = futuresList.stream()
                .collect(Collectors.toMap(Futures::getName, f -> f, (a, b) -> a));

        Map<String, FuturesFilter> primaryFilterByName = new LinkedHashMap<>();
        for (FuturesFilter f : activeFilters) {
            primaryFilterByName.merge(f.getName(), f, (existing, candidate) ->
                    indexPriorityRank(candidate.getIndexType()) < indexPriorityRank(existing.getIndexType())
                            ? candidate : existing);
        }

        // Pre-filter by live LTP: only fetch 1H candles for stocks actively breaching Expiry High/Low
        List<FuturesFilter> breachedCandidates = new ArrayList<>();
        for (FuturesFilter f : primaryFilterByName.values()) {
            if (f.getLastExpiryHigh() == null || f.getLastExpiryLow() == null) continue;
            StockSnapshot snap = snapshots.get(f.getName());
            if (snap == null || snap.ltp() == null) continue;

            BigDecimal ltp = snap.ltp();
            boolean bullish = "UP".equals(f.getDirection()) && ltp.compareTo(f.getLastExpiryHigh()) > 0;
            boolean bearish = "DOWN".equals(f.getDirection()) && ltp.compareTo(f.getLastExpiryLow()) < 0;
            if (bullish || bearish) {
                breachedCandidates.add(f);
            }
        }

        logger.info("⚡ LTP Pre-Filter cut 1H candle calls from {} → {} candidates",
                primaryFilterByName.size(), breachedCandidates.size());

        if (breachedCandidates.isEmpty()) {
            logger.info("✅ No expiry levels breached across {} stocks.", primaryFilterByName.size());
            return;
        }

        List<FuturesBreakEvent> detectedEvents = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger breakoutCount = new AtomicInteger(0);
        AtomicInteger breakdownCount = new AtomicInteger(0);
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(3, breachedCandidates.size()));
        LocalTime marketCutoff = LocalTime.of(15, 30);

        try {
            List<CompletableFuture<Void>> tasks = breachedCandidates.stream().map(f ->
                    CompletableFuture.runAsync(() -> {
                        if (!bypassMarketHours && LocalTime.now(IST).isAfter(marketCutoff)) return;

                        Indexes idx = indexByName.get(f.getName());
                        StockSnapshot snap = snapshots.get(f.getName());
                        if (idx == null || snap == null || snap.ltp() == null) return;

                        BigDecimal hourClose = fetchLatestOneHourClose(smartConnect, idx);
                        if (hourClose == null) return;

                        BigDecimal ltp = snap.ltp();
                        String primaryIndexType = determinePrimaryIndexType(futuresMap.get(f.getName()), configMap);
                        LocalDateTime timestamp = LocalDateTime.now(IST).withNano(0);

                        if ("UP".equals(f.getDirection())
                                && hourClose.compareTo(f.getLastExpiryHigh()) > 0
                                && ltp.compareTo(f.getLastExpiryHigh()) > 0) {

                            logger.info("🚀 BREAKOUT [{}]: {} → 1H Close={} & LTP={} > ExpiryHigh={}",
                                    primaryIndexType, f.getName(), hourClose, ltp, f.getLastExpiryHigh());
                            FuturesBreakEvent event = createBreakEventNoSave(f, hourClose, "BREAKOUT", timestamp, primaryIndexType);
                            event.setCurrentPrice(ltp);
                            detectedEvents.add(event);
                            breakoutCount.incrementAndGet();

                        } else if ("DOWN".equals(f.getDirection())
                                && hourClose.compareTo(f.getLastExpiryLow()) < 0
                                && ltp.compareTo(f.getLastExpiryLow()) < 0) {

                            logger.info("📉 BREAKDOWN [{}]: {} → 1H Close={} & LTP={} < ExpiryLow={}",
                                    primaryIndexType, f.getName(), hourClose, ltp, f.getLastExpiryLow());
                            FuturesBreakEvent event = createBreakEventNoSave(f, hourClose, "BREAKDOWN", timestamp, primaryIndexType);
                            event.setCurrentPrice(ltp);
                            detectedEvents.add(event);
                            breakdownCount.incrementAndGet();
                        }
                    }, executor)
            ).toList();

            CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).join();
        } finally {
            executor.shutdown();
        }

        logger.info("📊 Scan Summary: Universe={}, Candidates={}, Breakouts={}, Breakdowns={}",
                primaryFilterByName.size(), breachedCandidates.size(), breakoutCount.get(), breakdownCount.get());

        if (!detectedEvents.isEmpty()) {
            List<FuturesBreakEvent> newSignals = self.saveAllBreakEventsWithDedup(detectedEvents);
            if (!newSignals.isEmpty()) {
                sendBreakoutNotificationsWithConfig(newSignals);
            }
        }
        logger.info("========== FAST BREAKOUT SCAN COMPLETED ==========");
    }

    // ─────────────────────────────────────────────
    //  Save & Dedup (Preserves breakDate & checks expiry cycle)
    // ─────────────────────────────────────────────

    @Transactional
    public List<FuturesBreakEvent> saveAllBreakEventsWithDedup(List<FuturesBreakEvent> events) {
        Map<String, FuturesBreakEvent> uniqueMap = new LinkedHashMap<>();
        for (FuturesBreakEvent event : events) {
            uniqueMap.putIfAbsent(event.getName() + "_" + event.getBreakType(), event);
        }

        List<FuturesBreakEvent> newSignals = new ArrayList<>();
        for (FuturesBreakEvent newEvent : uniqueMap.values()) {
            Optional<FuturesBreakEvent> existingOpt = futuresBreakEventRepo
                    .findByNameAndBreakType(newEvent.getName(), newEvent.getBreakType());

            if (existingOpt.isPresent()) {
                FuturesBreakEvent record = existingOpt.get();
                boolean isSameCycle = isSameExpiryCycle(record.getLastExpiryDate(), newEvent.getLastExpiryDate(),
                        record.getBreakDate(), newEvent.getBreakDate());

                record.setIndexType(newEvent.getIndexType());
                record.setCurrentPrice(newEvent.getCurrentPrice());
                record.setPercentMove(newEvent.getPercentMove());
                record.setReferenceLevel(newEvent.getReferenceLevel());
                record.setStopLoss(newEvent.getStopLoss());

                if (isSameCycle) {
                    if (!"INACTIVE".equals(record.getStatus()) && checkStopLoss(record)) {
                        record.setStatus("INACTIVE");
                        record.setExitReason("SL_HIT");
                        record.setExitPrice(record.getCurrentPrice());
                        record.setExitDate(LocalDateTime.now(IST));
                    }
                    futuresBreakEventRepo.save(record);
                } else {
                    record.setStatus("ACTIVE");
                    record.setExitReason(null);
                    record.setExitPrice(null);
                    record.setExitDate(null);
                    record.setBreakPrice(newEvent.getBreakPrice());
                    record.setBreakDate(newEvent.getBreakDate());
                    record.setBreakTime(newEvent.getBreakTime());
                    record.setLastExpiryDate(newEvent.getLastExpiryDate());
                    record.setHighestPrice(newEvent.getCurrentPrice());
                    record.setLowestPrice(newEvent.getCurrentPrice());
                    record.setHoldingDays(0);

                    newSignals.add(futuresBreakEventRepo.save(record));
                }
            } else {
                newEvent.setStatus("ACTIVE");
                if (newEvent.getCurrentPrice() == null) {
                    newEvent.setCurrentPrice(newEvent.getBreakPrice());
                }
                newEvent.setHighestPrice(newEvent.getCurrentPrice());
                newEvent.setLowestPrice(newEvent.getCurrentPrice());
                newEvent.setHoldingDays(0);
                newSignals.add(futuresBreakEventRepo.save(newEvent));
            }
        }
        return newSignals;
    }

    // ─────────────────────────────────────────────
    //  Position Tracking (Pure DB Transaction — Telegram sent by caller)
    // ─────────────────────────────────────────────

    @Transactional
    public List<FuturesBreakEvent> trackExistingPositions(Map<String, StockSnapshot> snapshots,
                                                          LocalDate currentExpiryDate) {
        List<FuturesBreakEvent> activeEvents = futuresBreakEventRepo.findByStatus("ACTIVE");
        List<FuturesBreakEvent> updated = new ArrayList<>();
        List<FuturesBreakEvent> slHits = new ArrayList<>();
        LocalDate today = LocalDate.now(IST);

        for (FuturesBreakEvent event : activeEvents) {
            StockSnapshot snap = snapshots.get(event.getName());
            if (snap == null || snap.ltp() == null) continue;

            BigDecimal ltp = snap.ltp();
            event.setCurrentPrice(ltp);

            boolean isCurrentCycle = isSameExpiryCycle(event.getLastExpiryDate(), currentExpiryDate,
                    event.getBreakDate(), today);
            if (!isCurrentCycle) {
                updated.add(event);
                continue;
            }

            if (event.getBreakDate() != null) {
                event.setHoldingDays((int) ChronoUnit.DAYS.between(event.getBreakDate(), today));
            }
            if (event.getHighestPrice() == null || ltp.compareTo(event.getHighestPrice()) > 0) {
                event.setHighestPrice(ltp);
            }
            if (event.getLowestPrice() == null || ltp.compareTo(event.getLowestPrice()) < 0) {
                event.setLowestPrice(ltp);
            }

            BigDecimal pnl = ltp.subtract(event.getBreakPrice())
                    .divide(event.getBreakPrice(), 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));

            boolean slHit = false;
            if ("BREAKOUT".equals(event.getBreakType())) {
                slHit = event.getStopLoss() != null && ltp.compareTo(event.getStopLoss()) <= 0;
            } else if ("BREAKDOWN".equals(event.getBreakType())) {
                pnl = pnl.negate();
                slHit = event.getStopLoss() != null && ltp.compareTo(event.getStopLoss()) >= 0;
            }

            if (slHit) {
                event.setStatus("INACTIVE");
                event.setExitReason("SL_HIT");
                event.setExitPrice(ltp);
                event.setExitDate(LocalDateTime.now(IST));
                slHits.add(event);
            }

            event.setPercentMove(pnl);
            updated.add(event);
        }

        if (!updated.isEmpty()) {
            futuresBreakEventRepo.saveAll(updated);
        }
        return slHits;
    }

    public void sendEODReport() {
        List<FuturesBreakEvent> activeEvents = futuresBreakEventRepo.findByStatus("ACTIVE");
        LocalDate today = LocalDate.now(IST);
        LocalDate currentExpiryDate = resolveCurrentNiftyExpiryDate();

        List<FuturesBreakEvent> currentCycleEvents = activeEvents.stream()
                .filter(e -> isSameExpiryCycle(e.getLastExpiryDate(), currentExpiryDate, e.getBreakDate(), today))
                .toList();

        if (currentCycleEvents.isEmpty()) {
            logger.info("✅ EOD Report: No active positions for current expiry cycle.");
            return;
        }

        StringBuilder msg = new StringBuilder("📊 *EOD ACTIVE POSITIONS REPORT*\n\n```\n");
        msg.append(String.format("%-10s | %-3s | %-6s | %-4s | %s%n", "STOCK", "DIR", "PNL%", "DAYS", "PEAK"));
        msg.append("------------------------------------------\n");

        for (FuturesBreakEvent e : currentCycleEvents) {
            String dir = "BREAKOUT".equals(e.getBreakType()) ? "UP" : "DN";
            BigDecimal pnl = e.getPercentMove() != null ? e.getPercentMove() : BigDecimal.ZERO;
            Integer days = e.getHoldingDays() != null ? e.getHoldingDays() : 0;
            BigDecimal peak = "UP".equals(dir)
                    ? (e.getHighestPrice() != null ? e.getHighestPrice() : e.getCurrentPrice())
                    : (e.getLowestPrice() != null ? e.getLowestPrice() : e.getCurrentPrice());

            msg.append(String.format("%-10s | %-3s | %+5.2f%% | %-4d | %7.2f%n",
                    e.getName(), dir, pnl, days, peak));
        }
        msg.append("```");
        sendTelegramSafe(msg.toString());
    }

    // ─────────────────────────────────────────────
    //  Pre-Market Expiry OHLC Cache (Runs 0 calls on normal days)
    // ─────────────────────────────────────────────

    public void initializeDailyExpiryStructure() throws SmartAPIException {
        List<FuturesConfig> activeConfigs = configRepo.findByActive("Y");
        Map<String, FuturesConfig> configMap = activeConfigs.stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        List<Futures> allFutures = futuresRepo.findAll();
        if (allFutures.isEmpty()) return;

        LocalDate defaultExpiryDate = resolveCurrentNiftyExpiryDate();
        List<Futures> needsUpdate = allFutures.stream().filter(f -> {
            FuturesConfig cfg = configMap.get(determinePrimaryIndexType(f, configMap));
            LocalDate target = (cfg != null) ? resolveExecutionDate(cfg) : defaultExpiryDate;
            return f.getLastExpiryDate() == null || !f.getLastExpiryDate().equals(target) || f.getExpiryClose() == null;
        }).toList();

        if (needsUpdate.isEmpty()) {
            logger.info("✅ Expiry OHLC already up to date for all {} instruments. 0 calls needed.", allFutures.size());
            return;
        }

        SmartConnect sharedSession = angelOne.signIn();
        if (sharedSession == null) {
            logger.error("🛑 Failed to sign in for expiry initialization.");
            return;
        }

        // Prefer NSE -EQ series over -BL/-BE/-GE duplicates
        Map<String, Indexes> indexByName = indexesRepo
                .findByNameInAndExchange(needsUpdate.stream().map(Futures::getName).toList(), EXCHANGE)
                .stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(
                        Indexes::getName,
                        i -> i,
                        (existing, candidate) -> (candidate.getSymbol() != null && candidate.getSymbol().endsWith("-EQ"))
                                ? candidate : existing
                ));

        Indexes nifty50Idx = indexesRepo.findByToken("99926000");
        if (nifty50Idx != null) indexByName.put("NIFTY 50", nifty50Idx);

        int updated = 0;
        for (Futures f : needsUpdate) {
            Indexes idx = indexByName.get(f.getName());
            if (idx == null) continue;

            FuturesConfig cfg = configMap.get(determinePrimaryIndexType(f, configMap));
            LocalDate targetExpiry = (cfg != null) ? resolveExecutionDate(cfg) : defaultExpiryDate;

            ExpiryOHLC ohlc = fetchExpiryOHLC(sharedSession, idx, targetExpiry);
            if (ohlc == null || ohlc.close == null || ohlc.close.signum() == 0) continue;

            f.setExpiryHigh(ohlc.high);
            f.setExpiryLow(ohlc.low);
            f.setExpiryClose(ohlc.close);
            f.setLastExpiryDate(targetExpiry);
            f.setLastUpdated(LocalDateTime.now(IST));
            futuresRepo.save(f);
            updated++;
        }
        logger.info("✅ Expiry OHLC pre-cache updated {} instruments.", updated);
    }

    // ─────────────────────────────────────────────
    //  Candle API Helpers (2-Day 1H Window + Expiry Day Candle)
    // ─────────────────────────────────────────────

    private BigDecimal fetchLatestOneHourClose(SmartConnect smartConnect, Indexes idx) {
        int maxRetries = 4;
        long delay = RETRY_BASE_DELAY_MS;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                if (attempt > 1) {
                    sleepQuietly(delay);
                    delay *= 2;
                }
                waitForCandleRateLimit();

                LocalDateTime[] window = resolveNseOneHourWindow();
                JSONObject req = new JSONObject();
                req.put("exchange", idx.getExchange());
                req.put("symboltoken", idx.getToken());
                req.put("interval", "ONE_HOUR");
                req.put("fromdate", window[0].toString().replace("T", " "));
                req.put("todate", window[1].toString().replace("T", " "));

                JSONArray candles = smartConnect.candleData(req);
                if (candles != null && !candles.isEmpty()) {
                    return candles.getJSONArray(candles.length() - 1).getBigDecimal(4);
                }
            } catch (Exception e) {
                if (isRateLimitError(e)) sleepQuietly(RATE_LIMIT_SLEEP_MS);
                else logger.warn("1H candle error for {} ({}/{}): {}", idx.getName(), attempt, maxRetries, e.getMessage());
            }
        }
        return null;
    }

    public ExpiryOHLC fetchExpiryOHLC(SmartConnect smartConnect, Indexes idx, LocalDate expiryDate) {
        int maxRetries = 4;
        long delay = RETRY_BASE_DELAY_MS;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                if (attempt > 1) {
                    sleepQuietly(delay);
                    delay *= 2;
                }
                waitForCandleRateLimit();

                LocalDate tradingDate = NSEWorkingDays.isNSEWorkingDay(expiryDate)
                        ? expiryDate : NSEWorkingDays.getLastWorkingDay(expiryDate);
                LocalDate fromDate = tradingDate.minusDays(1);

                JSONObject req = new JSONObject();
                req.put("exchange", idx.getExchange());
                req.put("symboltoken", idx.getToken());
                req.put("interval", "ONE_DAY");
                req.put("fromdate", fromDate + " 09:15");
                req.put("todate", tradingDate + " 15:30");

                JSONArray candles = smartConnect.candleData(req);
                if (candles != null && !candles.isEmpty()) {
                    JSONArray c = candles.getJSONArray(candles.length() - 1);
                    return new ExpiryOHLC(c.getBigDecimal(1), c.getBigDecimal(2), c.getBigDecimal(3), c.getBigDecimal(4));
                }
            } catch (Exception e) {
                if (isRateLimitError(e)) sleepQuietly(RATE_LIMIT_SLEEP_MS);
            }
        }
        return null;
    }

    // ─────────────────────────────────────────────
    //  Helpers & Existing CRUD API
    // ─────────────────────────────────────────────

    private LocalDateTime[] resolveNseOneHourWindow() {
        LocalDate today = LocalDate.now(IST);
        LocalDate currentTradingDay = NSEWorkingDays.isNSEWorkingDay(today)
                ? today : NSEWorkingDays.getLastWorkingDay(today);
        LocalDate prevDay = currentTradingDay.minusDays(2);
        LocalDate previousTradingDay = NSEWorkingDays.isNSEWorkingDay(prevDay)
                ? prevDay : NSEWorkingDays.getLastWorkingDay(prevDay);

        return new LocalDateTime[]{
                LocalDateTime.of(previousTradingDay, LocalTime.of(9, 15)),
                LocalDateTime.of(currentTradingDay, LocalTime.of(15, 30))
        };
    }

    private LocalDate resolveCurrentNiftyExpiryDate() {
        LocalDate today = LocalDate.now(IST);
        LocalDate thisMonthExpiry = today.with(TemporalAdjusters.lastInMonth(DayOfWeek.TUESDAY));
        return !today.isAfter(thisMonthExpiry)
                ? today.minusMonths(1).with(TemporalAdjusters.lastInMonth(DayOfWeek.TUESDAY))
                : thisMonthExpiry;
    }

    private LocalDate resolveExecutionDate(FuturesConfig config) {
        if ("Y".equalsIgnoreCase(config.getUseNiftyExpiry())) return resolveCurrentNiftyExpiryDate();
        if (config.getExecutionDate() == null) {
            throw new IllegalStateException("execution_date must be set when use_nifty_expiry = N for " + config.getIndexType());
        }
        return config.getExecutionDate();
    }

    private boolean isSameExpiryCycle(LocalDate recExpiry, LocalDate targetExpiry,
                                      LocalDate recBreakDate, LocalDate refDate) {
        if (recExpiry != null && targetExpiry != null) return recExpiry.equals(targetExpiry);
        return recBreakDate != null && refDate != null
                && recBreakDate.getMonth() == refDate.getMonth()
                && recBreakDate.getYear() == refDate.getYear();
    }

    private FuturesFilter buildFilter(String name, String indexType, BigDecimal todayPrice,
                                      ExpiryOHLC ohlc, BigDecimal percentMove, BigDecimal rangePercent,
                                      LocalDate expiryDate, FuturesConfig config) {
        FuturesFilter ff = new FuturesFilter();
        ff.setName(name);
        ff.setIndexType(indexType);
        ff.setLastExpiryPrice(ohlc.close);
        ff.setLastExpiryHigh(ohlc.high);
        ff.setLastExpiryLow(ohlc.low);
        ff.setLastTradedPrice(todayPrice);
        ff.setPercentMove(percentMove);
        ff.setRangePercent(rangePercent);
        ff.setDirection(percentMove.signum() > 0 ? "UP" : percentMove.signum() < 0 ? "DOWN" : "NEUTRAL");

        if (percentMove.compareTo(config.getProfitPercent()) >= 0) ff.setStatus("PROFIT");
        else if (percentMove.compareTo(config.getLossPercent().negate()) <= 0) ff.setStatus("LOSS");
        else ff.setStatus("NEUTRAL");

        ff.setLastExpiryDate(expiryDate);
        ff.setLastTradedDate(LocalDateTime.now(IST));
        return ff;
    }

    private List<String> resolveIndexTypes(Futures f) {
        List<String> list = new ArrayList<>();
        if (Boolean.TRUE.equals(f.getIsNifty50()))     list.add("NIFTY_50");
        if (Boolean.TRUE.equals(f.getIsNiftyNext50())) list.add("NIFTY_NEXT_50");
        if (Boolean.TRUE.equals(f.getIsNifty100()))    list.add("NIFTY_100");
        if (Boolean.TRUE.equals(f.getIsNifty200()))    list.add("NIFTY_200");
        if (Boolean.TRUE.equals(f.getIsNifty500()))    list.add("NIFTY_500");
        return list;
    }

    private List<String> resolveActiveIndexTypes(Futures f, Set<String> activeIndexTypes) {
        return resolveIndexTypes(f).stream().filter(activeIndexTypes::contains).toList();
    }

    @Transactional
    public void updateFilters(FuturesConfig config, List<FuturesFilter> result) {
        filterRepo.deleteByIndexType(config.getIndexType());
        filterRepo.saveAll(result);
    }

    private boolean checkStopLoss(FuturesBreakEvent event) {
        if (event.getCurrentPrice() == null || event.getStopLoss() == null) return false;
        if ("BREAKOUT".equals(event.getBreakType())) return event.getCurrentPrice().compareTo(event.getStopLoss()) <= 0;
        if ("BREAKDOWN".equals(event.getBreakType())) return event.getCurrentPrice().compareTo(event.getStopLoss()) >= 0;
        return false;
    }

    private int indexPriorityRank(String indexType) {
        int idx = INDEX_PRIORITY.indexOf(indexType);
        return idx >= 0 ? idx : INDEX_PRIORITY.size();
    }

    private String determinePrimaryIndexType(Futures futures, Map<String, FuturesConfig> activeConfigMap) {
        if (futures == null || activeConfigMap.isEmpty()) return "NIFTY_500";
        return resolveActiveIndexTypes(futures, activeConfigMap.keySet()).stream()
                .min(Comparator.comparingInt(this::indexPriorityRank))
                .orElse("NIFTY_500");
    }

    private FuturesBreakEvent createBreakEventNoSave(FuturesFilter f, BigDecimal hourClose,
                                                     String breakType, LocalDateTime hourEnd, String primaryIndexType) {
        FuturesBreakEvent event = new FuturesBreakEvent();
        event.setName(f.getName());
        event.setIndexType(primaryIndexType);
        event.setBreakType(breakType);
        event.setReferenceLevel("BREAKOUT".equals(breakType) ? f.getLastExpiryHigh() : f.getLastExpiryLow());
        event.setStopLoss("BREAKOUT".equals(breakType) ? f.getLastExpiryLow() : f.getLastExpiryHigh());
        event.setBreakPrice(hourClose);
        event.setCurrentPrice(hourClose);
        event.setBreakDate(hourEnd.toLocalDate());
        event.setBreakTime(hourEnd);
        event.setRangePercent(f.getRangePercent());
        event.setPercentMove(f.getPercentMove());
        event.setStatus("ACTIVE");
        event.setLastExpiryDate(f.getLastExpiryDate());
        return event;
    }

    private void sendBreakoutNotificationsWithConfig(List<FuturesBreakEvent> events) {
        if (events.isEmpty()) return;
        Map<String, FuturesConfig> configMap = configRepo.findByActive("Y").stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        Map<String, List<FuturesBreakEvent>> eventsByIndex = events.stream()
                .collect(Collectors.groupingBy(FuturesBreakEvent::getIndexType));

        eventsByIndex.keySet().stream()
                .sorted(Comparator.comparingInt(this::indexPriorityRank))
                .forEach(indexType -> {
                    FuturesConfig cfg = configMap.get(indexType);
                    if (cfg == null || !"Y".equalsIgnoreCase(cfg.getNotificationRequired())) return;

                    List<FuturesBreakEvent> list = eventsByIndex.get(indexType);
                    List<FuturesBreakEvent> breakouts = list.stream().filter(e -> "BREAKOUT".equals(e.getBreakType())).toList();
                    List<FuturesBreakEvent> breakdowns = list.stream().filter(e -> "BREAKDOWN".equals(e.getBreakType())).toList();

                    if (!breakouts.isEmpty()) sendTelegramBatch("🚀 *BREAKOUT ALERTS - " + indexType + "*", breakouts);
                    if (!breakdowns.isEmpty()) sendTelegramBatch("📉 *BREAKDOWN ALERTS - " + indexType + "*", breakdowns);
                });
    }

    private void sendTelegramBatch(String headerText, List<FuturesBreakEvent> events) {
        String header = headerText + "\n\n```\n" +
                String.format("%-8s | %-12s | %8s | %8s%n", "SIGNAL", "STOCK", "ENTRY", "SL") +
                "---------------------------------------------------\n";
        String footer = "```\n";
        StringBuilder batch = new StringBuilder(header);
        final int TELEGRAM_LIMIT = 3800;

        for (FuturesBreakEvent e : events) {
            String signal = "BREAKOUT".equals(e.getBreakType()) ? "BUY" : "SELL";
            String row = String.format("%-8s | %-12s | %8.2f | %8.2f%n",
                    signal, e.getName(), e.getBreakPrice(), e.getStopLoss());

            if (batch.length() + row.length() + footer.length() > TELEGRAM_LIMIT) {
                batch.append(footer);
                sendTelegramSafe(batch.toString());
                batch = new StringBuilder(header);
            }
            batch.append(row);
        }
        if (batch.length() > header.length()) {
            batch.append(footer);
            sendTelegramSafe(batch.toString());
        }
    }

    private void sendTelegramSafe(String message) {
        try {
            telegramService.sendBroadcast(message);
            sleepQuietly(TELEGRAM_SEND_DELAY_MS);
        } catch (Exception ex) {
            logger.error("Telegram send failed: {}", ex.getMessage());
        }
    }

    private void waitForCandleRateLimit() {
        long waitMs;
        synchronized (candleRateLimitLock) {
            long now = System.currentTimeMillis();
            if (now < nextCandleFetchAllowedAt) {
                waitMs = nextCandleFetchAllowedAt - now;
                nextCandleFetchAllowedAt += OHLC_FETCH_DELAY_MS;
            } else {
                waitMs = 0L;
                nextCandleFetchAllowedAt = now + OHLC_FETCH_DELAY_MS;
            }
        }
        if (waitMs > 0) sleepQuietly(waitMs);
    }

    private boolean isRateLimitError(Exception e) {
        String msg = e.getMessage();
        return msg != null && (msg.contains("503") || msg.contains("403")
                || msg.contains("429") || msg.contains("Too Many Requests") || msg.contains("timedout"));
    }

    private void sleepQuietly(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    @Transactional
    public FuturesConfig partialUpdate(String indexType, FuturesConfigDto dto) {
        FuturesConfig config = configRepo.findByIndexType(indexType)
                .orElseThrow(() -> new IllegalStateException("Config not found for " + indexType));
        if (dto.getExpiryDate() != null)      config.setExecutionDate(dto.getExpiryDate());
        if (dto.getMovementPercent() != null) config.setMovementPercent(dto.getMovementPercent());
        if (dto.getProfitPercent() != null)   config.setProfitPercent(dto.getProfitPercent());
        if (dto.getLossPercent() != null)     config.setLossPercent(dto.getLossPercent());
        if (dto.getUseNiftyExpiry() != null)  config.setUseNiftyExpiry(dto.getUseNiftyExpiry());
        if (dto.getActive() != null)          config.setActive(dto.getActive());
        return configRepo.save(config);
    }

    public FuturesConfig fetch(String indexType) {
        return configRepo.findByIndexType(indexType)
                .orElseThrow(() -> new IllegalStateException("Config not found for " + indexType));
    }

    public List<FuturesConfig> fetchAllActive()                         { return configRepo.findByActive("Y"); }
    public List<FuturesConfig> fetchAll()                               { return configRepo.findAll(); }
    public List<FuturesBreakEvent> getAllBreakEvents()                  { return futuresBreakEventRepo.findAll(); }
    public List<FuturesBreakEvent> getBreakEventsByDate(LocalDate date) { return futuresBreakEventRepo.findByBreakDate(date); }
}
