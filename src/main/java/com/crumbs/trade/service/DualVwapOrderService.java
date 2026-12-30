package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.angelbroking.smartapi.SmartConnect;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.Token;
import com.crumbs.trade.dto.TrendChartResponse;
import com.crumbs.trade.dto.DualVwapDtos.*;
import com.crumbs.trade.entity.*;
import com.crumbs.trade.repo.*;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DualVwapOrderService {

    private static final Logger log = LoggerFactory.getLogger(DualVwapOrderService.class);

    public static final String STRATEGY_NAME = "DUAL_VWAP";
    private static final String RISK_PREFIX  = "DUAL_VWAP_";
    private static final String SRC_TREND    = "TREND_VWAP";
    private static final String SRC_DOM      = "VWAP_DOMINANCE";
    private static final String PAPER_ORDER  = "1";
    private static final String EXCH_MCX     = "MCX";

    private static final boolean REQUIRE_EXACT_SAME_STRIKE = false;

    private static final BigDecimal FALLBACK_MAX_LOSS = new BigDecimal("5000.00");
    private static final BigDecimal FALLBACK_TARGET   = new BigDecimal("5000.00");

    private static final ZoneId IST              = ZoneId.of("Asia/Kolkata");
    private static final LocalTime EQUITY_SQ_OFF = LocalTime.of(15, 20);
    private static final LocalTime MCX_SQ_OFF    = LocalTime.of(23, 20);
    private static final long MAX_ENTRY_AGE_MINS = 5L;
    private static final long LTP_SAMPLE_SECS    = 15L;
    private static final Pattern MSG_EXPIRY_PAT  = Pattern.compile("\\((\\d{2}[A-Z]{3}\\d{2})\\)");

    private final AlertRepo                   alertRepo;
    private final OrderRepository             orderRepository;
    private final StrategyRepo                strategyRepo;
    private final RiskConfigurationRepository riskConfigRepository;
    private final StraddleTrendCache          trendCache;
    private final StraddleTokenService        straddleTokenService;
    private final OrderService                orderService;
    private final MonitorOrderService         monitorOrderService;
    private final AngelOne                    angelOne;
    private final AngelOneService             angelOneService;
    private final TelegramService             telegramService;

    // Live LTP time-series buffer keyed by "SYMBOL|YYYY-MM-DD"
    private final Map<String, CopyOnWriteArrayList<PricePointDto>> livePriceSeries = new ConcurrentHashMap<>();
    private volatile LocalDate seriesDate = LocalDate.now(IST);

    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dual-vwap-order-worker");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean pollQueued    = new AtomicBoolean(false);
    private final AtomicBoolean monitorQueued = new AtomicBoolean(false);

    @PreDestroy
    public void shutdown() {
        worker.shutdownNow();
    }

    // =========================================================================
    // 1. Live Alert Sync Loop (Every 3s)
    // =========================================================================

    @Scheduled(cron = "*/3 * 9-23 * * MON-FRI", zone = "Asia/Kolkata")
    public void pollAlertsForExecution() {
        if (!pollQueued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                syncLiveExecutionsOnWorker();
            } catch (Throwable t) {
                log.error("❌ [{}] Execution poll failed: {}", STRATEGY_NAME, t.getMessage(), t);
            } finally {
                pollQueued.set(false);
            }
        });
    }

    // =========================================================================
    // 2. Fast 2-Second Risk Monitor + Live LTP Chart Sampler
    // =========================================================================

    @Scheduled(cron = "*/2 * 9-23 * * MON-FRI", zone = "Asia/Kolkata")
    public void triggerRiskMonitor() {
        if (!monitorQueued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                LocalDate today = LocalDate.now(IST);
                resetPriceSeriesIfNewDay(today);

                List<Orders> allActive = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
                if (allActive.isEmpty()) return;

                Map<String, List<Orders>> byRiskKey = allActive.stream()
                        .collect(Collectors.groupingBy(this::resolveRiskKeyFromOrder));

                for (Map.Entry<String, List<Orders>> entry : byRiskKey.entrySet()) {
                    String rKey = entry.getKey();
                    List<Orders> legs = entry.getValue();

                    boolean exiting = legs.stream()
                            .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
                    if (exiting) continue;

                    ensureRiskConfigExists(rKey);
                    monitorOrderService.evaluateAndClose(legs, rKey, null);

                    // Sample live LTP from MonitorOrderService for the time-series line chart
                    for (Orders leg : legs) {
                        BigDecimal ltp = monitorOrderService.getLiveLtpForUI().get(leg.getId());
                        if (ltp != null && ltp.compareTo(BigDecimal.ZERO) > 0) {
                            String sym = extractSymbolFromRiskKey(rKey, leg.getSymbol());
                            Integer strike = leg.getStrike() != null ? leg.getStrike().intValue() : null;
                            recordLivePriceSample(sym, today, LocalDateTime.now(IST), ltp, strike);
                        }
                    }
                }
            } catch (Throwable t) {
                log.error("❌ [{}] Risk monitor error: {}", STRATEGY_NAME, t.getMessage(), t);
            } finally {
                monitorQueued.set(false);
            }
        });
    }

    // =========================================================================
    // 3. Exchange-Driven EOD Auto Square-Off
    // =========================================================================

    @Scheduled(cron = "0 20 15 * * MON-FRI", zone = "Asia/Kolkata")
    public void eodSquareOffNonMcx() {
        worker.execute(() -> squareOffByExchange(false, "EOD_SQUARE_OFF_EQ_FO"));
    }

    @Scheduled(cron = "0 20 23 * * MON-FRI", zone = "Asia/Kolkata")
    public void eodSquareOffMcx() {
        worker.execute(() -> squareOffByExchange(true, "EOD_SQUARE_OFF_MCX"));
    }

    private void squareOffByExchange(boolean mcxOnly, String reason) {
        List<Orders> allActive = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);
        Map<String, List<Orders>> byRiskKey = allActive.stream()
                .filter(o -> !"EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()))
                .filter(o -> mcxOnly == isMcxExchange(o.getExchange()))
                .collect(Collectors.groupingBy(this::resolveRiskKeyFromOrder));

        for (Map.Entry<String, List<Orders>> e : byRiskKey.entrySet()) {
            String rKey = e.getKey();
            log.warn("⏰ [{}] {} liquidating {} leg(s)", rKey, reason, e.getValue().size());
            monitorOrderService.forceExit(e.getValue(), rKey, reason);
        }
    }

    // =========================================================================
    // 4. UI Read API (Scoped to Latest Session Date via idx_alert_sent_at)
    // =========================================================================

    public BoardResponse buildBoard(String symbolFilter) {
        String symFilter = (symbolFilter != null && !symbolFilter.isBlank())
                ? symbolFilter.trim().toUpperCase()
                : null;

        Strategy master = strategyRepo.findByName(STRATEGY_NAME);

        // Latest available trading date (ordered DESC in SQL)
        List<java.sql.Date> recentDates = alertRepo.findRecentDualVwapDates();
        LocalDate targetDate = recentDates.isEmpty()
                ? LocalDate.now(IST)
                : recentDates.get(0).toLocalDate();
        boolean isToday = targetDate.equals(LocalDate.now(IST));

        LocalDateTime startOfDay = targetDate.atStartOfDay();
        LocalDateTime endOfDay   = targetDate.plusDays(1).atStartOfDay();

        List<Alert> alerts = (symFilter == null)
                ? alertRepo.findDualVwapAlertsForWindow(startOfDay, endOfDay)
                : alertRepo.findDualVwapAlertsForWindow(startOfDay, endOfDay, symFilter);

        List<Orders> dayOrders = loadOrdersForDate(targetDate);

        Map<String, List<Alert>> bySymbol = alerts.stream()
                .collect(Collectors.groupingBy(
                        a -> a.getSymbol().trim().toUpperCase(),
                        LinkedHashMap::new,
                        Collectors.toList()));

        List<SymbolBoardDto> symbolBoards = bySymbol.entrySet().stream()
                .map(e -> evaluateSymbolBoard(e.getKey(), targetDate, e.getValue(), dayOrders, isToday))
                .toList();

        return BoardResponse.builder()
                .tradeDate(targetDate)
                .liveToday(isToday)
                .executionMode(resolveExecutionMode(master))
                .exactStrikeMode(REQUIRE_EXACT_SAME_STRIKE)
                .updatedAt(LocalDateTime.now(IST))
                .summary(buildSummary(symbolBoards))
                .symbols(symbolBoards)
                .build();
    }

    public List<LocalDate> getAvailableDates() {
        return alertRepo.findRecentDualVwapDates().stream()
                .map(java.sql.Date::toLocalDate)
                .toList();
    }

    // =========================================================================
    // 5. Execution Sync (Worker Thread — Uses idx_alert_sent_at)
    // =========================================================================

    private void syncLiveExecutionsOnWorker() {
        Strategy master = strategyRepo.findByName(STRATEGY_NAME);
        if (master == null || !isExecutionEnabled(master)) return;

        LocalDate today = LocalDate.now(IST);
        LocalTime nowIst = LocalTime.now(IST);

        // Query only today's window via idx_alert_sent_at instead of scanning entire alert history
        LocalDateTime startOfDay = today.atStartOfDay();
        LocalDateTime endOfDay   = today.plusDays(1).atStartOfDay();

        List<Alert> todayAlerts = alertRepo.findDualVwapAlertsForWindow(startOfDay, endOfDay);
        if (todayAlerts.isEmpty()) return;

        List<Orders> todayOrders = loadOrdersForDate(today);
        List<Orders> allActive   = orderRepository.findAllByNameAndActive(STRATEGY_NAME, 1);

        Map<String, List<Alert>> bySymbol = todayAlerts.stream()
                .collect(Collectors.groupingBy(
                        a -> a.getSymbol().trim().toUpperCase(),
                        LinkedHashMap::new,
                        Collectors.toList()));

        for (Map.Entry<String, List<Alert>> e : bySymbol.entrySet()) {
            String sym = e.getKey();
            String rKey = riskKey(sym);

            SymbolBoardDto board = evaluateSymbolBoard(sym, today, e.getValue(), todayOrders, true);

            List<Orders> symbolActiveLegs = allActive.stream()
                    .filter(o -> rKey.equalsIgnoreCase(resolveRiskKeyFromOrder(o)))
                    .toList();

            boolean exitInProgress = symbolActiveLegs.stream()
                    .anyMatch(o -> "EXIT_IN_PROGRESS".equalsIgnoreCase(o.getTradePhase()));
            if (exitInProgress) continue;

            // A) Active leg → check if card closed via opposite signal (EXIT)
            if (!symbolActiveLegs.isEmpty()) {
                Orders active = symbolActiveLegs.get(0);
                String cycleId = active.getTradeCycleId();
                Optional<SetupCardDto> matched = board.getCards().stream()
                        .filter(c -> Objects.equals(c.getTradeCycleId(), cycleId))
                        .findFirst();

                if (matched.isPresent() && matched.get().getStatus() == CardStatus.EXIT) {
                    String reason = matched.get().getOutcomeReason();
                    log.info("🔄 [{}] Opposite signal EXIT ({}) — closing {}",
                            rKey, reason, active.getSymbol());
                    monitorOrderService.forceExit(symbolActiveLegs, rKey, reason);
                }
                continue;
            }

            // B) Flat → check if currentCard is ENTRY (2/2 signals active)
            SetupCardDto current = board.getCurrentCard();
            if (current == null || current.getStatus() != CardStatus.ENTRY) continue;

            boolean alreadyTradedCycle = todayOrders.stream()
                    .anyMatch(o -> Objects.equals(o.getTradeCycleId(), current.getTradeCycleId()));
            if (alreadyTradedCycle) continue;

            if (master.getMaxDailyTrades() > 0) {
                long closedForSym = todayOrders.stream()
                        .filter(o -> o.getActive() == 0 && rKey.equalsIgnoreCase(resolveRiskKeyFromOrder(o)))
                        .count();
                if (closedForSym >= master.getMaxDailyTrades()) continue;
            }

            long ageMins = Duration.between(current.getEntryAt(), LocalDateTime.now(IST)).toMinutes();
            if (ageMins < -2 || ageMins > MAX_ENTRY_AGE_MINS) continue;

            placeSingleStrikeEntry(sym, rKey, master, current, e.getValue(), nowIst);
        }
    }

    private void placeSingleStrikeEntry(String sym, String rKey, Strategy master,
                                        SetupCardDto card, List<Alert> symbolAlerts,
                                        LocalTime nowIst) {
        try {
            String optionType = "BULL".equals(card.getBias()) ? "PE" : "CE";
            String expiry = resolveExpiry(sym, symbolAlerts);
            if (expiry == null || expiry.isBlank()) {
                log.error("❌ [{}] Expiry could not be resolved for {} — skipping entry", rKey, sym);
                return;
            }

            BigDecimal strikeBd = BigDecimal.valueOf(card.getEntryStrike());
            Optional<Token> tokenOpt = straddleTokenService.resolveOptionToken(sym, strikeBd, optionType, expiry);
            if (tokenOpt.isEmpty()) {
                log.error("❌ [{}] Token not found for {} {} {} ({})", rKey, sym, strikeBd, optionType, expiry);
                return;
            }

            Token token = tokenOpt.get();
            LocalTime cutoff = isMcxExchange(token.getExch_seg()) ? MCX_SQ_OFF : EQUITY_SQ_OFF;
            if (!nowIst.isBefore(cutoff)) return;

            ensureRiskConfigExists(rKey);

            int lotSize = token.getQuantity();
            int lots = (master != null && master.getQuantity() > 0) ? master.getQuantity() : 1;
            int finalQty = lotSize * lots;
            if (finalQty <= 0) return;

            token.setQuantity(finalQty);
            BigDecimal fallback = card.getEntryPrice() != null ? card.getEntryPrice() : BigDecimal.ZERO;
            BigDecimal entryLtp = fetchLiveLtp(token, fallback);
            token.setAskPrice(entryLtp);
            token.setEntryPrice(entryLtp);
            token.setStrike(strikeBd);

            boolean isLive = "Y".equalsIgnoreCase(master.getLive());
            orderService.orderPlaceWithToken(token, STRATEGY_NAME, "SELL", true);

            orderRepository.findByNameAndTokenAndActive(STRATEGY_NAME, token.getToken(), 1)
                    .ifPresent(saved -> {
                        saved.setStatus("OPEN");
                        saved.setTradePhase("ENTRY");
                        saved.setSide("SELL");
                        saved.setOptionType(optionType);
                        saved.setSignal(rKey);
                        saved.setTradeCycleId(card.getTradeCycleId());
                        orderRepository.save(saved);
                    });

            recordLivePriceSample(sym, LocalDate.now(IST), LocalDateTime.now(IST), entryLtp, card.getEntryStrike());
            sendTelegramEntry(rKey, isLive, token, entryLtp, card);
        } catch (Exception | SmartAPIException ex) {
            log.error("❌ [{}] Entry failed for {}: {}", rKey, card.getTradeCycleId(), ex.getMessage(), ex);
        }
    }

    // =========================================================================
    // 6. State Machine + Time-Series Chart Builder
    // =========================================================================

    private SymbolBoardDto evaluateSymbolBoard(String symbol, LocalDate tradeDate,
                                               List<Alert> alerts, List<Orders> dayOrders,
                                               boolean isToday) {
        String rKey = riskKey(symbol);

        List<Orders> symbolOrders = dayOrders.stream()
                .filter(o -> rKey.equalsIgnoreCase(resolveRiskKeyFromOrder(o)))
                .toList();

        Map<String, Orders> ordersByCycle = symbolOrders.stream()
                .filter(o -> o.getTradeCycleId() != null)
                .collect(Collectors.toMap(Orders::getTradeCycleId, o -> o, (a, b) -> b));

        boolean isMcx = resolveIsMcxSegment(symbol, symbolOrders, alerts);
        String segment      = isMcx ? "MCX"   : "NSE";
        String sessionStart = isMcx ? "16:00" : "09:15";
        String sessionEnd   = isMcx ? "23:30" : "15:30";

        List<SetupCardDto> cards = new ArrayList<>();
        List<PricePointDto> chartPoints = new ArrayList<>();
        List<SignalMarkerDto> chartMarkers = new ArrayList<>();

        SetupCardDto openCard = null;
        int seq = 0;

        for (Alert a : alerts) {
            if (a.getStrike() == null || a.getSignalType() == null) continue;

            // Check if MonitorOrderService already closed an ENTRY card (SL/TARGET) before this alert
            if (openCard != null && openCard.getStatus() == CardStatus.ENTRY) {
                Orders linked = ordersByCycle.get(openCard.getTradeCycleId());
                if (linked != null && linked.getActive() == 0
                        && (linked.getClosedOn() == null || !linked.getClosedOn().isAfter(a.getSentAt()))) {
                    applyOrderClosure(openCard, linked, chartPoints, chartMarkers);
                    openCard = null;
                }
            }

            String source = resolveSource(a);
            String dir    = resolveDirection(a.getSignalType());
            int strike    = a.getStrike();

            // ── FLAT → Open READY on 1st directional alert ─────────────────
            if (openCard == null) {
                if ("BULL".equals(dir) || "BEAR".equals(dir)) {
                    openCard = createReadyCard(++seq, symbol, rKey, tradeDate, dir, source, a);
                    cards.add(openCard);
                    BigDecimal px = alertLegPrice(dir, a);
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "READY", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), "1/2 Ready (" + source + ")");
                }
                continue;
            }

            // ── READY → VOID or promote to ENTRY ───────────────────────────
            if (openCard.getStatus() == CardStatus.READY) {
                BigDecimal px = alertLegPrice(openCard.getBias(), a);

                if ("SIDEWAYS".equals(dir)) {
                    String reason = "SIDEWAYS before 2nd signal";
                    markVoid(openCard, a, source, px, reason);
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "VOID", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), reason);
                    openCard = null;
                    continue;
                }

                if (!openCard.getBias().equals(dir)) {
                    String reason = "Opposite signal (" + a.getSignalType() + ")";
                    markVoid(openCard, a, source, px, reason);
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "VOID", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), reason);

                    openCard = createReadyCard(++seq, symbol, rKey, tradeDate, dir, source, a);
                    cards.add(openCard);
                    BigDecimal revPx = alertLegPrice(dir, a);
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), revPx, strike,
                            "READY", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), "1/2 Ready reverse (" + source + ")");
                    continue;
                }

                boolean sameSourceActive = SRC_TREND.equals(source)
                        ? openCard.getTrendVwap().isActive()
                        : openCard.getVwapDominance().isActive();

                if (sameSourceActive) {
                    openCard.setReadyStrike(strike);
                    openCard.setReadyAt(a.getSentAt());
                    lightLamp(openCard, source, a);
                    openCard.getEvents().add(event(a, source, px, "READY", "Updated ready strike to " + strike));
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "READY", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), "Ready strike updated to " + strike);
                    continue;
                }

                if (!isConfirmStrikeValid(openCard.getBias(), openCard.getReadyStrike(), strike)) {
                    String reason = REQUIRE_EXACT_SAME_STRIKE
                            ? "Strike mismatch (" + strike + " != " + openCard.getReadyStrike() + ")"
                            : "Adverse strike (" + strike + " vs " + openCard.getReadyStrike() + ")";
                    markVoid(openCard, a, source, px, reason);
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "VOID", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), reason);
                    openCard = null;
                    continue;
                }

                Orders linked = ordersByCycle.get(openCard.getTradeCycleId());
                promoteToEntry(openCard, source, a, linked);
                BigDecimal entryPx = openCard.getEntryPrice();
                addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), entryPx, strike,
                        "ENTRY", source, a.getSignalType(), openCard.getTradeAction(),
                        openCard.getTradeCycleId(),
                        "2/2 Confirmed → " + openCard.getTradeAction() + " " + strike + " @ " + fmtPx(entryPx));
                continue;
            }

            // ── ENTRY → Hold SIDEWAYS/same-side; EXIT on 1st opposite ──────
            if (openCard.getStatus() == CardStatus.ENTRY) {
                BigDecimal px = alertLegPrice(openCard.getBias(), a);

                if ("SIDEWAYS".equals(dir)) {
                    openCard.setHoldingSideways(true);
                    openCard.getEvents().add(event(a, source, px, "SIDEWAYS",
                            "SIDEWAYS @ " + strike + " — Holding " + openCard.getTradeAction() + " " + openCard.getEntryStrike()));
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "SIDEWAYS", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), "Momentum slowed — Holding");
                    continue;
                }

                if (openCard.getBias().equals(dir)) {
                    openCard.setHoldingSideways(false);
                    openCard.getEvents().add(event(a, source, px, "HOLD",
                            "Same-side signal (" + a.getSignalType() + " @ " + strike + ") — Holding"));
                    addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), px, strike,
                            "HOLD", source, a.getSignalType(), openCard.getTradeAction(),
                            openCard.getTradeCycleId(), "Same-side confirmation @ " + strike);
                    continue;
                }

                Orders linked = ordersByCycle.get(openCard.getTradeCycleId());
                markSignalExit(openCard, source, a, linked);
                BigDecimal exitPx = openCard.getExitPrice() != null ? openCard.getExitPrice() : px;
                addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), exitPx, strike,
                        "EXIT", source, a.getSignalType(), openCard.getTradeAction(),
                        openCard.getTradeCycleId(), "Opposite signal exit: " + a.getSignalType());

                // Exit signal immediately opens reverse READY
                openCard = createReadyCard(++seq, symbol, rKey, tradeDate, dir, source, a);
                cards.add(openCard);
                BigDecimal revPx = alertLegPrice(dir, a);
                addChartPointAndMarker(chartPoints, chartMarkers, a.getSentAt(), revPx, strike,
                        "READY", source, a.getSignalType(), openCard.getTradeAction(),
                        openCard.getTradeCycleId(), "1/2 Ready reverse (" + source + ")");
            }
        }

        // Reconcile still-open card with live MonitorOrderService LTP / closed Orders / EOD
        BigDecimal latestLiveLtp = null;
        if (openCard != null) {
            if (openCard.getStatus() == CardStatus.ENTRY) {
                Orders linked = ordersByCycle.get(openCard.getTradeCycleId());
                if (linked != null && linked.getActive() == 0) {
                    applyOrderClosure(openCard, linked, chartPoints, chartMarkers);
                } else if (linked != null && linked.getActive() == 1) {
                    attachOrderSnapshot(openCard, linked, true);
                    latestLiveLtp = openCard.getCurrentPrice();
                } else if (!isToday) {
                    openCard.setStatus(CardStatus.EXIT);
                    openCard.setActiveStage(3);
                    openCard.setOutcomeReason("EOD_SQUARE_OFF");
                }
            } else if (!isToday && openCard.getStatus() == CardStatus.READY) {
                openCard.setStatus(CardStatus.VOID);
                openCard.setActiveStage(2);
                openCard.setVoidReason("Session ended before 2nd signal confirmed");
            }
        }

        // Merge sampled live LTP ticks from MonitorOrderService
        List<PricePointDto> sampled = livePriceSeries.get(seriesKey(symbol, tradeDate));
        if (sampled != null && !sampled.isEmpty()) {
            chartPoints.addAll(sampled);
        }

        // Append latest live LTP tip so the line extends right up to current time
        if (isToday && openCard != null && openCard.getStatus() == CardStatus.ENTRY && latestLiveLtp != null) {
            chartPoints.add(PricePointDto.builder()
                    .time(LocalDateTime.now(IST))
                    .price(latestLiveLtp)
                    .strike(openCard.getEntryStrike())
                    .source("LIVE_LTP")
                    .build());
        }

        chartPoints.sort(Comparator.comparing(PricePointDto::getTime));
        chartMarkers.sort(Comparator.comparing(SignalMarkerDto::getTime));

        SetupCardDto currentCard = (openCard != null
                && (openCard.getStatus() == CardStatus.READY || openCard.getStatus() == CardStatus.ENTRY))
                ? openCard : null;

        // Determine active/latest entry reference for chart horizontal line
        SetupCardDto refEntryCard = (currentCard != null && currentCard.getStatus() == CardStatus.ENTRY)
                ? currentCard
                : cards.stream()
                .filter(c -> c.getEntryPrice() != null)
                .reduce((first, second) -> second)
                .orElse(null);

        BigDecimal currentPrice = latestLiveLtp;
        if (currentPrice == null && !chartPoints.isEmpty()) {
            currentPrice = chartPoints.get(chartPoints.size() - 1).getPrice();
        }

        return SymbolBoardDto.builder()
                .symbol(symbol)
                .segment(segment)
                .sessionStart(sessionStart)
                .sessionEnd(sessionEnd)
                .latestStatus(cards.isEmpty() ? null : cards.get(cards.size() - 1).getStatus())
                .activeTradeAction(refEntryCard != null ? refEntryCard.getTradeAction() : null)
                .activeEntryStrike(refEntryCard != null ? refEntryCard.getEntryStrike() : null)
                .activeEntryPrice(refEntryCard != null ? refEntryCard.getEntryPrice() : null)
                .currentPrice(currentPrice)
                .chartPoints(chartPoints)
                .chartMarkers(chartMarkers)
                .currentCard(currentCard)
                .cards(cards)
                .build();
    }

    // =========================================================================
    // Live Price Sampling & Helpers
    // =========================================================================

    private void resetPriceSeriesIfNewDay(LocalDate today) {
        if (!today.equals(seriesDate)) {
            livePriceSeries.clear();
            seriesDate = today;
        }
    }

    private void recordLivePriceSample(String symbol, LocalDate date, LocalDateTime now,
                                       BigDecimal ltp, Integer strike) {
        String key = seriesKey(symbol, date);
        CopyOnWriteArrayList<PricePointDto> list = livePriceSeries.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        if (!list.isEmpty()) {
            PricePointDto last = list.get(list.size() - 1);
            if (Duration.between(last.getTime(), now).getSeconds() < LTP_SAMPLE_SECS) {
                return;
            }
        }
        list.add(PricePointDto.builder()
                .time(now)
                .price(ltp.setScale(2, RoundingMode.HALF_UP))
                .strike(strike)
                .source("LIVE_LTP")
                .build());
    }

    private String seriesKey(String symbol, LocalDate date) {
        return symbol.trim().toUpperCase() + "|" + date;
    }

    private void addChartPointAndMarker(List<PricePointDto> points, List<SignalMarkerDto> markers,
                                        LocalDateTime time, BigDecimal price, Integer strike,
                                        String tag, String source, String signalType,
                                        String tradeAction, String cycleId, String detail) {
        if (time == null || price == null || price.compareTo(BigDecimal.ZERO) <= 0) return;
        BigDecimal scaled = price.setScale(2, RoundingMode.HALF_UP);
        points.add(PricePointDto.builder()
                .time(time).price(scaled).strike(strike).source(source).build());
        markers.add(SignalMarkerDto.builder()
                .time(time).price(scaled).strike(strike).tag(tag).source(source)
                .signalType(signalType).tradeAction(tradeAction).tradeCycleId(cycleId).detail(detail)
                .build());
    }

    private boolean resolveIsMcxSegment(String symbol, List<Orders> orders, List<Alert> alerts) {
        for (Orders o : orders) {
            if (o.getExchange() != null && !o.getExchange().isBlank()) {
                return isMcxExchange(o.getExchange());
            }
        }
        Strategy base = strategyRepo.findByName(symbol);
        if (base != null && base.getExchange() != null && !base.getExchange().isBlank()) {
            return isMcxExchange(base.getExchange());
        }
        // Fallback from alert session time (>= 15:45 IST -> MCX evening window)
        return alerts.stream()
                .map(Alert::getSentAt)
                .filter(Objects::nonNull)
                .anyMatch(t -> !t.toLocalTime().isBefore(LocalTime.of(15, 45)));
    }

    private void ensureRiskConfigExists(String rKey) {
        if (riskConfigRepository.existsById(rKey)) return;

        RiskConfiguration template = riskConfigRepository.findById(STRATEGY_NAME).orElse(null);
        RiskConfiguration created = new RiskConfiguration();
        created.setStrategyName(rKey);
        created.setMaxLossLimit(template != null && template.getMaxLossLimit() != null
                ? template.getMaxLossLimit() : FALLBACK_MAX_LOSS);
        created.setTargetProfit(template != null && template.getTargetProfit() != null
                ? template.getTargetProfit() : FALLBACK_TARGET);
        created.setSmartRiskFlag(template != null && template.getSmartRiskFlag() != null
                ? template.getSmartRiskFlag() : "Y");
        created.setStrategyType(template != null && template.getStrategyType() != null
                ? template.getStrategyType() : "OPTION_SELL");
        created.setUpdatedAt(LocalDateTime.now(IST));
        if (template != null) {
            created.setVelocityPanicDrop(template.getVelocityPanicDrop());
            created.setMilestonePercent(template.getMilestonePercent());
            created.setBreakevenFloor(template.getBreakevenFloor());
            created.setTrailingActivation(template.getTrailingActivation());
            created.setTrailingDrawdownPct(template.getTrailingDrawdownPct());
        }
        riskConfigRepository.save(created);
    }

    private SetupCardDto createReadyCard(int seq, String symbol, String rKey, LocalDate date,
                                         String dir, String source, Alert a) {
        BigDecimal px = alertLegPrice(dir, a);
        SetupCardDto card = SetupCardDto.builder()
                .cardNumber(seq)
                .tradeCycleId(rKey + ":" + date + ":#" + seq)
                .symbol(symbol)
                .bias(dir)
                .tradeAction("BULL".equals(dir) ? "SELL PE" : "SELL CE")
                .status(CardStatus.READY)
                .activeStage(1)
                .trendVwap(SignalLampDto.builder().name(SRC_TREND).active(false).build())
                .vwapDominance(SignalLampDto.builder().name(SRC_DOM).active(false).build())
                .readyAt(a.getSentAt())
                .readyStrike(a.getStrike())
                .events(new ArrayList<>())
                .build();

        lightLamp(card, source, a);
        card.getEvents().add(event(a, source, px, "READY",
                "1/2 Active (" + source + ") — waiting for " + otherSource(source)));
        return card;
    }

    private void markVoid(SetupCardDto card, Alert a, String source, BigDecimal px, String reason) {
        card.setStatus(CardStatus.VOID);
        card.setActiveStage(2);
        card.setVoidAt(a.getSentAt());
        card.setVoidReason(reason);
        card.getEvents().add(event(a, source, px, "VOID", reason));
    }

    private void promoteToEntry(SetupCardDto card, String source, Alert a, Orders linkedOrder) {
        lightLamp(card, source, a);
        BigDecimal alertPx = alertLegPrice(card.getBias(), a);

        card.setStatus(CardStatus.ENTRY);
        card.setActiveStage(2);
        card.setEntryAt(a.getSentAt());
        card.setEntryStrike(a.getStrike());
        card.setEntryPrice(alertPx);
        card.setOrderMode("SIGNAL_ONLY");

        if (linkedOrder != null) {
            attachOrderSnapshot(card, linkedOrder, linkedOrder.getActive() == 1);
        }
        card.getEvents().add(event(a, source, card.getEntryPrice(), "ENTRY",
                "2/2 Confirmed → " + card.getTradeAction() + " " + a.getStrike()
                        + " @ " + fmtPx(card.getEntryPrice())));
    }

    private void markSignalExit(SetupCardDto card, String source, Alert a, Orders linkedOrder) {
        BigDecimal alertPx = alertLegPrice(card.getBias(), a);
        card.setStatus(CardStatus.EXIT);
        card.setActiveStage(3);
        card.setClosedAt(a.getSentAt());
        card.setExitStrike(a.getStrike());
        card.setExitPrice(alertPx);
        card.setOutcomeReason(source + "_" + a.getSignalType());

        if (linkedOrder != null) {
            attachOrderSnapshot(card, linkedOrder, false);
        }
        card.getEvents().add(event(a, source, card.getExitPrice(), "EXIT",
                "Opposite signal exit: " + a.getSignalType() + " @ strike " + a.getStrike()));
    }

    private void applyOrderClosure(SetupCardDto card, Orders order,
                                   List<PricePointDto> points, List<SignalMarkerDto> markers) {
        attachOrderSnapshot(card, order, false);
        String reason = order.getExitReason() != null ? order.getExitReason().toUpperCase() : "EXIT";
        CardStatus status = classifyOrderExit(reason);

        card.setStatus(status);
        card.setActiveStage(3);
        card.setClosedAt(order.getClosedOn());
        card.setExitStrike(card.getEntryStrike());
        card.setOutcomeReason(reason);

        BigDecimal exitPx = order.getExitPrice() != null ? order.getExitPrice() : card.getEntryPrice();
        card.getEvents().add(CardEventDto.builder()
                .time(order.getClosedOn()).source("RISK_ENGINE").signalType(reason)
                .strike(card.getEntryStrike()).price(exitPx).tag(status.name())
                .detail(status.name() + " (" + reason + ") @ " + fmtPx(exitPx))
                .build());

        addChartPointAndMarker(points, markers, order.getClosedOn(), exitPx, card.getEntryStrike(),
                status.name(), "RISK_ENGINE", reason, card.getTradeAction(),
                card.getTradeCycleId(), status.name() + " @ " + fmtPx(exitPx));
    }

    private void attachOrderSnapshot(SetupCardDto card, Orders o, boolean isLiveOpen) {
        card.setTradingSymbol(o.getSymbol());
        card.setQuantity(o.getQuantity());
        if (o.getAskPrice() != null && o.getAskPrice().compareTo(BigDecimal.ZERO) > 0) {
            card.setEntryPrice(o.getAskPrice());
        }
        if (o.getExitPrice() != null && o.getExitPrice().compareTo(BigDecimal.ZERO) > 0) {
            card.setExitPrice(o.getExitPrice());
        }
        card.setOrderMode((o.getOrderid() != null && !PAPER_ORDER.equals(o.getOrderid())) ? "LIVE" : "PAPER");
        if (isLiveOpen) {
            BigDecimal ltp = monitorOrderService.getLiveLtpForUI().get(o.getId());
            if (ltp != null && ltp.compareTo(BigDecimal.ZERO) > 0) {
                card.setCurrentPrice(ltp);
            }
        }
    }

    private BigDecimal alertLegPrice(String bias, Alert a) {
        Double raw = "BULL".equals(bias) ? a.getPePrice() : a.getCePrice();
        if (raw == null || raw <= 0) return null;
        return BigDecimal.valueOf(raw).setScale(2, RoundingMode.HALF_UP);
    }

    private String fmtPx(BigDecimal px) {
        return px != null ? px.setScale(2, RoundingMode.HALF_UP).toPlainString() : "--";
    }

    private CardStatus classifyOrderExit(String reason) {
        if (reason.contains("MAX_LOSS") || reason.contains("SL") || reason.contains("PANIC")) return CardStatus.SL;
        if (reason.contains("TARGET") || reason.contains("MILESTONE") || reason.contains("RUBBER_BAND")) return CardStatus.TARGET;
        return CardStatus.EXIT;
    }

    private void lightLamp(SetupCardDto card, String source, Alert a) {
        SignalLampDto lamp = SRC_TREND.equals(source) ? card.getTrendVwap() : card.getVwapDominance();
        lamp.setActive(true);
        lamp.setSignalType(a.getSignalType());
        lamp.setStrike(a.getStrike());
        lamp.setTriggeredAt(a.getSentAt());
    }

    private String resolveExpiry(String sym, List<Alert> symbolAlerts) {
        Optional<String> cached = trendCache.getAll().stream()
                .filter(c -> c.name() != null && c.name().equalsIgnoreCase(sym)
                        && c.expiry() != null && !c.expiry().isBlank())
                .map(TrendChartResponse::expiry)
                .findFirst();
        if (cached.isPresent()) return cached.get().trim();

        Strategy underlying = strategyRepo.findByName(sym);
        if (underlying != null && underlying.getExpiry() != null && !underlying.getExpiry().isBlank()) {
            return underlying.getExpiry().trim();
        }
        for (int i = symbolAlerts.size() - 1; i >= 0; i--) {
            String msg = symbolAlerts.get(i).getMessage();
            if (msg != null) {
                Matcher m = MSG_EXPIRY_PAT.matcher(msg);
                if (m.find()) return m.group(1);
            }
        }
        return null;
    }

    private List<Orders> loadOrdersForDate(LocalDate istDate) {
        ZoneId sysZone = ZoneId.systemDefault();
        LocalDateTime start = ZonedDateTime.of(istDate, LocalTime.MIN, IST).withZoneSameInstant(sysZone).toLocalDateTime();
        LocalDateTime end   = ZonedDateTime.of(istDate, LocalTime.MAX, IST).withZoneSameInstant(sysZone).toLocalDateTime();
        return orderRepository.findOrdersByNameAndDateRange(STRATEGY_NAME, start, end);
    }

    private BigDecimal fetchLiveLtp(Token token, BigDecimal fallback) {
        try {
            SmartConnect sc = angelOne.signIn();
            if (sc != null) {
                BigDecimal ltp = angelOneService.getcurrentPrice(
                        sc, token.getExch_seg(), token.getSymbol(), token.getToken(), "ltp");
                if (ltp != null && ltp.compareTo(BigDecimal.ZERO) > 0) return ltp;
            }
        } catch (Exception e) {
            log.warn("⚠️ Live LTP fallback for {}: {}", token.getSymbol(), e.getMessage());
        }
        return fallback;
    }

    private void sendTelegramEntry(String rKey, boolean isLive, Token token, BigDecimal ltp, SetupCardDto card) {
        try {
            String msg = String.format(
                    "🚀 <b>%s [%s] — %s ENTRY</b>\nSymbol: <code>%s</code> (%s) | Strike: %d | Qty: %d\nEntry LTP: <code>%.2f</code>",
                    isLive ? "🔴 LIVE" : "📝 PAPER", rKey, card.getTradeAction(),
                    token.getSymbol(), token.getExch_seg(), card.getEntryStrike(), token.getQuantity(), ltp);
            telegramService.sendToNewChat(msg);
        } catch (Exception ignored) {}
    }

    private SummaryCounts buildSummary(List<SymbolBoardDto> boards) {
        int ready = 0, entry = 0, voided = 0, target = 0, sl = 0, exit = 0;
        for (SymbolBoardDto b : boards) {
            for (SetupCardDto c : b.getCards()) {
                switch (c.getStatus()) {
                    case READY  -> ready++;
                    case ENTRY  -> entry++;
                    case VOID   -> voided++;
                    case TARGET -> target++;
                    case SL     -> sl++;
                    case EXIT   -> exit++;
                }
            }
        }
        return SummaryCounts.builder()
                .ready(ready).entry(entry).voided(voided)
                .target(target).sl(sl).exit(exit).build();
    }

    private String resolveRiskKeyFromOrder(Orders o) {
        if (o.getSignal() != null && o.getSignal().startsWith(RISK_PREFIX)) {
            return o.getSignal().trim().toUpperCase();
        }
        if (o.getTradeCycleId() != null && o.getTradeCycleId().contains(":")) {
            return o.getTradeCycleId().substring(0, o.getTradeCycleId().indexOf(':')).toUpperCase();
        }
        return riskKey(extractUnderlyingPrefix(o.getSymbol()));
    }

    private String extractSymbolFromRiskKey(String rKey, String tradingSymbol) {
        if (rKey != null && rKey.startsWith(RISK_PREFIX)) {
            return rKey.substring(RISK_PREFIX.length());
        }
        return extractUnderlyingPrefix(tradingSymbol);
    }

    private boolean isMcxExchange(String exchange) {
        return exchange != null && EXCH_MCX.equalsIgnoreCase(exchange.trim());
    }

    private boolean isConfirmStrikeValid(String bias, int readyStrike, int confirmStrike) {
        if (REQUIRE_EXACT_SAME_STRIKE) return confirmStrike == readyStrike;
        return "BULL".equals(bias) ? confirmStrike >= readyStrike : confirmStrike <= readyStrike;
    }

    private String riskKey(String symbol) {
        return RISK_PREFIX + symbol.trim().toUpperCase();
    }

    private String extractUnderlyingPrefix(String tradingSymbol) {
        if (tradingSymbol == null || tradingSymbol.isBlank()) return "";
        String s = tradingSymbol.trim().toUpperCase();
        int i = 0;
        while (i < s.length() && Character.isLetter(s.charAt(i))) i++;
        return s.substring(0, i);
    }

    private boolean isExecutionEnabled(Strategy s) {
        return "Y".equalsIgnoreCase(s.getActive())
                && ("Y".equalsIgnoreCase(s.getLive()) || "Y".equalsIgnoreCase(s.getPapertrade()));
    }

    private String resolveExecutionMode(Strategy s) {
        if (s == null || !"Y".equalsIgnoreCase(s.getActive())) return "OFF";
        if ("Y".equalsIgnoreCase(s.getLive())) return "LIVE";
        if ("Y".equalsIgnoreCase(s.getPapertrade())) return "PAPER";
        return "OFF";
    }

    private String resolveSource(Alert a) {
        return ("VWAP_DOMINANCE_CE".equals(a.getSignalType()) || "VWAP_DOMINANCE_PE".equals(a.getSignalType()))
                ? SRC_DOM : SRC_TREND;
    }

    private String resolveDirection(String signalType) {
        return switch (signalType) {
            case "BULLISH", "VWAP_DOMINANCE_CE" -> "BULL";
            case "BEARISH", "VWAP_DOMINANCE_PE" -> "BEAR";
            default -> "SIDEWAYS";
        };
    }

    private String otherSource(String src) {
        return SRC_TREND.equals(src) ? SRC_DOM : SRC_TREND;
    }

    private CardEventDto event(Alert a, String source, BigDecimal price, String tag, String detail) {
        return CardEventDto.builder()
                .alertId(a.getId()).time(a.getSentAt()).source(source)
                .signalType(a.getSignalType()).strike(a.getStrike())
                .price(price).tag(tag).detail(detail).build();
    }
}
