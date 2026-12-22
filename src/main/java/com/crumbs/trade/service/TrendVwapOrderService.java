package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.angelbroking.smartapi.SmartConnect;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.Token;
import com.crumbs.trade.dto.TrendChartResponse;
import com.crumbs.trade.dto.TrendPointDto;
import com.crumbs.trade.dto.TrendState;
import com.crumbs.trade.dto.TrendTickEvent;
import com.crumbs.trade.entity.Orders;
import com.crumbs.trade.entity.RiskConfiguration;
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.OrderRepository;
import com.crumbs.trade.repo.RiskConfigurationRepository;
import com.crumbs.trade.repo.StrategyRepo;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;

@Service
@RequiredArgsConstructor
public class TrendVwapOrderService {

    private static final Logger log = LoggerFactory.getLogger(TrendVwapOrderService.class);

    // =========================================================================
    // CONFIGURATION (Edit symbols, lots, windows & per-symbol risk here)
    // =========================================================================
    public static final String STRATEGY_NAME = "TREND_VWAP";

    private static final Set<String> NSE_SYMBOLS = Set.of(
            "NIFTY", "BANKNIFTY", "SENSEX"
    );

    private static final Set<String> MCX_SYMBOLS = Set.of(
            "CRUDEOIL", "CRUDEOILM", "GOLDM", "SILVERM", "NATURALGAS"
    );

    // Lot multiplier per symbol (multiplied by Indexes.lotsize; default = 1 lot)
    private static final int DEFAULT_LOTS = 1;
    private static final Map<String, Integer> LOTS_BY_SYMBOL = Map.of(
            "NIFTY",      1,
            "BANKNIFTY",  1,
            "SENSEX",     1,
            "CRUDEOIL",   1,
            "CRUDEOILM",  1,
            "GOLDM",      1,
            "SILVERM",    1,
            "NATURALGAS", 1
    );

    // Per-symbol max loss in ₹ (fallback: risk_configurations -> strategy.maxloss -> DEFAULT_MAX_LOSS)
    // Note: Keep risk_configurations.max_loss_limit >= the highest value configured here.
    private static final BigDecimal DEFAULT_MAX_LOSS = new BigDecimal("5000.00");
    private static final Map<String, BigDecimal> MAX_LOSS_BY_SYMBOL = Map.of(
            "NIFTY",      new BigDecimal("5000.00"),
            "BANKNIFTY",  new BigDecimal("5000.00"),
            "SENSEX",     new BigDecimal("5000.00"),
            "CRUDEOIL",   new BigDecimal("5000.00"),
            "CRUDEOILM",  new BigDecimal("5000.00"),
            "GOLDM",      new BigDecimal("5000.00"),
            "SILVERM",    new BigDecimal("5000.00"),
            "NATURALGAS", new BigDecimal("5000.00")
    );

    // false = per-order SL (each order gets its own limit; symbol can re-enter up to max_daily_trades)
    // true  = per-symbol daily limit (locks only that symbol for the day; other symbols keep trading)
    private static final boolean LOCK_SYMBOL_FOR_DAY_ON_MAX_LOSS = false;

    // Session windows (IST)
    private static final ZoneId IST                = ZoneId.of("Asia/Kolkata");
    private static final LocalTime NSE_ENTRY_START = LocalTime.of(9, 35);
    private static final LocalTime NSE_ENTRY_END   = LocalTime.of(14, 45);
    private static final LocalTime NSE_SQUARE_OFF  = LocalTime.of(15, 20);

    private static final LocalTime MCX_ENTRY_START = LocalTime.of(9, 0);
    private static final LocalTime MCX_ENTRY_END   = LocalTime.of(22, 45);
    private static final LocalTime MCX_SQUARE_OFF  = LocalTime.of(23, 20);

    // Freshness, VWAP exit & daily cap guards
    private static final long MAX_STALE_CANDLE_MINS        = 5L;
    private static final boolean MAX_TRADES_PER_UNDERLYING = true; // true = cap per symbol, false = global cap
    private static final int VWAP_EXIT_CONSECUTIVE_HITS    = 5;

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
    private final AngelOne                    angelOne;
    private final AngelOneService             angelOneService;
    private final TelegramService             telegramService;

    // Dedicated single-thread worker: isolates order execution & broker sleeps from chart/scheduler threads
    private final ExecutorService orderExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "trend-vwap-order-worker");
        t.setDaemon(true);
        return t;
    });

    // Prevents duplicate 2-second monitor tasks piling up in the queue while a broker call is in flight
    private final AtomicBoolean monitorQueued = new AtomicBoolean(false);

    // Tracks consecutive VWAP breaches per underlying (accessed exclusively on orderExecutor thread)
    private final Map<String, Integer> vwapBreachCount = new HashMap<>();

    @PreDestroy
    public void shutdownWorker() {
        orderExecutor.shutdownNow();
    }

    // =========================================================================
    // 1. Non-Blocking Event Listener (Decoupled From StraddleTrendScheduler)
    // =========================================================================

    @EventListener
    public void onTrendTickEvent(TrendTickEvent event) {
        if (event == null || event.chart() == null) {
            return;
        }
        TrendChartResponse chart = event.chart();
        if (chart.latest() == null || chart.name() == null) {
            return;
        }

        String underlying = chart.name().trim().toUpperCase();
        boolean isDirectional = chart.latest().confirmedState() != null
                && chart.latest().confirmedState() != TrendState.SIDEWAYS;

        boolean isNse = NSE_SYMBOLS.contains(underlying);
        boolean isMcx = MCX_SYMBOLS.contains(underlying);
        if (!isNse && !isMcx) {
            if (isDirectional) {
                log.info("⏭️ [{}][{}] SKIP: Symbol not in NSE/MCX allowlist", STRATEGY_NAME, underlying);
            }
            return;
        }

        if (isDirectional) {
            log.info("📥 [{}][{}] Queuing directional tick: state={} | spot={} | candleTs={}",
                    STRATEGY_NAME, underlying, chart.latest().confirmedState(),
                    chart.latest().spot(), chart.latest().timestamp());
        }

        // Non-blocking handoff: returns immediately to StraddleTrendScheduler
        orderExecutor.execute(() -> {
            try {
                Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
                if (strategy == null || !isExecutionEnabled(strategy)) {
                    if (isDirectional) {
                        log.info("⏭️ [{}][{}] SKIP: Strategy '{}' missing/disabled (active={}, live={}, paper={})",
                                STRATEGY_NAME, underlying, STRATEGY_NAME,
                                strategy != null ? strategy.getActive() : "null",
                                strategy != null ? strategy.getLive() : "null",
                                strategy != null ? strategy.getPapertrade() : "null");
                    }
                    return;
                }
                processTickOnWorker(chart, underlying, isMcx, strategy);
            } catch (Throwable t) {
                log.error("❌ [{}][{}] Isolated order tick error ({}): {}",
                        STRATEGY_NAME, underlying, chart.expiry(), t.getMessage(), t);
            }
        });
    }

    // =========================================================================
    // 2. Risk Monitor & EOD Entrypoints (Invoked by TrendVwapScheduler)
    // =========================================================================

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

    private void monitorActivePositionsOnWorker() {
        List<Orders> allActiveLegs = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
        if (allActiveLegs.isEmpty()) {
            vwapBreachCount.clear();
            return;
        }

        Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
        List<Orders> todayOrders = LOCK_SYMBOL_FOR_DAY_ON_MAX_LOSS ? loadTodayOrders() : List.of();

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

            // Feeds WebSocket LTP & updates liveUiCachePnL for this symbol's leg(s) independently
            if (monitorOrderService.evaluateAndClose(symbolLegs, STRATEGY_NAME, null)) {
                vwapBreachCount.remove(underlying);
                log.warn("🛡️ [{}][{}] Leg(s) closed by MonitorOrderService risk engine", STRATEGY_NAME, underlying);
                continue;
            }

            BigDecimal negativeLimit = resolveMaxLossLimit(underlying, strategy).abs().negate();

            BigDecimal symbolOpenPnL = symbolLegs.stream()
                    .map(leg -> monitorOrderService.getLivePnLForUI()
                            .getOrDefault(leg.getId(), BigDecimal.ZERO))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal effectivePnL = symbolOpenPnL;
            if (LOCK_SYMBOL_FOR_DAY_ON_MAX_LOSS) {
                BigDecimal symbolRealizedPnL = todayOrders.stream()
                        .filter(o -> o.getActive() == 0 && o.getPl() != null)
                        .filter(o -> matchesUnderlying(o, underlying))
                        .map(Orders::getPl)
                        .reduce(BigDecimal.ZERO, BigDecimal::add);
                effectivePnL = symbolRealizedPnL.add(symbolOpenPnL);
            }

            if (effectivePnL.compareTo(negativeLimit) <= 0) {
                vwapBreachCount.remove(underlying);
                String reason = LOCK_SYMBOL_FOR_DAY_ON_MAX_LOSS
                        ? "DAILY_MAX_LOSS_" + underlying
                        : "ORDER_MAX_LOSS_" + underlying;
                log.warn("🛑 [{}][{}] Max loss breached (PnL={} <= {}) — force exiting {} leg(s)",
                        STRATEGY_NAME, underlying, effectivePnL, negativeLimit, symbolLegs.size());
                monitorOrderService.forceExit(symbolLegs, STRATEGY_NAME, reason);
            }
        }
    }

    private void squareOffSegmentOnWorker(Set<String> segmentSymbols, String reason) {
        try {
            segmentSymbols.forEach(vwapBreachCount::remove);

            List<Orders> allActive = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
            List<Orders> segmentLegs = allActive.stream()
                    .filter(o -> !"EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()))
                    .filter(o -> segmentSymbols.contains(extractUnderlyingPrefix(o.getSymbol())))
                    .toList();

            if (!segmentLegs.isEmpty()) {
                log.warn("⏰ [{}] Scheduled {} liquidating {} leg(s)", STRATEGY_NAME, reason, segmentLegs.size());
                monitorOrderService.forceExit(segmentLegs, STRATEGY_NAME, reason);
            }
        } catch (Throwable t) {
            log.error("❌ [{}] {} failed: {}", STRATEGY_NAME, reason, t.getMessage(), t);
        }
    }

    // =========================================================================
    // 3. Core Entry / Exit Decision Logic (Runs Exclusively on Order Worker Thread)
    // =========================================================================

    @SneakyThrows
    private void processTickOnWorker(
            TrendChartResponse chart,
            String underlying,
            boolean isMcx,
            Strategy strategy) throws Exception {

        TrendPointDto latest = chart.latest();
        boolean isDirectional = latest.confirmedState() != null
                && latest.confirmedState() != TrendState.SIDEWAYS;
        LocalTime nowIst = LocalTime.now(IST);

        List<Orders> allActiveLegs = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);

        List<Orders> symbolActiveLegs = allActiveLegs.stream()
                .filter(o -> matchesUnderlying(o, underlying))
                .toList();

        boolean symbolExitInProgress = symbolActiveLegs.stream()
                .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
        if (symbolExitInProgress) {
            log.info("⏳ [{}][{}] Exit already in progress — skipping tick", STRATEGY_NAME, underlying);
            return;
        }

        List<Orders> todayOrders = loadTodayOrders();

        // Gate 1: Hard EOD Square-Off (15:20 NSE / 23:20 MCX)
        LocalTime squareOffTime = isMcx ? MCX_SQUARE_OFF : NSE_SQUARE_OFF;
        if (!nowIst.isBefore(squareOffTime)) {
            vwapBreachCount.remove(underlying);
            if (!symbolActiveLegs.isEmpty()) {
                log.warn("⏰ [{}][{}] EOD square-off triggered at {} IST", STRATEGY_NAME, underlying, nowIst);
                monitorOrderService.forceExit(symbolActiveLegs, STRATEGY_NAME, "EOD_SQUARE_OFF_" + underlying);
            } else if (isDirectional) {
                log.info("⏭️ [{}][{}] SKIP: Past EOD square-off (now={} IST, cutoff={} IST)",
                        STRATEGY_NAME, underlying, nowIst, squareOffTime);
            }
            return;
        }

        // Gate 2: Per-Order / Per-Symbol Max Loss Guard (Never blocks other symbols)
        BigDecimal negativeLimit = resolveMaxLossLimit(underlying, strategy).abs().negate();

        BigDecimal symbolOpenPnL = symbolActiveLegs.stream()
                .map(leg -> monitorOrderService.getLivePnLForUI()
                        .getOrDefault(leg.getId(), BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        if (LOCK_SYMBOL_FOR_DAY_ON_MAX_LOSS) {
            List<Orders> symbolTodayClosed = todayOrders.stream()
                    .filter(o -> o.getActive() == 0 && matchesUnderlying(o, underlying))
                    .toList();

            BigDecimal symbolRealizedPnL = symbolTodayClosed.stream()
                    .filter(o -> o.getPl() != null)
                    .map(Orders::getPl)
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            BigDecimal symbolNetPnL = symbolRealizedPnL.add(symbolOpenPnL);
            boolean symbolMaxLossEarlier = symbolTodayClosed.stream()
                    .filter(o -> o.getExitReason() != null)
                    .anyMatch(o -> o.getExitReason().toUpperCase().contains("MAX_LOSS"));

            if (symbolNetPnL.compareTo(negativeLimit) <= 0) {
                if (!symbolActiveLegs.isEmpty()) {
                    vwapBreachCount.remove(underlying);
                    log.warn("🛑 [{}][{}] Daily max loss breached (Realized={} + Open={} = {} <= {}) — exiting",
                            STRATEGY_NAME, underlying, symbolRealizedPnL, symbolOpenPnL, symbolNetPnL, negativeLimit);
                    monitorOrderService.forceExit(symbolActiveLegs, STRATEGY_NAME, "DAILY_MAX_LOSS_" + underlying);
                } else if (isDirectional) {
                    log.info("🔒 [{}][{}] SKIP: Symbol daily max-loss lockout (realized={}, limit={})",
                            STRATEGY_NAME, underlying, symbolRealizedPnL, negativeLimit);
                }
                return;
            }

            if (symbolMaxLossEarlier || symbolRealizedPnL.compareTo(negativeLimit) <= 0) {
                if (isDirectional) {
                    log.info("🔒 [{}][{}] SKIP: Symbol daily max-loss lockout (breachedEarlier={}, realized={}, limit={})",
                            STRATEGY_NAME, underlying, symbolMaxLossEarlier, symbolRealizedPnL, negativeLimit);
                }
                return;
            }
        } else if (!symbolActiveLegs.isEmpty() && symbolOpenPnL.compareTo(negativeLimit) <= 0) {
            vwapBreachCount.remove(underlying);
            log.warn("🛑 [{}][{}] Order max loss breached (Open={} <= {}) — exiting",
                    STRATEGY_NAME, underlying, symbolOpenPnL, negativeLimit);
            monitorOrderService.forceExit(symbolActiveLegs, STRATEGY_NAME, "ORDER_MAX_LOSS_" + underlying);
            return;
        }

        // Gate 3: Manage Open Leg(s) for This Underlying — Opposite Trend-Flip & Consecutive VWAP Exit
        if (!symbolActiveLegs.isEmpty()) {
            manageOpenLegs(symbolActiveLegs, latest, underlying);
            return;
        }
        vwapBreachCount.remove(underlying);

        // Gate 4: Fresh Directional Entry Guards
        LocalTime entryStart = isMcx ? MCX_ENTRY_START : NSE_ENTRY_START;
        LocalTime entryEnd   = isMcx ? MCX_ENTRY_END   : NSE_ENTRY_END;
        if (nowIst.isBefore(entryStart) || nowIst.isAfter(entryEnd)) {
            if (isDirectional) {
                log.info("⏭️ [{}][{}] SKIP: Outside entry window (now={} IST, allowed={}–{})",
                        STRATEGY_NAME, underlying, nowIst, entryStart, entryEnd);
            }
            return;
        }

        if (!isFreshCandle(latest.timestamp())) {
            if (isDirectional) {
                LocalDateTime nowDt = LocalDateTime.now(IST);
                long ageMins = latest.timestamp() != null
                        ? Duration.between(latest.timestamp(), nowDt).toMinutes() : -999;
                log.info("⏭️ [{}][{}] SKIP: Stale candle (candleTs={}, nowIst={}, ageMins={})",
                        STRATEGY_NAME, underlying, latest.timestamp(), nowDt, ageMins);
            }
            return;
        }

        if (strategy.getMaxDailyTrades() > 0) {
            long closedCountToday = todayOrders.stream()
                    .filter(o -> o.getActive() == 0)
                    .filter(o -> !MAX_TRADES_PER_UNDERLYING || matchesUnderlying(o, underlying))
                    .count();
            if (closedCountToday >= strategy.getMaxDailyTrades()) {
                if (isDirectional) {
                    log.info("⏭️ [{}][{}] SKIP: Max daily trades reached ({}/{})",
                            STRATEGY_NAME, underlying, closedCountToday, strategy.getMaxDailyTrades());
                }
                return;
            }
        }

        // Skip fresh entry if trend is already fading (>= 2m pending shift)
        if (latest.pendingState() != null && latest.pendingMinutes() >= 2.0) {
            if (isDirectional) {
                log.info("⏭️ [{}][{}] SKIP: Trend fading -> {} ({}m)",
                        STRATEGY_NAME, underlying, latest.pendingState(), latest.pendingMinutes());
            }
            return;
        }

        String action = trendService.resolveDirectionalAction(latest);
        if (!"SELL_PE".equals(action) && !"SELL_CE".equals(action)) {
            if (isDirectional) {
                log.info("⏭️ [{}][{}] SKIP: Action={} (priceSignal={})",
                        STRATEGY_NAME, underlying, action, latest.priceSignal());
            }
            return;
        }

        String optionType = "SELL_PE".equals(action) ? "PE" : "CE";

        // Gate 5: Sold Leg LTP <= VWAP Confirmation
        BigDecimal legPrice = "PE".equals(optionType) ? latest.atmPePrice() : latest.atmCePrice();
        BigDecimal legVwap  = "PE".equals(optionType) ? latest.atmPeVwap()  : latest.atmCeVwap();

        if (!isLtpInEntryBand(legPrice, legVwap)) {
            log.info("⏳ [{}][{}] {} confirmed ({}), ATM {} LTP ({}) outside entry band [80%-100% of VWAP {}]",
                    STRATEGY_NAME, underlying, latest.confirmedState(), latest.atmStrike(),
                    optionType, legPrice, legVwap);
            return;
        }

        // Gate 6: Resolve Token From Indexes & Place Naked Short Entry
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
            log.error("❌ [{}][{}] Invalid lotSize ({}) for {} — aborting entry",
                    STRATEGY_NAME, underlying, lotSize, token.getSymbol());
            return;
        }
        token.setQuantity(finalQty);

        BigDecimal entryLtp = fetchLiveOptionLtp(token, legPrice);
        token.setAskPrice(entryLtp);
        token.setEntryPrice(entryLtp);
        token.setStrike(latest.atmStrike());

        boolean isLive = "Y".equalsIgnoreCase(strategy.getLive());
        log.info("🚀 [{}][{}] Placing {} ENTRY: {} | Strike={} | Qty={} ({} lot) | LTP={} | VWAP={} | Trend={}",
                STRATEGY_NAME, underlying, isLive ? "LIVE" : "PAPER", token.getSymbol(),
                latest.atmStrike(), finalQty, lots, entryLtp, legVwap, latest.confirmedState());

        vwapBreachCount.remove(underlying);
        orderService.orderPlaceWithToken(token, STRATEGY_NAME, "SELL", true);

        // Normalize status/tradePhase/signal to prevent null-status NPE in MonitorOrderService
        orderRepository.findByNameAndTokenAndActive(STRATEGY_NAME, token.getToken(), 1)
                .ifPresent(saved -> {
                    saved.setStatus("OPEN");
                    saved.setTradePhase("ENTRY");
                    saved.setSignal(STRATEGY_NAME);
                    orderRepository.save(saved);
                });

        sendEntryAlert(underlying, isLive, token, entryLtp, legVwap, latest);
    }

    private void manageOpenLegs(List<Orders> symbolActiveLegs, TrendPointDto latest, String underlying) {
        TrendState state = latest.confirmedState();

        // 1. Exit immediately on opposite directional flip (BULLISH <-> BEARISH; ignore SIDEWAYS)
        if (state == TrendState.BULLISH || state == TrendState.BEARISH) {
            String expectedOpt = (state == TrendState.BULLISH) ? "PE" : "CE";
            List<Orders> opposingLegs = symbolActiveLegs.stream()
                    .filter(leg -> !expectedOpt.equalsIgnoreCase(resolveLegOptionType(leg)))
                    .toList();

            if (!opposingLegs.isEmpty()) {
                vwapBreachCount.remove(underlying);
                String reason = "TREND_FLIP_" + state.name() + "_" + underlying;
                log.info("🔄 [{}][{}] Active leg opposes {} trend — force exiting ({})",
                        STRATEGY_NAME, underlying, state, reason);
                monitorOrderService.forceExit(opposingLegs, STRATEGY_NAME, reason);
                return;
            }
        }

        // 2. Exit after 5 consecutive ticks where sold leg LTP is above VWAP
        boolean vwapBreached = symbolActiveLegs.stream()
                .anyMatch(leg -> isSoldLegAboveVwap(leg, latest));

        if (vwapBreached) {
            int hits = vwapBreachCount.merge(underlying, 1, Integer::sum);
            if (hits >= VWAP_EXIT_CONSECUTIVE_HITS) {
                vwapBreachCount.remove(underlying);
                String reason = "VWAP_BREACH_" + underlying;
                log.info("📈 [{}][{}] Sold leg above VWAP for {}/{} consecutive hits @ {} — force exiting ({})",
                        STRATEGY_NAME, underlying, hits, VWAP_EXIT_CONSECUTIVE_HITS, latest.timeLabel(), reason);
                monitorOrderService.forceExit(symbolActiveLegs, STRATEGY_NAME, reason);
            } else {
                log.info("⚠️ [{}][{}] VWAP breach {}/{} @ {} — holding position",
                        STRATEGY_NAME, underlying, hits, VWAP_EXIT_CONSECUTIVE_HITS, latest.timeLabel());
            }
        } else if (vwapBreachCount.remove(underlying) != null) {
            log.info("✅ [{}][{}] Back at/below VWAP @ {} — reset breach counter",
                    STRATEGY_NAME, underlying, latest.timeLabel());
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private boolean isExecutionEnabled(Strategy strategy) {
        if (!"Y".equalsIgnoreCase(strategy.getActive())) {
            return false;
        }
        return "Y".equalsIgnoreCase(strategy.getLive())
                || "Y".equalsIgnoreCase(strategy.getPapertrade());
    }

    private boolean matchesUnderlying(Orders leg, String underlying) {
        if (leg == null || underlying == null) {
            return false;
        }
        return underlying.equalsIgnoreCase(extractUnderlyingPrefix(leg.getSymbol()));
    }

    private String extractUnderlyingPrefix(String tradingSymbol) {
        if (tradingSymbol == null || tradingSymbol.isBlank()) {
            return "";
        }
        String s = tradingSymbol.trim().toUpperCase();
        int i = 0;
        while (i < s.length() && Character.isLetter(s.charAt(i))) {
            i++;
        }
        return s.substring(0, i);
    }

    private boolean isLtpAtOrBelowVwap(BigDecimal price, BigDecimal vwap) {
        return price != null && vwap != null
                && price.compareTo(BigDecimal.ZERO) > 0
                && vwap.compareTo(BigDecimal.ZERO) > 0
                && price.compareTo(vwap) <= 0;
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
        if (candleIstTs == null) {
            return false;
        }
        LocalDateTime nowIst = LocalDateTime.now(IST);
        long ageMins = Duration.between(candleIstTs, nowIst).toMinutes();
        return ageMins >= -2 && ageMins <= MAX_STALE_CANDLE_MINS;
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
                if (parsed.compareTo(BigDecimal.ZERO) > 0) {
                    return parsed;
                }
            } catch (NumberFormatException ignored) {
                // fallback to default
            }
        }
        return DEFAULT_MAX_LOSS;
    }

    private List<Orders> loadTodayOrders() {
        LocalDate todayIst = LocalDate.now(IST);
        ZoneId sysZone = ZoneId.systemDefault();
        LocalDateTime start = ZonedDateTime.of(todayIst, LocalTime.MIN, IST)
                .withZoneSameInstant(sysZone).toLocalDateTime();
        LocalDateTime end = ZonedDateTime.of(todayIst, LocalTime.MAX, IST)
                .withZoneSameInstant(sysZone).toLocalDateTime();
        return orderRepository.findOrdersByNameAndDateRange(STRATEGY_NAME, start, end);
    }

    private BigDecimal fetchLiveOptionLtp(Token token, BigDecimal fallbackPrice) {
        try {
            SmartConnect sc = angelOne.signIn();
            if (sc != null) {
                BigDecimal ltp = angelOneService.getcurrentPrice(
                        sc, token.getExch_seg(), token.getSymbol(), token.getToken(), "ltp");
                if (ltp != null && ltp.compareTo(BigDecimal.ZERO) > 0) {
                    return ltp;
                }
            }
        } catch (Exception e) {
            log.warn("⚠️ Live LTP fetch failed for {}, using straddle_intraday price {}: {}",
                    token.getSymbol(), fallbackPrice, e.getMessage());
        }
        return fallbackPrice != null ? fallbackPrice : BigDecimal.ZERO;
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

    private void sendEntryAlert(
            String underlying,
            boolean isLive,
            Token token,
            BigDecimal entryLtp,
            BigDecimal vwap,
            TrendPointDto latest) {
        try {
            String mode = isLive ? "🔴 LIVE" : "📝 PAPER";
            String msg = String.format(
                    "🚀 <b>%s [%s - %s] — SHORT ENTRY</b>\n"
                            + "Symbol: <code>%s</code> | Qty: %d\n"
                            + "Entry LTP: <code>%.2f</code> (VWAP: %.2f)\n"
                            + "Trend: <b>%s</b> | Spot: %.1f | Time: %s",
                    mode, STRATEGY_NAME, underlying, token.getSymbol(), token.getQuantity(),
                    entryLtp, vwap, latest.confirmedState(), latest.spot(), latest.timeLabel());
            telegramService.sendToNewChat(msg);
        } catch (Exception ex) {
            log.warn("Failed to send entry Telegram alert for {}: {}", underlying, ex.getMessage());
        }
    }

    private boolean isLtpInEntryBand(BigDecimal price, BigDecimal vwap) {
        if (!isLtpAtOrBelowVwap(price, vwap)) {
            return false;
        }
        BigDecimal minAllowed = vwap.multiply(new BigDecimal("0.80")); // max 20% below VWAP
        return price.compareTo(minAllowed) >= 0;
    }
}
