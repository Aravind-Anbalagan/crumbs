package com.crumbs.trade.stockengine;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.entity.Futures;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.entity.Indicator;
import com.crumbs.trade.entity.NIFTY500;
import com.crumbs.trade.repo.FuturesRepo;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.repo.IndicatorRepo;
import com.crumbs.trade.repo.Nifty500Repo;
import com.crumbs.trade.repo.NiftyRepo;
import com.crumbs.trade.repo.StrategyRepo;
import com.crumbs.trade.service.PredictionService;
import com.crumbs.trade.utility.NSEWorkingDays;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class StockMarketDataEngine {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String EXCHANGE = "NSE";
    private static final String NIFTY_50_NAME = "NIFTY 50";
    private static final String NIFTY_50_TOKEN = "99926000";

    // /market/v1/quote: 50 tokens/batch, ~5.5 req/sec (under 10 req/sec cap)
    private static final int QUOTE_BATCH_SIZE = 50;
    private static final long QUOTE_BATCH_DELAY_MS = 180L;

    // Conservative pacing for one-time/gap getCandleData seeding + circuit breaker
    private static final long SEED_CANDLE_DELAY_MS = 600L;
    private static final int SEED_MAX_RETRIES = 3;
    private static final long SEED_RETRY_BASE_MS = 3000L;
    private static final int MAX_CONSECUTIVE_RATE_LIMITS = 5;

    private static final BigDecimal TWO = new BigDecimal("2");
    private static final BigDecimal THREE = new BigDecimal("3");
    private static final BigDecimal NINE = new BigDecimal("9");
    private static final BigDecimal THIRTEEN = new BigDecimal("13");
    private static final BigDecimal FOURTEEN = new BigDecimal("14");
    private static final BigDecimal TWENTY = new BigDecimal("20");
    private static final BigDecimal FIFTY = new BigDecimal("50");
    private static final BigDecimal HUNDRED = new BigDecimal("100");

    private final AngelOne angelOne;
    private final PredictionService predictionService;
    private final Nifty500Repo nifty500Repo;
    private final NiftyRepo niftyRepo;
    private final IndexesRepo indexesRepo;
    private final FuturesRepo futuresRepo;
    private final IndicatorRepo indicatorRepo;
    private final StrategyRepo strategyRepo;
    private final StockDailyStateRepo stateRepo;
    private final TransactionTemplate transactionTemplate;

    // Shared in-memory snapshot cache (consumed by FuturesStrategy, Screener UI & AdvisoryEngine)
    private final Map<String, StockSnapshot> latestSnapshots = new ConcurrentHashMap<>();

    // Prevents concurrent quote-refresh passes across schedulers & manual UI clicks
    private final ReentrantLock refreshLock = new ReentrantLock();
    private volatile Instant lastRefreshCompletedAt = Instant.EPOCH;

    // Cached deduplicated symbol list for chart dropdown & screener search
    private volatile List<SymbolOption> cachedSymbolOptions = Collections.emptyList();

    public record RefreshResult(
            SmartConnect session,
            Map<String, StockSnapshot> snapshots,
            Map<String, Indexes> indexByName
    ) {}

    public record SymbolOption(
            String symbol,
            String sector,
            boolean fno,
            String exchange,
            String source // "STRATEGY" | "EQUITY"
    ) {}

    private record RawQuote(
            BigDecimal ltp, BigDecimal open, BigDecimal high, BigDecimal low,
            BigDecimal prevClose, BigDecimal avgPrice, long tradeVolume
    ) {}

    private record CandleFetchResult(JSONArray candles, boolean rateLimited) {}

    private record StResult(
            BigDecimal value, String signal, BigDecimal atr10,
            BigDecimal finalUpper, BigDecimal finalLower, boolean uptrend
    ) {}

    private record RsiResult(BigDecimal rsi, BigDecimal avgGain, BigDecimal avgLoss) {}

    // =========================================================================
    // PUBLIC READ API FOR CONSUMERS (Futures, Advisory, Screener, SR Chart)
    // =========================================================================

    public Optional<StockSnapshot> getSnapshot(String symbol) {
        if (symbol == null) return Optional.empty();
        return Optional.ofNullable(latestSnapshots.get(symbol.trim().toUpperCase()));
    }

    public Map<String, StockSnapshot> getAllSnapshots() {
        return Collections.unmodifiableMap(latestSnapshots);
    }

    /**
     * Ensures in-memory snapshots are populated and newer than {@code maxAge}.
     * Zero API calls when UnifiedStockScheduler has just refreshed; self-heals if stale or cold.
     */
    public void ensureFreshSnapshots(Duration maxAge) {
        if (isCacheFresh(maxAge)) {
            return;
        }
        refreshLock.lock();
        try {
            if (isCacheFresh(maxAge)) {
                return;
            }
            log.info("🔄 [STOCK ENGINE] Snapshots stale or empty (age > {}s). Triggering shared refresh...",
                    maxAge.toSeconds());
            refreshUnified(true, false);
        } finally {
            refreshLock.unlock();
        }
    }

    private boolean isCacheFresh(Duration maxAge) {
        return !latestSnapshots.isEmpty()
                && Duration.between(lastRefreshCompletedAt, Instant.now()).compareTo(maxAge) < 0;
    }

    /**
     * Returns live in-memory snapshots if available; otherwise reconstructs from Postgres
     * (`indicator` + `stock_daily_state` + `futures`) so the UI never loads empty after restart.
     */
    public Collection<StockSnapshot> getSnapshotsOrLoadFromDb() {
        if (!latestSnapshots.isEmpty()) {
            return latestSnapshots.values().stream()
                    .filter(s -> !NIFTY_50_NAME.equalsIgnoreCase(s.symbol()))
                    .toList();
        }

        List<Indicator> indicators = indicatorRepo.findAll();
        if (indicators.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, StockDailyState> stateMap = stateRepo.findAll().stream()
                .filter(s -> s.getSymbol() != null)
                .collect(Collectors.toMap(StockDailyState::getSymbol, Function.identity(), (a, b) -> a));

        Map<String, Futures> futuresMap = futuresRepo.findAll().stream()
                .filter(f -> f.getName() != null)
                .collect(Collectors.toMap(Futures::getName, Function.identity(), (a, b) -> a));

        List<StockSnapshot> rebuilt = new ArrayList<>(indicators.size());
        for (Indicator ind : indicators) {
            if (ind.getName() == null || NIFTY_50_NAME.equalsIgnoreCase(ind.getName())) continue;

            StockDailyState st = stateMap.get(ind.getName());
            Futures fut = futuresMap.get(ind.getName());

            BigDecimal pivot = st != null ? st.getPivot() : parseBigDecimalSafe(ind.getPivot());
            rebuilt.add(new StockSnapshot(
                    ind.getName(),
                    ind.getTradingSymbol(),
                    ind.getToken(),
                    ind.getExchange(),
                    ind.getSector() != null ? ind.getSector() : "Unknown",
                    "Y".equalsIgnoreCase(ind.getOptions()),
                    ind.getCurrentPrice(),
                    ind.getOpenPrice(),
                    null,
                    null,
                    ind.getPrevdaycloseprice(),
                    parseLongSafe(ind.getVolume()),
                    fut != null ? fut.getExpiryHigh() : null,
                    fut != null ? fut.getExpiryLow() : null,
                    fut != null ? fut.getExpiryClose() : null,
                    ind.getMovingavg20(),
                    ind.getMovingavg50(),
                    ind.getAvgrange(),
                    ind.getCombineSignal() != null ? ind.getCombineSignal() : "CHOP",
                    ind.getDailyRSI(),
                    pivot,
                    st != null ? st.getCprBc() : null,
                    st != null ? st.getCprTc() : null,
                    st != null ? st.getR1() : null,
                    st != null ? st.getS1() : null,
                    ind.getCprflag(),
                    ind.getSuperTrendDaily(),
                    ind.getSuperTrendSignalDaily(),
                    ind.getVwapDaily(),
                    ind.getVwapSignalDaily(),
                    ind.getModifiedDate() != null ? ind.getModifiedDate() : ind.getExecutedDate()
            ));
        }
        return rebuilt;
    }

    // =========================================================================
    // UNIQUE SYMBOL LIST & SHARED NSE -EQ RESOLVER (For Chart Dropdown & UI)
    // =========================================================================

    public List<SymbolOption> getUniqueSymbols(String query, int limit) {
        List<SymbolOption> all = cachedSymbolOptions;
        if (all.isEmpty()) {
            all = refreshSymbolCache();
        }

        if (query == null || query.isBlank()) {
            return (limit > 0 && limit < all.size()) ? all.subList(0, limit) : all;
        }

        String q = query.trim().toUpperCase();
        return all.stream()
                .filter(o -> o.symbol().contains(q)
                        || (o.sector() != null && o.sector().toUpperCase().contains(q)))
                .sorted(Comparator
                        .comparing((SymbolOption o) -> !o.symbol().startsWith(q))
                        .thenComparing(SymbolOption::symbol))
                .limit(limit > 0 ? limit : all.size())
                .toList();
    }

    public synchronized List<SymbolOption> refreshSymbolCache() {
        Set<String> fnoSymbols = niftyRepo.getAllNames().stream()
                .filter(s -> s != null && !s.isBlank())
                .map(s -> s.trim().toUpperCase())
                .collect(Collectors.toSet());

        Map<String, String> sectorMap = nifty500Repo.findAll().stream()
                .filter(n -> n.getName() != null && !n.getName().isBlank())
                .collect(Collectors.toMap(
                        n -> n.getName().trim().toUpperCase(),
                        n -> (n.getSector() != null && !n.getSector().isBlank()) ? n.getSector().trim() : "Equity",
                        (a, b) -> a
                ));

        Map<String, SymbolOption> unique = new TreeMap<>();

        // 1. NIFTY 500 stocks (with sectors)
        sectorMap.forEach((sym, sector) ->
                unique.put(sym, new SymbolOption(sym, sector, fnoSymbols.contains(sym), EXCHANGE, "EQUITY"))
        );

        // 2. F&O stocks (NiftyRepo)
        fnoSymbols.forEach(sym ->
                unique.putIfAbsent(sym, new SymbolOption(sym, "F&O", true, EXCHANGE, "EQUITY"))
        );

        // 3. Futures universe (excluding NIFTY 50 index)
        futuresRepo.findAll().stream()
                .map(Futures::getName)
                .filter(s -> s != null && !s.isBlank() && !NIFTY_50_NAME.equalsIgnoreCase(s.trim()))
                .map(s -> s.trim().toUpperCase())
                .forEach(sym ->
                        unique.putIfAbsent(sym, new SymbolOption(sym, "Futures", fnoSymbols.contains(sym), EXCHANGE, "EQUITY"))
                );

        // 4. Existing Indicator table fallback
        indicatorRepo.findAll().stream()
                .filter(i -> i.getName() != null && !i.getName().isBlank()
                        && !NIFTY_50_NAME.equalsIgnoreCase(i.getName().trim()))
                .forEach(i -> {
                    String sym = i.getName().trim().toUpperCase();
                    String sector = (i.getSector() != null && !i.getSector().isBlank()) ? i.getSector().trim() : "Equity";
                    boolean isFno = "Y".equalsIgnoreCase(i.getOptions()) || fnoSymbols.contains(sym);
                    unique.putIfAbsent(sym, new SymbolOption(sym, sector, isFno, EXCHANGE, "EQUITY"));
                });

        // 5. Pinned Strategy instruments (NIFTY, CRUDEOIL, etc.)
        strategyRepo.findAll().stream()
                .filter(s -> s.getName() != null && !s.getName().isBlank())
                .filter(s -> s.getTradingsymbol() != null && !s.getTradingsymbol().isBlank())
                .filter(s -> s.getToken() != null && !s.getToken().isBlank())
                .filter(s -> !"NIFTY_INDEX".equalsIgnoreCase(s.getName().trim()))
                .forEach(s -> {
                    String sym = s.getName().trim().toUpperCase();
                    String exch = (s.getExchange() != null && !s.getExchange().isBlank())
                            ? s.getExchange().trim().toUpperCase() : "NFO";
                    unique.put(sym, new SymbolOption(sym, exch, false, exch, "STRATEGY"));
                });

        List<SymbolOption> sorted = unique.values().stream()
                .sorted(Comparator
                        .comparing((SymbolOption o) -> !"STRATEGY".equals(o.source()))
                        .thenComparing(SymbolOption::symbol))
                .toList();

        cachedSymbolOptions = sorted;
        log.info("📋 [STOCK ENGINE] Cached {} unique symbols for dropdown & screener.", sorted.size());
        return sorted;
    }

    public Indexes resolveEquityIndex(String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        String key = rawName.trim().toUpperCase();

        Indexes idx = indexesRepo.findByNameAndSymbolAndExchange(key, key + "-EQ", EXCHANGE);
        if (idx != null) return idx;

        idx = indexesRepo.findBySymbol(key);
        if (idx != null) return idx;

        List<Indexes> matches = indexesRepo.findByNameInAndExchange(List.of(key), EXCHANGE);
        return matches.stream()
                .filter(i -> i.getSymbol() != null && i.getSymbol().endsWith("-EQ"))
                .findFirst()
                .orElse(matches.isEmpty() ? null : matches.get(0));
    }

    // =========================================================================
    // PHASE 0 (08:45 AM): SEED ONLY MISSING OR STALE SYMBOLS
    // =========================================================================

    public int seedMissingOrStaleBaselines() {
        refreshSymbolCache();

        LocalDate today = LocalDate.now(IST);
        LocalDate expectedPrevTradingDay = NSEWorkingDays.getLastWorkingDay(today.minusDays(1));

        Set<String> universe = resolveStockUniverse();
        Map<String, StockDailyState> existingStates = stateRepo.findAll().stream()
                .filter(s -> s.getSymbol() != null)
                .collect(Collectors.toMap(StockDailyState::getSymbol, Function.identity(), (a, b) -> a));

        List<String> toSeed = universe.stream()
                .filter(sym -> !NIFTY_50_NAME.equals(sym))
                .filter(sym -> {
                    StockDailyState s = existingStates.get(sym);
                    return s == null || s.getLastRolledDate() == null
                            || s.getLastRolledDate().isBefore(expectedPrevTradingDay);
                })
                .sorted()
                .toList();

        if (toSeed.isEmpty()) {
            log.info("✅ [STOCK ENGINE] All {} stocks already rolled through {}. 0 historical API calls needed.",
                    universe.size(), expectedPrevTradingDay);
            return 0;
        }

        log.info("🌱 [STOCK ENGINE] Seeding {}/{} missing or stale stocks (expected prev day: {})...",
                toSeed.size(), universe.size(), expectedPrevTradingDay);

        SmartConnect sc = angelOne.signIn();
        if (sc == null) {
            log.error("🛑 [STOCK ENGINE] SmartConnect sign-in failed during seeding.");
            return 0;
        }

        Map<String, Indexes> indexByName = buildIndexMap(toSeed);
        List<StockDailyState> batchSave = new ArrayList<>();
        int seededCount = 0;
        int consecutiveRateLimits = 0;

        for (String symbol : toSeed) {
            if (Thread.currentThread().isInterrupted()) {
                log.warn("⚠️ [STOCK ENGINE] Seeding interrupted after {} symbols.", seededCount);
                break;
            }

            Indexes idx = indexByName.get(symbol);
            if (idx == null) continue;

            CandleFetchResult fetched = fetchDailyCandles(sc, idx, expectedPrevTradingDay);

            if (fetched.rateLimited()) {
                consecutiveRateLimits++;
                if (consecutiveRateLimits >= MAX_CONSECUTIVE_RATE_LIMITS) {
                    log.error("🛑 [STOCK ENGINE] Circuit breaker tripped after {} consecutive getCandleData rate limits. Saving {} seeded symbols and stopping.",
                            consecutiveRateLimits, seededCount);
                    break;
                }
                continue;
            }

            consecutiveRateLimits = 0;
            JSONArray candles = fetched.candles();
            if (candles == null || candles.length() < 50) continue;

            StockDailyState state = buildStateFromCandles(symbol, expectedPrevTradingDay, candles);
            if (state != null) {
                batchSave.add(state);
                seededCount++;
            }

            if (batchSave.size() >= 50) {
                stateRepo.saveAll(batchSave);
                batchSave.clear();
            }
        }

        if (!batchSave.isEmpty()) {
            stateRepo.saveAll(batchSave);
        }

        log.info("✅ [STOCK ENGINE] Baseline seeding complete: {}/{} symbols saved.", seededCount, toSeed.size());
        return seededCount;
    }

    // =========================================================================
    // HOURLY / EOD EXECUTION: SINGLE BATCH QUOTE FETCH -> SNAPSHOTS -> OUTPUTS
    // No outer @Transactional: DB connections are NEVER held across broker HTTP I/O.
    // =========================================================================

    public List<StockSnapshot> refreshAllSnapshots(boolean rollForwardEod) {
        return new ArrayList<>(refreshUnified(true, rollForwardEod).snapshots().values());
    }

    /**
     * Single market-data pass serving NIFTY 500 `indicator`, `FuturesStrategyService`, and `AdvisoryEngineService`.
     */
    public RefreshResult refreshUnified(boolean updateIndicatorTable, boolean rollForwardEod) {
        refreshLock.lock();
        try {
            long startMs = System.currentTimeMillis();
            LocalDate today = LocalDate.now(IST);
            LocalDateTime now = LocalDateTime.now(IST);

            Set<String> universe = resolveStockUniverse();
            if (universe.isEmpty()) {
                log.warn("⚠️ [STOCK ENGINE] Empty stock universe. Skipping refresh.");
                return new RefreshResult(null, Collections.emptyMap(), Collections.emptyMap());
            }

            Map<String, Indexes> indexByName = buildIndexMap(universe);
            List<String> tokens = indexByName.values().stream()
                    .map(Indexes::getToken)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();

            // 1. Network I/O OUTSIDE any DB transaction (0 Hikari connections held)
            SmartConnect sc = angelOne.signIn();
            if (sc == null) {
                log.error("🛑 [STOCK ENGINE] SmartConnect sign-in failed.");
                return new RefreshResult(null, Collections.emptyMap(), Collections.emptyMap());
            }

            Map<String, RawQuote> quoteByToken = fetchFullQuotesBatch(sc, tokens);

            // 2. Bulk-load supporting DB metadata (fast short reads)
            Map<String, StockDailyState> stateMap = stateRepo.findAll().stream()
                    .filter(s -> s.getSymbol() != null)
                    .collect(Collectors.toMap(StockDailyState::getSymbol, Function.identity(), (a, b) -> a));

            Map<String, Futures> futuresMap = futuresRepo.findAll().stream()
                    .filter(f -> f.getName() != null)
                    .collect(Collectors.toMap(Futures::getName, Function.identity(), (a, b) -> a));

            Map<String, String> sectorMap = nifty500Repo.findAll().stream()
                    .filter(n -> n.getName() != null)
                    .collect(Collectors.toMap(
                            NIFTY500::getName,
                            n -> n.getSector() != null ? n.getSector() : "Unknown",
                            (a, b) -> a
                    ));

            Set<String> fnoSymbols = niftyRepo.getAllNames().stream()
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            Map<String, Indicator> existingIndicators = updateIndicatorTable
                    ? indicatorRepo.findAll().stream()
                    .filter(i -> i.getName() != null)
                    .collect(Collectors.toMap(Indicator::getName, Function.identity(), (a, b) -> a))
                    : Collections.emptyMap();

            Map<String, StockSnapshot> snapshotMap = new LinkedHashMap<>(universe.size());
            List<Indicator> indicatorsToSave = new ArrayList<>();
            List<StockDailyState> rolledStatesToSave = new ArrayList<>();
            int bullish = 0;
            int bearish = 0;

            for (String symbol : universe) {
                Indexes idx = indexByName.get(symbol);
                if (idx == null) continue;

                RawQuote q = quoteByToken.get(idx.getToken());
                if (q == null || q.ltp() == null || q.ltp().signum() <= 0) continue;

                BigDecimal ltp  = q.ltp();
                BigDecimal high = (q.high() != null && q.high().signum() > 0) ? q.high() : ltp;
                BigDecimal low  = (q.low()  != null && q.low().signum()  > 0) ? q.low()  : ltp;
                BigDecimal vwap = (q.avgPrice() != null && q.avgPrice().signum() > 0) ? q.avgPrice() : ltp;

                Futures fut = futuresMap.get(symbol);
                BigDecimal expHigh  = fut != null ? fut.getExpiryHigh()  : null;
                BigDecimal expLow   = fut != null ? fut.getExpiryLow()   : null;
                BigDecimal expClose = fut != null ? fut.getExpiryClose() : null;

                StockDailyState state = stateMap.get(symbol);
                List<BigDecimal> closes = (state != null) ? parseCloses(state.getLast49Closes()) : Collections.emptyList();
                boolean hasBaseline = hasValidBaseline(state, closes);

                BigDecimal ma20 = null, ma50 = null, liveAtr14 = null, rsiVal = null;
                BigDecimal pivot = null, bc = null, tc = null, r1 = null, s1 = null, stVal = null;
                String cprSignal = null, stSignal = null, trendSignal = "CHOP";
                RsiResult rsiRes = null;
                StResult stRes = null;

                if (hasBaseline) {
                    ma20 = sumTail(closes, 19).add(ltp).divide(TWENTY, 2, RoundingMode.HALF_UP);
                    ma50 = sumTail(closes, 49).add(ltp).divide(FIFTY, 2, RoundingMode.HALF_UP);
                    rsiRes = computeLiveRsi(state, ltp);
                    rsiVal = rsiRes.rsi();
                    liveAtr14 = computeLiveAtr14(state, high, low);
                    stRes = computeLiveSuperTrend(state, high, low, ltp);
                    stVal = stRes.value();
                    stSignal = stRes.signal();

                    pivot = state.getPivot();
                    bc = state.getCprBc();
                    tc = state.getCprTc();
                    r1 = state.getR1();
                    s1 = state.getS1();
                    cprSignal = (bc != null && tc != null) ? resolveCprSignal(ltp, bc, tc) : null;

                    boolean isBullish = expHigh != null
                            && ltp.compareTo(ma20) > 0
                            && ltp.compareTo(ma50) > 0
                            && ltp.compareTo(expHigh) > 0;
                    boolean isBearish = expLow != null
                            && ltp.compareTo(ma20) < 0
                            && ltp.compareTo(ma50) < 0
                            && ltp.compareTo(expLow) < 0;

                    trendSignal = isBullish ? "BULLISH" : (isBearish ? "BEARISH" : "CHOP");
                    if (isBullish) bullish++;
                    else if (isBearish) bearish++;
                }

                StockSnapshot snap = new StockSnapshot(
                        symbol, idx.getSymbol(), idx.getToken(), idx.getExchange(),
                        sectorMap.getOrDefault(symbol, "Unknown"), fnoSymbols.contains(symbol),
                        ltp, q.open(), high, low, q.prevClose(), q.tradeVolume(),
                        expHigh, expLow, expClose,
                        ma20, ma50, liveAtr14, trendSignal,
                        rsiVal, pivot, bc, tc, r1, s1, cprSignal,
                        stVal, stSignal, vwap, ltp.compareTo(vwap) >= 0 ? "ABOVE" : "BELOW",
                        now
                );

                latestSnapshots.put(symbol, snap);
                snapshotMap.put(symbol, snap);

                // Persist `indicator` row before EOD mutation so today's active Pivot/CPR are preserved
                if (updateIndicatorTable && hasBaseline && !NIFTY_50_NAME.equals(symbol)) {
                    indicatorsToSave.add(mapToIndicator(existingIndicators.get(symbol), snap));
                }

                // EOD Roll-Forward: advance baseline so tomorrow needs 0 historical API calls
                if (rollForwardEod && hasBaseline && !today.equals(state.getLastRolledDate())) {
                    rollStateForNextDay(state, closes, today, high, low, ltp, rsiRes, liveAtr14, stRes);
                    rolledStatesToSave.add(state);
                }
            }

            // 3. Short atomic DB write transaction (milliseconds, zero HTTP I/O inside)
            if (!indicatorsToSave.isEmpty() || !rolledStatesToSave.isEmpty()) {
                transactionTemplate.executeWithoutResult(status -> {
                    if (!indicatorsToSave.isEmpty()) {
                        indicatorRepo.saveAll(indicatorsToSave);
                    }
                    if (!rolledStatesToSave.isEmpty()) {
                        stateRepo.saveAll(rolledStatesToSave);
                    }
                });
                if (!rolledStatesToSave.isEmpty()) {
                    log.info("📦 [STOCK ENGINE] EOD rolled forward {} baselines for next trading day.",
                            rolledStatesToSave.size());
                }
            }

            if (!snapshotMap.isEmpty()) {
                lastRefreshCompletedAt = Instant.now();
            }

            log.info("⚡ [STOCK ENGINE] Unified refresh in {} ms | Quoted: {}/{} | IndicatorSaved: {} | Bullish: {} | Bearish: {} | EODRoll: {}",
                    System.currentTimeMillis() - startMs, snapshotMap.size(), tokens.size(),
                    indicatorsToSave.size(), bullish, bearish, rollForwardEod);
            return new RefreshResult(sc, snapshotMap, indexByName);
        } finally {
            refreshLock.unlock();
        }
    }

    // =========================================================================
    // INDICATOR TABLE MAPPING (Reuses existing `indicator` schema)
    // =========================================================================

    private Indicator mapToIndicator(Indicator existing, StockSnapshot s) {
        Indicator ind = (existing != null) ? existing : new Indicator();
        ind.setName(s.symbol());
        ind.setTradingSymbol(s.tradingSymbol());
        ind.setToken(s.token());
        ind.setExchange(s.exchange());
        ind.setSector(s.sector());
        ind.setOptions(s.fno() ? "Y" : "N");
        ind.setTradetype("DAILY");
        ind.setTimeFrame("DAILY");

        // Quote & volatility
        ind.setCurrentPrice(s.ltp());
        ind.setOpenPrice(s.open());
        ind.setPrevdaycloseprice(s.prevClose());
        ind.setAvgrange(s.atr14());
        ind.setVolume(String.valueOf(s.tradeVolume()));

        // Moving averages (exact values + numeric direction flag: 1 / 0 / -1)
        ind.setMovingavg20(s.ma20());
        ind.setMovingavg50(s.ma50());
        ind.setMovingavg20Flag(s.ma20() != null ? BigDecimal.valueOf(s.ltp().compareTo(s.ma20())) : null);
        ind.setMovingavg50Flag(s.ma50() != null ? BigDecimal.valueOf(s.ltp().compareTo(s.ma50())) : null);

        // Momentum, Pivot & CPR
        ind.setDailyRSI(s.rsi14());
        ind.setPivot(s.pivot() != null ? s.pivot().toPlainString() : null);
        ind.setCpr(s.pivot() != null
                ? String.format("BC:%s | P:%s | TC:%s", s.cprBc(), s.pivot(), s.cprTc())
                : null);
        ind.setCprflag(s.cprSignal());
        ind.setCpr1D(s.cprSignal() != null ? s.cprSignal() + " | P:" + s.pivot() : null);

        // SuperTrend & VWAP
        ind.setSuperTrendDaily(s.superTrend());
        ind.setSuperTrendSignalDaily(s.superTrendSignal());
        ind.setVwapDaily(s.vwap());
        ind.setVwapSignalDaily(s.vwapSignal());

        // Expiry anchors & 3-Pillar signal
        ind.setLastExpiryLevel(s.expiryHigh() != null && s.expiryLow() != null
                ? String.format("H:%s | L:%s | C:%s", s.expiryHigh(), s.expiryLow(), s.expiryClose())
                : null);
        ind.setDailysignal(s.trendSignal());
        ind.setCombineSignal(s.trendSignal());
        ind.setCombineReasonSummary(String.format(
                "ExpH:%s ExpL:%s | 20MA:%s 50MA:%s | P:%s (BC:%s TC:%s) | ST:%s(%s) | VWAP:%s",
                s.expiryHigh(), s.expiryLow(), s.ma20(), s.ma50(),
                s.pivot(), s.cprBc(), s.cprTc(),
                s.superTrendSignal(), s.superTrend(), s.vwap()
        ));

        if (ind.getExecutedDate() == null) {
            ind.setExecutedDate(s.capturedAt());
        }
        ind.setModifiedDate(s.capturedAt());
        return ind;
    }

    // =========================================================================
    // INCREMENTAL INDICATOR MATH & EOD ROLL-FORWARD
    // =========================================================================

    private boolean hasValidBaseline(StockDailyState s, List<BigDecimal> closes) {
        return s != null
                && closes.size() >= 49
                && s.getPrevClose() != null
                && s.getPrevAvgGain() != null
                && s.getPrevAvgLoss() != null
                && s.getPrevAtr14() != null
                && s.getPrevAtr10() != null
                && s.getPrevFinalUpper() != null
                && s.getPrevFinalLower() != null;
    }

    private void rollStateForNextDay(StockDailyState state, List<BigDecimal> closes, LocalDate today,
                                     BigDecimal high, BigDecimal low, BigDecimal close,
                                     RsiResult rsiRes, BigDecimal liveAtr14, StResult stRes) {
        List<BigDecimal> updated = new ArrayList<>(closes);
        updated.add(close.setScale(2, RoundingMode.HALF_UP));
        while (updated.size() > 49) {
            updated.remove(0);
        }

        BigDecimal pivot = high.add(low).add(close).divide(THREE, 2, RoundingMode.HALF_UP);
        BigDecimal rawBc = high.add(low).divide(TWO, 2, RoundingMode.HALF_UP);
        BigDecimal rawTc = pivot.multiply(TWO).subtract(rawBc).setScale(2, RoundingMode.HALF_UP);

        state.setLastRolledDate(today);
        state.setLast49Closes(joinCloses(updated));
        state.setPrevClose(close);
        state.setPrevAvgGain(rsiRes.avgGain());
        state.setPrevAvgLoss(rsiRes.avgLoss());
        state.setPrevAtr14(liveAtr14);
        state.setPivot(pivot);
        state.setCprTc(rawTc.max(rawBc));
        state.setCprBc(rawTc.min(rawBc));
        state.setR1(pivot.multiply(TWO).subtract(low).setScale(2, RoundingMode.HALF_UP));
        state.setS1(pivot.multiply(TWO).subtract(high).setScale(2, RoundingMode.HALF_UP));
        state.setPrevAtr10(stRes.atr10());
        state.setPrevFinalUpper(stRes.finalUpper());
        state.setPrevFinalLower(stRes.finalLower());
        state.setPrevUptrend(stRes.uptrend());
    }

    private RsiResult computeLiveRsi(StockDailyState s, BigDecimal ltp) {
        BigDecimal diff = ltp.subtract(s.getPrevClose());
        BigDecimal gain = diff.signum() > 0 ? diff : BigDecimal.ZERO;
        BigDecimal loss = diff.signum() < 0 ? diff.abs() : BigDecimal.ZERO;

        BigDecimal avgGain = s.getPrevAvgGain().multiply(THIRTEEN).add(gain).divide(FOURTEEN, 6, RoundingMode.HALF_UP);
        BigDecimal avgLoss = s.getPrevAvgLoss().multiply(THIRTEEN).add(loss).divide(FOURTEEN, 6, RoundingMode.HALF_UP);

        BigDecimal rsi;
        if (avgLoss.signum() == 0) {
            rsi = avgGain.signum() == 0 ? FIFTY.setScale(2, RoundingMode.HALF_UP) : HUNDRED;
        } else {
            BigDecimal rs = avgGain.divide(avgLoss, 6, RoundingMode.HALF_UP);
            rsi = HUNDRED.subtract(HUNDRED.divide(BigDecimal.ONE.add(rs), 2, RoundingMode.HALF_UP));
        }
        return new RsiResult(rsi, avgGain, avgLoss);
    }

    private BigDecimal computeLiveAtr14(StockDailyState s, BigDecimal high, BigDecimal low) {
        BigDecimal pc = s.getPrevClose();
        BigDecimal tr = high.subtract(low).max(high.subtract(pc).abs()).max(low.subtract(pc).abs());
        return s.getPrevAtr14().multiply(THIRTEEN).add(tr).divide(FOURTEEN, 2, RoundingMode.HALF_UP);
    }

    private StResult computeLiveSuperTrend(StockDailyState s, BigDecimal high, BigDecimal low, BigDecimal ltp) {
        BigDecimal pc = s.getPrevClose();
        BigDecimal tr = high.subtract(low).max(high.subtract(pc).abs()).max(low.subtract(pc).abs());
        BigDecimal atr10 = s.getPrevAtr10().multiply(NINE).add(tr).divide(BigDecimal.TEN, 4, RoundingMode.HALF_UP);

        BigDecimal hl2 = high.add(low).divide(TWO, 4, RoundingMode.HALF_UP);
        BigDecimal bUpper = hl2.add(THREE.multiply(atr10));
        BigDecimal bLower = hl2.subtract(THREE.multiply(atr10));

        BigDecimal fUpper = (bUpper.compareTo(s.getPrevFinalUpper()) < 0 || pc.compareTo(s.getPrevFinalUpper()) > 0)
                ? bUpper : s.getPrevFinalUpper();
        BigDecimal fLower = (bLower.compareTo(s.getPrevFinalLower()) > 0 || pc.compareTo(s.getPrevFinalLower()) < 0)
                ? bLower : s.getPrevFinalLower();

        boolean uptrend = Boolean.TRUE.equals(s.getPrevUptrend());
        if (uptrend && ltp.compareTo(fLower) < 0) uptrend = false;
        else if (!uptrend && ltp.compareTo(fUpper) > 0) uptrend = true;

        BigDecimal val = (uptrend ? fLower : fUpper).setScale(2, RoundingMode.HALF_UP);
        return new StResult(val, uptrend ? "BUY" : "SELL", atr10, fUpper, fLower, uptrend);
    }

    private String resolveCprSignal(BigDecimal ltp, BigDecimal bc, BigDecimal tc) {
        if (ltp.compareTo(tc) > 0) return "ABOVE_CPR";
        if (ltp.compareTo(bc) < 0) return "BELOW_CPR";
        return "INSIDE_CPR";
    }

    // =========================================================================
    // ONE-TIME / GAP HISTORICAL SEEDING & BATCH FULL QUOTE FETCH
    // =========================================================================

    private CandleFetchResult fetchDailyCandles(SmartConnect sc, Indexes idx, LocalDate toDate) {
        LocalDate fromDate = toDate.minusDays(115);
        long delayMs = SEED_RETRY_BASE_MS;
        boolean lastWasRateLimit = false;

        for (int attempt = 1; attempt <= SEED_MAX_RETRIES; attempt++) {
            try {
                Thread.sleep(SEED_CANDLE_DELAY_MS);

                JSONObject req = new JSONObject();
                req.put("exchange", idx.getExchange());
                req.put("symboltoken", idx.getToken());
                req.put("interval", "ONE_DAY");
                req.put("fromdate", fromDate + " 09:15");
                req.put("todate", toDate + " 15:30");

                JSONArray candles = sc.candleData(req);
                if (candles != null && candles.length() > 0) {
                    return new CandleFetchResult(candles, false);
                }
                lastWasRateLimit = false;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new CandleFetchResult(null, false);
            } catch (Exception e) {
                lastWasRateLimit = isRateLimitError(e);
                log.warn("Seed candle fetch failed for {} (attempt {}/{}, rateLimited={}): {}",
                        idx.getName(), attempt, SEED_MAX_RETRIES, lastWasRateLimit, e.getMessage());

                if (attempt == SEED_MAX_RETRIES) {
                    return new CandleFetchResult(null, lastWasRateLimit);
                }

                try {
                    Thread.sleep(lastWasRateLimit ? delayMs * 2 : delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return new CandleFetchResult(null, false);
                }
                delayMs *= 2;
            }
        }
        return new CandleFetchResult(null, lastWasRateLimit);
    }

    private StockDailyState buildStateFromCandles(String symbol, LocalDate rolledDate, JSONArray candles) {
        int n = candles.length();
        if (n < 50) return null;

        BigDecimal[] h = new BigDecimal[n];
        BigDecimal[] l = new BigDecimal[n];
        BigDecimal[] c = new BigDecimal[n];

        for (int i = 0; i < n; i++) {
            JSONArray bar = candles.getJSONArray(i);
            h[i] = bar.getBigDecimal(2);
            l[i] = bar.getBigDecimal(3);
            c[i] = bar.getBigDecimal(4);
        }

        List<BigDecimal> last49 = new ArrayList<>(49);
        for (int i = n - 49; i < n; i++) {
            last49.add(c[i].setScale(2, RoundingMode.HALF_UP));
        }

        BigDecimal yh = h[n - 1], yl = l[n - 1], yc = c[n - 1];
        BigDecimal pivot = yh.add(yl).add(yc).divide(THREE, 2, RoundingMode.HALF_UP);
        BigDecimal rawBc = yh.add(yl).divide(TWO, 2, RoundingMode.HALF_UP);
        BigDecimal rawTc = pivot.multiply(TWO).subtract(rawBc).setScale(2, RoundingMode.HALF_UP);

        BigDecimal gainSum = BigDecimal.ZERO;
        BigDecimal lossSum = BigDecimal.ZERO;
        for (int i = 1; i <= 14; i++) {
            BigDecimal diff = c[i].subtract(c[i - 1]);
            if (diff.signum() > 0) gainSum = gainSum.add(diff);
            else lossSum = lossSum.add(diff.abs());
        }
        BigDecimal avgGain = gainSum.divide(FOURTEEN, 6, RoundingMode.HALF_UP);
        BigDecimal avgLoss = lossSum.divide(FOURTEEN, 6, RoundingMode.HALF_UP);
        for (int i = 15; i < n; i++) {
            BigDecimal diff = c[i].subtract(c[i - 1]);
            avgGain = avgGain.multiply(THIRTEEN).add(diff.signum() > 0 ? diff : BigDecimal.ZERO)
                    .divide(FOURTEEN, 6, RoundingMode.HALF_UP);
            avgLoss = avgLoss.multiply(THIRTEEN).add(diff.signum() < 0 ? diff.abs() : BigDecimal.ZERO)
                    .divide(FOURTEEN, 6, RoundingMode.HALF_UP);
        }

        BigDecimal[] tr = new BigDecimal[n];
        tr[0] = h[0].subtract(l[0]);
        for (int i = 1; i < n; i++) {
            tr[i] = h[i].subtract(l[i])
                    .max(h[i].subtract(c[i - 1]).abs())
                    .max(l[i].subtract(c[i - 1]).abs());
        }

        BigDecimal tr14Sum = BigDecimal.ZERO;
        for (int i = 1; i <= 14; i++) tr14Sum = tr14Sum.add(tr[i]);
        BigDecimal atr14 = tr14Sum.divide(FOURTEEN, 4, RoundingMode.HALF_UP);
        for (int i = 15; i < n; i++) {
            atr14 = atr14.multiply(THIRTEEN).add(tr[i]).divide(FOURTEEN, 4, RoundingMode.HALF_UP);
        }

        BigDecimal tr10Sum = BigDecimal.ZERO;
        for (int i = 1; i <= 10; i++) tr10Sum = tr10Sum.add(tr[i]);
        BigDecimal atr10 = tr10Sum.divide(BigDecimal.TEN, 4, RoundingMode.HALF_UP);
        BigDecimal fUpper = BigDecimal.ZERO;
        BigDecimal fLower = BigDecimal.ZERO;
        boolean uptrend = true;

        for (int i = 10; i < n; i++) {
            if (i > 10) {
                atr10 = atr10.multiply(NINE).add(tr[i]).divide(BigDecimal.TEN, 4, RoundingMode.HALF_UP);
            }
            BigDecimal hl2 = h[i].add(l[i]).divide(TWO, 4, RoundingMode.HALF_UP);
            BigDecimal bUpper = hl2.add(THREE.multiply(atr10));
            BigDecimal bLower = hl2.subtract(THREE.multiply(atr10));

            if (i == 10) {
                fUpper = bUpper;
                fLower = bLower;
                uptrend = c[i].compareTo(fUpper) >= 0;
            } else {
                fUpper = (bUpper.compareTo(fUpper) < 0 || c[i - 1].compareTo(fUpper) > 0) ? bUpper : fUpper;
                fLower = (bLower.compareTo(fLower) > 0 || c[i - 1].compareTo(fLower) < 0) ? bLower : fLower;
                if (uptrend && c[i].compareTo(fLower) < 0) uptrend = false;
                else if (!uptrend && c[i].compareTo(fUpper) > 0) uptrend = true;
            }
        }

        return StockDailyState.builder()
                .symbol(symbol)
                .lastRolledDate(rolledDate)
                .last49Closes(joinCloses(last49))
                .prevClose(yc)
                .prevAvgGain(avgGain)
                .prevAvgLoss(avgLoss)
                .prevAtr14(atr14)
                .pivot(pivot)
                .cprTc(rawTc.max(rawBc))
                .cprBc(rawTc.min(rawBc))
                .r1(pivot.multiply(TWO).subtract(yl).setScale(2, RoundingMode.HALF_UP))
                .s1(pivot.multiply(TWO).subtract(yh).setScale(2, RoundingMode.HALF_UP))
                .prevAtr10(atr10)
                .prevFinalUpper(fUpper)
                .prevFinalLower(fLower)
                .prevUptrend(uptrend)
                .build();
    }

    private Map<String, RawQuote> fetchFullQuotesBatch(SmartConnect sc, List<String> tokens) {
        Map<String, RawQuote> result = new HashMap<>(tokens.size());
        for (int i = 0; i < tokens.size(); i += QUOTE_BATCH_SIZE) {
            int end = Math.min(i + QUOTE_BATCH_SIZE, tokens.size());
            List<String> batch = tokens.subList(i, end);
            try {
                JSONObject payload = predictionService.buildMarketDataPayload(batch, EXCHANGE);
                JSONObject response = predictionService.callMarketDataWithRetry(sc, payload);
                JSONArray fetched = extractFetchedArray(response);
                if (fetched != null) {
                    for (int j = 0; j < fetched.length(); j++) {
                        JSONObject obj = fetched.getJSONObject(j);
                        String token = obj.optString("symbolToken", null);
                        if (token == null) continue;
                        result.put(token, new RawQuote(
                                optBD(obj, "ltp"),
                                optBD(obj, "open"),
                                optBD(obj, "high"),
                                optBD(obj, "low"),
                                optBD(obj, "close"),
                                optBD(obj, "avgPrice"),
                                obj.optLong("tradeVolume", 0L)
                        ));
                    }
                }
                if (end < tokens.size()) {
                    Thread.sleep(QUOTE_BATCH_DELAY_MS);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("⚠️ [STOCK ENGINE] Quote batch fetch interrupted at index {}.", i);
                break;
            } catch (SmartAPIException | Exception e) {
                log.error("Batch FULL quote failed at index {}: {}", i, e.getMessage());
            }
        }
        return result;
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private Set<String> resolveStockUniverse() {
        Set<String> names = new LinkedHashSet<>();
        nifty500Repo.getAllNames().stream().filter(s -> s != null && !s.isBlank()).forEach(names::add);
        niftyRepo.getAllNames().stream().filter(s -> s != null && !s.isBlank()).forEach(names::add);
        futuresRepo.findAll().stream().map(Futures::getName).filter(s -> s != null && !s.isBlank()).forEach(names::add);
        names.add(NIFTY_50_NAME);
        return names;
    }

    private Map<String, Indexes> buildIndexMap(Collection<String> symbols) {
        Map<String, Indexes> map = indexesRepo.findByNameInAndExchange(new ArrayList<>(symbols), EXCHANGE).stream()
                .filter(Objects::nonNull)
                .collect(Collectors.toMap(
                        Indexes::getName,
                        Function.identity(),
                        (existing, candidate) -> (candidate.getSymbol() != null && candidate.getSymbol().endsWith("-EQ"))
                                ? candidate : existing
                ));

        Indexes nifty50Idx = indexesRepo.findByToken(NIFTY_50_TOKEN);
        if (nifty50Idx != null) {
            map.put(NIFTY_50_NAME, nifty50Idx);
        }
        return map;
    }

    private List<BigDecimal> parseCloses(String csv) {
        if (csv == null || csv.isBlank()) return Collections.emptyList();
        try {
            return Arrays.stream(csv.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(BigDecimal::new)
                    .toList();
        } catch (NumberFormatException e) {
            log.warn("Corrupted last49Closes data ignored: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private String joinCloses(List<BigDecimal> closes) {
        return closes.stream().map(BigDecimal::toPlainString).collect(Collectors.joining(","));
    }

    private BigDecimal sumTail(List<BigDecimal> list, int count) {
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = list.size() - count; i < list.size(); i++) {
            sum = sum.add(list.get(i));
        }
        return sum;
    }

    private JSONArray extractFetchedArray(JSONObject response) {
        if (response == null) return null;
        try {
            if (response.has("data") && !response.isNull("data")) {
                JSONObject data = response.getJSONObject("data");
                if (data.has("fetched")) return data.getJSONArray("fetched");
            }
            if (response.has("fetched")) return response.getJSONArray("fetched");
        } catch (JSONException e) {
            log.warn("Could not extract fetched array: {}", e.getMessage());
        }
        return null;
    }

    private BigDecimal optBD(JSONObject obj, String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        try {
            return new BigDecimal(obj.get(key).toString());
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal parseBigDecimalSafe(String val) {
        if (val == null || val.isBlank()) return null;
        try {
            return new BigDecimal(val.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private long parseLongSafe(String val) {
        if (val == null || val.isBlank()) return 0L;
        try {
            return Long.parseLong(val.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private boolean isRateLimitError(Throwable e) {
        String msg = e != null ? e.getMessage() : null;
        if (msg == null) return false;
        String lower = msg.toLowerCase();
        return lower.contains("ab1021")
                || lower.contains("429")
                || lower.contains("403")
                || lower.contains("503")
                || lower.contains("too many requests")
                || lower.contains("exceeding access rate");
    }
}
