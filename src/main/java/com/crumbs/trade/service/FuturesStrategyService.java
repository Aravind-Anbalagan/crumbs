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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import com.angelbroking.smartapi.smartstream.models.ExchangeType;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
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
import com.crumbs.trade.repo.Nifty500Repo;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.utility.NSEWorkingDays;

@Service
public class FuturesStrategyService {

    @Autowired @Lazy private FuturesStrategyService self;
    private static final Logger logger = LogManager.getLogger(FuturesStrategyService.class);
    private static final String EXCHANGE = "NSE";
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // Ordered from most specific to broadest for deterministic primary index attribution
    private static final List<String> INDEX_PRIORITY = List.of(
            "NIFTY_50", "NIFTY_NEXT_50", "NIFTY_100", "NIFTY_200", "NIFTY_500"
    );

    // Tunable delay constants (ms)
    private static final int OHLC_FETCH_DELAY_MS    = 350;  // ~2.85 req/sec (under Angel One 3 req/sec cap)
    private static final int BATCH_FETCH_DELAY_MS   = 200;  // between LTP batches
    private static final int RETRY_BASE_DELAY_MS    = 3000; // base retry delay
    private static final int RATE_LIMIT_SLEEP_MS    = 6000; // extra sleep on 503 / rate limit
    private static final int TELEGRAM_SEND_DELAY_MS = 300;  // spacing between Telegram broadcasts

    private final Object candleRateLimitLock = new Object();
    private long nextCandleFetchAllowedAt = 0L;

    @Autowired private AngelWebSocketService angelWebSocketService;
    @Autowired private FuturesRepo futuresRepo;
    @Autowired private Nifty500Repo nifty500Repo;
    @Autowired private FuturesConfigRepo configRepo;
    @Autowired private FuturesFilterRepo filterRepo;
    @Autowired private IndexesRepo indexesRepo;
    @Autowired private PredictionService predictionService;
    @Autowired private AngelOne angelOne;
    @Autowired private TelegramService telegramService;
    @Autowired private FuturesBreakEventRepo futuresBreakEventRepo;
    @Autowired private SmcLiteService smcLiteService;

    // ─────────────────────────────────────────────
    //  Candlestick & SMC Domain Objects
    // ─────────────────────────────────────────────

    public static class HourlyCandle {
        String timestamp;
        BigDecimal open, high, low, close;
        long volume;

        public HourlyCandle(String timestamp, BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close, long volume) {
            this.timestamp = timestamp;
            this.open = open;
            this.high = high;
            this.low = low;
            this.close = close;
            this.volume = volume;
        }

        public BigDecimal getRange() {
            return high.subtract(low).abs();
        }

        public BigDecimal getBody() {
            return close.subtract(open).abs();
        }

        public BigDecimal getBodyStrengthPercent() {
            BigDecimal range = getRange();
            if (range.compareTo(BigDecimal.ZERO) == 0) return BigDecimal.ZERO;
            return getBody().divide(range, 4, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100));
        }
    }

    public static class CandleMetrics {
        BigDecimal atr;
        BigDecimal recentSwingHigh;
        BigDecimal recentSwingLow;
        BigDecimal bodyStrengthPct;
        boolean isVolumeSurge;
        boolean isBullish;

        public CandleMetrics(BigDecimal atr, BigDecimal recentSwingHigh, BigDecimal recentSwingLow,
                             BigDecimal bodyStrengthPct, boolean isVolumeSurge, boolean isBullish) {
            this.atr = atr;
            this.recentSwingHigh = recentSwingHigh;
            this.recentSwingLow = recentSwingLow;
            this.bodyStrengthPct = bodyStrengthPct;
            this.isVolumeSurge = isVolumeSurge;
            this.isBullish = isBullish;
        }
    }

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
    //  Entry points
    // ─────────────────────────────────────────────

    // Scheduled entry point (enforces 15:30 IST cutoff)
    public void executeAll() throws SmartAPIException {
        executeAll(false);
    }

    // Overloaded entry point (manual controller passes bypassMarketHours = true)
    public void executeAll(boolean bypassMarketHours) throws SmartAPIException {
        List<FuturesConfig> activeConfigs = configRepo.findByActive("Y");
        if (activeConfigs.isEmpty()) {
            logger.warn("No active FuturesConfig entries found. Skipping execution.");
            return;
        }

        Map<String, FuturesConfig> configMap = activeConfigs.stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        logger.info("Running master execution across {} active indexes: {}",
                configMap.size(), configMap.keySet());
        executeMaster(configMap, bypassMarketHours);
    }

    // ─────────────────────────────────────────────
    //  Master execution — ALL active indexes, SINGLE sign-in
    // ─────────────────────────────────────────────

    private void executeMaster(Map<String, FuturesConfig> configMap, boolean bypassMarketHours) throws SmartAPIException {
        Set<String> activeIndexTypes = configMap.keySet();

        // Fetch only instruments that belong to at least one active index
        List<Futures> futuresList = futuresRepo.findAll().stream()
                .filter(f -> !resolveActiveIndexTypes(f, activeIndexTypes).isEmpty())
                .toList();

        if (futuresList.isEmpty()) {
            logger.warn("No Futures stocks matched active indexes: {}", activeIndexTypes);
            return;
        }

        SmartConnect sharedSession = angelOne.signIn();
        if (sharedSession == null) {
            logger.error("Failed to sign in. Aborting execution.");
            return;
        }

        Map<String, Indexes> indexByName = buildIndexLookupMap(futuresList);
        List<String> tokens = indexByName.values().stream()
                .map(Indexes::getToken)
                .filter(Objects::nonNull)
                .distinct()
                .toList();

        // Reuse sharedSession instead of signing in a second time
        Map<String, BigDecimal> todayPriceMap = fetchTodayPriceUsingPredictionService(sharedSession, tokens);
        Map<String, List<FuturesFilter>> bucket = new HashMap<>();

        for (Futures f : futuresList) {
            Indexes idx = indexByName.get(f.getName());
            if (idx == null) {
                logger.debug("Skipping {} - no index token mapping found", f.getName());
                continue;
            }

            BigDecimal todayPrice = todayPriceMap.get(idx.getToken());
            if (todayPrice == null) continue;

            if (f.getExpiryClose() == null || f.getExpiryHigh() == null || f.getExpiryLow() == null
                    || f.getExpiryClose().signum() == 0) {
                logger.debug("Skipping {} - Morning setup hasn't cached OHLC data yet", f.getName());
                continue;
            }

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

        // Update filters for every active index (clear empty buckets too)
        for (Map.Entry<String, FuturesConfig> entry : configMap.entrySet()) {
            List<FuturesFilter> rows = bucket.getOrDefault(entry.getKey(), Collections.emptyList());
            self.updateFilters(entry.getValue(), rows);
        }

        logger.info("Running breakout scan after filter update across {} active indexes", configMap.size());
        runBreakoutScan(sharedSession, todayPriceMap, indexByName, bypassMarketHours);
    }

    private Map<String, Indexes> buildIndexLookupMap(List<Futures> futuresList) {
        List<Indexes> indexesList = new ArrayList<>(indexesRepo.findByNameInAndExchange(
                futuresList.stream().map(Futures::getName).toList(), EXCHANGE));

        Indexes nifty50Idx = indexesRepo.findByToken("99926000");
        if (nifty50Idx != null) {
            indexesList.add(nifty50Idx);
        }

        Map<String, Indexes> indexByName = indexesList.stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(
                        Indexes::getName,
                        i -> i,
                        (existing, duplicate) -> {
                            logger.warn("Duplicate index entry for {}. Keeping token {}, skipping {}",
                                    existing.getName(), existing.getToken(), duplicate.getToken());
                            return existing;
                        }
                ));

        if (nifty50Idx != null) {
            indexByName.put("NIFTY 50", nifty50Idx);
        }
        return indexByName;
    }

    // ─────────────────────────────────────────────
    //  Filter helpers
    // ─────────────────────────────────────────────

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
        ff.setDirection(percentMove.signum() > 0 ? "UP"
                : percentMove.signum() < 0 ? "DOWN"
                : "NEUTRAL");

        if (percentMove.compareTo(config.getProfitPercent()) >= 0)
            ff.setStatus("PROFIT");
        else if (percentMove.compareTo(config.getLossPercent().negate()) <= 0)
            ff.setStatus("LOSS");
        else
            ff.setStatus("NEUTRAL");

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
        return resolveIndexTypes(f).stream()
                .filter(activeIndexTypes::contains)
                .toList();
    }

    @Transactional
    public void updateFilters(FuturesConfig config, List<FuturesFilter> result) {
        String indexType = config.getIndexType();
        filterRepo.deleteByIndexType(indexType);
        List<FuturesFilter> saved = filterRepo.saveAll(result);
        logger.info("Saved {} filters for {} (with HIGH/LOW/RANGE data)", saved.size(), indexType);
    }

    // ─────────────────────────────────────────────
    //  Breakout scan — Rate-limited, Multi-Index, Deterministic
    // ─────────────────────────────────────────────

    public void runBreakoutScan(SmartConnect smartConnect,
                                Map<String, BigDecimal> ltpMap,
                                Map<String, Indexes> indexByName) {
        runBreakoutScan(smartConnect, ltpMap, indexByName, false);
    }

    public void runBreakoutScan(SmartConnect smartConnect,
                                Map<String, BigDecimal> ltpMap,
                                Map<String, Indexes> indexByName,
                                boolean bypassMarketHours) {

        logger.info("========== BREAKOUT SCAN STARTED (MULTI-INDEX, bypassMarketHours={}) ==========", bypassMarketHours);

        // Track existing positions first (now covers all active index positions)
        self.trackExistingPositions(ltpMap, indexByName);

        Map<String, FuturesConfig> configMap = configRepo.findByActive("Y").stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        if (configMap.isEmpty() || smartConnect == null) {
            logger.warn("No active configs or SmartConnect is null — aborting scan.");
            return;
        }

        // Only consider filter rows belonging to currently active indexes
        List<FuturesFilter> activeFilters = filterRepo.findAll().stream()
                .filter(f -> configMap.containsKey(f.getIndexType()))
                .toList();

        logger.info("Found {} active filter rows across {} active indexes", activeFilters.size(), configMap.size());
        if (activeFilters.isEmpty()) {
            logger.warn("No active filters to scan — aborting.");
            return;
        }

        Map<String, Futures> futuresMap = futuresRepo.findAll().stream()
                .collect(Collectors.toMap(Futures::getName, f -> f, (a, b) -> a));

        // Deduplicate to ONE representative filter row per unique stock, pinned to its highest-priority active index
        Map<String, FuturesFilter> primaryFilterByName = new LinkedHashMap<>();
        for (FuturesFilter f : activeFilters) {
            primaryFilterByName.merge(f.getName(), f, (existing, candidate) ->
                    indexPriorityRank(candidate.getIndexType()) < indexPriorityRank(existing.getIndexType())
                            ? candidate : existing);
        }

        logger.info("Deduplicated to {} unique instruments across active indexes", primaryFilterByName.size());

        List<FuturesBreakEvent> detectedEvents = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger scannedCount = new AtomicInteger(0);
        AtomicInteger breakoutCount = new AtomicInteger(0);
        AtomicInteger breakdownCount = new AtomicInteger(0);

        Map<String, List<HourlyCandle>> candleCacheByName = new ConcurrentHashMap<>();

        // 3 threads + synchronized 350ms pacing stays cleanly below Angel One's 3 req/sec limit
        ExecutorService executor = Executors.newFixedThreadPool(3);
        LocalTime MARKET_CUTOFF = LocalTime.of(15, 30);

        try {
            // ──────────────────────────────────────────────────────────
            // PASS 1: One rate-limited candle fetch + SMC evaluation per unique stock
            // ──────────────────────────────────────────────────────────
            List<CompletableFuture<Void>> smcFutures = primaryFilterByName.keySet().stream().map(name ->
                    CompletableFuture.runAsync(() -> {

                        if (!bypassMarketHours && LocalTime.now(IST).isAfter(MARKET_CUTOFF)) {
                            return;
                        }

                        scannedCount.incrementAndGet();

                        Indexes idx = indexByName.get(name);
                        BigDecimal ltp = (idx != null) ? ltpMap.get(idx.getToken()) : null;
                        if (idx == null || ltp == null) {
                            logger.debug("Skipping {} - no index mapping or LTP", name);
                            return;
                        }

                        Futures futuresEntity = futuresMap.get(name);
                        String primaryIndexType = determinePrimaryIndexType(futuresEntity, configMap);

                        List<HourlyCandle> hourlyCandles = new ArrayList<>();
                        try {
                            JSONArray rawCandles = fetchOneHourCandle(smartConnect, idx);
                            if (rawCandles != null && !rawCandles.isEmpty()) {
                                hourlyCandles = parseToHourlyCandles(rawCandles);

                                if (!hourlyCandles.isEmpty()) {
                                    CandleMetrics metrics = analyzeCandleStructure(hourlyCandles);
                                    if (metrics != null && metrics.bodyStrengthPct.compareTo(new BigDecimal("35.00")) < 0) {
                                        logger.warn("⚠️ [{}] Latest candle has weak body ({}%) - potential false breakout",
                                                name, metrics.bodyStrengthPct);
                                    }

                                    FuturesConfig primaryCfg = configMap.get(primaryIndexType);
                                    boolean smcNotifyEnabled = primaryCfg != null
                                            && "Y".equalsIgnoreCase(primaryCfg.getSmcNotificationRequired());

                                    if (smcNotifyEnabled) {
                                        smcLiteService.evaluateAndNotify(name, primaryIndexType, hourlyCandles, ltp, false)
                                                .ifPresent(smcSignal ->
                                                        logger.info("🧠 [SMC BOS CONFIRMED] {} ({}) Triggered at ₹{}",
                                                                name, primaryIndexType, smcSignal.getCurrentPrice()));
                                    }
                                }
                            }
                        } catch (Exception e) {
                            logger.error("🛑 SMC evaluation failed for {}: {}", name, e.getMessage());
                        }

                        candleCacheByName.put(name, hourlyCandles);

                    }, executor)
            ).toList();

            CompletableFuture.allOf(smcFutures.toArray(new CompletableFuture[0])).join();

            // ──────────────────────────────────────────────────────────
            // PASS 2: Expiry breakout check ONCE per unique stock using its primary active index
            // ──────────────────────────────────────────────────────────
            for (FuturesFilter f : primaryFilterByName.values()) {
                if (!bypassMarketHours && LocalTime.now(IST).isAfter(MARKET_CUTOFF)) {
                    break;
                }

                Indexes idx = indexByName.get(f.getName());
                BigDecimal ltp = (idx != null) ? ltpMap.get(idx.getToken()) : null;
                if (idx == null || ltp == null) continue;

                List<HourlyCandle> hourlyCandles = candleCacheByName.getOrDefault(f.getName(), Collections.emptyList());
                if (f.getLastExpiryHigh() == null || f.getLastExpiryLow() == null || hourlyCandles.isEmpty()) {
                    continue;
                }

                HourlyCandle lastCandle = hourlyCandles.get(hourlyCandles.size() - 1);
                BigDecimal hourClose = lastCandle.close;

                Futures futuresEntity = futuresMap.get(f.getName());
                String primaryIndexType = determinePrimaryIndexType(futuresEntity, configMap);
                LocalDateTime timestamp = LocalDateTime.now(IST).withNano(0);
                boolean criteriaMet = false;

                if ("UP".equals(f.getDirection())
                        && hourClose.compareTo(f.getLastExpiryHigh()) > 0
                        && ltp.compareTo(f.getLastExpiryHigh()) > 0) {

                    logger.info("🚀 BREAKOUT [{}]: {} → 1H Close={} & LTP={} > ExpiryHigh={}",
                            primaryIndexType, f.getName(), hourClose, ltp, f.getLastExpiryHigh());
                    FuturesBreakEvent event = createBreakEventNoSave(f, hourClose, "BREAKOUT", timestamp, primaryIndexType);
                    event.setCurrentPrice(ltp);
                    detectedEvents.add(event);
                    breakoutCount.incrementAndGet();
                    criteriaMet = true;
                }

                if ("DOWN".equals(f.getDirection())
                        && hourClose.compareTo(f.getLastExpiryLow()) < 0
                        && ltp.compareTo(f.getLastExpiryLow()) < 0) {

                    logger.info("📉 BREAKDOWN [{}]: {} → 1H Close={} & LTP={} < ExpiryLow={}",
                            primaryIndexType, f.getName(), hourClose, ltp, f.getLastExpiryLow());
                    FuturesBreakEvent event = createBreakEventNoSave(f, hourClose, "BREAKDOWN", timestamp, primaryIndexType);
                    event.setCurrentPrice(ltp);
                    detectedEvents.add(event);
                    breakdownCount.incrementAndGet();
                    criteriaMet = true;
                }

                if (!criteriaMet) {
                    logger.debug("ℹ️ [EXPIRY SCAN DONE] {} ({}) | 1H Close={} | LTP={} | No level breached (High={}, Low={})",
                            f.getName(), primaryIndexType, hourClose, ltp, f.getLastExpiryHigh(), f.getLastExpiryLow());
                }
            }

        } finally {
            executor.shutdown();
        }

        logger.info("📊 Scan Summary: Scanned={}, Breakouts={}, Breakdowns={}",
                scannedCount.get(), breakoutCount.get(), breakdownCount.get());

        if (!detectedEvents.isEmpty()) {
            logger.info("Processing {} detected events for save/dedup", detectedEvents.size());
            List<FuturesBreakEvent> newSignals = self.saveAllBreakEventsWithDedup(detectedEvents);
            if (!newSignals.isEmpty()) {
                logger.info("✅ Sending notifications for {} NEW signals", newSignals.size());
                sendBreakoutNotificationsWithConfig(newSignals);
            } else {
                logger.info("ℹ️ Expiry breakout scanning completed. No new signals to notify.");
            }
        } else {
            logger.info("✅ Expiry breakout scanning completed across {} instruments. No criteria met.", scannedCount.get());
        }

        logger.info("========== BREAKOUT SCAN COMPLETED ==========");
    }

    // ─────────────────────────────────────────────
    //  Save & dedup
    // ─────────────────────────────────────────────

    @Transactional
    public List<FuturesBreakEvent> saveAllBreakEventsWithDedup(List<FuturesBreakEvent> events) {
        logger.info("======== SAVE & DEDUP STARTED ({} events) ========", events.size());

        Map<String, FuturesBreakEvent> uniqueMap = new LinkedHashMap<>();
        for (FuturesBreakEvent event : events) {
            String key = event.getName() + "_" + event.getBreakType();
            uniqueMap.putIfAbsent(key, event);
        }
        logger.info("After in-memory dedup: {} unique events", uniqueMap.size());

        List<FuturesBreakEvent> newSignals = new ArrayList<>();
        int updatedCount = 0;

        for (FuturesBreakEvent newEvent : uniqueMap.values()) {
            Optional<FuturesBreakEvent> existingOpt = futuresBreakEventRepo
                    .findByNameAndBreakType(newEvent.getName(), newEvent.getBreakType());

            if (existingOpt.isPresent()) {
                FuturesBreakEvent record = existingOpt.get();

                boolean isSameMonth = record.getBreakDate() != null
                        && record.getBreakDate().getMonth() == newEvent.getBreakDate().getMonth()
                        && record.getBreakDate().getYear() == newEvent.getBreakDate().getYear();

                record.setIndexType(newEvent.getIndexType());
                record.setCurrentPrice(newEvent.getCurrentPrice());
                record.setPercentMove(newEvent.getPercentMove());
                record.setBreakDate(newEvent.getBreakDate());
                record.setBreakTime(newEvent.getBreakTime());
                record.setReferenceLevel(newEvent.getReferenceLevel());
                record.setStopLoss(newEvent.getStopLoss());

                if (isSameMonth) {
                    if ("INACTIVE".equals(record.getStatus())) {
                        logger.debug("🛑 {} already hit SL this month. Keeping INACTIVE.", record.getName());
                    } else if (checkStopLoss(record)) {
                        record.setStatus("INACTIVE");
                        record.setExitReason("SL_HIT");
                        record.setExitPrice(record.getCurrentPrice());
                        record.setExitDate(LocalDateTime.now(IST));
                        logger.warn("❌ SL Hit: {} {} | Entry={} | Exit={} | %Move={}%",
                                record.getName(), record.getBreakType(),
                                record.getBreakPrice(), record.getExitPrice(), record.getPercentMove());
                    } else {
                        record.setStatus("ACTIVE");
                        logger.info("🔄 Same-Month Update: {} [{}] {} | Price={} | PnL={}% — Silent (No Alert)",
                                record.getName(), record.getIndexType(), record.getBreakType(),
                                record.getCurrentPrice(), record.getPercentMove());
                    }

                    futuresBreakEventRepo.save(record);
                    updatedCount++;

                } else {
                    record.setStatus("ACTIVE");
                    record.setExitReason(null);
                    record.setExitPrice(null);
                    record.setExitDate(null);
                    record.setBreakPrice(newEvent.getBreakPrice());
                    record.setHighestPrice(null);
                    record.setLowestPrice(null);
                    record.setHoldingDays(0);

                    FuturesBreakEvent saved = futuresBreakEventRepo.save(record);
                    newSignals.add(saved);
                    logger.info("🔔 Previous-Month Rollover Alert (ID={}): {} [{}] {} at {} — Will Notify!",
                            saved.getId(), saved.getName(), saved.getIndexType(),
                            saved.getBreakType(), saved.getBreakPrice());
                }

            } else {
                newEvent.setStatus("ACTIVE");
                if (newEvent.getCurrentPrice() == null) {
                    newEvent.setCurrentPrice(newEvent.getBreakPrice());
                }
                FuturesBreakEvent saved = futuresBreakEventRepo.save(newEvent);
                newSignals.add(saved);
                logger.info("🆕 NEW signal (ID={}): {} [{}] {} at {} — Will Notify!",
                        saved.getId(), saved.getName(), saved.getIndexType(),
                        saved.getBreakType(), saved.getBreakPrice());
            }
        }

        logger.info("======== SAVE & DEDUP DONE: Alerts To Send={}, Silently Updated={} ========",
                newSignals.size(), updatedCount);

        return newSignals;
    }

    // ─────────────────────────────────────────────
    //  Break event & Index priority helpers
    // ─────────────────────────────────────────────

    private boolean checkStopLoss(FuturesBreakEvent event) {
        if (event.getCurrentPrice() == null || event.getStopLoss() == null) return false;
        if ("BREAKOUT".equals(event.getBreakType()))
            return event.getCurrentPrice().compareTo(event.getStopLoss()) <= 0;
        if ("BREAKDOWN".equals(event.getBreakType()))
            return event.getCurrentPrice().compareTo(event.getStopLoss()) >= 0;
        return false;
    }

    private int indexPriorityRank(String indexType) {
        int idx = INDEX_PRIORITY.indexOf(indexType);
        return idx >= 0 ? idx : INDEX_PRIORITY.size();
    }

    private String determinePrimaryIndexType(Futures futures) {
        if (futures == null) return "NIFTY_500";
        if (Boolean.TRUE.equals(futures.getIsNifty50()))     return "NIFTY_50";
        if (Boolean.TRUE.equals(futures.getIsNiftyNext50())) return "NIFTY_NEXT_50";
        if (Boolean.TRUE.equals(futures.getIsNifty100()))    return "NIFTY_100";
        if (Boolean.TRUE.equals(futures.getIsNifty200()))    return "NIFTY_200";
        if (Boolean.TRUE.equals(futures.getIsNifty500()))    return "NIFTY_500";
        return "NIFTY_500";
    }

    // Picks highest-priority index that is ALSO active in futures_config
    private String determinePrimaryIndexType(Futures futures, Map<String, FuturesConfig> activeConfigMap) {
        if (futures == null) {
            return activeConfigMap.keySet().stream()
                    .min(Comparator.comparingInt(this::indexPriorityRank))
                    .orElse("NIFTY_500");
        }
        return resolveActiveIndexTypes(futures, activeConfigMap.keySet()).stream()
                .min(Comparator.comparingInt(this::indexPriorityRank))
                .orElseGet(() -> determinePrimaryIndexType(futures));
    }

    private FuturesBreakEvent createBreakEventNoSave(FuturesFilter f, BigDecimal hourClose,
                                                     String breakType, LocalDateTime hourEnd, String primaryIndexType) {

        FuturesBreakEvent event = new FuturesBreakEvent();
        event.setName(f.getName());
        event.setIndexType(primaryIndexType);
        event.setBreakType(breakType);

        if ("BREAKOUT".equals(breakType)) {
            event.setReferenceLevel(f.getLastExpiryHigh());
            event.setStopLoss(f.getLastExpiryLow());
        } else {
            event.setReferenceLevel(f.getLastExpiryLow());
            event.setStopLoss(f.getLastExpiryHigh());
        }

        event.setBreakPrice(hourClose);
        event.setCurrentPrice(hourClose);
        event.setBreakDate(hourEnd.toLocalDate());
        event.setBreakTime(hourEnd);
        event.setRangePercent(f.getRangePercent());
        event.setPercentMove(f.getPercentMove());
        event.setStatus("ACTIVE");
        event.setLastExpiryDate(f.getLastExpiryDate());
        logger.info("✅ {} for {} (indexType={}) | Entry={} | SL={} | %Move={}%",
                breakType, f.getName(), primaryIndexType,
                hourClose, event.getStopLoss(), event.getPercentMove());
        return event;
    }

    // ─────────────────────────────────────────────
    //  API calls — shared session, rate-limited & 503 handling
    // ─────────────────────────────────────────────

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
        if (waitMs > 0) {
            sleepQuietly(waitMs);
        }
    }

    private JSONArray fetchOneHourCandle(SmartConnect smartConnect, Indexes idx) {
        int maxRetries = 5;
        long delay = RETRY_BASE_DELAY_MS;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                if (attempt > 1) {
                    logger.info("Retrying 1H candle for {} after {}ms (attempt {}/{})...",
                            idx.getName(), delay, attempt, maxRetries);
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

                logger.debug("Fetching 1H candle for {} from {} to {}", idx.getName(), window[0], window[1]);
                JSONArray candles = smartConnect.candleData(req);

                if (candles != null && !candles.isEmpty()) {
                    logger.debug("✅ 1H candle fetched for {} on attempt {}", idx.getName(), attempt);
                    return candles;
                }

                String reason = (candles == null) ? "NULL" : "empty";
                logger.warn("{} 1H candle response for {} (attempt {}/{}) — will retry",
                        reason, idx.getName(), attempt, maxRetries);

            } catch (Exception e) {
                boolean is503 = e.getMessage() != null &&
                        (e.getMessage().contains("503")
                                || e.getMessage().contains("timedout")
                                || e.getMessage().contains("Too Many Requests"));

                if (is503) {
                    logger.warn("⚠️ 503/Rate Limit hit for {} (attempt {}/{}). Backing off {}ms.",
                            idx.getName(), attempt, maxRetries, RATE_LIMIT_SLEEP_MS);
                    sleepQuietly(RATE_LIMIT_SLEEP_MS);
                } else {
                    logger.warn("Error fetching 1H candle for {} (attempt {}/{}): {} — will retry",
                            idx.getName(), attempt, maxRetries, e.getMessage());
                }
            }
        }

        logger.error("❌ Failed to fetch 1H candle for {} after {} retries", idx.getName(), maxRetries);
        return null;
    }

    public ExpiryOHLC fetchExpiryOHLC(SmartConnect smartConnect, Indexes idx, LocalDate expiryDate) {
        int maxRetries = 5;
        long delay = RETRY_BASE_DELAY_MS;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                if (attempt > 1) {
                    logger.info("Retrying {} after {}ms (attempt {}/{})...",
                            idx.getName(), delay, attempt, maxRetries);
                    sleepQuietly(delay);
                    delay *= 2;
                }

                waitForCandleRateLimit();

                LocalDate tradingDate = NSEWorkingDays.isNSEWorkingDay(expiryDate) ?
                        expiryDate : NSEWorkingDays.getLastWorkingDay(expiryDate);
                LocalDate fromDate = tradingDate.minusDays(1);

                JSONObject req = new JSONObject();
                req.put("exchange", idx.getExchange());
                req.put("symboltoken", idx.getToken());
                req.put("interval", "ONE_DAY");
                req.put("fromdate", fromDate + " 09:15");
                req.put("todate", tradingDate + " 15:15");

                JSONArray candles = smartConnect.candleData(req);

                if (candles != null && !candles.isEmpty()) {
                    JSONArray c = candles.getJSONArray(candles.length() - 1);
                    BigDecimal open  = c.getBigDecimal(1);
                    BigDecimal high  = c.getBigDecimal(2);
                    BigDecimal low   = c.getBigDecimal(3);
                    BigDecimal close = c.getBigDecimal(4);
                    logger.debug("OHLC {}: O={} H={} L={} C={}", idx.getName(), open, high, low, close);
                    return new ExpiryOHLC(open, high, low, close);
                }

                String reason = (candles == null) ? "NULL" : "empty";
                logger.warn("{} candle response for {} (attempt {}/{}) — will retry",
                        reason, idx.getName(), attempt, maxRetries);

            } catch (Exception e) {
                boolean is503 = e.getMessage() != null &&
                        (e.getMessage().contains("503")
                                || e.getMessage().contains("timedout")
                                || e.getMessage().contains("Too Many Requests"));

                if (is503) {
                    logger.warn("⚠️ 503/timeout for {} (attempt {}/{}) — backing off {}ms",
                            idx.getName(), attempt, maxRetries, RATE_LIMIT_SLEEP_MS);
                    sleepQuietly(RATE_LIMIT_SLEEP_MS);
                } else {
                    logger.warn("Error for {} (attempt {}/{}): {} — will retry",
                            idx.getName(), attempt, maxRetries, e.getMessage());
                }
            }
        }

        logger.error("❌ Failed to fetch OHLC for {} after {} retries", idx.getName(), maxRetries);
        return null;
    }

    // ─────────────────────────────────────────────
    //  LTP batch fetch — reuses sharedSession
    // ─────────────────────────────────────────────

    private Map<String, BigDecimal> fetchTodayPriceUsingPredictionService(SmartConnect sharedSession,
                                                                          List<String> tokens) throws SmartAPIException {
        if (tokens.isEmpty()) return Map.of();

        final int BATCH_SIZE = 50;
        Map<String, BigDecimal> priceMap = new HashMap<>();
        logger.info("Fetching LTPs for {} tokens in batches of {}", tokens.size(), BATCH_SIZE);

        SmartConnect smartconnect = (sharedSession != null) ? sharedSession : angelOne.signIn();
        if (smartconnect == null) {
            logger.error("Failed to sign in for LTP fetch. Aborting market data query.");
            return priceMap;
        }

        for (int i = 0; i < tokens.size(); i += BATCH_SIZE) {
            int endIndex = Math.min(i + BATCH_SIZE, tokens.size());
            List<String> batch = tokens.subList(i, endIndex);

            try {
                JSONObject payload = predictionService.buildMarketDataPayload(batch, EXCHANGE);
                JSONObject response = predictionService.callMarketDataWithRetry(smartconnect, payload);

                if (response != null) {
                    JSONArray fetched = extractFetchedArray(response);
                    if (fetched != null) {
                        for (int j = 0; j < fetched.length(); j++) {
                            JSONObject obj = fetched.getJSONObject(j);
                            String token = obj.get("symbolToken").toString();
                            if (obj.has("ltp") && !obj.isNull("ltp")) {
                                priceMap.put(token, new BigDecimal(obj.get("ltp").toString()));
                            }
                        }
                    }
                }

                if (endIndex < tokens.size()) {
                    sleepQuietly(BATCH_FETCH_DELAY_MS);
                }

            } catch (Exception e) {
                logger.error("Error fetching LTPs for batch at index {}: {}", i, e.getMessage());
            }
        }

        logger.info("Fetched LTPs: {}/{} tokens", priceMap.size(), tokens.size());
        return priceMap;
    }

    private JSONArray extractFetchedArray(JSONObject response) {
        try {
            if (response.has("data") && !response.isNull("data")) {
                JSONObject data = response.getJSONObject("data");
                if (data.has("fetched")) return data.getJSONArray("fetched");
            }
            if (response.has("fetched")) return response.getJSONArray("fetched");
        } catch (JSONException e) {
            logger.warn("Could not parse fetched array: {}", e.getMessage());
        }
        return null;
    }

    // ─────────────────────────────────────────────
    //  Notifications — ordered by index priority
    // ─────────────────────────────────────────────

    private void sendBreakoutNotificationsWithConfig(List<FuturesBreakEvent> events) {
        if (events.isEmpty()) return;

        Map<String, FuturesConfig> configMap = configRepo.findByActive("Y").stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        Map<String, List<FuturesBreakEvent>> eventsByIndex = events.stream()
                .collect(Collectors.groupingBy(FuturesBreakEvent::getIndexType));

        // Send alerts in clean index order (NIFTY_50 -> NIFTY_NEXT_50 -> NIFTY_100 -> NIFTY_200 -> NIFTY_500)
        List<String> sortedIndexes = eventsByIndex.keySet().stream()
                .sorted(Comparator.comparingInt(this::indexPriorityRank))
                .toList();

        for (String indexType : sortedIndexes) {
            List<FuturesBreakEvent> indexEvents = eventsByIndex.get(indexType);
            FuturesConfig config = configMap.get(indexType);
            if (config == null || !"Y".equalsIgnoreCase(config.getNotificationRequired())) {
                logger.info("Notifications disabled for {}. Skipping {} events.", indexType, indexEvents.size());
                continue;
            }

            List<FuturesBreakEvent> breakouts = indexEvents.stream()
                    .filter(e -> "BREAKOUT".equals(e.getBreakType())).toList();
            List<FuturesBreakEvent> breakdowns = indexEvents.stream()
                    .filter(e -> "BREAKDOWN".equals(e.getBreakType())).toList();

            if (!breakouts.isEmpty()) {
                sendTelegramBatch("🚀 *BREAKOUT ALERTS - " + indexType + "*", breakouts);
                logger.info("Sent {} breakout alerts for {}", breakouts.size(), indexType);
            }
            if (!breakdowns.isEmpty()) {
                sendTelegramBatch("📉 *BREAKDOWN ALERTS - " + indexType + "*", breakdowns);
                logger.info("Sent {} breakdown alerts for {}", breakdowns.size(), indexType);
            }
        }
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
                try {
                    telegramService.sendBroadcast(batch.toString());
                    sleepQuietly(TELEGRAM_SEND_DELAY_MS);
                } catch (Exception ex) {
                    logger.error("Telegram send failed: {}", ex.getMessage());
                }
                batch = new StringBuilder(header);
            }
            batch.append(row);
        }

        if (batch.length() > header.length()) {
            batch.append(footer);
            try {
                telegramService.sendBroadcast(batch.toString());
                sleepQuietly(TELEGRAM_SEND_DELAY_MS);
            } catch (Exception ex) {
                logger.error("Telegram send failed: {}", ex.getMessage());
            }
        }
    }

    // ─────────────────────────────────────────────
    //  Date / window helpers (IST-safe)
    // ─────────────────────────────────────────────

    private LocalDate resolveExecutionDate(FuturesConfig config) {
        if ("Y".equalsIgnoreCase(config.getUseNiftyExpiry())) {
            LocalDate today = LocalDate.now(IST);
            LocalDate thisMonthExpiry = today.with(TemporalAdjusters.lastInMonth(DayOfWeek.TUESDAY));

            if (!today.isAfter(thisMonthExpiry)) {
                return today.minusMonths(1).with(TemporalAdjusters.lastInMonth(DayOfWeek.TUESDAY));
            }
            return thisMonthExpiry;
        }
        if (config.getExecutionDate() == null) {
            throw new IllegalStateException("execution_date must be set when use_nifty_expiry = N for "
                    + config.getIndexType());
        }
        return config.getExecutionDate();
    }

    private LocalDateTime[] resolveNseOneHourWindow() {
        LocalDate today = LocalDate.now(IST);
        LocalDate currentTradingDay = NSEWorkingDays.isNSEWorkingDay(today) ?
                today : NSEWorkingDays.getLastWorkingDay(today);
        LocalDate prevDay = currentTradingDay.minusDays(15);
        LocalDate previousTradingDay = NSEWorkingDays.isNSEWorkingDay(prevDay) ?
                prevDay : NSEWorkingDays.getLastWorkingDay(prevDay);

        LocalDateTime from = LocalDateTime.of(previousTradingDay, LocalTime.of(9, 15));
        LocalDateTime to   = LocalDateTime.of(currentTradingDay,  LocalTime.of(15, 15));

        logger.debug("1H Window: from={}, to={}", from, to);
        return new LocalDateTime[]{from, to};
    }

    // ─────────────────────────────────────────────
    //  Config CRUD
    // ─────────────────────────────────────────────

    @Transactional
    public FuturesConfig partialUpdate(String indexType, FuturesConfigDto dto) {
        FuturesConfig config = configRepo.findByIndexType(indexType)
                .orElseThrow(() -> new IllegalStateException("Config not found for " + indexType));

        if (dto.getExpiryDate()       != null) config.setExecutionDate(dto.getExpiryDate());
        if (dto.getMovementPercent()  != null) config.setMovementPercent(dto.getMovementPercent());
        if (dto.getProfitPercent()    != null) config.setProfitPercent(dto.getProfitPercent());
        if (dto.getLossPercent()      != null) config.setLossPercent(dto.getLossPercent());
        if (dto.getUseNiftyExpiry()   != null) config.setUseNiftyExpiry(dto.getUseNiftyExpiry());
        if (dto.getActive()           != null) config.setActive(dto.getActive());

        return configRepo.save(config);
    }

    public FuturesConfig fetch(String indexType) {
        return configRepo.findByIndexType(indexType)
                .orElseThrow(() -> new IllegalStateException("Config not found for " + indexType));
    }

    public List<FuturesConfig> fetchAllActive() { return configRepo.findByActive("Y"); }
    public List<FuturesConfig> fetchAll()        { return configRepo.findAll(); }

    // ─────────────────────────────────────────────
    //  Break event queries
    // ─────────────────────────────────────────────

    public List<FuturesBreakEvent> getAllBreakEvents()                  { return futuresBreakEventRepo.findAll(); }
    public List<FuturesBreakEvent> getBreakEventsByDate(LocalDate date) { return futuresBreakEventRepo.findByBreakDate(date); }

    // ─────────────────────────────────────────────
    //  Utility
    // ─────────────────────────────────────────────

    private void sleepQuietly(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }

    // ─────────────────────────────────────────────
    //  Candlestick & SMC Pattern Engine
    // ─────────────────────────────────────────────

    private List<HourlyCandle> parseToHourlyCandles(JSONArray rawCandles) {
        List<HourlyCandle> candles = new ArrayList<>();
        if (rawCandles == null) return candles;

        try {
            for (int i = 0; i < rawCandles.length(); i++) {
                JSONArray c = rawCandles.getJSONArray(i);
                candles.add(new HourlyCandle(
                        c.getString(0),
                        c.getBigDecimal(1),
                        c.getBigDecimal(2),
                        c.getBigDecimal(3),
                        c.getBigDecimal(4),
                        c.getBigDecimal(5).longValue()
                ));
            }
        } catch (Exception e) {
            logger.warn("Failed parsing JSON candle array: {}", e.getMessage());
        }
        return candles;
    }

    private CandleMetrics analyzeCandleStructure(List<HourlyCandle> candles) {
        if (candles == null || candles.isEmpty()) return null;

        HourlyCandle latest = candles.get(candles.size() - 1);
        boolean isBullish = latest.close.compareTo(latest.open) >= 0;
        BigDecimal bodyStrength = latest.getBodyStrengthPercent();

        long volSum = 0;
        int volCount = 0;
        for (int i = Math.max(0, candles.size() - 6); i < candles.size() - 1; i++) {
            volSum += candles.get(i).volume;
            volCount++;
        }
        long avgVol = (volCount > 0) ? (volSum / volCount) : 0;
        boolean isVolumeSurge = avgVol > 0 && latest.volume > (avgVol * 1.25);

        BigDecimal swingHigh = latest.high;
        BigDecimal swingLow = latest.low;
        int lookback = Math.min(10, candles.size());
        for (int i = Math.max(0, candles.size() - lookback); i < candles.size() - 1; i++) {
            if (candles.get(i).high.compareTo(swingHigh) > 0) swingHigh = candles.get(i).high;
            if (candles.get(i).low.compareTo(swingLow) < 0) swingLow = candles.get(i).low;
        }

        BigDecimal trSum = BigDecimal.ZERO;
        for (int i = 1; i < candles.size(); i++) {
            HourlyCandle curr = candles.get(i);
            HourlyCandle prev = candles.get(i - 1);
            BigDecimal hl = curr.getRange();
            BigDecimal hc = curr.high.subtract(prev.close).abs();
            BigDecimal lc = curr.low.subtract(prev.close).abs();
            trSum = trSum.add(hl.max(hc).max(lc));
        }
        BigDecimal atr = (candles.size() > 1)
                ? trSum.divide(BigDecimal.valueOf(candles.size() - 1), 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        return new CandleMetrics(atr, swingHigh, swingLow, bodyStrength, isVolumeSurge, isBullish);
    }

    // ──────────────────────────────────────────────────────────────────────────
    //  MORNING INITIALIZATION: Pre-cache Expiry Structure for ALL Active Indexes
    // ──────────────────────────────────────────────────────────────────────────

    public void initializeDailyExpiryStructure() throws SmartAPIException {
        List<FuturesConfig> activeConfigs = configRepo.findByActive("Y");
        if (activeConfigs.isEmpty()) {
            logger.warn("⚠️ No active FuturesConfig found. Skipping morning setup initialization.");
            return;
        }

        Map<String, FuturesConfig> configMap = activeConfigs.stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        List<Futures> futuresList = futuresRepo.findAll().stream()
                .filter(f -> !resolveActiveIndexTypes(f, configMap.keySet()).isEmpty())
                .toList();

        logger.info("🌅 Starting Daily Expiry Pre-cache across active indexes {}. Processing {} instruments...",
                configMap.keySet(), futuresList.size());

        SmartConnect sharedSession = angelOne.signIn();
        if (sharedSession == null) {
            logger.error("🛑 Failed to establish session for morning setup initialization.");
            return;
        }

        Map<String, Indexes> indexByName = buildIndexLookupMap(futuresList);
        int updatedCount = 0;

        for (Futures f : futuresList) {
            Indexes idx = indexByName.get(f.getName());
            if (idx == null) continue;

            String primaryIndexType = determinePrimaryIndexType(f, configMap);
            FuturesConfig primaryCfg = configMap.get(primaryIndexType);
            if (primaryCfg == null) continue;

            LocalDate targetExpiryDate = resolveExecutionDate(primaryCfg);

            if (f.getLastExpiryDate() != null
                    && f.getLastExpiryDate().equals(targetExpiryDate)
                    && f.getExpiryClose() != null) {
                logger.debug("⏩ Structure for {} is already up to date for target expiry {}", f.getName(), targetExpiryDate);
                continue;
            }

            ExpiryOHLC ohlc = fetchExpiryOHLC(sharedSession, idx, targetExpiryDate);
            if (ohlc == null || ohlc.close == null || ohlc.close.signum() == 0) {
                continue;
            }

            f.setExpiryHigh(ohlc.high);
            f.setExpiryLow(ohlc.low);
            f.setExpiryClose(ohlc.close);
            f.setLastExpiryDate(targetExpiryDate);
            f.setLastUpdated(LocalDateTime.now(IST));

            futuresRepo.save(f);
            updatedCount++;
        }

        logger.info("✅ Morning Expiry Pre-cache Finished. Successfully updated {} instruments.", updatedCount);
    }

    /**
     * Re-evaluates BOS against already-cached SMC zones using fresh WebSocket LTPs.
     */
    public void recheckAllBosOnly() {
        Map<String, FuturesConfig> configMap = configRepo.findByActive("Y").stream()
                .collect(Collectors.toMap(FuturesConfig::getIndexType, c -> c, (a, b) -> a));

        if (configMap.isEmpty()) {
            logger.debug("No active configs. Skipping BOS-only recheck.");
            return;
        }

        List<Futures> futuresList = futuresRepo.findAll().stream()
                .filter(f -> !resolveActiveIndexTypes(f, configMap.keySet()).isEmpty())
                .toList();

        logger.info("🔁 BOS-only recheck starting for {} active instruments", futuresList.size());

        Map<String, Indexes> indexByName = buildIndexLookupMap(futuresList);

        int checked = 0;
        for (Futures f : futuresList) {
            Indexes idx = indexByName.get(f.getName());
            if (idx == null) continue;

            BigDecimal ltp = angelWebSocketService.getLatestLTP(ExchangeType.NSE_CM, idx.getToken());
            if (ltp == null || ltp.compareTo(BigDecimal.ZERO) <= 0) continue;

            String primaryIndexType = determinePrimaryIndexType(f, configMap);
            FuturesConfig primaryCfg = configMap.get(primaryIndexType);
            boolean smcNotifyEnabled = primaryCfg != null
                    && "Y".equalsIgnoreCase(primaryCfg.getSmcNotificationRequired());

            if (smcNotifyEnabled) {
                smcLiteService.recheckBosOnly(f.getName(), primaryIndexType, ltp, true);
            }
            checked++;
        }

        logger.info("🔁 BOS-only recheck done — checked {} instruments", checked);
    }

    @Transactional
    public void trackExistingPositions(Map<String, BigDecimal> ltpMap, Map<String, Indexes> indexByName) {
        List<FuturesBreakEvent> activeEvents = futuresBreakEventRepo.findByStatus("ACTIVE");
        List<FuturesBreakEvent> slHits = new ArrayList<>();
        LocalDate today = LocalDate.now(IST);

        for (FuturesBreakEvent event : activeEvents) {
            Indexes idx = indexByName.get(event.getName());
            if (idx == null) continue;

            BigDecimal ltp = ltpMap.get(idx.getToken());
            if (ltp == null) continue;

            event.setCurrentPrice(ltp);

            boolean isSameMonth = event.getBreakDate() != null
                    && event.getBreakDate().getMonth() == today.getMonth()
                    && event.getBreakDate().getYear() == today.getYear();

            if (!isSameMonth) {
                logger.debug("⏩ Skipping SL check for {} - breakdate {} is not current month. Updating price only.",
                        event.getName(), event.getBreakDate());
                futuresBreakEventRepo.save(event);
                continue;
            }

            long days = ChronoUnit.DAYS.between(event.getBreakDate(), today);
            event.setHoldingDays((int) days);

            if (event.getHighestPrice() == null || ltp.compareTo(event.getHighestPrice()) > 0) {
                event.setHighestPrice(ltp);
            }
            if (event.getLowestPrice() == null || ltp.compareTo(event.getLowestPrice()) < 0) {
                event.setLowestPrice(ltp);
            }

            BigDecimal pnl = ltp.subtract(event.getBreakPrice())
                    .divide(event.getBreakPrice(), 4, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));

            boolean slHitThisMonth = false;

            if ("BREAKOUT".equals(event.getBreakType())) {
                if (event.getStopLoss() != null && ltp.compareTo(event.getStopLoss()) <= 0) {
                    slHitThisMonth = true;
                }
            } else if ("BREAKDOWN".equals(event.getBreakType())) {
                pnl = pnl.negate();
                if (event.getStopLoss() != null && ltp.compareTo(event.getStopLoss()) >= 0) {
                    slHitThisMonth = true;
                }
            }

            if (slHitThisMonth) {
                event.setStatus("INACTIVE");
                event.setExitReason("SL_HIT");
                event.setExitPrice(ltp);
                event.setExitDate(LocalDateTime.now(IST));
                slHits.add(event);
                logger.warn("❌ SL HIT (Current Month): {} [{}] {} | Entry={} | Exit={} | PnL={}%",
                        event.getName(), event.getIndexType(), event.getBreakType(),
                        event.getBreakPrice(), ltp, pnl);
            }

            event.setPercentMove(pnl);
            futuresBreakEventRepo.save(event);
        }

        if (!slHits.isEmpty()) {
            logger.info("📢 Sending SL hit alerts for {} current-month positions", slHits.size());
            sendTelegramBatch("❌ *SL HIT ALERT (CURRENT MONTH ONLY)*", slHits);
        }
    }

    public void sendEODReport() {
        List<FuturesBreakEvent> activeEvents = futuresBreakEventRepo.findByStatus("ACTIVE");

        LocalDate today = LocalDate.now(IST);
        List<FuturesBreakEvent> currentMonthEvents = activeEvents.stream()
                .filter(e -> e.getBreakDate() != null
                        && e.getBreakDate().getMonth() == today.getMonth()
                        && e.getBreakDate().getYear() == today.getYear())
                .toList();

        if (currentMonthEvents.isEmpty()) {
            logger.info("✅ EOD Report: No active positions for current month.");
            return;
        }

        StringBuilder msg = new StringBuilder("📊 *EOD ACTIVE POSITIONS REPORT (CURRENT MONTH)*\n\n```\n");
        msg.append(String.format("%-10s | %-3s | %-6s | %-4s | %s%n", "STOCK", "DIR", "PNL%", "DAYS", "PEAK"));
        msg.append("------------------------------------------\n");

        for (FuturesBreakEvent e : currentMonthEvents) {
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
        msg.append("\n\n_Active positions from previous months are automatically archived._");

        try {
            telegramService.sendBroadcast(msg.toString());
            logger.info("✅ EOD Report sent for {} current-month positions", currentMonthEvents.size());
        } catch (Exception ex) {
            logger.error("EOD report failed", ex);
        }
    }
}