package com.crumbs.trade.advisory;

import com.crumbs.trade.service.TelegramService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class PositionExitService {

    private static final int MAX_MODIFIES_PER_LEG = 15;
    private static final int DEFAULT_TIMEOUT_SEC  = 35;
    private static final int DEFAULT_POLL_MS      = 2000;
    private static final ZoneId IST               = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final List<BrokerOrderGateway> gatewayList;
    private final SpreadAdaptivePricer pricer;
    private final BrokerPositionMonitorService monitorService;
    private final TelegramService telegramService;

    private final Map<String, BrokerOrderGateway> gateways = new ConcurrentHashMap<>();
    private final Map<String, ExitJobState> jobs = new ConcurrentHashMap<>();
    private final Set<String> activeContractLocks = ConcurrentHashMap.newKeySet();
    private ExecutorService exitExecutor;

    @PostConstruct
    public void init() {
        for (BrokerOrderGateway g : gatewayList) {
            gateways.put(g.brokerName().toUpperCase(), g);
        }
        exitExecutor = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "ui-exit-chaser");
            t.setDaemon(true);
            return t;
        });
        log.info("PositionExitService initialized with gateways: {}", gateways.keySet());
    }

    @PreDestroy
    public void shutdown() {
        if (exitExecutor != null) {
            exitExecutor.shutdownNow();
        }
    }

    // =========================================================================
    // DTOs & LIVE JOB STATE
    // =========================================================================

    public record ExitLegRequest(
            String broker,
            String exchange,
            String tradingsymbol,
            String underlying,
            String product,
            String symbolToken,
            Integer quantity // optional; null/0 closes full open broker netQty
    ) {}

    public record ClosePositionRequest(
            List<ExitLegRequest> legs,
            String orderType,       // "LIMIT" (default) or "MARKET"
            Double maxSlippagePct,  // null/<=0 = Auto from live Bid/Ask depth
            Integer timeoutSeconds, // default 35s
            String onTimeout,       // "HOLD_LIMIT" (default) | "CANCEL" | "MARKET"
            Integer pollIntervalMs  // default 2000ms
    ) {}

    public record DepthPreviewResponse(
            String broker,
            String exchange,
            String tradingsymbol,
            int liveNetQty,
            String exitSide, // BUY | SELL | NONE
            BrokerOrderGateway.MarketDepth depth,
            SpreadAdaptivePricer.PriceDecision initialQuote
    ) {}

    @Data
    public static class LegExecutionState {
        private String broker;
        private String exchange;
        private String tradingsymbol;
        private String product;
        private String transactionType; // BUY | SELL
        private int requestedQty;
        private int filledQty;
        private int pendingQty;
        private String orderId;
        private String status; // QUEUED | PLACING | CHASING | FILLED | PARTIAL | OPEN_AT_LIMIT | CANCELLED | FAILED | SKIPPED
        private BigDecimal currentLimitPrice;
        private BigDecimal avgFillPrice;
        private BigDecimal bestBid;
        private BigDecimal bestAsk;
        private BigDecimal spread;
        private String spreadTier;
        private int modifyCount;
        private String message;
    }

    @Data
    public static class ExitJobState {
        private String jobId;
        private String status; // RUNNING | COMPLETED | PARTIAL | CANCELLED | FAILED
        private String orderType;
        private String onTimeout;
        private Double maxSlippagePct; // null = Auto Depth Cap
        private Instant startedAt;
        private Instant finishedAt;
        private List<LegExecutionState> legs = new CopyOnWriteArrayList<>();
        private List<String> events = new CopyOnWriteArrayList<>();
        private volatile boolean cancelRequested;
        private volatile boolean forceMarketRequested;

        void addEvent(String msg) {
            String stamped = LocalTime.now(IST).format(TIME_FMT) + " · " + msg;
            events.add(stamped);
            if (events.size() > 40) {
                events.remove(0);
            }
        }
    }

    // =========================================================================
    // PUBLIC API (CALLED BY UI CONTROLLER ONLY)
    // =========================================================================

    /**
     * Fetches live 5-level depth + initial adaptive limit quote for the Close / Exit All modal.
     */
    public DepthPreviewResponse previewDepth(String broker, String exchange, String tradingsymbol,
                                             String underlying, String product, String symbolToken,
                                             Double maxSlippagePct) {
        BrokerOrderGateway gw = requireGateway(broker);
        BrokerOrderGateway.OrderTarget target = new BrokerOrderGateway.OrderTarget(
                broker.toUpperCase(), exchange.toUpperCase(), tradingsymbol.toUpperCase(),
                underlying != null ? underlying.toUpperCase() : tradingsymbol.toUpperCase(),
                product != null ? product.toUpperCase() : "NRML",
                symbolToken
        );

        int liveNetQty = gw.fetchLiveNetQty(target);
        String exitSide = liveNetQty < 0 ? "BUY" : (liveNetQty > 0 ? "SELL" : "NONE");
        BrokerOrderGateway.MarketDepth depth = gw.fetchDepth(target);
        Double slippage = (maxSlippagePct != null && maxSlippagePct > 0)
                ? clampDouble(maxSlippagePct, 0.05, 20.0)
                : null; // null = Auto from live Bid/Ask depth

        SpreadAdaptivePricer.PriceDecision initialQuote = null;
        if (!"NONE".equals(exitSide)) {
            BigDecimal ref = pricer.computeReferencePrice(depth);
            initialQuote = pricer.computeTargetPrice(exitSide, depth, Math.abs(liveNetQty), 0, ref, slippage);
        }

        return new DepthPreviewResponse(
                target.broker(), target.exchange(), target.tradingsymbol(),
                liveNetQty, exitSide, depth, initialQuote
        );
    }

    /**
     * Starts an asynchronous UI close job (single leg, multi-leg strategy, or multi-exchange Exit All).
     */
    public ExitJobState startClose(ClosePositionRequest req) {
        if (req == null || req.legs() == null || req.legs().isEmpty()) {
            throw new IllegalArgumentException("At least one leg is required to close");
        }

        pruneOldJobs();

        String orderType = "MARKET".equalsIgnoreCase(req.orderType()) ? "MARKET" : "LIMIT";
        Double maxSlippage = (req.maxSlippagePct() != null && req.maxSlippagePct() > 0)
                ? clampDouble(req.maxSlippagePct(), 0.05, 20.0)
                : null;
        int timeoutSec = req.timeoutSeconds() != null ? clampInt(req.timeoutSeconds(), 10, 180) : DEFAULT_TIMEOUT_SEC;
        int pollMs = req.pollIntervalMs() != null ? clampInt(req.pollIntervalMs(), 1200, 5000) : DEFAULT_POLL_MS;
        String onTimeout = normalizeTimeoutPolicy(req.onTimeout());

        // Lock all requested contracts atomically to block double-clicks
        List<String> acquiredKeys = new ArrayList<>();
        try {
            for (ExitLegRequest leg : req.legs()) {
                requireGateway(leg.broker());
                String key = (leg.broker() + "|" + leg.tradingsymbol() + "|" + leg.product()).toUpperCase();
                if (!activeContractLocks.add(key)) {
                    throw new IllegalStateException("An exit order is already active for " + leg.tradingsymbol());
                }
                acquiredKeys.add(key);
            }
        } catch (RuntimeException ex) {
            acquiredKeys.forEach(activeContractLocks::remove);
            throw ex;
        }

        ExitJobState job = new ExitJobState();
        job.setJobId("EX-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
        job.setStatus("RUNNING");
        job.setOrderType(orderType);
        job.setOnTimeout(onTimeout);
        job.setMaxSlippagePct(maxSlippage);
        job.setStartedAt(Instant.now());

        String slipLabel = maxSlippage != null
                ? String.format("manual cap %.2f%%", maxSlippage)
                : "auto depth cap";
        job.addEvent(String.format("Exit job started (%s, %s, timeout %ds -> %s)",
                orderType, slipLabel, timeoutSec, onTimeout));

        jobs.put(job.getJobId(), job);

        ClosePositionRequest normalizedReq = new ClosePositionRequest(
                req.legs(), orderType, maxSlippage, timeoutSec, onTimeout, pollMs);

        exitExecutor.submit(() -> runExitJob(job, normalizedReq, acquiredKeys));
        return job;
    }

    public ExitJobState getJob(String jobId) {
        return jobs.get(jobId);
    }

    public List<ExitJobState> getActiveAndRecentJobs() {
        pruneOldJobs();
        return jobs.values().stream()
                .sorted(Comparator.comparing(ExitJobState::getStartedAt).reversed())
                .toList();
    }

    public ExitJobState requestCancel(String jobId) {
        ExitJobState job = requireJob(jobId);
        if ("RUNNING".equals(job.getStatus())) {
            job.setCancelRequested(true);
            job.addEvent("Cancel requested by user");
        }
        return job;
    }

    public ExitJobState requestForceMarket(String jobId) {
        ExitJobState job = requireJob(jobId);
        if ("RUNNING".equals(job.getStatus())) {
            job.setForceMarketRequested(true);
            job.addEvent("Force MARKET requested by user");
        }
        return job;
    }

    // =========================================================================
    // ASYNC EXIT JOB EXECUTION (SHORT LEGS FIRST -> LONG HEDGE LEGS PER UNDERLYING)
    // =========================================================================

    private record PreparedLeg(
            BrokerOrderGateway gateway,
            BrokerOrderGateway.OrderTarget target,
            LegExecutionState state,
            boolean isShortExit
    ) {}

    private void runExitJob(ExitJobState job, ClosePositionRequest req, List<String> lockKeys) {
        boolean anyFilled = false;
        try {
            // 1. Verify live broker netQty for every leg before sending any order
            List<PreparedLeg> prepared = new ArrayList<>();
            for (ExitLegRequest legReq : req.legs()) {
                BrokerOrderGateway gw = requireGateway(legReq.broker());
                BrokerOrderGateway.OrderTarget target = new BrokerOrderGateway.OrderTarget(
                        legReq.broker().toUpperCase(),
                        legReq.exchange().toUpperCase(),
                        legReq.tradingsymbol().toUpperCase(),
                        legReq.underlying() != null ? legReq.underlying().toUpperCase() : legReq.tradingsymbol().toUpperCase(),
                        legReq.product() != null ? legReq.product().toUpperCase() : "NRML",
                        legReq.symbolToken()
                );

                LegExecutionState legState = new LegExecutionState();
                legState.setBroker(target.broker());
                legState.setExchange(target.exchange());
                legState.setTradingsymbol(target.tradingsymbol());
                legState.setProduct(target.product());
                legState.setStatus("QUEUED");

                try {
                    int liveNetQty = gw.fetchLiveNetQty(target);
                    if (liveNetQty == 0) {
                        legState.setStatus("SKIPPED");
                        legState.setMessage("Already flat at broker (netQty=0)");
                        job.addEvent(target.tradingsymbol() + " already closed at broker — skipped");
                        job.getLegs().add(legState);
                        continue;
                    }

                    boolean isShortExit = liveNetQty < 0;
                    int openAbs = Math.abs(liveNetQty);
                    int qtyToClose = (legReq.quantity() != null && legReq.quantity() > 0)
                            ? Math.min(legReq.quantity(), openAbs)
                            : openAbs;

                    legState.setTransactionType(isShortExit ? "BUY" : "SELL");
                    legState.setRequestedQty(qtyToClose);
                    legState.setPendingQty(qtyToClose);
                    prepared.add(new PreparedLeg(gw, target, legState, isShortExit));
                } catch (Exception e) {
                    legState.setStatus("FAILED");
                    legState.setMessage("Pre-check failed: " + e.getMessage());
                    job.addEvent(target.tradingsymbol() + " pre-check failed: " + e.getMessage());
                    job.getLegs().add(legState);
                }
            }

            // 2. Margin-safe ordering: close SHORT legs (BUY) first, LONG hedge legs (SELL) second
            prepared.sort(Comparator.comparing((PreparedLeg p) -> !p.isShortExit()));
            for (PreparedLeg p : prepared) {
                job.getLegs().add(p.state());
            }

            // Per-underlying hedge protection so an unfilled short on one underlying never blocks another
            Set<String> groupsWithShorts = new HashSet<>();
            for (PreparedLeg p : prepared) {
                if (p.isShortExit()) {
                    groupsWithShorts.add(hedgeGroupKey(p.target()));
                }
            }
            Set<String> unfilledShortGroups = new HashSet<>();

            for (PreparedLeg p : prepared) {
                LegExecutionState st = p.state();
                String hKey = hedgeGroupKey(p.target());

                if (job.isCancelRequested()) {
                    st.setStatus("CANCELLED");
                    st.setMessage("Cancelled before placement");
                    continue;
                }

                if (!p.isShortExit()
                        && groupsWithShorts.contains(hKey)
                        && unfilledShortGroups.contains(hKey)) {
                    st.setStatus("SKIPPED");
                    st.setMessage("Kept hedge intact — short leg for " + p.target().underlying() + " did not fill");
                    job.addEvent("Skipped long hedge " + st.getTradingsymbol() + " to protect margin");
                    continue;
                }

                boolean filled = executeSingleLeg(job, p, req);
                if (filled || st.getFilledQty() > 0) {
                    anyFilled = true;
                }
                if (p.isShortExit() && !filled) {
                    unfilledShortGroups.add(hKey);
                }
            }

            job.setStatus(deriveFinalJobStatus(job));
            job.setFinishedAt(Instant.now());
            job.addEvent("Job finished: " + job.getStatus());

            sendExecutionTelegram(job);

            // Immediately sync broker positions so closed legs move to Closed History
            if (anyFilled) {
                try {
                    monitorService.runCycle(true);
                } catch (Exception e) {
                    log.warn("Post-exit broker sync warning: {}", e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Exit job {} crashed: {}", job.getJobId(), e.getMessage(), e);
            job.setStatus("FAILED");
            job.setFinishedAt(Instant.now());
            job.addEvent("Fatal error: " + e.getMessage());
        } finally {
            lockKeys.forEach(activeContractLocks::remove);
        }
    }

    private boolean executeSingleLeg(ExitJobState job, PreparedLeg p, ClosePositionRequest req) {
        LegExecutionState st = p.state();
        BrokerOrderGateway gw = p.gateway();
        BrokerOrderGateway.OrderTarget target = p.target();
        String side = st.getTransactionType();
        int totalQty = st.getRequestedQty();
        boolean useMarket = "MARKET".equalsIgnoreCase(req.orderType()) || job.isForceMarketRequested();

        st.setStatus("PLACING");

        // --- PATH A: DIRECT MARKET EXIT ---
        if (useMarket) {
            try {
                BrokerOrderGateway.OrderCommand cmd = new BrokerOrderGateway.OrderCommand(
                        target, side, "MARKET", totalQty, null, "UIEXIT");
                String orderId = gw.placeOrder(cmd);
                st.setOrderId(orderId);
                st.setStatus("CHASING");
                st.setMessage("Market order placed (" + orderId + ")");
                job.addEvent(String.format("Placed MARKET %s %d %s (id=%s)", side, totalQty, target.tradingsymbol(), orderId));
                return pollUntilMarketResolves(job, gw, target, st, 10_000);
            } catch (Exception e) {
                st.setStatus("FAILED");
                st.setMessage(e.getMessage());
                job.addEvent("MARKET order failed for " + target.tradingsymbol() + ": " + e.getMessage());
                return false;
            }
        }

        // --- PATH B: SPREAD-ADAPTIVE LIMIT CHASER ---
        BigDecimal initialRef;
        SpreadAdaptivePricer.PriceDecision initialDecision;
        try {
            BrokerOrderGateway.MarketDepth depth = gw.fetchDepth(target);
            applyDepthSnapshot(st, depth);
            initialRef = pricer.computeReferencePrice(depth);
            initialDecision = pricer.computeTargetPrice(side, depth, totalQty, 0, initialRef, req.maxSlippagePct());
            st.setSpreadTier(initialDecision.tier());
        } catch (Exception e) {
            st.setStatus("FAILED");
            st.setMessage("Depth fetch failed: " + e.getMessage());
            job.addEvent("Depth fetch failed for " + target.tradingsymbol() + ": " + e.getMessage());
            return false;
        }

        // Lock the initial depth-derived cap for this leg so mid-chase liquidity vacuums cannot widen it
        Double legLockedSlippagePct = req.maxSlippagePct();
        if (legLockedSlippagePct == null || legLockedSlippagePct <= 0.0) {
            if (initialDecision.effectiveSlippagePct() > 0.0) {
                legLockedSlippagePct = initialDecision.effectiveSlippagePct();
            } else if (initialRef.compareTo(BigDecimal.ZERO) > 0
                    && initialDecision.slippageBuffer().compareTo(BigDecimal.ZERO) > 0) {
                legLockedSlippagePct = initialDecision.slippageBuffer()
                        .divide(initialRef, 6, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(100))
                        .doubleValue();
            }
        }

        String orderId;
        try {
            BrokerOrderGateway.OrderCommand initialCmd = new BrokerOrderGateway.OrderCommand(
                    target, side, "LIMIT", totalQty, initialDecision.targetPrice(), "UIEXIT");
            orderId = gw.placeOrder(initialCmd);
            st.setOrderId(orderId);
            st.setCurrentLimitPrice(initialDecision.targetPrice());
            st.setStatus("CHASING");
            st.setMessage(initialDecision.rationale());
            job.addEvent(String.format("Placed LIMIT %s %d %s @ ₹%s (%s)",
                    side, totalQty, target.tradingsymbol(), initialDecision.targetPrice(), initialDecision.rationale()));
        } catch (Exception e) {
            st.setStatus("FAILED");
            st.setMessage("Place failed: " + e.getMessage());
            job.addEvent("Place LIMIT failed for " + target.tradingsymbol() + ": " + e.getMessage());
            return false;
        }

        Instant deadline = Instant.now().plusSeconds(req.timeoutSeconds());
        int attempt = 0;

        while (Instant.now().isBefore(deadline) && st.getModifyCount() < MAX_MODIFIES_PER_LEG) {
            sleepQuietly(req.pollIntervalMs());

            // 1. Check live order state first
            BrokerOrderGateway.OrderStatusSnapshot snap;
            try {
                snap = gw.fetchOrderStatus(orderId, target);
                applyOrderSnapshot(st, snap);
            } catch (Exception e) {
                log.warn("Status poll error for {} ({}): {}", target.tradingsymbol(), orderId, e.getMessage());
                continue;
            }

            if (snap.state() == BrokerOrderGateway.NormalizedOrderState.COMPLETE) {
                markFilled(job, st, snap);
                return true;
            }
            if (snap.state() == BrokerOrderGateway.NormalizedOrderState.REJECTED) {
                st.setStatus("FAILED");
                st.setMessage("Rejected: " + snap.message());
                job.addEvent(target.tradingsymbol() + " REJECTED: " + snap.message());
                return false;
            }
            if (snap.state() == BrokerOrderGateway.NormalizedOrderState.CANCELLED) {
                st.setStatus(st.getFilledQty() > 0 ? "PARTIAL" : "CANCELLED");
                st.setMessage("Cancelled at broker");
                job.addEvent(target.tradingsymbol() + " cancelled at broker");
                return false;
            }

            // 2. Handle manual Cancel button
            if (job.isCancelRequested()) {
                return cancelAndVerify(job, gw, target, st, "Cancelled by user");
            }

            // 3. Handle manual Force Market button
            if (job.isForceMarketRequested()) {
                return convertToMarketAndVerify(job, gw, target, st, totalQty, "Converted to MARKET by user");
            }

            // 4. Re-fetch 5-level depth & compute next adaptive limit price under locked cap
            attempt++;
            try {
                BrokerOrderGateway.MarketDepth freshDepth = gw.fetchDepth(target);
                applyDepthSnapshot(st, freshDepth);

                int remainingQty = st.getPendingQty() > 0 ? st.getPendingQty() : totalQty;
                SpreadAdaptivePricer.PriceDecision next = pricer.computeTargetPrice(
                        side, freshDepth, remainingQty, attempt, initialRef, legLockedSlippagePct);
                st.setSpreadTier(next.tier());

                if (st.getCurrentLimitPrice() == null
                        || next.targetPrice().compareTo(st.getCurrentLimitPrice()) != 0) {
                    // Both Zerodha & Angel expect TOTAL order quantity on modifyOrder (filled + pending)
                    BrokerOrderGateway.OrderCommand modCmd = new BrokerOrderGateway.OrderCommand(
                            target, side, "LIMIT", totalQty, next.targetPrice(), "UIEXIT");
                    try {
                        gw.modifyOrder(orderId, modCmd);
                        st.setCurrentLimitPrice(next.targetPrice());
                        st.setModifyCount(st.getModifyCount() + 1);
                        st.setMessage(next.rationale());
                        job.addEvent(String.format("Modify #%d %s -> ₹%s (Bid %s / Ask %s)",
                                st.getModifyCount(), target.tradingsymbol(), next.targetPrice(),
                                freshDepth.bestBid(), freshDepth.bestAsk()));
                    } catch (Exception modEx) {
                        // Modify race check: order may have filled milliseconds before modify arrived
                        if (checkIfAlreadyComplete(job, gw, target, st)) {
                            return true;
                        }
                        st.setMessage("Modify skipped: " + modEx.getMessage());
                        log.warn("Modify failed for {} (orderId={}): {}", target.tradingsymbol(), orderId, modEx.getMessage());
                    }
                } else {
                    st.setMessage("Holding ₹" + st.getCurrentLimitPrice() + " — " + next.rationale());
                }
            } catch (Exception depthEx) {
                log.warn("Depth refresh error for {}: {}", target.tradingsymbol(), depthEx.getMessage());
            }
        }

        // 5. Final status check before applying timeout fallback
        if (checkIfAlreadyComplete(job, gw, target, st)) {
            return true;
        }

        if ("MARKET".equalsIgnoreCase(req.onTimeout())) {
            return convertToMarketAndVerify(job, gw, target, st, totalQty, "Timeout reached — converted to MARKET");
        }
        if ("CANCEL".equalsIgnoreCase(req.onTimeout())) {
            return cancelAndVerify(job, gw, target, st, "Timeout reached — order cancelled");
        }

        // Default: HOLD_LIMIT — safest for illiquid stock options
        st.setStatus(st.getFilledQty() > 0 ? "PARTIAL" : "OPEN_AT_LIMIT");
        st.setMessage("Chase stopped — limit order left open at ₹" + st.getCurrentLimitPrice());
        job.addEvent(target.tradingsymbol() + " left open at LIMIT ₹" + st.getCurrentLimitPrice());
        return false;
    }

    private boolean convertToMarketAndVerify(ExitJobState job, BrokerOrderGateway gw,
                                             BrokerOrderGateway.OrderTarget target,
                                             LegExecutionState st, int totalQty, String reason) {
        try {
            BrokerOrderGateway.OrderCommand mktCmd = new BrokerOrderGateway.OrderCommand(
                    target, st.getTransactionType(), "MARKET", totalQty, null, "UIEXIT");
            gw.modifyOrder(st.getOrderId(), mktCmd);
            st.setModifyCount(st.getModifyCount() + 1);
            st.setMessage(reason);
            job.addEvent(target.tradingsymbol() + ": " + reason);
            return pollUntilMarketResolves(job, gw, target, st, 8_000);
        } catch (Exception e) {
            if (checkIfAlreadyComplete(job, gw, target, st)) {
                return true;
            }
            st.setStatus("FAILED");
            st.setMessage("Force market failed: " + e.getMessage());
            job.addEvent("Force market failed for " + target.tradingsymbol() + ": " + e.getMessage());
            return false;
        }
    }

    private boolean cancelAndVerify(ExitJobState job, BrokerOrderGateway gw,
                                    BrokerOrderGateway.OrderTarget target,
                                    LegExecutionState st, String reason) {
        try {
            gw.cancelOrder(st.getOrderId(), target);
        } catch (Exception e) {
            if (checkIfAlreadyComplete(job, gw, target, st)) {
                return true;
            }
            log.warn("Cancel error for {}: {}", target.tradingsymbol(), e.getMessage());
        }
        sleepQuietly(700);
        if (checkIfAlreadyComplete(job, gw, target, st)) {
            return true;
        }
        st.setStatus(st.getFilledQty() > 0 ? "PARTIAL" : "CANCELLED");
        st.setMessage(reason);
        job.addEvent(target.tradingsymbol() + ": " + reason);
        return false;
    }

    private boolean pollUntilMarketResolves(ExitJobState job, BrokerOrderGateway gw,
                                            BrokerOrderGateway.OrderTarget target,
                                            LegExecutionState st, long maxWaitMs) {
        Instant end = Instant.now().plusMillis(maxWaitMs);
        while (Instant.now().isBefore(end)) {
            sleepQuietly(1000);
            try {
                BrokerOrderGateway.OrderStatusSnapshot snap = gw.fetchOrderStatus(st.getOrderId(), target);
                applyOrderSnapshot(st, snap);
                if (snap.state() == BrokerOrderGateway.NormalizedOrderState.COMPLETE) {
                    markFilled(job, st, snap);
                    return true;
                }
                if (snap.state() == BrokerOrderGateway.NormalizedOrderState.REJECTED) {
                    st.setStatus("FAILED");
                    st.setMessage("Rejected: " + snap.message());
                    job.addEvent(target.tradingsymbol() + " REJECTED: " + snap.message());
                    return false;
                }
                if (snap.state() == BrokerOrderGateway.NormalizedOrderState.CANCELLED) {
                    st.setStatus("CANCELLED");
                    st.setMessage("Cancelled: " + snap.message());
                    return false;
                }
            } catch (Exception e) {
                log.warn("Market status poll warning for {}: {}", target.tradingsymbol(), e.getMessage());
            }
        }
        st.setStatus(st.getFilledQty() > 0 ? "PARTIAL" : "OPEN_AT_LIMIT");
        st.setMessage("Order still pending at broker — check order book");
        return false;
    }

    private boolean checkIfAlreadyComplete(ExitJobState job, BrokerOrderGateway gw,
                                           BrokerOrderGateway.OrderTarget target, LegExecutionState st) {
        try {
            BrokerOrderGateway.OrderStatusSnapshot snap = gw.fetchOrderStatus(st.getOrderId(), target);
            applyOrderSnapshot(st, snap);
            if (snap.state() == BrokerOrderGateway.NormalizedOrderState.COMPLETE) {
                markFilled(job, st, snap);
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    private void markFilled(ExitJobState job, LegExecutionState st, BrokerOrderGateway.OrderStatusSnapshot snap) {
        st.setStatus("FILLED");
        st.setFilledQty(snap.filledQty() > 0 ? snap.filledQty() : st.getRequestedQty());
        st.setPendingQty(0);
        st.setAvgFillPrice(snap.averagePrice());
        st.setMessage("Filled @ ₹" + snap.averagePrice());
        job.addEvent(String.format("FILLED %s %d %s @ ₹%s (modifies=%d)",
                st.getTransactionType(), st.getFilledQty(), st.getTradingsymbol(),
                snap.averagePrice(), st.getModifyCount()));
    }

    private static void applyDepthSnapshot(LegExecutionState st, BrokerOrderGateway.MarketDepth d) {
        st.setBestBid(d.bestBid());
        st.setBestAsk(d.bestAsk());
        st.setSpread(d.spread());
    }

    private static void applyOrderSnapshot(LegExecutionState st, BrokerOrderGateway.OrderStatusSnapshot snap) {
        if (snap.filledQty() > 0) st.setFilledQty(snap.filledQty());
        if (snap.state() == BrokerOrderGateway.NormalizedOrderState.COMPLETE) {
            st.setPendingQty(0);
        } else if (snap.pendingQty() >= 0) {
            st.setPendingQty(snap.pendingQty());
        }
        if (snap.averagePrice() != null && snap.averagePrice().compareTo(BigDecimal.ZERO) > 0) {
            st.setAvgFillPrice(snap.averagePrice());
        }
    }

    private static String deriveFinalJobStatus(ExitJobState job) {
        List<LegExecutionState> legs = job.getLegs();
        if (legs.isEmpty()) return "FAILED";
        boolean allFilledOrSkipped = legs.stream().allMatch(l -> "FILLED".equals(l.getStatus()) || "SKIPPED".equals(l.getStatus()));
        if (allFilledOrSkipped) return "COMPLETED";
        boolean anyFilled = legs.stream().anyMatch(l -> "FILLED".equals(l.getStatus()) || l.getFilledQty() > 0);
        if (anyFilled) return "PARTIAL";
        boolean allCancelled = legs.stream().allMatch(l -> "CANCELLED".equals(l.getStatus()) || "SKIPPED".equals(l.getStatus()));
        if (allCancelled) return "CANCELLED";
        return "FAILED";
    }

    private void sendExecutionTelegram(ExitJobState job) {
        StringBuilder sb = new StringBuilder();
        String icon = "COMPLETED".equals(job.getStatus()) ? "✅" : ("FAILED".equals(job.getStatus()) ? "❌" : "⚠️");
        sb.append(icon).append(" EXIT ").append(job.getStatus()).append(" | ").append(job.getJobId()).append("\n");
        for (LegExecutionState l : job.getLegs()) {
            sb.append("• ").append(l.getBroker()).append(" | ").append(l.getTradingsymbol())
                    .append(" | ").append(l.getStatus());
            if ("FILLED".equals(l.getStatus())) {
                sb.append(" @ ₹").append(l.getAvgFillPrice()).append(" (qty ").append(l.getFilledQty())
                        .append(", mod ").append(l.getModifyCount()).append(")");
            } else if (l.getMessage() != null && !l.getMessage().isBlank()) {
                sb.append(" — ").append(l.getMessage());
            }
            sb.append("\n");
        }
        try {
            telegramService.sendMessage(sb.toString().trim());
        } catch (Exception e) {
            log.warn("Exit Telegram notification failed: {}", e.getMessage());
        }
    }

    private BrokerOrderGateway requireGateway(String broker) {
        if (broker == null || broker.isBlank()) {
            throw new IllegalArgumentException("Broker name is required");
        }
        BrokerOrderGateway gw = gateways.get(broker.trim().toUpperCase());
        if (gw == null) {
            throw new IllegalArgumentException("Unsupported broker for exit execution: " + broker);
        }
        return gw;
    }

    private ExitJobState requireJob(String jobId) {
        ExitJobState job = jobs.get(jobId);
        if (job == null) {
            throw new NoSuchElementException("Exit job not found: " + jobId);
        }
        return job;
    }

    private void pruneOldJobs() {
        Instant cutoff = Instant.now().minusSeconds(1800); // keep finished jobs for 30 mins
        jobs.entrySet().removeIf(e ->
                e.getValue().getFinishedAt() != null && e.getValue().getFinishedAt().isBefore(cutoff));
    }

    private static String hedgeGroupKey(BrokerOrderGateway.OrderTarget t) {
        return (t.broker() + "|" + t.exchange() + "|" + t.underlying()).toUpperCase();
    }

    private static String normalizeTimeoutPolicy(String raw) {
        if ("MARKET".equalsIgnoreCase(raw)) return "MARKET";
        if ("CANCEL".equalsIgnoreCase(raw)) return "CANCEL";
        return "HOLD_LIMIT";
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static double clampDouble(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }
}
