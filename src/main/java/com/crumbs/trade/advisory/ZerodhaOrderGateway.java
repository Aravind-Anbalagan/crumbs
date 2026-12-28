package com.crumbs.trade.advisory;

import com.crumbs.trade.broker.Zerodha;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class ZerodhaOrderGateway implements BrokerOrderGateway {

    private final Zerodha zerodha;
    private final SpreadAdaptivePricer pricer;
    private final AngelOneOrderGateway angelOneGateway;

    // Latches true if Zerodha API key is on the Personal (Free) tier where /quote returns 403
    private volatile boolean kiteQuoteBlocked = false;

    @Override
    public String brokerName() {
        return "ZERODHA";
    }

    @Override
    public MarketDepth fetchDepth(OrderTarget target) {
        if (!kiteQuoteBlocked) {
            try {
                return fetchKiteDepth(target);
            } catch (RuntimeException ex) {
                String msg = ex.getMessage() != null ? ex.getMessage().toLowerCase() : "";
                if (msg.contains("insufficient permission") || msg.contains("permissionexception")) {
                    kiteQuoteBlocked = true;
                    log.warn("Zerodha /quote blocked (Personal free API plan) — routing Zerodha market depth through Angel One SmartAPI");
                } else {
                    throw ex;
                }
            }
        }

        // Fallback 1: Free 5-level depth from Angel One SmartAPI for the same exchange contract
        try {
            return angelOneGateway.fetchDepthForExternalSymbol(
                    target.exchange(), target.underlying(), target.tradingsymbol());
        } catch (Exception angelEx) {
            log.warn("Angel depth fallback failed for Zerodha {} ({}); falling back to Zerodha position LTP",
                    target.tradingsymbol(), angelEx.getMessage());
        }

        // Fallback 2: LTP-only snapshot from Zerodha /portfolio/positions (always allowed on Personal tier)
        BigDecimal posLtp = fetchPositionLtp(target);
        if (posLtp.compareTo(BigDecimal.ZERO) > 0) {
            BigDecimal tick = pricer.resolveTickSize(target.exchange(), target.underlying(), List.of());
            return new MarketDepth(posLtp, BigDecimal.ZERO, 0, BigDecimal.ZERO, 0,
                    BigDecimal.ZERO, tick, List.of(), List.of());
        }

        throw new RuntimeException("Unable to fetch depth/LTP for Zerodha " + target.tradingsymbol()
                + " (Kite /quote requires paid Connect plan and Angel token lookup missed)");
    }

    private MarketDepth fetchKiteDepth(OrderTarget target) {
        JSONObject q = zerodha.getMarketQuote(target.exchange(), target.tradingsymbol());
        BigDecimal ltp = toBd(q.optDouble("last_price", 0.0));
        JSONObject depthObj = q.optJSONObject("depth");

        List<DepthLevel> bids = parseLevels(depthObj != null ? depthObj.optJSONArray("buy") : null, true);
        List<DepthLevel> asks = parseLevels(depthObj != null ? depthObj.optJSONArray("sell") : null, false);

        List<DepthLevel> all = new ArrayList<>(bids.size() + asks.size());
        all.addAll(bids);
        all.addAll(asks);
        BigDecimal tickSize = pricer.resolveTickSize(target.exchange(), target.underlying(), all);

        BigDecimal bestBid = bids.isEmpty() ? BigDecimal.ZERO : bids.get(0).price();
        int bestBidQty = bids.isEmpty() ? 0 : bids.get(0).quantity();
        BigDecimal bestAsk = asks.isEmpty() ? BigDecimal.ZERO : asks.get(0).price();
        int bestAskQty = asks.isEmpty() ? 0 : asks.get(0).quantity();
        BigDecimal spread = (bestBid.compareTo(BigDecimal.ZERO) > 0 && bestAsk.compareTo(bestBid) >= 0)
                ? bestAsk.subtract(bestBid) : BigDecimal.ZERO;

        return new MarketDepth(ltp, bestBid, bestBidQty, bestAsk, bestAskQty, spread, tickSize, bids, asks);
    }

    private BigDecimal fetchPositionLtp(OrderTarget target) {
        for (Zerodha.Position p : zerodha.getNetPositions()) {
            if (target.tradingsymbol().equalsIgnoreCase(p.tradingsymbol())
                    && (target.product() == null || target.product().isBlank()
                    || target.product().equalsIgnoreCase(p.product()))) {
                return toBd(p.lastPrice());
            }
        }
        return BigDecimal.ZERO;
    }

    @Override
    public int fetchLiveNetQty(OrderTarget target) {
        List<Zerodha.Position> net = zerodha.getNetPositions();
        for (Zerodha.Position p : net) {
            boolean symMatch = target.tradingsymbol().equalsIgnoreCase(p.tradingsymbol());
            boolean exchMatch = target.exchange() == null || target.exchange().isBlank()
                    || target.exchange().equalsIgnoreCase(p.exchange());
            boolean prodMatch = target.product() == null || target.product().isBlank()
                    || target.product().equalsIgnoreCase(p.product());
            if (symMatch && exchMatch && prodMatch) {
                return p.quantity();
            }
        }
        return 0;
    }

    @Override
    public String placeOrder(OrderCommand cmd) {
        String priceStr = ("LIMIT".equalsIgnoreCase(cmd.orderType()) && cmd.price() != null)
                ? cmd.price().setScale(2, RoundingMode.HALF_UP).toPlainString()
                : null;
        return zerodha.placeRegularOrder(
                cmd.target().exchange().toUpperCase(),
                cmd.target().tradingsymbol().toUpperCase(),
                cmd.transactionType().toUpperCase(),
                cmd.orderType().toUpperCase(),
                cmd.quantity(),
                cmd.target().product().toUpperCase(),
                priceStr,
                cmd.tag()
        );
    }

    @Override
    public void modifyOrder(String orderId, OrderCommand updated) {
        String priceStr = ("LIMIT".equalsIgnoreCase(updated.orderType()) && updated.price() != null)
                ? updated.price().setScale(2, RoundingMode.HALF_UP).toPlainString()
                : null;
        zerodha.modifyRegularOrder(
                orderId,
                updated.orderType().toUpperCase(),
                updated.quantity(),
                priceStr
        );
    }

    @Override
    public void cancelOrder(String orderId, OrderTarget target) {
        zerodha.cancelRegularOrder(orderId);
    }

    @Override
    public OrderStatusSnapshot fetchOrderStatus(String orderId, OrderTarget target) {
        JSONObject st = zerodha.getLatestOrderState(orderId);
        String raw = st.optString("status", "").toUpperCase();
        NormalizedOrderState norm = switch (raw) {
            case "COMPLETE" -> NormalizedOrderState.COMPLETE;
            case "REJECTED" -> NormalizedOrderState.REJECTED;
            case "CANCELLED" -> NormalizedOrderState.CANCELLED;
            default -> raw.isBlank() ? NormalizedOrderState.UNKNOWN : NormalizedOrderState.OPEN;
        };

        return new OrderStatusSnapshot(
                orderId,
                norm,
                raw,
                st.optInt("filled_quantity", 0),
                st.optInt("pending_quantity", 0),
                toBd(st.optDouble("average_price", 0.0)),
                toBd(st.optDouble("price", 0.0)),
                st.optString("status_message", "")
        );
    }

    private static List<DepthLevel> parseLevels(JSONArray arr, boolean descending) {
        List<DepthLevel> list = new ArrayList<>();
        if (arr == null) return list;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            BigDecimal px = toBd(o.optDouble("price", 0.0));
            int qty = o.optInt("quantity", 0);
            int orders = o.optInt("orders", 0);
            if (px.compareTo(BigDecimal.ZERO) > 0 && qty > 0) {
                list.add(new DepthLevel(px, qty, orders));
            }
        }
        list.sort(descending
                ? Comparator.comparing(DepthLevel::price).reversed()
                : Comparator.comparing(DepthLevel::price));
        return list;
    }

    private static BigDecimal toBd(double val) {
        return Double.isNaN(val) || Double.isInfinite(val)
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(val).setScale(2, RoundingMode.HALF_UP);
    }
}
