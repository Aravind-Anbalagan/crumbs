package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.crumbs.trade.cache.CandleCache;
import com.crumbs.trade.dto.CandleDTO;
import com.crumbs.trade.dto.CandleRequestDto;
import com.crumbs.trade.dto.ChartDataDTO;
import com.crumbs.trade.dto.ExpiryLevelDTO;
import com.crumbs.trade.dto.PriceActionResult;
import com.crumbs.trade.dto.SRLevelDTO;
import com.crumbs.trade.dto.SrActionPlan;
import com.crumbs.trade.dto.SrActionPlan.Action;
import com.crumbs.trade.dto.SrLevelsSnapshot;
import com.crumbs.trade.dto.SrLevelsSnapshot.LocationCheck;
import com.crumbs.trade.dto.SrLevelsSnapshot.LocationStatus;
import com.crumbs.trade.dto.SrLevelsSnapshot.MergedWall;
import com.crumbs.trade.dto.TrendDTO;
import com.crumbs.trade.entity.Futures;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.entity.PricesIndex;
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.FuturesRepo;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.stockengine.StockMarketDataEngine;
import com.crumbs.trade.stockengine.StockSnapshot;
import com.crumbs.trade.utility.TimerLog;

import jakarta.annotation.PreDestroy;

@Service
public class SRService {

    @Autowired ChartService chartService;
    @Autowired IndexesRepo indexesRepo;
    @Autowired StrategyRepo strategyRepo;
    @Autowired FuturesRepo futuresRepo;
    @Autowired StockMarketDataEngine stockMarketDataEngine;
    @Autowired CandleCache candleCache;
    @Autowired PriceActionService priceActionService;
    @Autowired TrendService trendService;

    private static final ZoneId            NSE_ZONE  = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static final int        ADR_PERIOD                  = 14;
    private static final int        AWR_AMR_PERIOD              = 12;
    private static final int        INTRADAY_SESSION_LOOKBACK   = 5;
    private static final BigDecimal INTRADAY_RANGE_MULTIPLIER   = BigDecimal.valueOf(0.50);
    private static final BigDecimal POSITIONAL_RANGE_MULTIPLIER = BigDecimal.valueOf(0.85);

    private static final String TRADING_TF          = "FIVE_MINUTE";
    private static final String MULTI_BASE_CHART_TF = "ONE_MINUTE";
    private static final List<String> MULTI_SR_TIMEFRAMES = List.of(
            "ONE_MINUTE",
            "FIVE_MINUTE",
            "FIFTEEN_MINUTE",
            "THIRTY_MINUTE",
            "ONE_HOUR",
            "ONE_DAY",
            "ONE_WEEK",
            "ONE_MONTH"
    );
    private static final Set<String> MAJOR_TF_LABELS = Set.of("15m", "30m", "1H", "1D", "1W", "1M");

    // Tiered cache TTLs & Stale-While-Revalidate thresholds
    private static final long SNAPSHOT_SOFT_TTL_SEC = 60L;   // Trigger async SWR refresh after 60s
    private static final long TF_1M_TTL_SEC         = 60L;   // 1m refreshes every 1 min
    private static final long TF_5M_15M_TTL_SEC     = 300L;  // 5m & 15m refresh every 5 mins
    private static final long TF_30M_1H_TTL_SEC     = 900L;  // 30m & 1H refresh every 15 mins
    private static final long EXPIRY_DB_TTL_SEC     = 1800L; // Cold-start Futures DB cache TTL (30 mins)

    private static final Map<String, String> lastFetchedToDate = new ConcurrentHashMap<>();
    private static final Map<String, Long>   lastFetchedAt     = new ConcurrentHashMap<>();

    // Built-in shared MULTI S/R caches (usable by TREND_VWAP, UI, and any other strategy)
    private final ConcurrentHashMap<String, SrLevelsSnapshot> multiSnapshotCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CachedTfWalls>    tfWallCache        = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CompletableFuture<SrLevelsSnapshot>> inFlightRefreshes =
            new ConcurrentHashMap<>();

    // L2 cold-start Futures expiry level cache (populated only when StockMarketDataEngine cache misses)
    private volatile Map<String, ExpiryLevelDTO> futuresExpiryCache   = Collections.emptyMap();
    private volatile Instant                     futuresCacheLoadedAt = Instant.EPOCH;

    private final ExecutorService srRefreshPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "sr-multi-refresher");
        t.setDaemon(true);
        return t;
    });

    private record ResolvedInstrument(String name, String symbol, String exchange) {}

    private record CachedTfWalls(
            List<BigDecimal> supportPrices,
            List<BigDecimal> resistancePrices,
            BigDecimal latestClose,
            BigDecimal atr14,
            Instant computedAt,
            LocalDate tradeDate
    ) {}

    private final Logger logger = LoggerFactory.getLogger(SRService.class);

    @PreDestroy
    public void shutdownSrPool() {
        srRefreshPool.shutdownNow();
    }

    // ==================== TIMEFRAME ENUM ====================

    public enum TimeFrame {
        ONE_MINUTE(3, 1, 3),
        FIVE_MINUTE(7, 5, 5),
        FIFTEEN_MINUTE(15, 15, 10),
        THIRTY_MINUTE(30, 30, 20),
        ONE_HOUR(45, 60, 30),
        ONE_DAY(1095, 1440, 1095);

        private final int nseBestDays;
        private final int candleMinutes;
        private final int mcxBestDays;

        TimeFrame(int nseBestDays, int candleMinutes, int mcxBestDays) {
            this.nseBestDays   = nseBestDays;
            this.candleMinutes = candleMinutes;
            this.mcxBestDays   = mcxBestDays;
        }

        public int getCandleMinutes() { return candleMinutes; }
        public int getBestDays(Market market) {
            return market == Market.NSE ? nseBestDays : mcxBestDays;
        }

        public enum Market { NSE, MCX }
    }

    // ==================== SHARED ASYNC MULTI-TF CACHE API ====================

    /**
     * Non-blocking O(1) lookup for trading hot paths (TREND_VWAP and any other strategy).
     * Returns immediately from memory and triggers single-flight async refresh if missing or soft-stale.
     */
    public Optional<SrLevelsSnapshot> getMultiSnapshotNonBlocking(String rawName) {
        if (rawName == null || rawName.isBlank()) return Optional.empty();
        String key = rawName.trim().toUpperCase();
        SrLevelsSnapshot snap = multiSnapshotCache.get(key);
        if (snap == null || isSoftStale(snap)) {
            refreshMultiAsync(key);
        }
        return Optional.ofNullable(snap);
    }

    /**
     * One-call S/R location gate for VWAP-first strategies.
     * Checks cached MULTI Support/Resistance walls ONLY (ignores SRService trend).
     */
    public LocationCheck checkSellRegion(String rawName, BigDecimal spot, boolean isBullish) {
        Optional<SrLevelsSnapshot> snapOpt = getMultiSnapshotNonBlocking(rawName);
        if (snapOpt.isEmpty()) {
            return LocationCheck.rejected(LocationStatus.WARMING_UP, null, null, null,
                    "MULTI S/R cache warming up async for " + rawName);
        }
        return snapOpt.get().evaluateSellRegion(spot, isBullish);
    }

    /**
     * Single-flight coalesced async refresh of tiered MULTI S/R levels.
     * Concurrent callers for the same symbol share one background execution.
     */
    public CompletableFuture<SrLevelsSnapshot> refreshMultiAsync(String rawName) {
        if (rawName == null || rawName.isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        String key = rawName.trim().toUpperCase();
        return inFlightRefreshes.computeIfAbsent(key, sym ->
                CompletableFuture.supplyAsync(() -> recomputeDueMultiAndMerge(sym), srRefreshPool)
                        .handle((result, ex) -> {
                            try {
                                if (ex != null) {
                                    logger.warn("⚠️ [SR-CACHE][{}] Async MULTI refresh failed: {}", sym, ex.getMessage());
                                    return markSnapshotDegraded(sym);
                                }
                                if (result != null) {
                                    multiSnapshotCache.put(sym, result);
                                    return result;
                                }
                                return markSnapshotDegraded(sym);
                            } finally {
                                inFlightRefreshes.remove(sym);
                            }
                        })
        );
    }

    private SrLevelsSnapshot recomputeDueMultiAndMerge(String key) {
        ResolvedInstrument inst = resolveInstrument(key);
        if (inst == null) {
            logger.warn("SR cache skipped — instrument not found for '{}'", key);
            return null;
        }

        Instant now = Instant.now();
        LocalDate todayIst = LocalDate.now(NSE_ZONE);
        Map<String, List<CandleDTO>> memo = new LinkedHashMap<>();

        Map<BigDecimal, Set<String>> supportTfsByPrice    = new TreeMap<>();
        Map<BigDecimal, Set<String>> resistanceTfsByPrice = new TreeMap<>();
        BigDecimal latestSpot = null;
        BigDecimal fiveMinAtr = null;

        for (String eachTf : MULTI_SR_TIMEFRAMES) {
            String tfKey = inst.name() + ":" + eachTf;
            CachedTfWalls cached = tfWallCache.get(tfKey);

            if (cached == null || isTfCacheExpired(eachTf, cached, now, todayIst)) {
                List<CandleDTO> tfCandles = getRequestCandles(
                        memo, inst.name(), inst.symbol(), inst.exchange(), eachTf);
                if (!tfCandles.isEmpty()) {
                    PriceActionResult srResult = computeSrForTimeFrame(
                            inst.name(), inst.symbol(), inst.exchange(), eachTf, tfCandles, memo);

                    List<BigDecimal> supPrices = extractTopLevelPrice(srResult.getSupportLevels());
                    List<BigDecimal> resPrices = extractTopLevelPrice(srResult.getResistanceLevels());
                    BigDecimal close = tfCandles.get(tfCandles.size() - 1).getClose();
                    BigDecimal atr = TRADING_TF.equals(eachTf) ? computeAtr14(tfCandles) : null;

                    cached = new CachedTfWalls(supPrices, resPrices, close, atr, now, todayIst);
                    tfWallCache.put(tfKey, cached);
                }
            }

            if (cached == null) continue;

            if (MULTI_BASE_CHART_TF.equals(eachTf) && cached.latestClose() != null) {
                latestSpot = cached.latestClose();
            } else if (latestSpot == null && cached.latestClose() != null) {
                latestSpot = cached.latestClose();
            }
            if (TRADING_TF.equals(eachTf) && cached.atr14() != null && cached.atr14().signum() > 0) {
                fiveMinAtr = cached.atr14();
            }

            String tfLabel = shortTfLabel(eachTf);
            for (BigDecimal p : cached.supportPrices()) {
                supportTfsByPrice.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(tfLabel);
            }
            for (BigDecimal p : cached.resistancePrices()) {
                resistanceTfsByPrice.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(tfLabel);
            }
        }

        if (supportTfsByPrice.isEmpty() && resistanceTfsByPrice.isEmpty()) {
            return null;
        }

        NavigableMap<BigDecimal, MergedWall> supports    = toImmutableWallMap(supportTfsByPrice);
        NavigableMap<BigDecimal, MergedWall> resistances = toImmutableWallMap(resistanceTfsByPrice);

        return new SrLevelsSnapshot(
                inst.name(), inst.exchange(), latestSpot, fiveMinAtr,
                supports, resistances, now, false);
    }

    private List<BigDecimal> extractTopLevelPrice(List<SRLevelDTO> levels) {
        if (levels == null || levels.isEmpty() || levels.get(0) == null || levels.get(0).getPrice() == null) {
            return Collections.emptyList();
        }
        return List.of(levels.get(0).getPrice().setScale(2, RoundingMode.HALF_UP));
    }

    private NavigableMap<BigDecimal, MergedWall> toImmutableWallMap(Map<BigDecimal, Set<String>> byPrice) {
        TreeMap<BigDecimal, MergedWall> map = new TreeMap<>();
        for (Map.Entry<BigDecimal, Set<String>> e : byPrice.entrySet()) {
            Set<String> tfs = Collections.unmodifiableSet(new LinkedHashSet<>(e.getValue()));
            boolean isMajor = tfs.size() >= 2 || tfs.stream().anyMatch(MAJOR_TF_LABELS::contains);
            map.put(e.getKey(), new MergedWall(e.getKey(), tfs, isMajor));
        }
        return Collections.unmodifiableNavigableMap(map);
    }

    private boolean isSoftStale(SrLevelsSnapshot snap) {
        return Duration.between(snap.updatedAt(), Instant.now()).getSeconds() >= SNAPSHOT_SOFT_TTL_SEC;
    }

    private boolean isTfCacheExpired(String tf, CachedTfWalls cached, Instant now, LocalDate todayIst) {
        if (isPositionalFrame(tf)) {
            return !todayIst.equals(cached.tradeDate()); // 1D / 1W / 1M: once per trading day
        }
        long ageSec = Duration.between(cached.computedAt(), now).getSeconds();
        return switch (tf) {
            case "ONE_MINUTE"                     -> ageSec >= TF_1M_TTL_SEC;
            case "FIVE_MINUTE", "FIFTEEN_MINUTE"  -> ageSec >= TF_5M_15M_TTL_SEC;
            case "THIRTY_MINUTE", "ONE_HOUR"      -> ageSec >= TF_30M_1H_TTL_SEC;
            default                               -> ageSec >= TF_5M_15M_TTL_SEC;
        };
    }

    private SrLevelsSnapshot markSnapshotDegraded(String sym) {
        SrLevelsSnapshot prev = multiSnapshotCache.get(sym);
        if (prev == null) return null;
        SrLevelsSnapshot degraded = new SrLevelsSnapshot(
                prev.symbol(), prev.exchange(), prev.refSpot(), prev.atr14(),
                prev.supports(), prev.resistances(), prev.updatedAt(), true);
        multiSnapshotCache.put(sym, degraded);
        return degraded;
    }

    // ==================== EXPIRY HIGH / LOW RESOLUTION (ZERO EXTRA API CALLS) ====================

    /**
     * Resolves Expiry High/Low/Close for any timeframe without triggering broker API calls.
     * L1: StockMarketDataEngine in-memory snapshot.
     * L2: Cold-start FuturesRepo DB snapshot cached for 30m.
     * Returns null cleanly for MCX or non-F&O instruments absent from Futures.
     */
    public ExpiryLevelDTO resolveExpiryLevel(String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        String key = rawName.trim().toUpperCase();

        // L1: In-memory lookup from StockMarketDataEngine (< 0.1ms)
        ExpiryLevelDTO fromEngine = lookupExpiryInEngine(key);
        if (fromEngine == null && "NIFTY".equals(key)) {
            fromEngine = lookupExpiryInEngine("NIFTY 50");
        }
        if (fromEngine != null) {
            return fromEngine;
        }

        // L2: Cached Futures table fallback (covers app restart before first stock engine refresh)
        Map<String, ExpiryLevelDTO> dbMap = getOrLoadFuturesExpiryCache();
        ExpiryLevelDTO fromDb = dbMap.get(key);
        if (fromDb == null && "NIFTY".equals(key)) {
            fromDb = dbMap.get("NIFTY 50");
        }
        return fromDb;
    }

    private ExpiryLevelDTO lookupExpiryInEngine(String key) {
        if (stockMarketDataEngine == null) return null;
        Optional<StockSnapshot> snapOpt = stockMarketDataEngine.getSnapshot(key);
        if (snapOpt.isEmpty()) return null;
        StockSnapshot s = snapOpt.get();
        return toExpiryLevelDTO(s.expiryHigh(), s.expiryLow(), s.expiryClose());
    }

    private Map<String, ExpiryLevelDTO> getOrLoadFuturesExpiryCache() {
        Instant now = Instant.now();
        if (Duration.between(futuresCacheLoadedAt, now).getSeconds() < EXPIRY_DB_TTL_SEC) {
            return futuresExpiryCache;
        }
        synchronized (this) {
            if (Duration.between(futuresCacheLoadedAt, Instant.now()).getSeconds() < EXPIRY_DB_TTL_SEC) {
                return futuresExpiryCache;
            }
            try {
                List<Futures> rows = futuresRepo.findAll();
                Map<String, ExpiryLevelDTO> rebuilt = new HashMap<>(rows.size());
                for (Futures f : rows) {
                    if (f == null || f.getName() == null || f.getName().isBlank()) continue;
                    ExpiryLevelDTO dto = toExpiryLevelDTO(f.getExpiryHigh(), f.getExpiryLow(), f.getExpiryClose());
                    if (dto != null) {
                        rebuilt.put(f.getName().trim().toUpperCase(), dto);
                    }
                }
                futuresExpiryCache = Collections.unmodifiableMap(rebuilt);
                futuresCacheLoadedAt = Instant.now();
            } catch (Exception e) {
                logger.warn("⚠️ [SR-EXPIRY] Failed to load Futures expiry cache: {}", e.getMessage());
            }
            return futuresExpiryCache;
        }
    }

    private ExpiryLevelDTO toExpiryLevelDTO(BigDecimal high, BigDecimal low, BigDecimal close) {
        BigDecimal h = positiveOrNull(high);
        BigDecimal l = positiveOrNull(low);
        BigDecimal c = positiveOrNull(close);
        if (h == null && l == null) {
            return null;
        }
        return new ExpiryLevelDTO(h, l, c);
    }

    private BigDecimal positiveOrNull(BigDecimal v) {
        return (v != null && v.signum() > 0) ? v.setScale(2, RoundingMode.HALF_UP) : null;
    }

    // ==================== INSTRUMENT RESOLUTION ====================

    private ResolvedInstrument resolveInstrument(String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        String key = rawName.trim().toUpperCase();

        Strategy strategy = strategyRepo.findByName(key);
        if (strategy != null && strategy.getTradingsymbol() != null && !strategy.getTradingsymbol().isBlank()) {
            return new ResolvedInstrument(
                    strategy.getName(),
                    strategy.getTradingsymbol(),
                    resolveExchange(strategy, strategy.getName())
            );
        }

        Indexes idx = indexesRepo.findByNameAndSymbolAndExchange(key, key + "-EQ", "NSE");
        if (idx == null) {
            idx = indexesRepo.findBySymbol(key);
        }
        if (idx == null) {
            List<Indexes> matches = indexesRepo.findByNameInAndExchange(List.of(key), "NSE");
            idx = matches.stream()
                    .filter(i -> i.getSymbol() != null && i.getSymbol().endsWith("-EQ"))
                    .findFirst()
                    .orElse(matches.isEmpty() ? null : matches.get(0));
        }
        if (idx == null) return null;

        String exch = (idx.getExchange() != null && !idx.getExchange().isBlank())
                ? idx.getExchange().trim().toUpperCase() : "NSE";
        return new ResolvedInstrument(idx.getName(), idx.getSymbol(), exch);
    }

    public Indexes resolveInstrumentIndex(String rawName) {
        ResolvedInstrument inst = resolveInstrument(rawName);
        if (inst == null) return null;
        return indexesRepo.findByNameAndSymbol(inst.name(), inst.symbol());
    }

    // ==================== MAIN ANALYSIS ENTRYPOINTS ====================

    public ChartDataDTO analyzeIntraday(String name, String timeFrame) {
        long total = TimerLog.start();

        ResolvedInstrument inst = resolveInstrument(name);
        if (inst == null) {
            logger.warn("Instrument not found in Strategy or Indexes for '{}'", name);
            return null;
        }

        String tf           = (timeFrame == null || timeFrame.isBlank()) ? "MULTI" : timeFrame.toUpperCase();
        String resolvedName = inst.name();
        String symbol       = inst.symbol();
        String exchange     = inst.exchange();

        if ("MULTI".equals(tf)) {
            return analyzeMulti(resolvedName, symbol, exchange, total);
        }

        Map<String, List<CandleDTO>> fullCandlesMap = new LinkedHashMap<>();
        List<CandleDTO> chartCandles = getRequestCandles(fullCandlesMap, resolvedName, symbol, exchange, tf);
        if (chartCandles.isEmpty()) {
            logger.warn("No candles available for {} [{}]", resolvedName, tf);
            TimerLog.end(logger, "=== TOTAL analyzeIntraday ===", total);
            return null;
        }

        BigDecimal currentPrice = chartCandles.get(chartCandles.size() - 1).getClose();

        long t = TimerLog.start();
        PriceActionResult srResult = computeSrForTimeFrame(
                resolvedName, symbol, exchange, tf, chartCandles, fullCandlesMap);
        TimerLog.end(logger, "priceActionService.analyzeHTF", t);

        String bossTf = trendService.parentTimeFrame(tf);
        List<CandleDTO> bossCandles = getRequestCandles(fullCandlesMap, resolvedName, symbol, exchange, bossTf);
        TrendDTO trend = trendService.analyze(chartCandles, tf, bossCandles, bossTf);

        SRLevelDTO strongSup = srResult.getSupportLevels().isEmpty()    ? null : srResult.getSupportLevels().get(0);
        SRLevelDTO strongRes = srResult.getResistanceLevels().isEmpty() ? null : srResult.getResistanceLevels().get(0);
        enrichTrendWithAction(trend, chartCandles, currentPrice, strongSup, strongRes);

        ChartDataDTO dto = new ChartDataDTO();
        dto.setCandles(chartCandles);
        dto.setSupportLevels(srResult.getSupportLevels());
        dto.setResistanceLevels(srResult.getResistanceLevels());
        dto.setTrend(trend);
        dto.setExpiryLevel(resolveExpiryLevel(resolvedName));

        TimerLog.end(logger, "=== TOTAL analyzeIntraday ===", total);
        return dto;
    }

    public SrActionPlan evaluateIntradayPlan(String name) {
        ResolvedInstrument inst = resolveInstrument(name);
        if (inst == null) {
            logger.warn("SR plan skipped — instrument not found for '{}'", name);
            return null;
        }

        Map<String, List<CandleDTO>> memo = new LinkedHashMap<>();
        List<CandleDTO> rawCandles = getRequestCandles(
                memo, inst.name(), inst.symbol(), inst.exchange(), TRADING_TF);
        List<CandleDTO> closedCandles = trimFormingCandle(rawCandles, TimeFrame.FIVE_MINUTE.getCandleMinutes());
        if (closedCandles.size() < 5) {
            logger.warn("SR plan skipped — insufficient closed 5m candles for {}", inst.name());
            return null;
        }

        CandleDTO latestBar = closedCandles.get(closedCandles.size() - 1);
        BigDecimal currentPrice = latestBar.getClose();
        if (currentPrice == null || currentPrice.signum() <= 0) {
            return null;
        }

        PriceActionResult srResult = computeSrForTimeFrame(
                inst.name(), inst.symbol(), inst.exchange(), TRADING_TF, closedCandles, memo);

        String bossTf = trendService.parentTimeFrame(TRADING_TF);
        List<CandleDTO> bossCandles = getRequestCandles(
                memo, inst.name(), inst.symbol(), inst.exchange(), bossTf);
        TrendDTO trend = trendService.analyze(closedCandles, TRADING_TF, bossCandles, bossTf);

        SRLevelDTO strongSup = srResult.getSupportLevels().isEmpty()    ? null : srResult.getSupportLevels().get(0);
        SRLevelDTO strongRes = srResult.getResistanceLevels().isEmpty() ? null : srResult.getResistanceLevels().get(0);

        return buildActionPlan(inst.name(), inst.exchange(), trend, closedCandles, currentPrice, strongSup, strongRes);
    }

    private List<CandleDTO> trimFormingCandle(List<CandleDTO> candles, int candleMinutes) {
        if (candles == null || candles.size() <= 1) {
            return candles == null ? Collections.emptyList() : candles;
        }
        long nowEpoch = Instant.now().getEpochSecond();
        long barSeconds = candleMinutes * 60L;
        int end = candles.size();
        while (end > 1 && (candles.get(end - 1).getTime() + barSeconds) > nowEpoch) {
            end--;
        }
        return end == candles.size() ? candles : candles.subList(0, end);
    }

    // ==================== MULTI-TIMEFRAME AGGREGATION (UI + WARMS SHARED CACHE) ====================

    private ChartDataDTO analyzeMulti(String name, String symbol, String exchange, long total) {
        Map<String, List<CandleDTO>> memo = new LinkedHashMap<>();

        List<CandleDTO> chartCandles = getRequestCandles(memo, name, symbol, exchange, MULTI_BASE_CHART_TF);
        if (chartCandles.isEmpty()) {
            logger.warn("No candles available for {} [MULTI]", name);
            TimerLog.end(logger, "=== TOTAL analyzeMulti ===", total);
            return null;
        }

        BigDecimal currentPrice = chartCandles.get(chartCandles.size() - 1).getClose();

        Map<BigDecimal, SRLevelDTO> supportsByPrice       = new LinkedHashMap<>();
        Map<BigDecimal, SRLevelDTO> resistancesByPrice    = new LinkedHashMap<>();
        Map<BigDecimal, Set<String>> supportTfsByPrice    = new TreeMap<>();
        Map<BigDecimal, Set<String>> resistanceTfsByPrice = new TreeMap<>();
        SRLevelDTO baseSup = null;
        SRLevelDTO baseRes = null;
        BigDecimal fiveMinAtr = null;
        Instant now = Instant.now();
        LocalDate todayIst = LocalDate.now(NSE_ZONE);

        long t = TimerLog.start();
        for (String eachTf : MULTI_SR_TIMEFRAMES) {
            List<CandleDTO> tfCandles = getRequestCandles(memo, name, symbol, exchange, eachTf);
            if (tfCandles.isEmpty()) continue;

            PriceActionResult srResult = computeSrForTimeFrame(
                    name, symbol, exchange, eachTf, tfCandles, memo);
            String tfLabel = shortTfLabel(eachTf);

            if (MULTI_BASE_CHART_TF.equals(eachTf)) {
                if (!srResult.getSupportLevels().isEmpty())    baseSup = srResult.getSupportLevels().get(0);
                if (!srResult.getResistanceLevels().isEmpty()) baseRes = srResult.getResistanceLevels().get(0);
            }
            if (TRADING_TF.equals(eachTf)) {
                fiveMinAtr = computeAtr14(tfCandles);
            }

            // Populate shared per-TF wall cache so strategy calls reuse UI work with 0 extra HTTP calls
            List<BigDecimal> supPrices = extractTopLevelPrice(srResult.getSupportLevels());
            List<BigDecimal> resPrices = extractTopLevelPrice(srResult.getResistanceLevels());
            BigDecimal close = tfCandles.get(tfCandles.size() - 1).getClose();
            tfWallCache.put(name + ":" + eachTf, new CachedTfWalls(
                    supPrices, resPrices, close, TRADING_TF.equals(eachTf) ? fiveMinAtr : null, now, todayIst));
            for (BigDecimal p : supPrices) {
                supportTfsByPrice.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(tfLabel);
            }
            for (BigDecimal p : resPrices) {
                resistanceTfsByPrice.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(tfLabel);
            }

            collectMultiLevel(supportsByPrice,    srResult.getSupportLevels(),    tfLabel);
            collectMultiLevel(resistancesByPrice, srResult.getResistanceLevels(), tfLabel);
        }
        TimerLog.end(logger, "priceActionService.analyzeHTF [MULTI]", t);

        // Publish fresh snapshot into shared cache
        if (!supportTfsByPrice.isEmpty() || !resistanceTfsByPrice.isEmpty()) {
            multiSnapshotCache.put(name.trim().toUpperCase(), new SrLevelsSnapshot(
                    name, exchange, currentPrice, fiveMinAtr,
                    toImmutableWallMap(supportTfsByPrice),
                    toImmutableWallMap(resistanceTfsByPrice),
                    now, false));
        }

        Comparator<SRLevelDTO> byProximity = Comparator.comparing(
                lvl -> lvl.getPrice().subtract(currentPrice).abs());

        List<SRLevelDTO> allSupports = supportsByPrice.values().stream()
                .sorted(byProximity)
                .collect(Collectors.toList());
        List<SRLevelDTO> allResistances = resistancesByPrice.values().stream()
                .sorted(byProximity)
                .collect(Collectors.toList());

        String bossTf = trendService.parentTimeFrame(MULTI_BASE_CHART_TF);
        List<CandleDTO> bossCandles = getRequestCandles(memo, name, symbol, exchange, bossTf);
        TrendDTO trend = trendService.analyze(chartCandles, MULTI_BASE_CHART_TF, bossCandles, bossTf);

        SRLevelDTO actionSup = baseSup != null ? baseSup : (allSupports.isEmpty()    ? null : allSupports.get(0));
        SRLevelDTO actionRes = baseRes != null ? baseRes : (allResistances.isEmpty() ? null : allResistances.get(0));
        enrichTrendWithAction(trend, chartCandles, currentPrice, actionSup, actionRes);

        ChartDataDTO dto = new ChartDataDTO();
        dto.setCandles(chartCandles);
        dto.setSupportLevels(allSupports);
        dto.setResistanceLevels(allResistances);
        dto.setTrend(trend);
        dto.setExpiryLevel(resolveExpiryLevel(name));

        TimerLog.end(logger, "=== TOTAL analyzeMulti ===", total);
        return dto;
    }

    private PriceActionResult computeSrForTimeFrame(String name, String symbol, String exchange,
                                                    String tf, List<CandleDTO> tfCandles,
                                                    Map<String, List<CandleDTO>> memo) {
        BigDecimal currentPrice = tfCandles.get(tfCandles.size() - 1).getClose();
        BigDecimal anchorPrice  = resolveAnchorPrice(tfCandles, tf);

        boolean isPositional   = isPositionalFrame(tf);
        List<String> srTfOrder = resolveSrTimeFrames(tf);

        Map<String, List<CandleDTO>> srCandlesMap = new LinkedHashMap<>();
        for (String srTf : srTfOrder) {
            List<CandleDTO> fullList = srTf.equals(tf)
                    ? tfCandles
                    : getRequestCandles(memo, name, symbol, exchange, srTf);
            if (!fullList.isEmpty()) {
                List<CandleDTO> srSlice = isPositional
                        ? fullList
                        : filterRecentSessions(fullList, INTRADAY_SESSION_LOOKBACK);
                if (!srSlice.isEmpty()) {
                    srCandlesMap.put(srTf, srSlice);
                }
            }
        }

        BigDecimal maxDistance = computeDynamicRange(name, symbol, exchange, tf, anchorPrice, memo);
        BigDecimal htfRefPrice = resolveHtfRefPrice(tf, tfCandles, srCandlesMap, anchorPrice, currentPrice);

        return priceActionService.analyzeHTF(
                anchorPrice, htfRefPrice, srCandlesMap, exchange, maxDistance);
    }

    private void collectMultiLevel(Map<BigDecimal, SRLevelDTO> byPrice,
                                   List<SRLevelDTO> levels,
                                   String tfLabel) {
        if (levels == null || levels.isEmpty()) return;
        SRLevelDTO lvl = levels.get(0);
        if (lvl == null || lvl.getPrice() == null) return;

        BigDecimal key = lvl.getPrice().setScale(2, RoundingMode.HALF_UP);
        SRLevelDTO existing = byPrice.get(key);
        if (existing == null) {
            lvl.setTimeFrame(tfLabel);
            byPrice.put(key, lvl);
        } else {
            existing.setTimeFrame(existing.getTimeFrame() + ", " + tfLabel);
        }
    }

    private String shortTfLabel(String tf) {
        return switch (tf) {
            case "ONE_MINUTE"     -> "1m";
            case "FIVE_MINUTE"    -> "5m";
            case "FIFTEEN_MINUTE" -> "15m";
            case "THIRTY_MINUTE"  -> "30m";
            case "ONE_HOUR"       -> "1H";
            case "ONE_DAY"        -> "1D";
            case "ONE_WEEK"       -> "1W";
            case "ONE_MONTH"      -> "1M";
            default               -> tf;
        };
    }

    // ==================== TREND-LOCKED ACTION ENGINE ====================

    private void enrichTrendWithAction(TrendDTO trend, List<CandleDTO> candles,
                                       BigDecimal px, SRLevelDTO supDto, SRLevelDTO resDto) {
        if (trend == null || px == null || px.signum() <= 0 || candles == null || candles.isEmpty()) {
            return;
        }
        SrActionPlan plan = buildActionPlan("", "", trend, candles, px, supDto, resDto);
        trend.setReason(plan.reason());
    }

    private SrActionPlan buildActionPlan(String symbol, String exchange, TrendDTO trend,
                                         List<CandleDTO> candles, BigDecimal px,
                                         SRLevelDTO supDto, SRLevelDTO resDto) {
        String allowed = (trend != null && trend.getAllowedSide() != null)
                ? trend.getAllowedSide().toUpperCase() : "NONE";
        BigDecimal sup = supDto != null ? supDto.getPrice() : null;
        BigDecimal res = resDto != null ? resDto.getPrice() : null;
        BigDecimal atr14 = computeAtr14(candles);
        BigDecimal buf = zoneBuffer(atr14, px);

        CandleDTO latestBar = candles.get(candles.size() - 1);
        long candleTs = latestBar.getTime();
        Instant now = Instant.now();

        if ("BUY".equals(allowed)) {
            BigDecimal pullbackBuy = sup != null ? sup.add(buf) : null;
            BigDecimal invalidLow  = sup != null ? sup.subtract(buf) : null;
            BigDecimal breakoutBuy = res != null ? res.add(buf) : null;

            if (invalidLow != null && px.compareTo(invalidLow) < 0) {
                return new SrActionPlan(symbol, exchange, Action.INVALIDATED, allowed, px, candleTs,
                        sup, res, buf, atr14, invalidLow, null, null, false,
                        "INVALIDATED — Strong S " + fmt(sup) + " broken (< " + fmt(invalidLow)
                                + "). Stay out; no SELL in UP trend.", now);
            }
            if (breakoutBuy != null && px.compareTo(breakoutBuy) > 0) {
                BigDecimal sl = res.subtract(buf);
                if (px.compareTo(breakoutBuy.add(buf.multiply(BigDecimal.valueOf(4)))) <= 0) {
                    boolean quality = isQualityTriggerCandle(latestBar, atr14, true);
                    return new SrActionPlan(symbol, exchange, Action.BREAKOUT_BUY, allowed, px, candleTs,
                            sup, res, buf, atr14, sl, null, null, quality,
                            "BUY NOW (Breakout > " + fmt(breakoutBuy) + ") | SL " + fmt(sl), now);
                }
                return new SrActionPlan(symbol, exchange, Action.EXTENDED, allowed, px, candleTs,
                        sup, res, buf, atr14, sl, null, null, false,
                        "BUY trend extended above Strong R " + fmt(res) + " — wait for pullback.", now);
            }
            if (sup != null && dippedIntoSupport(candles, sup, buf)
                    && px.compareTo(pullbackBuy) >= 0
                    && px.compareTo(pullbackBuy.add(buf.multiply(BigDecimal.valueOf(3)))) <= 0) {
                BigDecimal rr = computeRoomToRisk(px, invalidLow, res, true);
                boolean quality = isQualityTriggerCandle(latestBar, atr14, true);
                String tgt = res != null ? " | Target " + fmt(res) : "";
                return new SrActionPlan(symbol, exchange, Action.RECLAIM_BUY, allowed, px, candleTs,
                        sup, res, buf, atr14, invalidLow, res, rr, quality,
                        "BUY NOW (Reclaim > " + fmt(pullbackBuy) + ") | SL " + fmt(invalidLow) + tgt, now);
            }
            if (sup != null && px.compareTo(pullbackBuy) <= 0 && px.compareTo(invalidLow) >= 0) {
                String tgt = res != null ? " | Target " + fmt(res) : "";
                return new SrActionPlan(symbol, exchange, Action.ARMED_BUY, allowed, px, candleTs,
                        sup, res, buf, atr14, invalidLow, res, null, false,
                        "ARMED at Strong S " + fmt(sup) + " — BUY if LTP > " + fmt(pullbackBuy)
                                + " | SL " + fmt(invalidLow) + tgt, now);
            }
            StringBuilder sb = new StringBuilder("WAIT (BUY only) — ");
            if (pullbackBuy != null) sb.append("Buy > ").append(fmt(pullbackBuy)).append(" on pullback");
            if (pullbackBuy != null && breakoutBuy != null) sb.append(" or ");
            if (breakoutBuy != null) sb.append("Buy > ").append(fmt(breakoutBuy)).append(" on breakout");
            if (invalidLow != null)  sb.append(" | Invalid < ").append(fmt(invalidLow));
            return new SrActionPlan(symbol, exchange, Action.WAIT, allowed, px, candleTs,
                    sup, res, buf, atr14, invalidLow, res, null, false, sb.toString(), now);

        } else if ("SELL".equals(allowed)) {
            BigDecimal pullbackSell = res != null ? res.subtract(buf) : null;
            BigDecimal invalidHigh  = res != null ? res.add(buf) : null;
            BigDecimal breakoutSell = sup != null ? sup.subtract(buf) : null;

            if (invalidHigh != null && px.compareTo(invalidHigh) > 0) {
                return new SrActionPlan(symbol, exchange, Action.INVALIDATED, allowed, px, candleTs,
                        sup, res, buf, atr14, invalidHigh, null, null, false,
                        "INVALIDATED — Strong R " + fmt(res) + " broken (> " + fmt(invalidHigh)
                                + "). Stay out; no BUY in DOWN trend.", now);
            }
            if (breakoutSell != null && px.compareTo(breakoutSell) < 0) {
                BigDecimal sl = sup.add(buf);
                if (px.compareTo(breakoutSell.subtract(buf.multiply(BigDecimal.valueOf(4)))) >= 0) {
                    boolean quality = isQualityTriggerCandle(latestBar, atr14, false);
                    return new SrActionPlan(symbol, exchange, Action.BREAKDOWN_SELL, allowed, px, candleTs,
                            sup, res, buf, atr14, sl, null, null, quality,
                            "SELL NOW (Breakdown < " + fmt(breakoutSell) + ") | SL " + fmt(sl), now);
                }
                return new SrActionPlan(symbol, exchange, Action.EXTENDED, allowed, px, candleTs,
                        sup, res, buf, atr14, sl, null, null, false,
                        "SELL trend extended below Strong S " + fmt(sup) + " — wait for rally.", now);
            }
            if (res != null && ralliedIntoResistance(candles, res, buf)
                    && px.compareTo(pullbackSell) <= 0
                    && px.compareTo(pullbackSell.subtract(buf.multiply(BigDecimal.valueOf(3)))) >= 0) {
                BigDecimal rr = computeRoomToRisk(px, invalidHigh, sup, false);
                boolean quality = isQualityTriggerCandle(latestBar, atr14, false);
                String tgt = sup != null ? " | Target " + fmt(sup) : "";
                return new SrActionPlan(symbol, exchange, Action.REJECT_SELL, allowed, px, candleTs,
                        sup, res, buf, atr14, invalidHigh, sup, rr, quality,
                        "SELL NOW (Reject < " + fmt(pullbackSell) + ") | SL " + fmt(invalidHigh) + tgt, now);
            }
            if (res != null && px.compareTo(pullbackSell) >= 0 && px.compareTo(invalidHigh) <= 0) {
                String tgt = sup != null ? " | Target " + fmt(sup) : "";
                return new SrActionPlan(symbol, exchange, Action.ARMED_SELL, allowed, px, candleTs,
                        sup, res, buf, atr14, invalidHigh, sup, null, false,
                        "ARMED at Strong R " + fmt(res) + " — SELL if LTP < " + fmt(pullbackSell)
                                + " | SL " + fmt(invalidHigh) + tgt, now);
            }
            StringBuilder sb = new StringBuilder("WAIT (SELL only) — ");
            if (pullbackSell != null) sb.append("Sell < ").append(fmt(pullbackSell)).append(" on rally");
            if (pullbackSell != null && breakoutSell != null) sb.append(" or ");
            if (breakoutSell != null) sb.append("Sell < ").append(fmt(breakoutSell)).append(" on breakdown");
            if (invalidHigh != null)  sb.append(" | Invalid > ").append(fmt(invalidHigh));
            return new SrActionPlan(symbol, exchange, Action.WAIT, allowed, px, candleTs,
                    sup, res, buf, atr14, invalidHigh, sup, null, false, sb.toString(), now);
        }

        String sTxt = sup != null ? fmt(sup) : "-";
        String rTxt = res != null ? fmt(res) : "-";
        return new SrActionPlan(symbol, exchange, Action.SIDEWAYS, "NONE", px, candleTs,
                sup, res, buf, atr14, null, null, null, false,
                "SIDEWAYS — No trade. Strong S: " + sTxt + " | Strong R: " + rTxt, now);
    }

    private boolean dippedIntoSupport(List<CandleDTO> candles, BigDecimal sup, BigDecimal buf) {
        int start = Math.max(0, candles.size() - 4);
        BigDecimal zoneTop = sup.add(buf);
        BigDecimal zoneBot = sup.subtract(buf.multiply(BigDecimal.valueOf(2)));
        for (int i = start; i < candles.size(); i++) {
            BigDecimal low = candles.get(i).getLow();
            if (low != null && low.compareTo(zoneTop) <= 0 && low.compareTo(zoneBot) >= 0) {
                return true;
            }
        }
        return false;
    }

    private boolean ralliedIntoResistance(List<CandleDTO> candles, BigDecimal res, BigDecimal buf) {
        int start = Math.max(0, candles.size() - 4);
        BigDecimal zoneBot = res.subtract(buf);
        BigDecimal zoneTop = res.add(buf.multiply(BigDecimal.valueOf(2)));
        for (int i = start; i < candles.size(); i++) {
            BigDecimal high = candles.get(i).getHigh();
            if (high != null && high.compareTo(zoneBot) >= 0 && high.compareTo(zoneTop) <= 0) {
                return true;
            }
        }
        return false;
    }

    private BigDecimal computeAtr14(List<CandleDTO> candles) {
        int n = candles.size();
        int p = Math.min(14, n - 1);
        if (p <= 0) return BigDecimal.ZERO;
        double sum = 0;
        int valid = 0;
        for (int i = n - p; i < n; i++) {
            CandleDTO cur  = candles.get(i);
            CandleDTO prev = candles.get(i - 1);
            if (cur.getHigh() == null || cur.getLow() == null || prev.getClose() == null) {
                continue;
            }
            double h  = cur.getHigh().doubleValue();
            double l  = cur.getLow().doubleValue();
            double pc = prev.getClose().doubleValue();
            sum += Math.max(h - l, Math.max(Math.abs(h - pc), Math.abs(l - pc)));
            valid++;
        }
        return valid == 0
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(sum / valid).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal zoneBuffer(BigDecimal atr14, BigDecimal price) {
        BigDecimal raw = (atr14 != null ? atr14 : BigDecimal.ZERO).multiply(BigDecimal.valueOf(0.25));
        BigDecimal min = price.multiply(BigDecimal.valueOf(0.0005));
        BigDecimal max = price.multiply(BigDecimal.valueOf(0.0040));
        return raw.max(min).min(max).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal computeRoomToRisk(BigDecimal px, BigDecimal invalidation, BigDecimal target, boolean isBuy) {
        if (px == null || invalidation == null || target == null) return null;
        BigDecimal risk = isBuy ? px.subtract(invalidation) : invalidation.subtract(px);
        BigDecimal room = isBuy ? target.subtract(px)       : px.subtract(target);
        if (risk.signum() <= 0) return BigDecimal.ZERO;
        return room.divide(risk, 2, RoundingMode.HALF_UP);
    }

    private boolean isQualityTriggerCandle(CandleDTO bar, BigDecimal atr14, boolean isBuy) {
        if (bar == null || bar.getHigh() == null || bar.getLow() == null || bar.getClose() == null) {
            return false;
        }
        BigDecimal range = bar.getHigh().subtract(bar.getLow());
        if (range.signum() <= 0) return false;

        if (atr14 != null && atr14.signum() > 0
                && range.compareTo(atr14.multiply(BigDecimal.valueOf(2.5))) > 0) {
            return false;
        }

        BigDecimal midpoint = bar.getLow().add(range.multiply(BigDecimal.valueOf(0.50)));
        if (isBuy) {
            if (bar.getClose().compareTo(midpoint) < 0) return false;
            BigDecimal upperWick = bar.getHigh().subtract(bar.getClose());
            return upperWick.divide(range, 4, RoundingMode.HALF_UP)
                    .compareTo(BigDecimal.valueOf(0.40)) <= 0;
        } else {
            if (bar.getClose().compareTo(midpoint) > 0) return false;
            BigDecimal lowerWick = bar.getClose().subtract(bar.getLow());
            return lowerWick.divide(range, 4, RoundingMode.HALF_UP)
                    .compareTo(BigDecimal.valueOf(0.40)) <= 0;
        }
    }

    private String fmt(BigDecimal v) {
        return v == null ? "-" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    // ==================== STABILITY ANCHORS & SLICING ====================

    private List<CandleDTO> filterRecentSessions(List<CandleDTO> candles, int maxSessions) {
        if (candles == null || candles.isEmpty()) return Collections.emptyList();
        Set<LocalDate> dates = new LinkedHashSet<>();
        for (int i = candles.size() - 1; i >= 0; i--) {
            LocalDate d = Instant.ofEpochSecond(candles.get(i).getTime()).atZone(NSE_ZONE).toLocalDate();
            dates.add(d);
            if (dates.size() > maxSessions) {
                return candles.subList(i + 1, candles.size());
            }
        }
        return candles;
    }

    private BigDecimal resolveAnchorPrice(List<CandleDTO> chartCandles, String tf) {
        CandleDTO latest = chartCandles.get(chartCandles.size() - 1);
        if (isPositionalFrame(tf)) {
            return latest.getOpen() != null ? latest.getOpen() : latest.getClose();
        }
        LocalDate sessionDate = Instant.ofEpochSecond(latest.getTime()).atZone(NSE_ZONE).toLocalDate();
        for (int i = chartCandles.size() - 1; i >= 0; i--) {
            LocalDate d = Instant.ofEpochSecond(chartCandles.get(i).getTime()).atZone(NSE_ZONE).toLocalDate();
            if (!d.equals(sessionDate)) {
                CandleDTO firstOfSession = chartCandles.get(i + 1);
                return firstOfSession.getOpen() != null ? firstOfSession.getOpen() : firstOfSession.getClose();
            }
        }
        CandleDTO first = chartCandles.get(0);
        return first.getOpen() != null ? first.getOpen() : first.getClose();
    }

    private BigDecimal resolveHtfRefPrice(String tf, List<CandleDTO> chartCandles,
                                          Map<String, List<CandleDTO>> srCandlesMap,
                                          BigDecimal anchorPrice, BigDecimal currentPrice) {
        if (isPositionalFrame(tf) || "ONE_HOUR".equals(tf)) {
            return currentPrice;
        }
        LocalDate sessionDate = Instant.ofEpochSecond(chartCandles.get(chartCandles.size() - 1).getTime())
                .atZone(NSE_ZONE).toLocalDate();

        BigDecimal ref = null;
        for (Map.Entry<String, List<CandleDTO>> e : srCandlesMap.entrySet()) {
            List<CandleDTO> list = e.getValue();
            if (list == null || list.isEmpty()) continue;

            CandleDTO lastBar = list.get(list.size() - 1);
            LocalDate barDate = Instant.ofEpochSecond(lastBar.getTime()).atZone(NSE_ZONE).toLocalDate();
            if (barDate.equals(sessionDate) && lastBar.getClose() != null && lastBar.getClose().signum() > 0) {
                ref = lastBar.getClose();
            }
        }
        return ref != null ? ref : anchorPrice;
    }

    // ==================== MODE & INTRADAY-ONLY S/R CASCADE ====================

    private boolean isPositionalFrame(String tf) {
        return "ONE_DAY".equals(tf) || "ONE_WEEK".equals(tf) || "ONE_MONTH".equals(tf);
    }

    private List<String> resolveSrTimeFrames(String tf) {
        return switch (tf) {
            case "ONE_MINUTE"     -> List.of("FIFTEEN_MINUTE", "FIVE_MINUTE");
            case "FIVE_MINUTE"    -> List.of("ONE_HOUR", "FIFTEEN_MINUTE");
            case "FIFTEEN_MINUTE" -> List.of("ONE_HOUR", "FIFTEEN_MINUTE");
            case "THIRTY_MINUTE"  -> List.of("ONE_HOUR", "THIRTY_MINUTE");
            case "ONE_HOUR"       -> List.of("ONE_HOUR");
            case "ONE_DAY"        -> List.of("ONE_WEEK", "ONE_DAY");
            case "ONE_WEEK"       -> List.of("ONE_MONTH", "ONE_WEEK");
            case "ONE_MONTH"      -> List.of("ONE_MONTH");
            default               -> List.of("ONE_HOUR", "FIFTEEN_MINUTE");
        };
    }

    private BigDecimal computeDynamicRange(String name, String symbol, String exchange,
                                           String tf, BigDecimal anchorPrice,
                                           Map<String, List<CandleDTO>> memo) {
        List<CandleDTO> base;
        int period;
        boolean positional = isPositionalFrame(tf);

        if ("ONE_WEEK".equals(tf) || "ONE_MONTH".equals(tf)) {
            base   = getRequestCandles(memo, name, symbol, exchange, "ONE_MONTH");
            period = AWR_AMR_PERIOD;
        } else if ("ONE_DAY".equals(tf)) {
            base   = getRequestCandles(memo, name, symbol, exchange, "ONE_WEEK");
            period = AWR_AMR_PERIOD;
        } else {
            base   = getRequestCandles(memo, name, symbol, exchange, "ONE_DAY");
            period = ADR_PERIOD;
        }

        BigDecimal multiplier = positional ? POSITIONAL_RANGE_MULTIPLIER : INTRADAY_RANGE_MULTIPLIER;
        BigDecimal avgRange   = averageRange(base, period);
        if (avgRange.signum() > 0) {
            return avgRange.multiply(multiplier).setScale(2, RoundingMode.HALF_UP);
        }
        return anchorPrice.multiply(positional
                ? BigDecimal.valueOf(0.06)
                : BigDecimal.valueOf(0.005));
    }

    private BigDecimal averageRange(List<CandleDTO> candles, int period) {
        if (candles == null || candles.isEmpty()) return BigDecimal.ZERO;
        int n = candles.size();
        int count = Math.min(period, n);
        BigDecimal sum = BigDecimal.ZERO;
        int valid = 0;

        for (int i = n - count; i < n; i++) {
            CandleDTO c = candles.get(i);
            if (c.getHigh() != null && c.getLow() != null) {
                sum = sum.add(c.getHigh().subtract(c.getLow()));
                valid++;
            }
        }
        return valid == 0
                ? BigDecimal.ZERO
                : sum.divide(BigDecimal.valueOf(valid), 4, RoundingMode.HALF_UP);
    }

    // ==================== CANDLE FETCHING (WITH CandleCache) ====================

    private List<CandleDTO> getRequestCandles(Map<String, List<CandleDTO>> memo,
                                              String name, String symbol, String exchange, String tf) {
        if (memo.containsKey(tf)) {
            return memo.get(tf);
        }
        List<CandleDTO> result;
        if ("ONE_WEEK".equals(tf)) {
            result = aggregateWeekly(getRequestCandles(memo, name, symbol, exchange, "ONE_DAY"));
        } else if ("ONE_MONTH".equals(tf)) {
            result = aggregateMonthly(getRequestCandles(memo, name, symbol, exchange, "ONE_DAY"));
        } else {
            result = fetchDirectCandles(name, symbol, exchange, tf);
        }
        memo.put(tf, result);
        return result;
    }

    private List<CandleDTO> fetchDirectCandles(String name, String symbol, String exchange, String tf) {
        CandleRequestDto req = getCandleTiming(tf, exchange);
        req.setName(name);
        List<PricesIndex> raw = getCandleData(req, name, symbol);
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        return toCandleList(dedupe(raw));
    }

    public List<PricesIndex> getCandleData(CandleRequestDto candleRequestDto, String name, String symbol) {
        Indexes indexes = indexesRepo.findByNameAndSymbol(name, symbol);
        if (indexes == null) return Collections.emptyList();

        String tf       = candleRequestDto.getTimeFrame();
        String cacheKey = CandleCache.cacheKey(name, symbol, tf);
        List<PricesIndex> cached = candleCache.get(cacheKey);

        long now = System.currentTimeMillis();
        boolean sameToDate  = Objects.equals(candleRequestDto.getToDate(), lastFetchedToDate.get(cacheKey));
        boolean freshEnough = (now - lastFetchedAt.getOrDefault(cacheKey, 0L)) < minRefreshMs(tf);

        if (cached != null && !cached.isEmpty() && sameToDate && freshEnough) {
            return cached;
        }

        chartService.readCandle(
                indexes, candleRequestDto.getType(), false,
                tf, name,
                candleRequestDto.getFromDate(), candleRequestDto.getToDate(), name
        );
        lastFetchedToDate.put(cacheKey, candleRequestDto.getToDate());
        lastFetchedAt.put(cacheKey, now);
        return candleCache.get(cacheKey);
    }

    private long minRefreshMs(String tf) {
        return switch (tf.toUpperCase()) {
            case "ONE_MINUTE"     -> 30_000L;
            case "FIVE_MINUTE"    -> 60_000L;
            case "FIFTEEN_MINUTE" -> 180_000L;
            case "THIRTY_MINUTE"  -> 300_000L;
            case "ONE_HOUR"       -> 300_000L;
            default               -> 900_000L;
        };
    }

    // ==================== IN-MEMORY 1W & 1M AGGREGATION ====================

    private List<CandleDTO> aggregateWeekly(List<CandleDTO> daily) {
        if (daily == null || daily.isEmpty()) return Collections.emptyList();
        Map<String, CandleDTO> grouped = new LinkedHashMap<>();

        for (CandleDTO c : daily) {
            LocalDate d = Instant.ofEpochSecond(c.getTime()).atZone(NSE_ZONE).toLocalDate();
            String key = d.get(WeekFields.ISO.weekBasedYear()) + "-W"
                    + String.format("%02d", d.get(WeekFields.ISO.weekOfWeekBasedYear()));
            mergeCandle(grouped, key, c);
        }
        return new ArrayList<>(grouped.values());
    }

    private List<CandleDTO> aggregateMonthly(List<CandleDTO> daily) {
        if (daily == null || daily.isEmpty()) return Collections.emptyList();
        Map<YearMonth, CandleDTO> grouped = new LinkedHashMap<>();

        for (CandleDTO c : daily) {
            YearMonth key = YearMonth.from(Instant.ofEpochSecond(c.getTime()).atZone(NSE_ZONE).toLocalDate());
            mergeCandle(grouped, key, c);
        }
        return new ArrayList<>(grouped.values());
    }

    private <K> void mergeCandle(Map<K, CandleDTO> grouped, K key, CandleDTO c) {
        CandleDTO acc = grouped.get(key);
        if (acc == null) {
            CandleDTO copy = new CandleDTO();
            copy.setTime(c.getTime());
            copy.setOpen(c.getOpen());
            copy.setHigh(c.getHigh());
            copy.setLow(c.getLow());
            copy.setClose(c.getClose());
            copy.setVolume(Optional.ofNullable(c.getVolume()).orElse(BigDecimal.ZERO));
            grouped.put(key, copy);
        } else {
            if (c.getHigh() != null && (acc.getHigh() == null || c.getHigh().compareTo(acc.getHigh()) > 0)) {
                acc.setHigh(c.getHigh());
            }
            if (c.getLow() != null && (acc.getLow() == null || c.getLow().compareTo(acc.getLow()) < 0)) {
                acc.setLow(c.getLow());
            }
            if (c.getClose() != null) {
                acc.setClose(c.getClose());
            }
            BigDecimal addVol = Optional.ofNullable(c.getVolume()).orElse(BigDecimal.ZERO);
            acc.setVolume(Optional.ofNullable(acc.getVolume()).orElse(BigDecimal.ZERO).add(addVol));
        }
    }

    // ==================== TIMING HELPERS ====================

    private LocalDateTime getLastValidCandleCloseForMarket(TimeFrame tf, TimeFrame.Market market) {
        if (market == TimeFrame.Market.NSE) {
            return getLastValidCandleClose(tf);
        }
        LocalDateTime now         = LocalDateTime.now(NSE_ZONE);
        LocalTime     marketOpen  = LocalTime.of(9, 0);
        LocalTime     marketClose = LocalTime.of(23, 30);

        if (tf == TimeFrame.ONE_DAY) {
            return now.toLocalTime().isBefore(marketClose)
                    ? LocalDate.now(NSE_ZONE).minusDays(1).atTime(marketClose)
                    : LocalDate.now(NSE_ZONE).atTime(marketClose);
        }
        if (now.toLocalTime().isBefore(marketOpen)) return LocalDate.now(NSE_ZONE).minusDays(1).atTime(marketClose);
        if (now.toLocalTime().isAfter(marketClose)) return LocalDate.now(NSE_ZONE).atTime(marketClose);

        int           interval    = tf.getCandleMinutes();
        LocalDateTime marketStart = LocalDate.now(NSE_ZONE).atTime(marketOpen);
        long          completed   = (ChronoUnit.MINUTES.between(marketStart, now) / interval) * interval;
        return marketStart.plusMinutes(completed);
    }

    private static LocalDateTime getLastValidCandleClose(TimeFrame tf) {
        LocalDateTime now         = LocalDateTime.now(NSE_ZONE);
        LocalTime     marketOpen  = LocalTime.of(9, 15);
        LocalTime     marketClose = LocalTime.of(15, 30);

        if (tf == TimeFrame.ONE_DAY) {
            return now.toLocalTime().isBefore(marketClose)
                    ? LocalDate.now(NSE_ZONE).minusDays(1).atTime(15, 30)
                    : LocalDate.now(NSE_ZONE).atTime(15, 30);
        }
        if (now.toLocalTime().isBefore(marketOpen)) return LocalDate.now(NSE_ZONE).minusDays(1).atTime(15, 30);
        if (now.toLocalTime().isAfter(marketClose)) return LocalDate.now(NSE_ZONE).atTime(15, 30);

        int           interval    = tf.getCandleMinutes();
        LocalDateTime marketStart = LocalDate.now(NSE_ZONE).atTime(marketOpen);
        long          completed   = (ChronoUnit.MINUTES.between(marketStart, now) / interval) * interval;
        return marketStart.plusMinutes(completed);
    }

    public CandleRequestDto getCandleTiming(String timeFrame, String exchange) {
        CandleRequestDto candle   = new CandleRequestDto();
        TimeFrame        selected = TimeFrame.valueOf(timeFrame);
        TimeFrame.Market market   = mapExchangeToMarket(exchange);

        LocalDateTime toDateTime   = getLastValidCandleCloseForMarket(selected, market);
        LocalDateTime fromDateTime = toDateTime.minusDays(selected.getBestDays(market));

        candle.setFromDate(fromDateTime.format(FORMATTER));
        candle.setToDate(toDateTime.format(FORMATTER));
        candle.setTimeFrame(timeFrame);
        candle.setType(exchange);
        return candle;
    }

    private TimeFrame.Market mapExchangeToMarket(String exchange) {
        return "MCX".equalsIgnoreCase(exchange) ? TimeFrame.Market.MCX : TimeFrame.Market.NSE;
    }

    // ==================== HELPERS ====================

    private String resolveExchange(Strategy strategy, String name) {
        if (strategy != null && strategy.getExchange() != null && !strategy.getExchange().isBlank()) {
            return strategy.getExchange().trim().toUpperCase();
        }
        return getExchange(name);
    }

    public String getExchange(String input) {
        if (input == null) return "MCX";
        return switch (input.trim().toUpperCase()) {
            case "NIFTY", "BANKNIFTY", "FINNIFTY", "MIDCPNIFTY" -> "NFO";
            case "SENSEX", "BANKEX"                             -> "BFO";
            default                                             -> "MCX";
        };
    }

    private List<CandleDTO> toCandleList(List<PricesIndex> pricesList) {
        return pricesList.stream().map(p -> {
            CandleDTO c = new CandleDTO();
            c.setTime(Instant.parse(p.getTimestamp()).atZone(NSE_ZONE).toEpochSecond());
            c.setOpen(p.getOpen());
            c.setHigh(p.getHigh());
            c.setLow(p.getLow());
            c.setClose(p.getClose());
            c.setVolume(Optional.ofNullable(p.getVolume()).orElse(BigDecimal.ZERO));
            return c;
        }).collect(Collectors.toList());
    }

    private List<PricesIndex> dedupe(List<PricesIndex> in) {
        if (in == null || in.isEmpty()) return Collections.emptyList();
        Map<Instant, PricesIndex> m = new TreeMap<>();
        for (PricesIndex p : in) {
            if (p == null || p.getTimestamp() == null) continue;
            Instant key = Instant.parse(p.getTimestamp());
            PricesIndex old = m.get(key);
            boolean hasVol   = p.getVolume() != null && p.getVolume().signum() > 0;
            boolean oldNoVol = old == null || old.getVolume() == null || old.getVolume().signum() == 0;
            if (old == null || (hasVol && oldNoVol)) m.put(key, p);
        }
        return new ArrayList<>(m.values());
    }
}
