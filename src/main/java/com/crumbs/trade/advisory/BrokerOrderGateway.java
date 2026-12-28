package com.crumbs.trade.advisory;

import java.math.BigDecimal;
import java.util.List;

public interface BrokerOrderGateway {

    String brokerName(); // "ZERODHA" or "ANGELONE"

    MarketDepth fetchDepth(OrderTarget target);

    int fetchLiveNetQty(OrderTarget target);

    String placeOrder(OrderCommand command);

    void modifyOrder(String orderId, OrderCommand updated);

    void cancelOrder(String orderId, OrderTarget target);

    OrderStatusSnapshot fetchOrderStatus(String orderId, OrderTarget target);

    // ---------- Shared Broker-Agnostic Models ----------

    record OrderTarget(
            String broker,
            String exchange,
            String tradingsymbol,
            String underlying,
            String product,
            String symbolToken // optional; resolved automatically by AngelOneOrderGateway if blank
    ) {
        public String lockKey() {
            return (broker + "|" + tradingsymbol + "|" + product).toUpperCase();
        }
    }

    record OrderCommand(
            OrderTarget target,
            String transactionType, // "BUY" or "SELL"
            String orderType,       // "LIMIT" or "MARKET"
            int quantity,           // positive qty
            BigDecimal price,       // null or 0 for MARKET
            String tag
    ) {}

    record DepthLevel(BigDecimal price, int quantity, int orders) {}

    record MarketDepth(
            BigDecimal ltp,
            BigDecimal bestBid,
            int bestBidQty,
            BigDecimal bestAsk,
            int bestAskQty,
            BigDecimal spread,
            BigDecimal tickSize,
            List<DepthLevel> bids,
            List<DepthLevel> asks
    ) {}

    enum NormalizedOrderState { OPEN, COMPLETE, REJECTED, CANCELLED, UNKNOWN }

    record OrderStatusSnapshot(
            String orderId,
            NormalizedOrderState state,
            String rawStatus,
            int filledQty,
            int pendingQty,
            BigDecimal averagePrice,
            BigDecimal orderPrice,
            String message
    ) {}
}
