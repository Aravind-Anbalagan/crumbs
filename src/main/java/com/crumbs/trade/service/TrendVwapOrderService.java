package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import lombok.SneakyThrows;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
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

@Service
@RequiredArgsConstructor
public class TrendVwapOrderService {

    private static final Logger log = LoggerFactory.getLogger(TrendVwapOrderService.class);

    // =========================================================================
    // CONFIGURATION (Edit symbols, lots, windows & limits here)
    // =========================================================================
    public static final String STRATEGY_NAME = "TREND_VWAP";

    private static final Set<String> NSE_SYMBOLS = Set.of(
            "NIFTY", "BANKNIFTY", "SENSEX"
    );

    private static final Set<String> MCX_SYMBOLS = Set.of(
            "CRUDEOIL", "GOLDM", "SILVERM"
    );

    // Lot multiplier per symbol (multiplied by Indexes.lotsize; default = 1 lot)
    private static final int DEFAULT_LOTS = 1;
    private static final Map<String, Integer> LOTS_BY_SYMBOL = Map.of(
            "NIFTY",     1,
            "BANKNIFTY", 1,
            "SENSEX",    1,
            "CRUDEOIL",  1,
            "GOLDM",     1,
            "SILVERM",   1
    );

    // Session windows (IST)
    private static final ZoneId IST                = ZoneId.of("Asia/Kolkata");
    private static final LocalTime NSE_ENTRY_START = LocalTime.of(9, 35);
    private static final LocalTime NSE_ENTRY_END   = LocalTime.of(14, 45);
    private static final LocalTime NSE_SQUARE_OFF  = LocalTime.of(15, 20);

    private static final LocalTime MCX_ENTRY_START = LocalTime.of(16, 15);
    private static final LocalTime MCX_ENTRY_END   = LocalTime.of(22, 45);
    private static final LocalTime MCX_SQUARE_OFF  = LocalTime.of(23, 20);

    // Risk & freshness guards
    private static final BigDecimal DEFAULT_MAX_LOSS       = new BigDecimal("5000.00");
    private static final long MAX_STALE_CANDLE_MINS        = 5L;
    private static final boolean MAX_TRADES_PER_UNDERLYING = true; // true = cap per symbol, false = global cap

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
        boolean isNse = NSE_SYMBOLS.contains(underlying);
        boolean isMcx = MCX_SYMBOLS.contains(underlying);
        if (!isNse && !isMcx) {
            return;
        }

        // Non-blocking handoff: returns immediately to StraddleTrendScheduler
        orderExecutor.execute(() -> {
            try {
                Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
                if (strategy == null || !isExecutionEnabled(strategy)) {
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
    // 2. Fast 2-Second Risk Monitor Loop (Offloaded to Order Worker Thread)
    // =========================================================================

    @Scheduled(cron = "*/2 * 9-23 * * MON-FRI", zone = "Asia/Kolkata")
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

    private void monitorActivePositionsOnWorker() {
        List<Orders> allActiveLegs = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
        if (allActiveLegs.isEmpty()) {
            return;
        }

        boolean exitInProgress = allActiveLegs.stream()
                .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
        if (exitInProgress) {
            return;
        }

        // Feeds WebSocket LTP, refreshes liveUiCachePnL, and triggers HARD_MAX_LOSS_BREACHED
        if (monitorOrderService.evaluateAndClose(allActiveLegs, STRATEGY_NAME, null)) {
            log.warn("🛡️ [{}] Active leg(s) closed by MonitorOrderService risk engine", STRATEGY_NAME);
            return;
        }

        // Cumulative daily max loss check (Today Realized + Current Open <= -Limit)
        Strategy strategy = strategyRepo.findByName(STRATEGY_NAME);
        BigDecimal negativeLimit = resolveMaxLossLimit(strategy).abs().negate();

        List<Orders> todayOrders = loadTodayOrders();
        BigDecimal realizedPnL = todayOrders.stream()
                .filter(o -> o.getActive() == 0 && o.getPl() != null)
                .map(Orders::getPl)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal openPnL = allActiveLegs.stream()
                .map(leg -> monitorOrderService.getLivePnLForUI()
                        .getOrDefault(leg.getId(), BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal netDayPnL = realizedPnL.add(openPnL);
        if (netDayPnL.compareTo(negativeLimit) <= 0) {
            log.warn("🛑 [{}] Cumulative daily max loss breached (Realized={} + Open={} = {} <= {}) — force exiting",
                    STRATEGY_NAME, realizedPnL, openPnL, netDayPnL, negativeLimit);
            monitorOrderService.forceExit(allActiveLegs, STRATEGY_NAME, "DAILY_MAX_LOSS_BREACHED");
        }
    }

    // =========================================================================
    // 3. Guaranteed EOD Auto Square-Off Schedulers (Offloaded to Order Worker)
    // =========================================================================

    @Scheduled(cron = "0 20 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void eodSquareOffNse() {
        orderExecutor.execute(() -> squareOffSegmentOnWorker(NSE_SYMBOLS, "EOD_SQUARE_OFF_NSE"));
    }

    @Scheduled(cron = "0 20 23 * * MON-FRI", zone = "Asia/Kolkata")
    public void eodSquareOffMcx() {
        orderExecutor.execute(() -> squareOffSegmentOnWorker(MCX_SYMBOLS, "EOD_SQUARE_OFF_MCX"));
    }

    private void squareOffSegmentOnWorker(Set<String> segmentSymbols, String reason) {
        try {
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
    // Core Entry / Exit Decision Logic (Runs Exclusively on Order Worker Thread)
    // =========================================================================

    @SneakyThrows
    private void processTickOnWorker(
            TrendChartResponse chart,
            String underlying,
            boolean isMcx,
            Strategy strategy) throws Exception {

        TrendPointDto latest = chart.latest();
        LocalTime nowIst = LocalTime.now(IST);

        List<Orders> allActiveLegs = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);

        boolean anyExitInProgress = allActiveLegs.stream()
                .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
        if (anyExitInProgress) {
            log.info("⏳ [{}][{}] Exit already in progress — skipping tick", STRATEGY_NAME, underlying);
            return;
        }

        List<Orders> symbolActiveLegs = allActiveLegs.stream()
                .filter(o -> matchesUnderlying(o, underlying))
                .toList();

        List<Orders> todayOrders = loadTodayOrders();

        // Gate 1: Hard EOD Square-Off (15:20 NSE / 23:20 MCX)
        LocalTime squareOffTime = isMcx ? MCX_SQUARE_OFF : NSE_SQUARE_OFF;
        if (!nowIst.isBefore(squareOffTime)) {
            if (!symbolActiveLegs.isEmpty()) {
                log.warn("⏰ [{}][{}] EOD square-off triggered at {} IST", STRATEGY_NAME, underlying, nowIst);
                monitorOrderService.forceExit(symbolActiveLegs, STRATEGY_NAME, "EOD_SQUARE_OFF_" + underlying);
            }
            return;
        }

        // Gate 2: Daily Hard Max Loss Lockout (Blocks Re-Entry After Breach)
        BigDecimal negativeLimit = resolveMaxLossLimit(strategy).abs().negate();

        BigDecimal realizedPnL = todayOrders.stream()
                .filter(o -> o.getActive() == 0 && o.getPl() != null)
                .map(Orders::getPl)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal openPnL = allActiveLegs.stream()
                .map(leg -> monitorOrderService.getLivePnLForUI()
                        .getOrDefault(leg.getId(), BigDecimal.ZERO))
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal netDayPnL = realizedPnL.add(openPnL);

        boolean maxLossBreachedEarlier = todayOrders.stream()
                .filter(o -> o.getActive() == 0 && o.getExitReason() != null)
                .anyMatch(o -> o.getExitReason().toUpperCase().contains("MAX_LOSS"));

        if (netDayPnL.compareTo(negativeLimit) <= 0) {
            if (!allActiveLegs.isEmpty()) {
                log.warn("🛑 [{}] Daily max loss breached (Realized={} + Open={} = {} <= {}) — liquidating all {} leg(s)",
                        STRATEGY_NAME, realizedPnL, openPnL, netDayPnL, negativeLimit, allActiveLegs.size());
                monitorOrderService.forceExit(allActiveLegs, STRATEGY_NAME, "DAILY_MAX_LOSS_BREACHED");
            }
            return;
        }

        if (maxLossBreachedEarlier || realizedPnL.compareTo(negativeLimit) <= 0) {
            return;
        }

        // Gate 3: Manage Open Leg(s) for This Underlying — Trend-Flip Exit Only
        if (!symbolActiveLegs.isEmpty()) {
            manageOpenLegs(symbolActiveLegs, latest, underlying);
            return;
        }

        // Gate 4: Fresh Directional Entry Guards
        LocalTime entryStart = isMcx ? MCX_ENTRY_START : NSE_ENTRY_START;
        LocalTime entryEnd   = isMcx ? MCX_ENTRY_END   : NSE_ENTRY_END;
        if (nowIst.isBefore(entryStart) || nowIst.isAfter(entryEnd)) {
            return;
        }

        if (!isFreshCandle(latest.timestamp())) {
            log.debug("⏭️ [{}][{}] Skipping fresh entry — candle {} is stale",
                    STRATEGY_NAME, underlying, latest.timestamp());
            return;
        }

        if (strategy.getMaxDailyTrades() > 0) {
            long closedCountToday = todayOrders.stream()
                    .filter(o -> o.getActive() == 0)
                    .filter(o -> !MAX_TRADES_PER_UNDERLYING || matchesUnderlying(o, underlying))
                    .count();
            if (closedCountToday >= strategy.getMaxDailyTrades()) {
                return;
            }
        }

        // Skip fresh entry if trend is already fading (>= 5m pending shift)
        if (latest.pendingState() != null && latest.pendingMinutes() >= 5.0) {
            return;
        }

        String action = trendService.resolveDirectionalAction(latest);
        if (!"SELL_PE".equals(action) && !"SELL_CE".equals(action)) {
            return;
        }

        String optionType = "SELL_PE".equals(action) ? "PE" : "CE";

        // Gate 5: Sold Leg LTP <= VWAP Confirmation
        BigDecimal legPrice = "PE".equals(optionType) ? latest.atmPePrice() : latest.atmCePrice();
        BigDecimal legVwap  = "PE".equals(optionType) ? latest.atmPeVwap()  : latest.atmCeVwap();

        if (!isLtpAtOrBelowVwap(legPrice, legVwap)) {
            log.info("⏳ [{}][{}] {} confirmed ({}), waiting for ATM {} LTP ({}) <= VWAP ({})",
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
        if (state == null) {
            return;
        }

        if (state == TrendState.SIDEWAYS) {
            log.info("🔄 [{}][{}] Trend flipped to SIDEWAYS @ {} — exiting {} leg(s)",
                    STRATEGY_NAME, underlying, latest.timeLabel(), symbolActiveLegs.size());
            monitorOrderService.forceExit(symbolActiveLegs, STRATEGY_NAME, "TREND_FLIP_SIDEWAYS_" + underlying);
            return;
        }

        String expectedOpt = (state == TrendState.BULLISH) ? "PE" : "CE";
        List<Orders> opposingLegs = symbolActiveLegs.stream()
                .filter(leg -> !expectedOpt.equalsIgnoreCase(resolveLegOptionType(leg)))
                .toList();

        if (!opposingLegs.isEmpty()) {
            String reason = "TREND_FLIP_" + state.name() + "_" + underlying;
            log.info("🔄 [{}][{}] Active leg opposes {} trend — force exiting ({})",
                    STRATEGY_NAME, underlying, state, reason);
            monitorOrderService.forceExit(opposingLegs, STRATEGY_NAME, reason);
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

    private boolean isFreshCandle(LocalDateTime candleIstTs) {
        if (candleIstTs == null) {
            return false;
        }
        LocalDateTime nowIst = LocalDateTime.now(IST);
        long ageMins = Duration.between(candleIstTs, nowIst).toMinutes();
        return ageMins >= -2 && ageMins <= MAX_STALE_CANDLE_MINS;
    }

    private BigDecimal resolveMaxLossLimit(Strategy strategy) {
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
}