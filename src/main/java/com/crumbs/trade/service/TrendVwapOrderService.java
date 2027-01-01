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
import java.util.HashSet;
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
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.SrActionPlan;
import com.crumbs.trade.dto.SrActionPlan.Action;
import com.crumbs.trade.dto.Token;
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
    // CONFIGURATION (Intraday-only, S/R quality entries, tight SL)
    // =========================================================================
    public static final String STRATEGY_NAME = "TREND_VWAP";

    // Active allowlists (enable additional symbols here as needed; never run CRUDEOIL + CRUDEOILM together)
    private static final Set<String> NSE_SYMBOLS = Set.of();
    private static final Set<String> MCX_SYMBOLS = Set.of("CRUDEOIL");

    private static final int DEFAULT_LOTS = 1;
    private static final Map<String, Integer> LOTS_BY_SYMBOL = Map.of(
            "CRUDEOIL",   1,
            "NIFTY",      1,
            "BANKNIFTY",  1,
            "SENSEX",     1,
            "NATURALGAS", 1,
            "GOLDM",      1,
            "SILVERM",    1
    );

    // Option strike step per symbol (used to anchor strike to S/R or ATM)
    private static final BigDecimal DEFAULT_STRIKE_STEP = new BigDecimal("50");
    private static final Map<String, BigDecimal> STRIKE_STEP_BY_SYMBOL = Map.of(
            "CRUDEOIL",   new BigDecimal("50"),
            "NIFTY",      new BigDecimal("50"),
            "BANKNIFTY",  new BigDecimal("100"),
            "SENSEX",     new BigDecimal("100"),
            "NATURALGAS", new BigDecimal("5"),
            "GOLDM",      new BigDecimal("100"),
            "SILVERM",    new BigDecimal("250")
    );

    // Symbol-calibrated tight ₹ SL cap per lot (fallback: risk_configurations -> strategy.maxloss -> DEFAULT_MAX_LOSS)
    private static final BigDecimal DEFAULT_MAX_LOSS = new BigDecimal("2000.00");
    private static final Map<String, BigDecimal> MAX_LOSS_BY_SYMBOL = Map.of(
            "CRUDEOIL",   new BigDecimal("2000.00"),
            "NIFTY",      new BigDecimal("2000.00"),
            "BANKNIFTY",  new BigDecimal("2500.00"),
            "SENSEX",     new BigDecimal("2000.00"),
            "NATURALGAS", new BigDecimal("2500.00"),
            "GOLDM",      new BigDecimal("2000.00"),
            "SILVERM",    new BigDecimal("2000.00")
    );

    // Session windows (IST)
    private static final ZoneId IST                = ZoneId.of("Asia/Kolkata");
    private static final LocalTime NSE_ENTRY_START = LocalTime.of(9, 35);
    private static final LocalTime NSE_ENTRY_END   = LocalTime.of(14, 45);
    private static final LocalTime NSE_SQUARE_OFF  = LocalTime.of(15, 20);

    private static final LocalTime MCX_ENTRY_START = LocalTime.of(9, 20);
    private static final LocalTime MCX_ENTRY_END   = LocalTime.of(22, 15);
    private static final LocalTime MCX_SQUARE_OFF  = LocalTime.of(23, 20);

    // Quality, frequency & spread controls
    private static final int        DEFAULT_MAX_DAILY_TRADES  = 2;
    private static final int        MAX_CONSECUTIVE_LOSSES    = 2;
    private static final long       COOLDOWN_MINS_NSE         = 10L;
    private static final long       COOLDOWN_MINS_MCX         = 15L;
    private static final BigDecimal MIN_ROOM_TO_RISK          = new BigDecimal("2.00");
    private static final BigDecimal MIN_OPTION_PREMIUM        = new BigDecimal("15.00");
    private static final BigDecimal MAX_SPREAD_PCT_NSE        = new BigDecimal("0.015"); // 1.5%
    private static final BigDecimal MAX_SPREAD_PCT_MCX        = new BigDecimal("0.025"); // 2.5%

    // Option % hard stop, breakeven, trailing & target decay thresholds
    private static final BigDecimal HARD_SL_PCT_NSE           = new BigDecimal("0.15"); // +15%
    private static final BigDecimal HARD_SL_PCT_MCX           = new BigDecimal("0.12"); // +12%
    private static final BigDecimal BREAKEVEN_DECAY_PCT       = new BigDecimal("0.25"); // 25% decay -> cost SL
    private static final BigDecimal TRAIL_START_DECAY_PCT     = new BigDecimal("0.45"); // 45% decay -> trail 1.20x
    private static final BigDecimal TRAIL_MULTIPLIER          = new BigDecimal("1.20");
    private static final BigDecimal TARGET_WALL_TRAIL_MULT    = new BigDecimal("1.12"); // tighter near opposing wall
    private static final BigDecimal TARGET_WALL_BUFFER_MULT   = new BigDecimal("1.50");
    private static final BigDecimal TARGET_DECAY_PCT_NSE      = new BigDecimal("0.80"); // 80% decay
    private static final BigDecimal TARGET_DECAY_PCT_MCX      = new BigDecimal("0.75"); // 75% decay
    private static final BigDecimal DUST_EXIT_PREMIUM         = new BigDecimal("5.00");

    // Stagnation scratch & live-check pacing
    private static final long       STAGNATION_MINS             = 25L;
    private static final BigDecimal STAGNATION_MIN_DECAY_PCT    = new BigDecimal("0.10");
    private static final long       LIVE_SPOT_CHECK_INTERVAL_MS = 10_000L;
    private static final long       IDLE_DB_SYNC_INTERVAL_MS    = 60_000L;
    private static final long       SR_SYMBOL_STAGGER_MS        = 450L;
    private static final long       MAX_PLAN_AGE_SECONDS        = 180L;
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
    private final SRService                   srService;
    private final AngelOne                    angelOne;
    private final AngelOneService             angelOneService;
    private final TelegramService             telegramService;

    // Dedicated S/R refresher thread: keeps historical candle HTTP calls off orderExecutor
    private final ExecutorService srRefreshExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "trend-vwap-sr-refresher");
        t.setDaemon(true);
        return t;
    });

    // Dedicated single-thread order & risk worker: eliminates race conditions
    private final ExecutorService orderExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "trend-vwap-order-worker");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean srRefreshQueued = new AtomicBoolean(false);
    private final AtomicBoolean monitorQueued   = new AtomicBoolean(false);
    private final AtomicBoolean hasActiveLegs   = new AtomicBoolean(true); // true at startup so first pass syncs DB

    // Shared immutable caches
    private final Map<String, SrActionPlan> latestPlanBySymbol   = new ConcurrentHashMap<>();
    private final Map<String, String>       latestExpiryBySymbol = new ConcurrentHashMap<>();
    private final Map<String, Indexes>      spotIndexBySymbol    = new ConcurrentHashMap<>();

    // Worker-exclusive mutable state (accessed ONLY on orderExecutor thread)
    private LocalDate                        stateDate                = LocalDate.now(IST);
    private long                             lastIdleDbSyncMs         = 0L;
    private final Map<String, ActiveTrade>   activeTradeBySymbol      = new HashMap<>();
    private final Map<String, Long>          lastEvaluatedCandleEpoch = new HashMap<>();
    private final Map<String, LocalDateTime> symbolCooldownUntil      = new HashMap<>();
    private final Set<String>                attemptedSrLevelKeys     = new HashSet<>();

    private record DepthQuote(BigDecimal ltp, BigDecimal bestBid, BigDecimal bestAsk, BigDecimal spreadPct) {}

    private static final class ActiveTrade {
        final Long orderId;
        final String underlying;
        final boolean isMcx;
        final boolean isBuySetup;
        final Action setupAction;
        final String optionSymbol;
        final String optionToken;
        final String optionExchSeg;
        final int quantity;
        final BigDecimal entryLtp;
        final BigDecimal spotInvalidation;
        final BigDecimal spotTarget;
        final BigDecimal zoneBuffer;
        final Instant entryTime;

        BigDecimal lowestLtpSeen;
        boolean breakevenLocked;
        boolean targetTrailTightened;
        int spotBreachHits;
        long lastSpotCheckMs;
        long lastRestOptionCheckMs;

        ActiveTrade(Long orderId, String underlying, boolean isMcx, SrActionPlan plan,
                    Token token, BigDecimal entryLtp) {
            this.orderId          = orderId;
            this.underlying       = underlying;
            this.isMcx            = isMcx;
            this.isBuySetup       = plan.isBuySetup();
            this.setupAction      = plan.action();
            this.optionSymbol     = token.getSymbol();
            this.optionToken      = token.getToken();
            this.optionExchSeg    = token.getExch_seg();
            this.quantity         = token.getQuantity();
            this.entryLtp         = entryLtp;
            this.spotInvalidation = plan.spotInvalidation();
            this.spotTarget       = plan.spotTarget();
            this.zoneBuffer       = plan.zoneBuffer();
            this.entryTime        = Instant.now();
            this.lowestLtpSeen    = entryLtp;
        }
    }

    @PreDestroy
    public void shutdownWorkers() {
        srRefreshExecutor.shutdownNow();
        orderExecutor.shutdownNow();
    }

    // =========================================================================
    // 1. Passive Expiry Cache Listener (No StraddleTrend entry logic used)
    // =========================================================================

    @EventListener
    public void onTrendTickEvent(TrendTickEvent event) {
        if (event == null || event.chart() == null) return;
        String name = event.chart().name();
        String expiry = event.chart().expiry();
        if (name != null && !name.isBlank() && expiry != null && !expiry.isBlank()) {
            String underlying = name.trim().toUpperCase();
            if (isTrackedSymbol(underlying)) {
                latestExpiryBySymbol.put(underlying, expiry.trim());
            }
        }
    }

    // =========================================================================
    // 2. Scheduled Entrypoints (Invoked by TrendVwapScheduler)
    // =========================================================================

    public void triggerSrRefresh() {
        if (!srRefreshQueued.compareAndSet(false, true)) {
            return;
        }
        srRefreshExecutor.execute(() -> {
            try {
                refreshAllSrPlansOffWorker();
            } catch (Throwable t) {
                log.error("❌ [{}] S/R refresh pass failed: {}", STRATEGY_NAME, t.getMessage(), t);
            } finally {
                srRefreshQueued.set(false);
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

    // =========================================================================
    // 3. Background S/R Refresh (Staggered & Rate-Limit Safe)
    // =========================================================================

    private void refreshAllSrPlansOffWorker() {
        Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
        if (strategy == null || !isExecutionEnabled(strategy)) {
            return;
        }

        LocalTime nowIst = LocalTime.now(IST);
        List<String> activeSymbols = getActiveSessionSymbols(nowIst);
        if (activeSymbols.isEmpty()) {
            return;
        }

        for (int i = 0; i < activeSymbols.size(); i++) {
            String underlying = activeSymbols.get(i);
            try {
                SrActionPlan plan = srService.evaluateIntradayPlan(underlying);
                if (plan == null) {
                    continue;
                }
                latestPlanBySymbol.put(underlying, plan);

                // Cache exact Indexes row used by SRService so live Spot SL matches 1:1
                spotIndexBySymbol.computeIfAbsent(underlying, srService::resolveInstrumentIndex);

                // Coalesced handoff: worker evaluates only the newest plan stored in latestPlanBySymbol
                orderExecutor.execute(() -> evaluateLatestPlanOnWorker(underlying));

                if (i + 1 < activeSymbols.size()) {
                    Thread.sleep(SR_SYMBOL_STAGGER_MS);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                log.error("❌ [{}][{}] S/R evaluation failed: {}", STRATEGY_NAME, underlying, t.getMessage(), t);
            }
        }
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
    // 4. Core Entry & Structural Evaluation (Runs Exclusively on orderExecutor)
    // =========================================================================

    private void evaluateLatestPlanOnWorker(String underlying) {
        try {
            resetDailyStateIfNewDay();

            SrActionPlan plan = latestPlanBySymbol.get(underlying);
            if (plan == null) return;

            if (Duration.between(plan.evaluatedAt(), Instant.now()).getSeconds() > MAX_PLAN_AGE_SECONDS) {
                return;
            }

            Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
            if (strategy == null || !isExecutionEnabled(strategy)) {
                return;
            }

            boolean isMcx = MCX_SYMBOLS.contains(underlying);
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

            // Gate 1: Hard EOD Cutoff
            LocalTime squareOffTime = isMcx ? MCX_SQUARE_OFF : NSE_SQUARE_OFF;
            if (!nowIst.isBefore(squareOffTime)) {
                if (!symbolActiveLegs.isEmpty()) {
                    executeExit(underlying, symbolActiveLegs, "EOD_SQUARE_OFF_" + underlying, false);
                }
                return;
            }

            // Gate 2: Manage Active Position on Closed 5m S/R Structure
            if (!symbolActiveLegs.isEmpty()) {
                checkClosedCandleStructuralExit(underlying, symbolActiveLegs, plan);
                return;
            }
            activeTradeBySymbol.remove(underlying);

            // Gate 3: Deduplicate Closed 5m Candle (Evaluate each 5m bar at most once)
            Long prevCandle = lastEvaluatedCandleEpoch.put(underlying, plan.candleEpochSec());
            if (prevCandle != null && prevCandle.longValue() == plan.candleEpochSec()) {
                return;
            }

            // Gate 4: Only act on Setup A (RECLAIM/REJECT) or Setup B (BREAKOUT/BREAKDOWN)
            if (!plan.isEntrySignal()) {
                if (plan.action() == Action.ARMED_BUY || plan.action() == Action.ARMED_SELL) {
                    log.info("👀 [{}][{}] {} | Px={} | {}",
                            STRATEGY_NAME, underlying, plan.action(), plan.currentPrice(), plan.reason());
                }
                return;
            }

            // Gate 5: Entry Window
            LocalTime entryStart = isMcx ? MCX_ENTRY_START : NSE_ENTRY_START;
            LocalTime entryEnd   = isMcx ? MCX_ENTRY_END   : NSE_ENTRY_END;
            if (nowIst.isBefore(entryStart) || nowIst.isAfter(entryEnd)) {
                log.info("⏭️ [{}][{}] SKIP {}: Outside entry window ({} IST, allowed {}–{})",
                        STRATEGY_NAME, underlying, plan.action(), nowIst, entryStart, entryEnd);
                return;
            }

            // Gate 6: Post-SL Cooldown
            LocalDateTime cooldownUntil = symbolCooldownUntil.get(underlying);
            if (cooldownUntil != null && LocalDateTime.now(IST).isBefore(cooldownUntil)) {
                log.info("⏭️ [{}][{}] SKIP {}: Cooldown active until {}",
                        STRATEGY_NAME, underlying, plan.action(), cooldownUntil.toLocalTime());
                return;
            }

            // Gate 7: Daily Quality Caps (Max Trades + 2-Strike Consecutive Loss Lockout)
            List<Orders> symbolClosedToday = loadTodayOrders().stream()
                    .filter(o -> o.getActive() == 0 && matchesUnderlying(o, underlying) && o.getPl() != null)
                    .sorted(Comparator.comparing(Orders::getId).reversed())
                    .toList();

            int maxTrades = strategy.getMaxDailyTrades() > 0
                    ? Math.min(strategy.getMaxDailyTrades(), DEFAULT_MAX_DAILY_TRADES)
                    : DEFAULT_MAX_DAILY_TRADES;
            if (symbolClosedToday.size() >= maxTrades) {
                log.info("⏭️ [{}][{}] SKIP {}: Max daily quality trades reached ({}/{})",
                        STRATEGY_NAME, underlying, plan.action(), symbolClosedToday.size(), maxTrades);
                return;
            }

            int consecutiveLosses = countConsecutiveLosses(symbolClosedToday);
            if (consecutiveLosses >= MAX_CONSECUTIVE_LOSSES) {
                log.info("🔒 [{}][{}] SKIP {}: Locked for day ({} consecutive losses)",
                        STRATEGY_NAME, underlying, plan.action(), consecutiveLosses);
                return;
            }

            // Gate 8: Candle Quality Veto (Rejects climax bars & >40% opposing wicks)
            if (!plan.candleQualityOk()) {
                log.info("⏭️ [{}][{}] SKIP {}: Failed 5m candle quality veto (climax/weak close/wick)",
                        STRATEGY_NAME, underlying, plan.action());
                return;
            }

            // Gate 9: Setup A Minimum Room-to-Risk Ratio (>= 2.0)
            boolean isReclaimOrReject = plan.action() == Action.RECLAIM_BUY || plan.action() == Action.REJECT_SELL;
            if (isReclaimOrReject && plan.spotTarget() != null) {
                if (plan.roomToRiskRatio() == null || plan.roomToRiskRatio().compareTo(MIN_ROOM_TO_RISK) < 0) {
                    log.info("⏭️ [{}][{}] SKIP {}: Insufficient Room-to-Risk ({} < {})",
                            STRATEGY_NAME, underlying, plan.action(), plan.roomToRiskRatio(), MIN_ROOM_TO_RISK);
                    return;
                }
            }

            // Gate 10: Level Fatigue Guard (Max 1 attempt per S/R wall level per day)
            String levelKey = buildSrLevelKey(underlying, plan);
            if (levelKey != null && attemptedSrLevelKeys.contains(levelKey)) {
                log.info("⏭️ [{}][{}] SKIP {}: S/R wall {} already attempted today",
                        STRATEGY_NAME, underlying, plan.action(), levelKey);
                return;
            }

            // Gate 11: Resolve Expiry & S/R-Anchored Option Strike
            String expiry = latestExpiryBySymbol.get(underlying);
            if (expiry == null || expiry.isBlank()) {
                log.warn("⚠️ [{}][{}] SKIP {}: Active option expiry not cached yet (waiting for TrendTickEvent)",
                        STRATEGY_NAME, underlying, plan.action());
                return;
            }

            String optionType = plan.isBuySetup() ? "PE" : "CE";
            BigDecimal selectedStrike = selectSrAnchoredStrike(underlying, plan);

            Optional<Token> tokenOpt = straddleTokenService.resolveOptionToken(
                    underlying, selectedStrike, optionType, expiry);
            if (tokenOpt.isEmpty()) {
                log.error("❌ [{}][{}] Could not resolve {} {} token for expiry {}",
                        STRATEGY_NAME, underlying, selectedStrike, optionType, expiry);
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

            // Gate 12: 5-Level Market Depth (Live Premium Floor + Bid-Ask Spread Cap)
            DepthQuote quote = fetchDepthQuote(token, isLive);
            if (quote == null || quote.ltp() == null || quote.ltp().compareTo(MIN_OPTION_PREMIUM) < 0) {
                log.info("⏭️ [{}][{}] SKIP {}: Live premium {} below min floor {}",
                        STRATEGY_NAME, underlying, plan.action(),
                        quote != null ? quote.ltp() : null, MIN_OPTION_PREMIUM);
                return;
            }

            BigDecimal maxSpread = isMcx ? MAX_SPREAD_PCT_MCX : MAX_SPREAD_PCT_NSE;
            if (quote.spreadPct() != null && quote.spreadPct().compareTo(maxSpread) > 0) {
                log.info("⏭️ [{}][{}] SKIP {}: Bid-Ask spread {}% exceeds cap {}% (bid={}, ask={})",
                        STRATEGY_NAME, underlying, plan.action(),
                        pctStr(quote.spreadPct()), pctStr(maxSpread), quote.bestBid(), quote.bestAsk());
                return;
            }

            // Gate 13: Re-verify Live Spot Has Not Broken Invalidation
            BigDecimal liveSpot = fetchLiveSpotLtp(underlying);
            if (liveSpot != null && isSpotBeyondInvalidation(liveSpot, plan.spotInvalidation(), plan.isBuySetup())) {
                log.info("⏭️ [{}][{}] SKIP {}: Live Spot ({}) already broke invalidation ({})",
                        STRATEGY_NAME, underlying, plan.action(), liveSpot, plan.spotInvalidation());
                return;
            }

            BigDecimal entryLtp = quote.ltp();
            token.setAskPrice(entryLtp);
            token.setEntryPrice(entryLtp);
            token.setStrike(selectedStrike);

            log.info("🚀 [{}][{}] Placing {} {}: {} | Strike={} | Qty={} | EstLTP={} | Spread={}% | SpotSL={} | Target={} | RR={}",
                    STRATEGY_NAME, underlying, isLive ? "LIVE" : "PAPER", plan.action(),
                    token.getSymbol(), selectedStrike, finalQty, entryLtp,
                    quote.spreadPct() != null ? pctStr(quote.spreadPct()) : "N/A",
                    plan.spotInvalidation(), plan.spotTarget(), plan.roomToRiskRatio());

            orderService.orderPlaceWithToken(token, STRATEGY_NAME, "SELL", true);

            // Confirm persisted active leg BEFORE recording context or sending Telegram alert
            Optional<Orders> savedOpt = orderRepository.findByNameAndTokenAndActive(
                    STRATEGY_NAME, token.getToken(), 1);
            if (savedOpt.isEmpty()) {
                log.error("❌ [{}][{}] Order placement did not persist an active leg for {} — alert suppressed",
                        STRATEGY_NAME, underlying, token.getSymbol());
                return;
            }

            Orders saved = savedOpt.get();
            saved.setStatus("OPEN");
            saved.setTradePhase("ENTRY");
            saved.setSignal(plan.action().name());
            orderRepository.save(saved);

            BigDecimal actualEntryLtp = (saved.getAskPrice() != null && saved.getAskPrice().signum() > 0)
                    ? saved.getAskPrice() : entryLtp;

            if (levelKey != null) {
                attemptedSrLevelKeys.add(levelKey);
            }
            hasActiveLegs.set(true);

            activeTradeBySymbol.put(underlying, new ActiveTrade(
                    saved.getId(), underlying, isMcx, plan, token, actualEntryLtp));

            sendEntryAlert(underlying, isLive, plan, token, actualEntryLtp);

        } catch (Throwable t) {
            log.error("❌ [{}][{}] Isolated S/R evaluation error: {}", STRATEGY_NAME, underlying, t.getMessage(), t);
        }
    }

    private void checkClosedCandleStructuralExit(String underlying, List<Orders> symbolLegs, SrActionPlan plan) {
        ActiveTrade ctx = activeTradeBySymbol.get(underlying);
        boolean isBuySetup = (ctx != null) ? ctx.isBuySetup : inferIsBuySetupFromLegs(symbolLegs);

        // 1. Opposite HTF trend flip
        if (isBuySetup && "SELL".equalsIgnoreCase(plan.allowedSide())) {
            executeExit(underlying, symbolLegs, "SR_TREND_FLIP_SELL_" + underlying, true);
            return;
        }
        if (!isBuySetup && "BUY".equalsIgnoreCase(plan.allowedSide())) {
            executeExit(underlying, symbolLegs, "SR_TREND_FLIP_BUY_" + underlying, true);
            return;
        }

        // 2. Closed 5m candle broke frozen Spot invalidation
        BigDecimal frozenSl = (ctx != null && ctx.spotInvalidation != null)
                ? ctx.spotInvalidation : plan.spotInvalidation();
        if (frozenSl != null && isSpotBeyondInvalidation(plan.currentPrice(), frozenSl, isBuySetup)) {
            log.warn("🛑 [{}][{}] Closed 5m candle ({}) broke frozen Spot SL ({}) — exiting",
                    STRATEGY_NAME, underlying, plan.currentPrice(), frozenSl);
            executeExit(underlying, symbolLegs, "SPOT_5M_SL_" + underlying, true);
        }
    }

    // =========================================================================
    // 5. Fast 2-Second Tight-SL & Profit-Trail Monitor (Runs on orderExecutor)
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
                continue; // Restarted leg without in-memory context: protected by ₹ cap + 5m S/R exit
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

                // Exit 4: Breakeven Lock & Profit Trail (tightened near opposing S/R target wall)
                if (!ctx.breakevenLocked && bestDecayPct.compareTo(BREAKEVEN_DECAY_PCT) >= 0) {
                    ctx.breakevenLocked = true;
                    log.info("🔒 [{}][{}] Breakeven locked at cost {} (best decay {}%)",
                            STRATEGY_NAME, underlying, ctx.entryLtp, pctStr(bestDecayPct));
                }

                BigDecimal trailSlLtp = resolveTrailingSlLtp(ctx, bestDecayPct);
                if (trailSlLtp != null && currentOptLtp.compareTo(trailSlLtp) >= 0) {
                    String reason = ctx.targetTrailTightened
                            ? "TARGET_WALL_TRAIL_" + underlying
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

            // Exit 6: Live Spot Frozen Invalidation & Target-Wall Proximity (throttled every 10s)
            if ((nowMs - ctx.lastSpotCheckMs) >= LIVE_SPOT_CHECK_INTERVAL_MS) {
                ctx.lastSpotCheckMs = nowMs;
                BigDecimal liveSpot = fetchLiveSpotLtp(underlying);
                if (liveSpot != null) {
                    if (ctx.spotInvalidation != null
                            && isSpotBeyondInvalidation(liveSpot, ctx.spotInvalidation, ctx.isBuySetup)) {
                        ctx.spotBreachHits++;
                        if (ctx.spotBreachHits >= SPOT_BREACH_CONFIRM_HITS) {
                            log.warn("🛑 [{}][{}] Live Spot ({}) held beyond frozen SL ({}) for {} checks — exiting",
                                    STRATEGY_NAME, underlying, liveSpot, ctx.spotInvalidation, ctx.spotBreachHits);
                            executeExit(underlying, symbolLegs, "SPOT_LIVE_SL_" + underlying, true);
                            continue;
                        }
                    } else {
                        ctx.spotBreachHits = 0;
                    }

                    // Tighten trail sharply once Spot approaches opposing S/R wall
                    if (!ctx.targetTrailTightened && ctx.spotTarget != null && ctx.zoneBuffer != null
                            && isNearTargetWall(liveSpot, ctx.spotTarget, ctx.zoneBuffer, ctx.isBuySetup)) {
                        ctx.targetTrailTightened = true;
                        log.info("🧱 [{}][{}] Spot ({}) reached opposing S/R wall ({}) — tightening profit trail",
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
        if (applyCooldown) {
            long mins = MCX_SYMBOLS.contains(underlying) ? COOLDOWN_MINS_MCX : COOLDOWN_MINS_NSE;
            symbolCooldownUntil.put(underlying, LocalDateTime.now(IST).plusMinutes(mins));
        }
        hasActiveLegs.set(!orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1).isEmpty());
    }

    // =========================================================================
    // 6. Depth, Strike & Risk Helpers
    // =========================================================================

    private DepthQuote fetchDepthQuote(Token token, boolean isLive) {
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
                return null; // In LIVE mode, never sell blindly without seeing bid-ask spread
            }
        }
        BigDecimal fallbackLtp = fetchLiveOptionLtp(token);
        return fallbackLtp != null ? new DepthQuote(fallbackLtp, null, null, null) : null;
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

    private BigDecimal selectSrAnchoredStrike(String underlying, SrActionPlan plan) {
        BigDecimal step = STRIKE_STEP_BY_SYMBOL.getOrDefault(underlying, DEFAULT_STRIKE_STEP);
        BigDecimal atm = roundToNearestStep(plan.currentPrice(), step);

        if (plan.action() == Action.RECLAIM_BUY && plan.strongSupport() != null) {
            BigDecimal wallStrike = floorToStep(plan.strongSupport(), step);
            BigDecimal minOtm = atm.subtract(step); // Clamp to ATM or max 1-strike OTM
            return wallStrike.max(minOtm).min(atm);
        }
        if (plan.action() == Action.REJECT_SELL && plan.strongResistance() != null) {
            BigDecimal wallStrike = ceilToStep(plan.strongResistance(), step);
            BigDecimal maxOtm = atm.add(step);      // Clamp to ATM or max 1-strike OTM
            return wallStrike.min(maxOtm).max(atm);
        }
        return atm; // Setup B (Breakout/Breakdown): ATM strike
    }

    private BigDecimal roundToNearestStep(BigDecimal price, BigDecimal step) {
        return price.divide(step, 0, RoundingMode.HALF_UP).multiply(step).setScale(0, RoundingMode.HALF_UP);
    }

    private BigDecimal floorToStep(BigDecimal price, BigDecimal step) {
        return price.divide(step, 0, RoundingMode.FLOOR).multiply(step).setScale(0, RoundingMode.HALF_UP);
    }

    private BigDecimal ceilToStep(BigDecimal price, BigDecimal step) {
        return price.divide(step, 0, RoundingMode.CEILING).multiply(step).setScale(0, RoundingMode.HALF_UP);
    }

    private BigDecimal resolveSymbolOpenPnL(List<Orders> symbolLegs, ActiveTrade ctx,
                                            Map<Long, BigDecimal> livePnLMap, long nowMs) {
        boolean allPresent = symbolLegs.stream().allMatch(leg -> livePnLMap.containsKey(leg.getId()));
        if (allPresent) {
            return symbolLegs.stream()
                    .map(leg -> livePnLMap.get(leg.getId()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        // WebSocket PnL missing: do NOT silently assume 0; fall back to throttled REST quote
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
        // SHORT option: PnL = (entryLtp - currentLtp) * qty  =>  currentLtp = entryLtp - PnL / qty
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
        if (entryLtp == null || entryLtp.signum() <= 0 || currentLtp == null) {
            return BigDecimal.ZERO;
        }
        return entryLtp.subtract(currentLtp).divide(entryLtp, 4, RoundingMode.HALF_UP);
    }

    private boolean isSpotBeyondInvalidation(BigDecimal spot, BigDecimal invalidation, boolean isBuySetup) {
        if (spot == null || invalidation == null) return false;
        return isBuySetup
                ? spot.compareTo(invalidation) < 0
                : spot.compareTo(invalidation) > 0;
    }

    private boolean isNearTargetWall(BigDecimal spot, BigDecimal target, BigDecimal buf, boolean isBuySetup) {
        BigDecimal margin = buf.multiply(TARGET_WALL_BUFFER_MULT);
        return isBuySetup
                ? spot.compareTo(target.subtract(margin)) >= 0
                : spot.compareTo(target.add(margin)) <= 0;
    }

    private String buildSrLevelKey(String underlying, SrActionPlan plan) {
        BigDecimal wall = switch (plan.action()) {
            case RECLAIM_BUY, BREAKDOWN_SELL -> plan.strongSupport();
            case REJECT_SELL, BREAKOUT_BUY   -> plan.strongResistance();
            default                          -> null;
        };
        if (wall == null) return null;
        return underlying + ":" + plan.action().name() + ":" + wall.setScale(0, RoundingMode.HALF_UP);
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

    private boolean inferIsBuySetupFromLegs(List<Orders> legs) {
        return legs.stream().anyMatch(l -> "PE".equalsIgnoreCase(resolveLegOptionType(l)));
    }

    private void resetDailyStateIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (!today.equals(stateDate)) {
            stateDate = today;
            lastEvaluatedCandleEpoch.clear();
            symbolCooldownUntil.clear();
            attemptedSrLevelKeys.clear();
            activeTradeBySymbol.clear();
            log.info("🌅 [{}] Cleared daily S/R state for {}", STRATEGY_NAME, today);
        }
    }

    private boolean isTrackedSymbol(String underlying) {
        return NSE_SYMBOLS.contains(underlying) || MCX_SYMBOLS.contains(underlying);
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
        // Avoid LocalTime.MAX nanosecond rounding into next day in PostgreSQL TIMESTAMP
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

    private void sendEntryAlert(String underlying, boolean isLive, SrActionPlan plan,
                                Token token, BigDecimal entryLtp) {
        try {
            String mode = isLive ? "🔴 LIVE" : "📝 PAPER";
            BigDecimal slPct = MCX_SYMBOLS.contains(underlying) ? HARD_SL_PCT_MCX : HARD_SL_PCT_NSE;
            String msg = String.format(
                    "🚀 <b>%s [%s - %s] — %s</b>\n"
                            + "Symbol: <code>%s</code> | Qty: %d\n"
                            + "Entry LTP: <code>%s</code> | Hard SL: +%s%%\n"
                            + "Spot: %s | Spot SL: %s | Target: %s",
                    mode, STRATEGY_NAME, underlying, plan.action().name(),
                    token.getSymbol(), token.getQuantity(),
                    fmt(entryLtp), pctStr(slPct),
                    fmt(plan.currentPrice()), fmt(plan.spotInvalidation()),
                    plan.spotTarget() != null ? fmt(plan.spotTarget()) : "OPEN");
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
