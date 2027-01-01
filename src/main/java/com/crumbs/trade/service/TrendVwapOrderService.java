package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.SrLevelsSnapshot.LocationCheck;
import com.crumbs.trade.dto.Token;
import com.crumbs.trade.dto.TrendChartResponse;
import com.crumbs.trade.dto.TrendPointDto;
import com.crumbs.trade.dto.TrendState;
import com.crumbs.trade.dto.TrendTickEvent;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.entity.Orders;
import com.crumbs.trade.entity.RiskConfiguration;
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.OrderRepository;
import com.crumbs.trade.repo.RiskConfigurationRepository;
import com.crumbs.trade.repo.StrategyRepo;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class TrendVwapOrderService {

    private static final Logger log = LoggerFactory.getLogger(TrendVwapOrderService.class);

    // =========================================================================
    // CONFIGURATION (VWAP Primary + MULTI S/R Location Filter + Tight SL)
    // =========================================================================
    public static final String STRATEGY_NAME = "TREND_VWAP";

    private static final Set<String> NSE_SYMBOLS = Set.of(
            "NIFTY", "BANKNIFTY", "SENSEX"
    );

    private static final Set<String> MCX_SYMBOLS = Set.of(
            "CRUDEOIL", "CRUDEOILM", "GOLDM", "SILVERM", "NATURALGAS"
    );

    private static final int DEFAULT_LOTS = 1;
    private static final Map<String, Integer> LOTS_BY_SYMBOL = Map.of(
            "CRUDEOIL",   1,
            "CRUDEOILM",  1,
            "NIFTY",      1,
            "BANKNIFTY",  1,
            "SENSEX",     1,
            "NATURALGAS", 1,
            "GOLDM",      1,
            "SILVERM",    1
    );

    // Symbol-calibrated tight ₹ SL cap per lot (fallback: risk_configurations -> strategy.maxloss -> DEFAULT_MAX_LOSS)
    private static final BigDecimal DEFAULT_MAX_LOSS = new BigDecimal("2000.00");
    private static final Map<String, BigDecimal> MAX_LOSS_BY_SYMBOL = Map.of(
            "CRUDEOIL",   new BigDecimal("2000.00"),
            "CRUDEOILM",  new BigDecimal("500.00"),
            "NIFTY",      new BigDecimal("2000.00"),
            "BANKNIFTY",  new BigDecimal("2500.00"),
            "SENSEX",     new BigDecimal("2000.00"),
            "NATURALGAS", new BigDecimal("2500.00"),
            "GOLDM",      new BigDecimal("2000.00"),
            "SILVERM",    new BigDecimal("2000.00")
    );

    // Session windows (IST)
    private static final ZoneId IST                = ZoneId.of("Asia/Kolkata");
    private static final LocalTime NSE_ENTRY_START = LocalTime.of(9, 30);
    private static final LocalTime NSE_ENTRY_END   = LocalTime.of(14, 45);
    private static final LocalTime NSE_SQUARE_OFF  = LocalTime.of(15, 20);

    private static final LocalTime MCX_ENTRY_START = LocalTime.of(9, 20);
    private static final LocalTime MCX_ENTRY_END   = LocalTime.of(22, 15);
    private static final LocalTime MCX_SQUARE_OFF  = LocalTime.of(23, 20);

    // VWAP freshness, entry band, quality & spread controls
    private static final long       MAX_STALE_CANDLE_MINS      = 3L;
    private static final int        VWAP_EXIT_CONSECUTIVE_HITS = 3;
    private static final BigDecimal ENTRY_BAND_MIN_MULT        = new BigDecimal("0.85"); // 85%–100% of VWAP
    private static final int        DEFAULT_MAX_DAILY_TRADES   = 2;
    private static final int        MAX_CONSECUTIVE_LOSSES     = 2;
    private static final long       COOLDOWN_MINS_NSE          = 10L;
    private static final long       COOLDOWN_MINS_MCX          = 15L;
    private static final BigDecimal MIN_OPTION_PREMIUM         = new BigDecimal("15.00");
    private static final BigDecimal MAX_SPREAD_PCT_NSE         = new BigDecimal("0.015"); // 1.5%
    private static final BigDecimal MAX_SPREAD_PCT_MCX         = new BigDecimal("0.025"); // 2.5%

    // Option % hard stop, breakeven, trailing & target decay thresholds
    private static final BigDecimal HARD_SL_PCT_NSE            = new BigDecimal("0.15"); // +15%
    private static final BigDecimal HARD_SL_PCT_MCX            = new BigDecimal("0.12"); // +12%
    private static final BigDecimal BREAKEVEN_DECAY_PCT        = new BigDecimal("0.25"); // 25% decay -> cost SL
    private static final BigDecimal TRAIL_START_DECAY_PCT      = new BigDecimal("0.45"); // 45% decay -> trail 1.20x
    private static final BigDecimal TRAIL_MULTIPLIER           = new BigDecimal("1.20");
    private static final BigDecimal TARGET_WALL_TRAIL_MULT     = new BigDecimal("1.12"); // tighter near opposing S/R
    private static final BigDecimal TARGET_WALL_BUFFER_MULT    = new BigDecimal("1.50");
    private static final BigDecimal TARGET_DECAY_PCT_NSE       = new BigDecimal("0.80"); // 80% decay
    private static final BigDecimal TARGET_DECAY_PCT_MCX       = new BigDecimal("0.75"); // 75% decay
    private static final BigDecimal DUST_EXIT_PREMIUM          = new BigDecimal("5.00");

    // Stagnation scratch, warmup stagger & live-check pacing
    private static final long       STAGNATION_MINS             = 25L;
    private static final BigDecimal STAGNATION_MIN_DECAY_PCT    = new BigDecimal("0.10");
    private static final long       LIVE_SPOT_CHECK_INTERVAL_MS = 10_000L;
    private static final long       IDLE_DB_SYNC_INTERVAL_MS    = 60_000L;
    private static final long       SR_WARMUP_STAGGER_MS        = 600L;
    private static final int        SPOT_BREACH_CONFIRM_HITS    = 2;

    // =========================================================================
    // Dependencies
    // =========================================================================
    private final StrategyRepo                strategyRepo;
    private final OrderRepository             orderRepository;
    private final RiskConfigurationRepository riskConfigRepository;
    private final OrderService                orderService;
    private final MonitorOrderService         monitorOrderService;
    private final StraddleTokenService        straddleTokenService;
    private final StraddleTrendService        trendService;
    private final SRService                   srService;
    private final AngelOne                    angelOne;
    private final AngelOneService             angelOneService;
    private final TelegramService             telegramService;

    // Dedicated single-thread worker: isolates order execution & risk checks with zero races
    private final ExecutorService orderExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "trend-vwap-order-worker");
        t.setDaemon(true);
        return t;
    });

    // Dedicated background thread for staggered S/R warmup (never delays @Scheduled 2s monitor)
    private final ExecutorService srWarmupExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "trend-vwap-sr-warmup");
        t.setDaemon(true);
        return t;
    });

    // Latest-tick coalescing per symbol (prevents tick backlogs starving 2s SL / EOD)
    private final ConcurrentHashMap<String, TrendChartResponse> latestPendingChart = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicBoolean>      tickQueuedBySymbol = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Indexes>            spotIndexBySymbol  = new ConcurrentHashMap<>();

    private final AtomicBoolean warmupRunning = new AtomicBoolean(false);
    private final AtomicBoolean monitorQueued = new AtomicBoolean(false);
    private final AtomicBoolean hasActiveLegs = new AtomicBoolean(true); // true at startup so first pass syncs DB

    // Worker-exclusive mutable state (accessed ONLY on orderExecutor thread)
    private LocalDate                        stateDate           = LocalDate.now(IST);
    private long                             lastIdleDbSyncMs    = 0L;
    private final Map<String, ActiveTrade>   activeTradeBySymbol = new HashMap<>();
    private final Map<String, Integer>       vwapBreachCount     = new HashMap<>();
    private final Map<String, LocalDateTime> lastVwapBreachTs    = new HashMap<>();
    private final Map<String, LocalDateTime> symbolCooldownUntil = new HashMap<>();

    private record DepthQuote(BigDecimal ltp, BigDecimal bestBid, BigDecimal bestAsk, BigDecimal spreadPct) {}

    private static final class ActiveTrade {
        final Long orderId;
        final String underlying;
        final boolean isMcx;
        final boolean isBullish;
        final String optionSymbol;
        final String optionToken;
        final String optionExchSeg;
        final BigDecimal strike;
        final int quantity;
        final BigDecimal entryLtp;
        final BigDecimal spotInvalidation;
        final BigDecimal spotTarget;
        final BigDecimal slBuffer;
        final Instant entryTime;

        BigDecimal lowestLtpSeen;
        boolean breakevenLocked;
        boolean targetTrailTightened;
        int spotBreachHits;
        long lastSpotCheckMs;
        long lastRestOptionCheckMs;

        ActiveTrade(Long orderId, String underlying, boolean isMcx, boolean isBullish,
                    LocationCheck srCheck, Token token, BigDecimal entryLtp) {
            this.orderId          = orderId;
            this.underlying       = underlying;
            this.isMcx            = isMcx;
            this.isBullish        = isBullish;
            this.optionSymbol     = token.getSymbol();
            this.optionToken      = token.getToken();
            this.optionExchSeg    = token.getExch_seg();
            this.strike           = token.getStrike();
            this.quantity         = token.getQuantity();
            this.entryLtp         = entryLtp;
            this.spotInvalidation = srCheck != null ? srCheck.spotInvalidation() : null;
            this.spotTarget       = srCheck != null ? srCheck.spotTarget() : null;
            this.slBuffer         = srCheck != null ? srCheck.slBuffer() : null;
            this.entryTime        = Instant.now();
            this.lowestLtpSeen    = entryLtp;
        }
    }

    @PreDestroy
    public void shutdownWorkers() {
        srWarmupExecutor.shutdownNow();
        orderExecutor.shutdownNow();
    }

    // =========================================================================
    // 1. Primary VWAP Event Listener (Non-Blocking + Per-Symbol Coalesced)
    // =========================================================================

    @EventListener
    public void onTrendTickEvent(TrendTickEvent event) {
        if (event == null || event.chart() == null) return;
        TrendChartResponse chart = event.chart();
        if (chart.latest() == null || chart.name() == null) return;

        String underlying = chart.name().trim().toUpperCase();
        boolean isNse = NSE_SYMBOLS.contains(underlying);
        boolean isMcx = MCX_SYMBOLS.contains(underlying);
        if (!isNse && !isMcx) {
            return;
        }

        // Overwrite any older unprocessed tick for this symbol so queue never backs up
        latestPendingChart.put(underlying, chart);
        scheduleTickDrain(underlying, isMcx);
    }

    private void scheduleTickDrain(String underlying, boolean isMcx) {
        AtomicBoolean flag = tickQueuedBySymbol.computeIfAbsent(underlying, k -> new AtomicBoolean(false));
        if (!flag.compareAndSet(false, true)) {
            return;
        }
        orderExecutor.execute(() -> {
            try {
                TrendChartResponse newest = latestPendingChart.remove(underlying);
                if (newest != null) {
                    processTickOnWorker(newest, underlying, isMcx);
                }
            } catch (Throwable t) {
                log.error("❌ [{}][{}] Isolated VWAP tick error: {}", STRATEGY_NAME, underlying, t.getMessage(), t);
            } finally {
                flag.set(false);
                if (latestPendingChart.containsKey(underlying)) {
                    scheduleTickDrain(underlying, isMcx);
                }
            }
        });
    }

    // =========================================================================
    // 2. Scheduled Entrypoints (Invoked by TrendVwapScheduler)
    // =========================================================================

    public void triggerSrCacheWarmup() {
        if (!warmupRunning.compareAndSet(false, true)) {
            return;
        }
        srWarmupExecutor.execute(() -> {
            try {
                Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
                if (strategy == null || !isExecutionEnabled(strategy)) {
                    return;
                }
                LocalTime nowIst = LocalTime.now(IST);
                List<String> activeSymbols = getActiveSessionSymbols(nowIst);
                for (int i = 0; i < activeSymbols.size(); i++) {
                    String sym = activeSymbols.get(i);
                    srService.refreshMultiAsync(sym);
                    spotIndexBySymbol.computeIfAbsent(sym, srService::resolveInstrumentIndex);
                    if (i + 1 < activeSymbols.size()) {
                        Thread.sleep(SR_WARMUP_STAGGER_MS);
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                log.error("❌ [{}] S/R cache warmup error: {}", STRATEGY_NAME, t.getMessage(), t);
            } finally {
                warmupRunning.set(false);
            }
        });
    }

    public void triggerRiskMonitor() {
        if (!monitorQueued.compareAndSet(false, true)) {
            return;
        }
        orderExecutor.execute(() -> {
            try {
                monitorActivePositionsOnWorker();
            } catch (Throwable t) {
                log.error("❌ [{}] Isolated risk monitor error: {}", STRATEGY_NAME, t.getMessage(), t);
            } finally {
                monitorQueued.set(false);
            }
        });
    }

    public void eodSquareOffNse() {
        orderExecutor.execute(() -> squareOffSegmentOnWorker(NSE_SYMBOLS, "EOD_SQUARE_OFF_NSE"));
    }

    public void eodSquareOffMcx() {
        orderExecutor.execute(() -> squareOffSegmentOnWorker(MCX_SYMBOLS, "EOD_SQUARE_OFF_MCX"));
    }

    private List<String> getActiveSessionSymbols(LocalTime nowIst) {
        List<String> out = new ArrayList<>();
        if (!nowIst.isBefore(LocalTime.of(9, 15)) && nowIst.isBefore(NSE_SQUARE_OFF)) {
            out.addAll(NSE_SYMBOLS);
        }
        if (!nowIst.isBefore(LocalTime.of(9, 0)) && nowIst.isBefore(MCX_SQUARE_OFF)) {
            out.addAll(MCX_SYMBOLS);
        }
        return out;
    }

    // =========================================================================
    // 3. Core VWAP Entry + MULTI S/R Region Gate (Runs Exclusively on orderExecutor)
    // =========================================================================

    private void processTickOnWorker(TrendChartResponse chart, String underlying, boolean isMcx) throws Exception {
        resetDailyStateIfNewDay();

        Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
        if (strategy == null || !isExecutionEnabled(strategy)) {
            return;
        }

        TrendPointDto latest = chart.latest();
        boolean isDirectional = latest.confirmedState() != null
                && latest.confirmedState() != TrendState.SIDEWAYS;
        LocalTime nowIst = LocalTime.now(IST);

        List<Orders> allActiveLegs = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
        hasActiveLegs.set(!allActiveLegs.isEmpty());

        List<Orders> symbolActiveLegs = allActiveLegs.stream()
                .filter(o -> matchesUnderlying(o, underlying))
                .toList();

        boolean exitInProgress = symbolActiveLegs.stream()
                .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
        if (exitInProgress) {
            return;
        }

        // Gate 1: Hard EOD Square-Off
        LocalTime squareOffTime = isMcx ? MCX_SQUARE_OFF : NSE_SQUARE_OFF;
        if (!nowIst.isBefore(squareOffTime)) {
            if (!symbolActiveLegs.isEmpty()) {
                executeExit(underlying, symbolActiveLegs, "EOD_SQUARE_OFF_" + underlying, false);
            }
            return;
        }

        // Gate 2: Fresh Candle Guard (protects BOTH open-leg exits and fresh entries)
        if (!isFreshCandle(latest.timestamp())) {
            if (isDirectional && symbolActiveLegs.isEmpty()) {
                log.info("⏭️ [{}][{}] SKIP: Stale VWAP candle ({})", STRATEGY_NAME, underlying, latest.timestamp());
            }
            return;
        }

        // Gate 3: Manage Open Leg(s) on VWAP Flip & Deduplicated Held-Strike VWAP Breach
        if (!symbolActiveLegs.isEmpty()) {
            manageOpenLegsOnVwapTick(symbolActiveLegs, latest, underlying);
            return;
        }
        clearVwapBreachState(underlying);
        activeTradeBySymbol.remove(underlying);

        // Gate 4: Must Have Confirmed Directional VWAP Signal (Primary Engine)
        if (!isDirectional) {
            return;
        }

        if ("VOL_SPIKE".equalsIgnoreCase(latest.priceSignal())) {
            log.info("⏭️ [{}][{}] SKIP: VOL_SPIKE (both CE & PE expanding above VWAP)", STRATEGY_NAME, underlying);
            return;
        }

        if (latest.pendingState() != null && latest.pendingMinutes() >= 2.0) {
            log.info("⏭️ [{}][{}] SKIP: Trend fading -> {} ({}m)",
                    STRATEGY_NAME, underlying, latest.pendingState(), latest.pendingMinutes());
            return;
        }

        String action = trendService.resolveDirectionalAction(latest);
        if (!"SELL_PE".equals(action) && !"SELL_CE".equals(action)) {
            return;
        }

        // Gate 5: Entry Window
        LocalTime entryStart = isMcx ? MCX_ENTRY_START : NSE_ENTRY_START;
        LocalTime entryEnd   = isMcx ? MCX_ENTRY_END   : NSE_ENTRY_END;
        if (nowIst.isBefore(entryStart) || nowIst.isAfter(entryEnd)) {
            log.info("⏭️ [{}][{}] SKIP {}: Outside entry window ({} IST, allowed {}–{})",
                    STRATEGY_NAME, underlying, action, nowIst, entryStart, entryEnd);
            return;
        }

        // Gate 6: Post-SL Cooldown
        LocalDateTime cooldownUntil = symbolCooldownUntil.get(underlying);
        if (cooldownUntil != null && LocalDateTime.now(IST).isBefore(cooldownUntil)) {
            log.info("⏭️ [{}][{}] SKIP {}: Cooldown active until {}",
                    STRATEGY_NAME, underlying, action, cooldownUntil.toLocalTime());
            return;
        }

        // Gate 7: Daily Quality Caps (Honors DB maxDailyTrades + 2 Consecutive Loss Lockout)
        List<Orders> symbolClosedToday = loadTodayOrders().stream()
                .filter(o -> o.getActive() == 0 && matchesUnderlying(o, underlying) && o.getPl() != null)
                .sorted(Comparator.comparing(Orders::getId).reversed())
                .toList();

        int maxTrades = strategy.getMaxDailyTrades() > 0
                ? strategy.getMaxDailyTrades()
                : DEFAULT_MAX_DAILY_TRADES;
        if (symbolClosedToday.size() >= maxTrades) {
            log.info("⏭️ [{}][{}] SKIP {}: Max daily quality trades reached ({}/{})",
                    STRATEGY_NAME, underlying, action, symbolClosedToday.size(), maxTrades);
            return;
        }

        int consecutiveLosses = countConsecutiveLosses(symbolClosedToday);
        if (consecutiveLosses >= MAX_CONSECUTIVE_LOSSES) {
            log.info("🔒 [{}][{}] SKIP {}: Locked for day ({} consecutive losses)",
                    STRATEGY_NAME, underlying, action, consecutiveLosses);
            return;
        }

        // Gate 8: Option Candle LTP Inside Tight VWAP Entry Band (85%–100% of VWAP)
        boolean isBullish = "SELL_PE".equals(action);
        String optionType = isBullish ? "PE" : "CE";
        BigDecimal legPrice = isBullish ? latest.atmPePrice() : latest.atmCePrice();
        BigDecimal legVwap  = isBullish ? latest.atmPeVwap()  : latest.atmCeVwap();

        if (!isLtpInEntryBand(legPrice, legVwap)) {
            log.info("⏳ [{}][{}] {} ({}): ATM {} candle LTP ({}) outside [85%-100% of VWAP {}]",
                    STRATEGY_NAME, underlying, action, latest.atmStrike(), optionType, legPrice, legVwap);
            return;
        }

        // Gate 9: MULTI S/R Region Location Check (< 1ms Non-Blocking Cache Read, Ignores SR Trend)
        LocationCheck srCheck = srService.checkSellRegion(underlying, latest.spot(), isBullish);
        if (!srCheck.approved()) {
            log.info("🧱 [{}][{}] SKIP {} [{}]: {}",
                    STRATEGY_NAME, underlying, action, srCheck.status(), srCheck.reason());
            return;
        }

        // Gate 10: Resolve ATM Token & Fetch Live 5-Level Depth (Spread + Live LTP Band Re-Check)
        Optional<Token> tokenOpt = straddleTokenService.resolveOptionToken(
                underlying, latest.atmStrike(), optionType, chart.expiry());
        if (tokenOpt.isEmpty()) {
            log.error("❌ [{}][{}] Could not resolve {} {} token for expiry {}",
                    STRATEGY_NAME, underlying, latest.atmStrike(), optionType, chart.expiry());
            return;
        }

        Token token = tokenOpt.get();
        int lotSize = token.getQuantity();
        int lots = Math.max(1, LOTS_BY_SYMBOL.getOrDefault(underlying, DEFAULT_LOTS));
        int finalQty = lotSize * lots;
        if (finalQty <= 0) {
            log.error("❌ [{}][{}] Invalid lotSize ({}) for {} — aborting",
                    STRATEGY_NAME, underlying, lotSize, token.getSymbol());
            return;
        }
        token.setQuantity(finalQty);

        boolean isLive = "Y".equalsIgnoreCase(strategy.getLive());
        DepthQuote quote = fetchDepthQuote(token, isLive, legPrice);
        if (quote == null || quote.ltp() == null || quote.ltp().compareTo(MIN_OPTION_PREMIUM) < 0) {
            log.info("⏭️ [{}][{}] SKIP {}: Live premium {} below min floor {}",
                    STRATEGY_NAME, underlying, action,
                    quote != null ? quote.ltp() : null, MIN_OPTION_PREMIUM);
            return;
        }

        // Re-verify LIVE LTP is still inside 85%–100% of VWAP (prevents stale-candle chasing)
        if (!isLtpInEntryBand(quote.ltp(), legVwap)) {
            log.info("⏭️ [{}][{}] SKIP {}: Live LTP ({}) moved outside [85%-100% of VWAP {}]",
                    STRATEGY_NAME, underlying, action, quote.ltp(), legVwap);
            return;
        }

        BigDecimal maxSpread = isMcx ? MAX_SPREAD_PCT_MCX : MAX_SPREAD_PCT_NSE;
        if (quote.spreadPct() != null && quote.spreadPct().compareTo(maxSpread) > 0) {
            log.info("⏭️ [{}][{}] SKIP {}: Bid-Ask spread {}% exceeds cap {}% (bid={}, ask={})",
                    STRATEGY_NAME, underlying, action,
                    pctStr(quote.spreadPct()), pctStr(maxSpread), quote.bestBid(), quote.bestAsk());
            return;
        }

        // Re-verify live Spot hasn't broken the behind-you S/R wall
        BigDecimal liveSpot = fetchLiveSpotLtp(underlying);
        if (liveSpot != null && isSpotBeyondInvalidation(liveSpot, srCheck.spotInvalidation(), isBullish)) {
            log.info("⏭️ [{}][{}] SKIP {}: Live Spot ({}) already broke S/R invalidation ({})",
                    STRATEGY_NAME, underlying, action, liveSpot, srCheck.spotInvalidation());
            return;
        }

        BigDecimal entryLtp = quote.ltp();
        token.setAskPrice(entryLtp);
        token.setEntryPrice(entryLtp);
        token.setStrike(latest.atmStrike());

        log.info("🚀 [{}][{}] Placing {} {}: {} | Strike={} | Qty={} | LiveLTP={} | VWAP={} | Spread={}% | {}",
                STRATEGY_NAME, underlying, isLive ? "LIVE" : "PAPER", action,
                token.getSymbol(), latest.atmStrike(), finalQty, entryLtp, legVwap,
                quote.spreadPct() != null ? pctStr(quote.spreadPct()) : "N/A",
                srCheck.reason());

        clearVwapBreachState(underlying);
        try {
            orderService.orderPlaceWithToken(token, STRATEGY_NAME, "SELL", true);
        } catch (SmartAPIException e) {
            log.error("❌ [{}][{}] SmartAPI error placing {}: {}", STRATEGY_NAME, underlying, token.getSymbol(), e.getMessage());
            return;
        }

        // Confirm persisted active leg BEFORE recording context or sending Telegram alert
        Optional<Orders> savedOpt = orderRepository.findByNameAndTokenAndActive(
                STRATEGY_NAME, token.getToken(), 1);
        if (savedOpt.isEmpty()) {
            log.error("❌ [{}][{}] Order placement did not persist active leg for {} — alert suppressed",
                    STRATEGY_NAME, underlying, token.getSymbol());
            return;
        }

        Orders saved = savedOpt.get();
        saved.setStatus("OPEN");
        saved.setTradePhase("ENTRY");
        saved.setSignal(STRATEGY_NAME + "_" + underlying);
        orderRepository.save(saved);

        BigDecimal actualEntryLtp = (saved.getAskPrice() != null && saved.getAskPrice().signum() > 0)
                ? saved.getAskPrice() : entryLtp;

        hasActiveLegs.set(true);
        activeTradeBySymbol.put(underlying, new ActiveTrade(
                saved.getId(), underlying, isMcx, isBullish, srCheck, token, actualEntryLtp));

        sendEntryAlert(underlying, isLive, action, token, actualEntryLtp, legVwap, srCheck, latest);
    }

    private void manageOpenLegsOnVwapTick(List<Orders> symbolActiveLegs, TrendPointDto latest, String underlying) {
        TrendState state = latest.confirmedState();

        // 1. Exit immediately on fresh opposite directional flip (BULLISH <-> BEARISH; ignore SIDEWAYS)
        if (state == TrendState.BULLISH || state == TrendState.BEARISH) {
            String expectedOpt = (state == TrendState.BULLISH) ? "PE" : "CE";
            List<Orders> opposingLegs = symbolActiveLegs.stream()
                    .filter(leg -> !expectedOpt.equalsIgnoreCase(resolveLegOptionType(leg)))
                    .toList();

            if (!opposingLegs.isEmpty()) {
                String reason = "TREND_FLIP_" + state.name() + "_" + underlying;
                log.info("🔄 [{}][{}] Active leg opposes {} trend — exiting ({})",
                        STRATEGY_NAME, underlying, state, reason);
                executeExit(underlying, opposingLegs, reason, true);
                return;
            }
        }

        // 2. Deduplicated VWAP breach exit — ONLY while leg is still ATM & not yet breakeven-locked
        //    (prevents rolling ATM VWAP noise from killing an OTM winning short)
        ActiveTrade ctx = activeTradeBySymbol.get(underlying);
        if (ctx != null && ctx.breakevenLocked) {
            clearVwapBreachState(underlying);
            return;
        }

        boolean strikeStillAtm = symbolActiveLegs.stream().anyMatch(leg ->
                leg.getStrike() == null || latest.atmStrike() == null
                        || leg.getStrike().compareTo(latest.atmStrike()) == 0);
        if (!strikeStillAtm) {
            clearVwapBreachState(underlying);
            return;
        }

        boolean vwapBreached = symbolActiveLegs.stream()
                .anyMatch(leg -> isSoldLegAboveVwap(leg, latest));

        if (vwapBreached) {
            LocalDateTime candleTs = latest.timestamp();
            if (candleTs != null && candleTs.equals(lastVwapBreachTs.get(underlying))) {
                return; // Deduplicate multiple events on the same 1-min candle
            }
            if (candleTs != null) {
                lastVwapBreachTs.put(underlying, candleTs);
            }

            int hits = vwapBreachCount.merge(underlying, 1, Integer::sum);
            if (hits >= VWAP_EXIT_CONSECUTIVE_HITS) {
                String reason = "VWAP_BREACH_" + underlying;
                log.info("📈 [{}][{}] Sold ATM leg above VWAP for {}/{} distinct candles @ {} — exiting",
                        STRATEGY_NAME, underlying, hits, VWAP_EXIT_CONSECUTIVE_HITS, latest.timeLabel());
                executeExit(underlying, symbolActiveLegs, reason, true);
            } else {
                log.info("⚠️ [{}][{}] VWAP breach {}/{} @ {} — holding",
                        STRATEGY_NAME, underlying, hits, VWAP_EXIT_CONSECUTIVE_HITS, latest.timeLabel());
            }
        } else if (vwapBreachCount.containsKey(underlying)) {
            clearVwapBreachState(underlying);
            log.info("✅ [{}][{}] Back at/below VWAP @ {} — reset breach counter",
                    STRATEGY_NAME, underlying, latest.timeLabel());
        }
    }

    // =========================================================================
    // 4. Fast 2-Second Tight-SL & Profit-Trail Monitor (Runs on orderExecutor)
    // =========================================================================

    private void monitorActivePositionsOnWorker() {
        resetDailyStateIfNewDay();

        long nowMs = System.currentTimeMillis();
        if (!hasActiveLegs.get() && (nowMs - lastIdleDbSyncMs) < IDLE_DB_SYNC_INTERVAL_MS) {
            return;
        }

        List<Orders> allActiveLegs = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
        lastIdleDbSyncMs = nowMs;

        if (allActiveLegs.isEmpty()) {
            hasActiveLegs.set(false);
            activeTradeBySymbol.clear();
            vwapBreachCount.clear();
            lastVwapBreachTs.clear();
            return;
        }
        hasActiveLegs.set(true);

        Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
        Map<String, List<Orders>> legsBySymbol = allActiveLegs.stream()
                .collect(Collectors.groupingBy(leg -> extractUnderlyingPrefix(leg.getSymbol())));

        for (Map.Entry<String, List<Orders>> entry : legsBySymbol.entrySet()) {
            String underlying = entry.getKey();
            List<Orders> symbolLegs = entry.getValue();

            boolean exitInProgress = symbolLegs.stream()
                    .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
            if (exitInProgress) {
                continue;
            }

            // Feeds WebSocket LTP & updates liveUiCachePnL
            if (monitorOrderService.evaluateAndClose(symbolLegs, STRATEGY_NAME, null)) {
                log.warn("🛡️ [{}][{}] Leg(s) closed by MonitorOrderService risk engine", STRATEGY_NAME, underlying);
                onPositionClosed(underlying, true);
                continue;
            }

            ActiveTrade ctx = activeTradeBySymbol.get(underlying);
            Map<Long, BigDecimal> livePnLMap = monitorOrderService.getLivePnLForUI();

            // Resolve open PnL without silently defaulting missing WS feed to 0
            BigDecimal symbolOpenPnL = resolveSymbolOpenPnL(symbolLegs, ctx, livePnLMap, nowMs);

            // Exit 1: Calibrated ₹ Max-Loss Cap
            BigDecimal negativeLimit = resolveMaxLossLimit(underlying, strategy).abs().negate();
            if (symbolOpenPnL != null && symbolOpenPnL.compareTo(negativeLimit) <= 0) {
                log.warn("🛑 [{}][{}] ₹ Max loss breached (OpenPnL={} <= {}) — exiting",
                        STRATEGY_NAME, underlying, symbolOpenPnL, negativeLimit);
                executeExit(underlying, symbolLegs, "ORDER_MAX_LOSS_" + underlying, true);
                continue;
            }

            if (ctx == null) {
                continue;
            }

            // Derive live option LTP from WS PnL (zero extra REST calls)
            BigDecimal currentOptLtp = deriveCurrentOptionLtp(ctx, symbolOpenPnL);
            if (currentOptLtp != null && currentOptLtp.signum() > 0) {
                if (currentOptLtp.compareTo(ctx.lowestLtpSeen) < 0) {
                    ctx.lowestLtpSeen = currentOptLtp;
                }

                // Exit 2: Tight Option % Hard SL (+12% MCX / +15% NSE)
                BigDecimal slPct = ctx.isMcx ? HARD_SL_PCT_MCX : HARD_SL_PCT_NSE;
                BigDecimal hardSlLtp = ctx.entryLtp.multiply(BigDecimal.ONE.add(slPct))
                        .setScale(2, RoundingMode.HALF_UP);
                if (currentOptLtp.compareTo(hardSlLtp) >= 0) {
                    log.warn("🛑 [{}][{}] Option % SL breached (LTP={} >= {}) — exiting",
                            STRATEGY_NAME, underlying, currentOptLtp, hardSlLtp);
                    executeExit(underlying, symbolLegs, "OPTION_PCT_SL_" + underlying, true);
                    continue;
                }

                BigDecimal decayPct = computeDecayPct(ctx.entryLtp, currentOptLtp);
                BigDecimal bestDecayPct = computeDecayPct(ctx.entryLtp, ctx.lowestLtpSeen);

                // Exit 3: Full Target Decay / Dust Exit
                BigDecimal targetDecay = ctx.isMcx ? TARGET_DECAY_PCT_MCX : TARGET_DECAY_PCT_NSE;
                if (decayPct.compareTo(targetDecay) >= 0 || currentOptLtp.compareTo(DUST_EXIT_PREMIUM) <= 0) {
                    log.info("🎯 [{}][{}] Profit target hit (LTP={}, Decay={}%) — booking",
                            STRATEGY_NAME, underlying, currentOptLtp, pctStr(decayPct));
                    executeExit(underlying, symbolLegs, "TARGET_DECAY_" + underlying, false);
                    continue;
                }

                // Exit 4: Breakeven Lock & Profit Trail (tightened near opposing MULTI S/R wall)
                if (!ctx.breakevenLocked && bestDecayPct.compareTo(BREAKEVEN_DECAY_PCT) >= 0) {
                    ctx.breakevenLocked = true;
                    log.info("🔒 [{}][{}] Breakeven locked at cost {} (best decay {}%)",
                            STRATEGY_NAME, underlying, ctx.entryLtp, pctStr(bestDecayPct));
                }

                BigDecimal trailSlLtp = resolveTrailingSlLtp(ctx, bestDecayPct);
                if (trailSlLtp != null && currentOptLtp.compareTo(trailSlLtp) >= 0) {
                    String reason = ctx.targetTrailTightened
                            ? "SR_WALL_TRAIL_" + underlying
                            : (bestDecayPct.compareTo(TRAIL_START_DECAY_PCT) >= 0
                            ? "PROFIT_TRAIL_SL_" + underlying
                            : "BREAKEVEN_SL_" + underlying);
                    log.info("💰 [{}][{}] Trailing stop triggered (LTP={} >= TrailSL={}, BestLow={}) — exiting",
                            STRATEGY_NAME, underlying, currentOptLtp, trailSlLtp, ctx.lowestLtpSeen);
                    executeExit(underlying, symbolLegs, reason, false);
                    continue;
                }

                // Exit 5: Stagnation Scratch (25m elapsed with < 10% best decay)
                long openMins = Duration.between(ctx.entryTime, Instant.now()).toMinutes();
                if (openMins >= STAGNATION_MINS && bestDecayPct.compareTo(STAGNATION_MIN_DECAY_PCT) < 0) {
                    log.info("⏱️ [{}][{}] Stagnation scratch ({}m open, bestDecay={}%, LTP={}) — exiting",
                            STRATEGY_NAME, underlying, openMins, pctStr(bestDecayPct), currentOptLtp);
                    executeExit(underlying, symbolLegs, "STAGNATION_SCRATCH_" + underlying, true);
                    continue;
                }
            }

            // Exit 6: Live Spot Frozen MULTI S/R Invalidation & Target-Wall Proximity (throttled every 10s)
            if ((nowMs - ctx.lastSpotCheckMs) >= LIVE_SPOT_CHECK_INTERVAL_MS) {
                ctx.lastSpotCheckMs = nowMs;
                BigDecimal liveSpot = fetchLiveSpotLtp(underlying);
                if (liveSpot != null) {
                    if (ctx.spotInvalidation != null
                            && isSpotBeyondInvalidation(liveSpot, ctx.spotInvalidation, ctx.isBullish)) {
                        ctx.spotBreachHits++;
                        if (ctx.spotBreachHits >= SPOT_BREACH_CONFIRM_HITS) {
                            log.warn("🛑 [{}][{}] Live Spot ({}) broke frozen MULTI S/R SL ({}) for {} checks — exiting",
                                    STRATEGY_NAME, underlying, liveSpot, ctx.spotInvalidation, ctx.spotBreachHits);
                            executeExit(underlying, symbolLegs, "SR_SPOT_SL_" + underlying, true);
                            continue;
                        }
                    } else {
                        ctx.spotBreachHits = 0;
                    }

                    if (!ctx.targetTrailTightened && ctx.spotTarget != null && ctx.slBuffer != null
                            && isNearTargetWall(liveSpot, ctx.spotTarget, ctx.slBuffer, ctx.isBullish)) {
                        ctx.targetTrailTightened = true;
                        log.info("🧱 [{}][{}] Spot ({}) reached opposing MULTI S/R wall ({}) — tightening profit trail",
                                STRATEGY_NAME, underlying, liveSpot, ctx.spotTarget);
                    }
                }
            }
        }
    }

    private void squareOffSegmentOnWorker(Set<String> segmentSymbols, String reason) {
        if (segmentSymbols.isEmpty()) return;
        try {
            List<Orders> allActive = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
            Map<String, List<Orders>> segmentBySymbol = allActive.stream()
                    .filter(o -> !"EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()))
                    .filter(o -> segmentSymbols.contains(extractUnderlyingPrefix(o.getSymbol())))
                    .collect(Collectors.groupingBy(o -> extractUnderlyingPrefix(o.getSymbol())));

            for (Map.Entry<String, List<Orders>> e : segmentBySymbol.entrySet()) {
                log.warn("⏰ [{}][{}] Scheduled {} liquidating {} leg(s)",
                        STRATEGY_NAME, e.getKey(), reason, e.getValue().size());
                executeExit(e.getKey(), e.getValue(), reason, false);
            }
        } catch (Throwable t) {
            log.error("❌ [{}] {} failed: {}", STRATEGY_NAME, reason, t.getMessage(), t);
        }
    }

    private void executeExit(String underlying, List<Orders> symbolLegs, String reason, boolean applyCooldown) {
        monitorOrderService.forceExit(symbolLegs, STRATEGY_NAME, reason);
        onPositionClosed(underlying, applyCooldown);
        sendExitAlert(underlying, reason);
    }

    private void onPositionClosed(String underlying, boolean applyCooldown) {
        activeTradeBySymbol.remove(underlying);
        clearVwapBreachState(underlying);
        if (applyCooldown) {
            long mins = MCX_SYMBOLS.contains(underlying) ? COOLDOWN_MINS_MCX : COOLDOWN_MINS_NSE;
            symbolCooldownUntil.put(underlying, LocalDateTime.now(IST).plusMinutes(mins));
        }
        hasActiveLegs.set(!orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1).isEmpty());
    }

    private void clearVwapBreachState(String underlying) {
        vwapBreachCount.remove(underlying);
        lastVwapBreachTs.remove(underlying);
    }

    // =========================================================================
    // 5. Helpers
    // =========================================================================

    private DepthQuote fetchDepthQuote(Token token, boolean isLive, BigDecimal fallbackCandlePrice) {
        try {
            JSONObject depthJson = angelOneService.getMarketDepth(token.getExch_seg(), token.getToken());
            BigDecimal ltp = optPositiveBD(depthJson, "ltp");
            JSONObject depth = depthJson.optJSONObject("depth");
            BigDecimal bestBid = extractTopDepthPrice(depth, "buy");
            BigDecimal bestAsk = extractTopDepthPrice(depth, "sell");

            BigDecimal spreadPct = null;
            if (bestBid != null && bestAsk != null && bestBid.signum() > 0 && bestAsk.compareTo(bestBid) >= 0) {
                spreadPct = bestAsk.subtract(bestBid).divide(bestBid, 4, RoundingMode.HALF_UP);
            }
            if (ltp != null) {
                return new DepthQuote(ltp, bestBid, bestAsk, spreadPct);
            }
        } catch (Exception e) {
            log.warn("⚠️ Market depth fetch failed for {}: {}", token.getSymbol(), e.getMessage());
            if (isLive) {
                return null; // In LIVE mode, never short blindly without checking spread
            }
        }
        BigDecimal ltp = fetchLiveOptionLtp(token);
        if (ltp == null) ltp = fallbackCandlePrice;
        return ltp != null ? new DepthQuote(ltp, null, null, null) : null;
    }

    private BigDecimal extractTopDepthPrice(JSONObject depth, String side) {
        if (depth == null) return null;
        JSONArray levels = depth.optJSONArray(side);
        if (levels == null || levels.isEmpty()) return null;
        return optPositiveBD(levels.getJSONObject(0), "price");
    }

    private BigDecimal optPositiveBD(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return null;
        try {
            BigDecimal v = new BigDecimal(obj.get(key).toString());
            return v.signum() > 0 ? v : null;
        } catch (Exception e) {
            return null;
        }
    }

    private BigDecimal resolveSymbolOpenPnL(List<Orders> symbolLegs, ActiveTrade ctx,
                                            Map<Long, BigDecimal> livePnLMap, long nowMs) {
        boolean allPresent = symbolLegs.stream().allMatch(leg -> livePnLMap.containsKey(leg.getId()));
        if (allPresent) {
            return symbolLegs.stream()
                    .map(leg -> livePnLMap.get(leg.getId()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        if (ctx != null && (nowMs - ctx.lastRestOptionCheckMs) >= LIVE_SPOT_CHECK_INTERVAL_MS) {
            ctx.lastRestOptionCheckMs = nowMs;
            BigDecimal restLtp = fetchLiveLtpByParts(ctx.optionExchSeg, ctx.optionSymbol, ctx.optionToken);
            if (restLtp != null && restLtp.signum() > 0) {
                log.warn("⚠️ [{}][{}] WS PnL missing — using REST fallback LTP {}",
                        STRATEGY_NAME, ctx.underlying, restLtp);
                return ctx.entryLtp.subtract(restLtp).multiply(BigDecimal.valueOf(ctx.quantity));
            }
        }
        return null;
    }

    private BigDecimal deriveCurrentOptionLtp(ActiveTrade ctx, BigDecimal openPnL) {
        if (openPnL == null || ctx.quantity <= 0) return null;
        BigDecimal perUnitPnL = openPnL.divide(BigDecimal.valueOf(ctx.quantity), 4, RoundingMode.HALF_UP);
        return ctx.entryLtp.subtract(perUnitPnL).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal resolveTrailingSlLtp(ActiveTrade ctx, BigDecimal bestDecayPct) {
        if (ctx.targetTrailTightened && bestDecayPct.compareTo(new BigDecimal("0.15")) >= 0) {
            return ctx.lowestLtpSeen.multiply(TARGET_WALL_TRAIL_MULT)
                    .min(ctx.entryLtp).setScale(2, RoundingMode.HALF_UP);
        }
        if (bestDecayPct.compareTo(TRAIL_START_DECAY_PCT) >= 0) {
            return ctx.lowestLtpSeen.multiply(TRAIL_MULTIPLIER)
                    .min(ctx.entryLtp).setScale(2, RoundingMode.HALF_UP);
        }
        if (ctx.breakevenLocked) {
            return ctx.entryLtp;
        }
        return null;
    }

    private BigDecimal computeDecayPct(BigDecimal entryLtp, BigDecimal currentLtp) {
        if (entryLtp == null || entryLtp.signum() <= 0 || currentLtp == null) return BigDecimal.ZERO;
        return entryLtp.subtract(currentLtp).divide(entryLtp, 4, RoundingMode.HALF_UP);
    }

    private boolean isLtpInEntryBand(BigDecimal price, BigDecimal vwap) {
        if (price == null || vwap == null
                || price.compareTo(BigDecimal.ZERO) <= 0
                || vwap.compareTo(BigDecimal.ZERO) <= 0
                || price.compareTo(vwap) > 0) {
            return false;
        }
        BigDecimal minAllowed = vwap.multiply(ENTRY_BAND_MIN_MULT);
        return price.compareTo(minAllowed) >= 0;
    }

    private boolean isSoldLegAboveVwap(Orders leg, TrendPointDto latest) {
        String optType = resolveLegOptionType(leg);
        BigDecimal legPrice;
        BigDecimal legVwap;

        if ("PE".equals(optType)) {
            legPrice = latest.atmPePrice();
            legVwap  = latest.atmPeVwap();
        } else if ("CE".equals(optType)) {
            legPrice = latest.atmCePrice();
            legVwap  = latest.atmCeVwap();
        } else {
            return false;
        }

        return legPrice != null && legVwap != null
                && legPrice.compareTo(BigDecimal.ZERO) > 0
                && legVwap.compareTo(BigDecimal.ZERO) > 0
                && legPrice.compareTo(legVwap) > 0;
    }

    private boolean isFreshCandle(LocalDateTime candleIstTs) {
        if (candleIstTs == null) return false;
        LocalDateTime nowIst = LocalDateTime.now(IST);
        long ageMins = Duration.between(candleIstTs, nowIst).toMinutes();
        return ageMins >= -2 && ageMins <= MAX_STALE_CANDLE_MINS;
    }

    private boolean isSpotBeyondInvalidation(BigDecimal spot, BigDecimal invalidation, boolean isBullish) {
        if (spot == null || invalidation == null) return false;
        return isBullish
                ? spot.compareTo(invalidation) < 0
                : spot.compareTo(invalidation) > 0;
    }

    private boolean isNearTargetWall(BigDecimal spot, BigDecimal target, BigDecimal buf, boolean isBullish) {
        BigDecimal margin = buf.multiply(TARGET_WALL_BUFFER_MULT);
        return isBullish
                ? spot.compareTo(target.subtract(margin)) >= 0
                : spot.compareTo(target.add(margin)) <= 0;
    }

    private int countConsecutiveLosses(List<Orders> newestFirstClosed) {
        int count = 0;
        for (Orders o : newestFirstClosed) {
            if (o.getPl() != null && o.getPl().compareTo(BigDecimal.ZERO) < 0) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    private void resetDailyStateIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(stateDate)) {
            stateDate = today;
            symbolCooldownUntil.clear();
            activeTradeBySymbol.clear();
            vwapBreachCount.clear();
            lastVwapBreachTs.clear();
            log.info("🌅 [{}] Cleared daily VWAP+SR state for {}", STRATEGY_NAME, today);
        }
    }

    private boolean isExecutionEnabled(Strategy strategy) {
        if (!"Y".equalsIgnoreCase(strategy.getActive())) return false;
        return "Y".equalsIgnoreCase(strategy.getLive())
                || "Y".equalsIgnoreCase(strategy.getPapertrade());
    }

    private boolean matchesUnderlying(Orders leg, String underlying) {
        if (leg == null || underlying == null) return false;
        return underlying.equalsIgnoreCase(extractUnderlyingPrefix(leg.getSymbol()));
    }

    private String extractUnderlyingPrefix(String tradingSymbol) {
        if (tradingSymbol == null || tradingSymbol.isBlank()) return "";
        String s = tradingSymbol.trim().toUpperCase();
        int i = 0;
        while (i < s.length() && Character.isLetter(s.charAt(i))) {
            i++;
        }
        return s.substring(0, i);
    }

    private BigDecimal resolveMaxLossLimit(String underlying, Strategy strategy) {
        if (underlying != null) {
            BigDecimal configured = MAX_LOSS_BY_SYMBOL.get(underlying.trim().toUpperCase());
            if (configured != null && configured.compareTo(BigDecimal.ZERO) > 0) {
                return configured.abs();
            }
        }
        Optional<RiskConfiguration> cfg = riskConfigRepository.findById(STRATEGY_NAME);
        if (cfg.isPresent() && cfg.get().getMaxLossLimit() != null
                && cfg.get().getMaxLossLimit().compareTo(BigDecimal.ZERO) != 0) {
            return cfg.get().getMaxLossLimit().abs();
        }
        if (strategy != null && strategy.getMaxloss() != null && !strategy.getMaxloss().isBlank()) {
            try {
                BigDecimal parsed = new BigDecimal(strategy.getMaxloss().trim()).abs();
                if (parsed.compareTo(BigDecimal.ZERO) > 0) return parsed;
            } catch (NumberFormatException ignored) {}
        }
        return DEFAULT_MAX_LOSS;
    }

    private List<Orders> loadTodayOrders() {
        LocalDate todayIst = LocalDate.now(IST);
        ZoneId sysZone = ZoneId.systemDefault();
        LocalDateTime start = ZonedDateTime.of(todayIst, LocalTime.MIDNIGHT, IST)
                .withZoneSameInstant(sysZone).toLocalDateTime();
        LocalDateTime end = ZonedDateTime.of(todayIst, LocalTime.of(23, 59, 59), IST)
                .withZoneSameInstant(sysZone).toLocalDateTime();
        return orderRepository.findOrdersByNameAndDateRange(STRATEGY_NAME, start, end);
    }

    private BigDecimal fetchLiveOptionLtp(Token token) {
        return fetchLiveLtpByParts(token.getExch_seg(), token.getSymbol(), token.getToken());
    }

    private BigDecimal fetchLiveSpotLtp(String underlying) {
        Indexes idx = spotIndexBySymbol.computeIfAbsent(underlying, srService::resolveInstrumentIndex);
        if (idx == null) return null;
        return fetchLiveLtpByParts(idx.getExchange(), idx.getSymbol(), idx.getToken());
    }

    private BigDecimal fetchLiveLtpByParts(String exchange, String symbol, String tokenId) {
        try {
            SmartConnect sc = angelOne.signIn();
            if (sc != null) {
                return angelOneService.getcurrentPrice(sc, exchange, symbol, tokenId);
            }
        } catch (Exception e) {
            log.warn("⚠️ Live LTP fetch failed for {}: {}", symbol, e.getMessage());
        }
        return null;
    }

    private String resolveLegOptionType(Orders leg) {
        if (leg.getOptionType() != null && !leg.getOptionType().isBlank()) {
            return leg.getOptionType().trim().toUpperCase();
        }
        if (leg.getSymbol() != null) {
            String sym = leg.getSymbol().trim().toUpperCase();
            if (sym.endsWith("CE")) return "CE";
            if (sym.endsWith("PE")) return "PE";
        }
        return "";
    }

    private String pctStr(BigDecimal ratio) {
        return ratio.multiply(BigDecimal.valueOf(100)).setScale(1, RoundingMode.HALF_UP).toPlainString();
    }

    private String fmt(BigDecimal v) {
        return v == null ? "-" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private void sendEntryAlert(String underlying, boolean isLive, String action, Token token,
                                BigDecimal entryLtp, BigDecimal vwap, LocationCheck srCheck,
                                TrendPointDto latest) {
        try {
            String mode = isLive ? "🔴 LIVE" : "📝 PAPER";
            BigDecimal slPct = MCX_SYMBOLS.contains(underlying) ? HARD_SL_PCT_MCX : HARD_SL_PCT_NSE;
            String msg = String.format(
                    "🚀 <b>%s [%s - %s] — %s</b>\n"
                            + "Symbol: <code>%s</code> | Qty: %d\n"
                            + "Entry LTP: <code>%s</code> (VWAP: %s) | Hard SL: +%s%%\n"
                            + "Spot: %s | S/R SL: %s | Opposing Wall: %s | Time: %s",
                    mode, STRATEGY_NAME, underlying, action,
                    token.getSymbol(), token.getQuantity(),
                    fmt(entryLtp), fmt(vwap), pctStr(slPct),
                    fmt(latest.spot()),
                    fmt(srCheck.spotInvalidation()),
                    srCheck.opposingWall() != null ? srCheck.opposingWall().label() : "OPEN_SKY",
                    latest.timeLabel());
            telegramService.sendToNewChat(msg);
        } catch (Exception ex) {
            log.warn("Failed to send entry Telegram alert for {}: {}", underlying, ex.getMessage());
        }
    }

    private void sendExitAlert(String underlying, String reason) {
        try {
            String msg = String.format("🏁 <b>[%s - %s] — EXIT</b>\nReason: <code>%s</code>",
                    STRATEGY_NAME, underlying, reason);
            telegramService.sendToNewChat(msg);
        } catch (Exception ex) {
            log.warn("Failed to send exit Telegram alert for {}: {}", underlying, ex.getMessage());
        }
    }
}
