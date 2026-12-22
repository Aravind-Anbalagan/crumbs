package com.crumbs.trade.controller;

import com.crumbs.trade.dto.OrdersDTO;
import com.crumbs.trade.dto.UnifiedOrderDto;
import com.crumbs.trade.entity.ResultVix;
import com.crumbs.trade.repo.ResultVixRepo;
import com.crumbs.trade.service.TradeExecutionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/orders")
@CrossOrigin(origins = "*") // Crucial for UI Integration
public class OrdersController {

    private static final ZoneId MARKET_ZONE = ZoneId.of("Asia/Kolkata");
    private static final String MODE_LIVE = "LIVE";
    private static final String DEFAULT_STRATEGY_KEY = "UNNAMED_STRATEGY";

    @Autowired
    private TradeExecutionService tradeExecutionService;

    private final ResultVixRepo resultVixRepo;

    // Server-side daily MTM peak tracking (auto-resets each IST calendar day)
    private final Object peakLock = new Object();
    private LocalDate trackedDate = LocalDate.now(MARKET_ZONE);
    private boolean hasSnapshot = false;
    private final PeakRange livePeaks = new PeakRange();
    private final PeakRange paperPeaks = new PeakRange();
    private final PeakRange totalPeaks = new PeakRange();
    private final Map<String, PeakRange> strategyPeaks = new HashMap<>();

    public OrdersController(ResultVixRepo ordersRepository) {
        this.resultVixRepo = ordersRepository;
    }

    @GetMapping
    public ResponseEntity<List<OrdersDTO>> getAllOrders() {
        List<OrdersDTO> orders = resultVixRepo.findAll().stream()
                .map(this::convertToDto)
                .collect(Collectors.toList());

        return ResponseEntity.ok(orders);
    }

    // Unified UI Endpoint
    // Example: /api/orders/orderList?name=SHORT_STRADDLE_NIFTY
    @GetMapping("/orderList")
    public ResponseEntity<List<UnifiedOrderDto>> getOrders(
            @RequestParam(value = "name", required = false) String name
    ) {
        List<UnifiedOrderDto> strategyOrders = tradeExecutionService.getAllOrders(name);
        if (strategyOrders == null || strategyOrders.isEmpty()) {
            return ResponseEntity.ok(Collections.emptyList());
        }

        boolean isFullPortfolio = (name == null || name.isBlank());
        recordPortfolioPeaks(strategyOrders, isFullPortfolio);

        return ResponseEntity.ok(strategyOrders);
    }

    // Returns server-side daily Peak MTM Profit & Loss for Live, Paper, Total, and each Strategy.
    // Pass ?refresh=true to force an immediate recalculation without waiting for /orderList polling.
    @GetMapping("/mtmPeaks")
    public ResponseEntity<Map<String, Object>> getMtmPeaks(
            @RequestParam(value = "refresh", defaultValue = "false") boolean refresh
    ) {
        boolean shouldRefresh;
        synchronized (peakLock) {
            rollOverIfNewDayLocked();
            shouldRefresh = refresh || !hasSnapshot;
        }

        if (shouldRefresh) {
            List<UnifiedOrderDto> allOrders = tradeExecutionService.getAllOrders(null);
            if (allOrders != null && !allOrders.isEmpty()) {
                recordPortfolioPeaks(allOrders, true);
            }
        }

        return ResponseEntity.ok(buildPeaksResponse());
    }

    // Resets today's server-side combined MTM peak trackers.
    @PostMapping("/mtmPeaks/reset")
    public ResponseEntity<Map<String, Object>> resetMtmPeaks() {
        synchronized (peakLock) {
            resetPeaksLocked(LocalDate.now(MARKET_ZONE));
        }
        return ResponseEntity.ok(buildPeaksResponse());
    }

    /**
     * Updates combined daily MTM peaks directly from TradeExecutionService results
     * (which already apply MonitorOrderService live PnL + GOLDM effective quantity scaling).
     */
    private void recordPortfolioPeaks(List<UnifiedOrderDto> orders, boolean isFullPortfolio) {
        BigDecimal livePnl = BigDecimal.ZERO;
        BigDecimal paperPnl = BigDecimal.ZERO;
        Map<String, BigDecimal> perStrategyPnl = new HashMap<>();

        for (UnifiedOrderDto order : orders) {
            BigDecimal pnl = order.getPnl() != null ? order.getPnl() : BigDecimal.ZERO;

            if (isFullPortfolio) {
                if (MODE_LIVE.equalsIgnoreCase(order.getTradeMode())) {
                    livePnl = livePnl.add(pnl);
                } else {
                    paperPnl = paperPnl.add(pnl);
                }
            }

            String strategyKey = (order.getStrategyName() != null && !order.getStrategyName().isBlank())
                    ? order.getStrategyName()
                    : DEFAULT_STRATEGY_KEY;
            perStrategyPnl.merge(strategyKey, pnl, BigDecimal::add);
        }

        BigDecimal totalPnl = livePnl.add(paperPnl);

        synchronized (peakLock) {
            rollOverIfNewDayLocked();

            if (isFullPortfolio) {
                livePeaks.update(livePnl);
                paperPeaks.update(paperPnl);
                totalPeaks.update(totalPnl);
                hasSnapshot = true;
            }

            for (Map.Entry<String, BigDecimal> entry : perStrategyPnl.entrySet()) {
                strategyPeaks.computeIfAbsent(entry.getKey(), k -> new PeakRange())
                        .update(entry.getValue());
            }
        }
    }

    private void rollOverIfNewDayLocked() {
        LocalDate today = LocalDate.now(MARKET_ZONE);
        if (!today.equals(trackedDate)) {
            resetPeaksLocked(today);
        }
    }

    private void resetPeaksLocked(LocalDate today) {
        livePeaks.reset();
        paperPeaks.reset();
        totalPeaks.reset();
        strategyPeaks.clear();
        trackedDate = today;
        hasSnapshot = false;
    }

    private Map<String, Object> buildPeaksResponse() {
        synchronized (peakLock) {
            rollOverIfNewDayLocked();

            Map<String, Object> response = new LinkedHashMap<>();
            response.put("date", trackedDate.toString());
            response.put("live", livePeaks.toMap());
            response.put("paper", paperPeaks.toMap());
            response.put("total", totalPeaks.toMap());

            Map<String, Map<String, BigDecimal>> strategies = new TreeMap<>();
            for (Map.Entry<String, PeakRange> entry : strategyPeaks.entrySet()) {
                strategies.put(entry.getKey(), entry.getValue().toMap());
            }
            response.put("strategies", strategies);
            return response;
        }
    }

    private OrdersDTO convertToDto(ResultVix order) {
        OrdersDTO dto = new OrdersDTO();
        dto.setId(order.getId());
        dto.setName(order.getName());
        dto.setActive(order.isActive() ? "Y" : null);
        dto.setCreatedDate(order.getCreatedDate());
        dto.setModifiedDate(order.getModifiedDate());
        dto.setComment(order.getComment());
        dto.setType(order.getType());
        dto.setResult(order.getResult());
        dto.setTimestamp(order.getTimestamp());
        dto.setEntryTime(order.getEntryTime());
        dto.setExitTime(order.getExitTime());
        dto.setEntryPrice(order.getEntryPrice());
        dto.setExitPrice(order.getExitPrice());
        dto.setPoints(order.getPoints());
        dto.setLotSize(order.getLotSize());
        dto.setExchange(order.getExchange());
        dto.setToken(order.getToken());
        dto.setSymbol(order.getSymbol());
        dto.setPr(order.getPriceAction());
        dto.setFibo(order.getFibo());
        dto.setMa(order.getMa());
        dto.setSupertrend(order.getSuperTrend());
        return dto;
    }

    private static class PeakRange {
        private BigDecimal maxProfit = BigDecimal.ZERO;
        private BigDecimal maxLoss = BigDecimal.ZERO;

        void update(BigDecimal value) {
            if (value == null) return;
            if (value.compareTo(maxProfit) > 0) maxProfit = value;
            if (value.compareTo(maxLoss) < 0) maxLoss = value;
        }

        void reset() {
            maxProfit = BigDecimal.ZERO;
            maxLoss = BigDecimal.ZERO;
        }

        Map<String, BigDecimal> toMap() {
            Map<String, BigDecimal> map = new LinkedHashMap<>();
            map.put("maxProfit", maxProfit.setScale(2, RoundingMode.HALF_UP));
            map.put("maxLoss", maxLoss.setScale(2, RoundingMode.HALF_UP));
            return map;
        }
    }
}