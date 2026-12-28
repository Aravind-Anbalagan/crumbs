package com.crumbs.trade.broker;

import com.crumbs.trade.entity.Brokers;
import com.crumbs.trade.repo.BrokersRepo;
import jakarta.annotation.PostConstruct;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Component
public class Zerodha {

    private static final Logger logger = LoggerFactory.getLogger(Zerodha.class);

    private static final String BROKER_NAME    = "ZERODHA";
    private static final String LOGIN_BASE_URL = "https://kite.zerodha.com/connect/login?v=3&api_key=";
    private static final String SESSION_URL    = "https://api.kite.trade/session/token";
    private static final String PROFILE_URL    = "https://api.kite.trade/user/profile";
    private static final String POSITIONS_URL  = "https://api.kite.trade/portfolio/positions";
    private static final String QUOTE_URL          = "https://api.kite.trade/quote";
    private static final String ORDERS_REGULAR_URL = "https://api.kite.trade/orders/regular";
    private static final String ORDERS_URL         = "https://api.kite.trade/orders";
    private static final String KITE_VERSION   = "3";
    private static final ZoneId IST            = ZoneId.of("Asia/Kolkata");
    private static final LocalTime RESET_TIME  = LocalTime.of(6, 0);

    public record KiteSession(String apiKey, String accessToken, String userId, Instant tokenTimestamp) {}

    public record Position(
            String tradingsymbol,
            String exchange,
            long instrumentToken,
            String product,
            int quantity,
            int overnightQuantity,
            int multiplier,
            double averagePrice,
            double lastPrice,
            double closePrice,
            double value,
            double pnl,
            double m2m,
            double unrealised,
            double realised,
            int buyQuantity,
            double buyPrice,
            int sellQuantity,
            double sellPrice
    ) {
        public boolean isOpen() {
            return quantity != 0;
        }
    }

    @Autowired
    private BrokerProxyClient proxyClient;

    @Autowired
    private BrokersRepo brokersRepo;

    private final ReentrantLock loginLock = new ReentrantLock();

    private volatile KiteSession session;

    @PostConstruct
    public void initFromDb() {
        try {
            loadSessionFromDb();
        } catch (Exception ex) {
            logger.warn("Could not preload Zerodha session from DB on startup: {}", ex.getMessage());
        }
    }

    /**
     * Step 1: Open this URL in the browser once each morning.
     */
    public String getLoginUrl() {
        Brokers broker = loadBrokerRow();
        String apiKey = requireNonBlank(broker.getApikey(), "apikey");
        return LOGIN_BASE_URL + encode(apiKey);
    }

    /**
     * Step 2: Exchange one-time request_token from /api/zerodha/callback and persist in brokers table.
     */
    public KiteSession generateSession(String requestToken) {
        if (requestToken == null || requestToken.isBlank()) {
            throw new IllegalArgumentException("request_token is required");
        }

        boolean acquired = false;
        try {
            acquired = loginLock.tryLock(5, TimeUnit.SECONDS);
            if (!acquired) {
                throw new RuntimeException("Zerodha session exchange already in progress");
            }

            Brokers broker = loadBrokerRow();
            String apiKey = requireNonBlank(broker.getApikey(), "apikey");
            String apiSecret = requireNonBlank(broker.getApisecret(), "apisecret");

            logger.info("Exchanging Zerodha request_token via proxy...");
            String checksum = sha256Hex(apiKey + requestToken + apiSecret);

            String formBody = "api_key=" + encode(apiKey)
                    + "&request_token=" + encode(requestToken)
                    + "&checksum=" + encode(checksum);

            HttpRequest req = HttpRequest.newBuilder(URI.create(SESSION_URL))
                    .timeout(Duration.ofSeconds(15))
                    .header("X-Kite-Version", KITE_VERSION)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody))
                    .build();

            JSONObject json = execute(req, "session exchange");
            JSONObject data = json.getJSONObject("data");

            String newAccessToken = data.getString("access_token");
            String newUserId = data.optString("user_id", "");
            Instant now = Instant.now();

            broker.setUsername(newUserId);
            broker.setRequestcode(requestToken);
            broker.setApitoken(newAccessToken);
            broker.setTokentimestamp(now);
            brokersRepo.save(broker);

            KiteSession newSession = new KiteSession(apiKey, newAccessToken, newUserId, now);
            this.session = newSession;

            logger.info("✅ Proxied Zerodha login successful and saved to DB for user {}", newUserId);
            return newSession;

        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Zerodha login interrupted", ie);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException("Zerodha session exchange error: " + ex.getMessage(), ex);
        } finally {
            if (acquired) {
                loginLock.unlock();
            }
        }
    }

    /**
     * GET /portfolio/positions — returns raw data object containing "net" and "day" arrays.
     */
    public JSONObject getPositionsRaw() {
        HttpRequest req = authorizedRequest(POSITIONS_URL).GET().build();
        return execute(req, "get positions").getJSONObject("data");
    }

    /**
     * Returns all net positions (both open and closed today).
     */
    public List<Position> getNetPositions() {
        JSONArray net = getPositionsRaw().optJSONArray("net");
        return parsePositions(net);
    }

    /**
     * Returns only currently open net positions (quantity != 0).
     */
    public List<Position> getOpenPositions() {
        return getNetPositions().stream()
                .filter(Position::isOpen)
                .toList();
    }

    /**
     * Returns today's intraday position snapshot ("day" array).
     */
    public List<Position> getDayPositions() {
        JSONArray day = getPositionsRaw().optJSONArray("day");
        return parsePositions(day);
    }

    /**
     * Verifies whether the current access_token is still active against /user/profile.
     */
    public boolean isSessionValid() {
        KiteSession current = resolveActiveSession(false);
        if (current == null) {
            return false;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(PROFILE_URL))
                    .timeout(Duration.ofSeconds(15))
                    .header("X-Kite-Version", KITE_VERSION)
                    .header("Authorization", "token " + current.apiKey() + ":" + current.accessToken())
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> resp = proxyClient.sendOrder(req);
            if (resp.statusCode() == 200
                    && "success".equalsIgnoreCase(new JSONObject(resp.body()).optString("status"))) {
                return true;
            }
            if (resp.statusCode() == 403) {
                clearSession();
            }
            return false;
        } catch (Exception ex) {
            logger.warn("Zerodha session validation failed: {}", ex.getMessage());
            return false;
        }
    }

    /**
     * Reusable builder for any authenticated Kite API call.
     */
    public HttpRequest.Builder authorizedRequest(String url) {
        KiteSession current = resolveActiveSession(true);
        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("X-Kite-Version", KITE_VERSION)
                .header("Authorization", "token " + current.apiKey() + ":" + current.accessToken())
                .header("Accept", "application/json");
    }

    public String getAccessToken() {
        return resolveActiveSession(true).accessToken();
    }

    public String getUserId() {
        KiteSession current = resolveActiveSession(false);
        return current != null ? current.userId() : "";
    }

    public String getApiKey() {
        KiteSession current = this.session;
        if (current != null && current.apiKey() != null && !current.apiKey().isBlank()) {
            return current.apiKey();
        }
        return requireNonBlank(loadBrokerRow().getApikey(), "apikey");
    }

    public void clearSession() {
        this.session = null;
        brokersRepo.findByBrokername(BROKER_NAME).ifPresent(broker -> {
            broker.setApitoken(null);
            broker.setTokentimestamp(null);
            brokersRepo.save(broker);
        });
    }

    public KiteSession loadSessionFromDb() {
        Brokers broker = loadBrokerRow();
        String apiKey = broker.getApikey();
        String token = broker.getApitoken();
        Instant ts = broker.getTokentimestamp();

        if (apiKey == null || apiKey.isBlank() || token == null || token.isBlank()) {
            this.session = null;
            return null;
        }

        if (ts != null && !isFromCurrentTradingSession(ts)) {
            logger.info("Stored Zerodha token from {} is older than today's 6:00 AM IST reset — relogin required", ts);
            this.session = null;
            return null;
        }

        KiteSession loaded = new KiteSession(
                apiKey.trim(),
                token.trim(),
                broker.getUsername() != null ? broker.getUsername().trim() : "",
                ts
        );
        this.session = loaded;
        logger.info("Loaded Zerodha session from DB for user {} (tokenTimestamp={})", loaded.userId(), ts);
        return loaded;
    }

    private KiteSession resolveActiveSession(boolean required) {
        KiteSession current = this.session;
        if (current != null && current.tokenTimestamp() != null && !isFromCurrentTradingSession(current.tokenTimestamp())) {
            this.session = null;
            current = null;
        }
        if (current == null) {
            current = loadSessionFromDb();
        }
        if (current == null && required) {
            throw new IllegalStateException("Zerodha session unavailable — complete daily login at /api/zerodha/login");
        }
        return current;
    }

    private JSONObject execute(HttpRequest req, String operation) {
        try {
            HttpResponse<String> resp = proxyClient.sendOrder(req);
            if (resp.body() == null || resp.body().isBlank()) {
                throw new RuntimeException("Empty response from Zerodha during " + operation + " (HTTP " + resp.statusCode() + ")");
            }
            JSONObject json = new JSONObject(resp.body());
            if (resp.statusCode() == 200 && "success".equalsIgnoreCase(json.optString("status"))) {
                return json;
            }
            if (resp.statusCode() == 403 && "TokenException".equalsIgnoreCase(json.optString("error_type"))) {
                clearSession();
            }
            String errMsg = json.optString("message", "Unknown error");
            logger.error("❌ Zerodha {} failed (HTTP {}): {}", operation, resp.statusCode(), errMsg);
            throw new RuntimeException("Zerodha " + operation + " failed: " + errMsg);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception ex) {
            throw new RuntimeException("Zerodha " + operation + " error: " + ex.getMessage(), ex);
        }
    }

    private static List<Position> parsePositions(JSONArray arr) {
        List<Position> result = new ArrayList<>();
        if (arr == null) {
            return result;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            result.add(new Position(
                    o.optString("tradingsymbol", ""),
                    o.optString("exchange", ""),
                    o.optLong("instrument_token", 0L),
                    o.optString("product", ""),
                    o.optInt("quantity", 0),
                    o.optInt("overnight_quantity", 0),
                    o.optInt("multiplier", 1),
                    o.optDouble("average_price", 0.0),
                    o.optDouble("last_price", 0.0),
                    o.optDouble("close_price", 0.0),
                    o.optDouble("value", 0.0),
                    o.optDouble("pnl", 0.0),
                    o.optDouble("m2m", 0.0),
                    o.optDouble("unrealised", 0.0),
                    o.optDouble("realised", 0.0),
                    o.optInt("buy_quantity", 0),
                    o.optDouble("buy_price", 0.0),
                    o.optInt("sell_quantity", 0),
                    o.optDouble("sell_price", 0.0)
            ));
        }
        return result;
    }

    private static boolean isFromCurrentTradingSession(Instant tokenTimestamp) {
        ZonedDateTime nowIst = ZonedDateTime.now(IST);
        ZonedDateTime lastReset = nowIst.toLocalTime().isBefore(RESET_TIME)
                ? nowIst.minusDays(1).with(RESET_TIME)
                : nowIst.with(RESET_TIME);
        return tokenTimestamp.isAfter(lastReset.toInstant());
    }

    private Brokers loadBrokerRow() {
        return brokersRepo.findByBrokername(BROKER_NAME)
                .orElseThrow(() -> new IllegalStateException("No '" + BROKER_NAME + "' row configured in brokers table"));
    }

    private static String requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Zerodha '" + fieldName + "' is blank in brokers table");
        }
        return value.trim();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String sha256Hex(String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(hash);
    }
    /**
     * GET /quote?i=EXCHANGE:TRADINGSYMBOL — returns full quote including 5-level depth.
     */
    public JSONObject getMarketQuote(String exchange, String tradingsymbol) {
        String key = exchange.toUpperCase() + ":" + tradingsymbol.toUpperCase();
        String url = QUOTE_URL + "?i=" + encode(key);
        HttpRequest req = authorizedRequest(url).GET().build();
        JSONObject data = execute(req, "get quote").optJSONObject("data");
        if (data == null || !data.has(key)) {
            throw new RuntimeException("Zerodha quote missing for " + key);
        }
        return data.getJSONObject(key);
    }

    /**
     * POST /orders/regular — places a MARKET or LIMIT order and returns Kite order_id.
     */
    public String placeRegularOrder(String exchange, String tradingsymbol, String transactionType,
                                    String orderType, int quantity, String product,
                                    String price, String tag) {
        StringBuilder body = new StringBuilder();
        body.append("tradingsymbol=").append(encode(tradingsymbol))
                .append("&exchange=").append(encode(exchange))
                .append("&transaction_type=").append(encode(transactionType))
                .append("&order_type=").append(encode(orderType))
                .append("&quantity=").append(quantity)
                .append("&product=").append(encode(product))
                .append("&validity=DAY");
        if ("LIMIT".equalsIgnoreCase(orderType) && price != null && !price.isBlank()) {
            body.append("&price=").append(encode(price));
        }
        if (tag != null && !tag.isBlank()) {
            body.append("&tag=").append(encode(tag.length() > 20 ? tag.substring(0, 20) : tag));
        }

        HttpRequest req = authorizedRequest(ORDERS_REGULAR_URL)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        JSONObject data = execute(req, "place order").getJSONObject("data");
        return data.getString("order_id");
    }

    /**
     * PUT /orders/regular/{order_id} — modifies price / order_type / quantity on an open order.
     */
    public String modifyRegularOrder(String orderId, String orderType, int quantity, String price) {
        StringBuilder body = new StringBuilder();
        body.append("order_type=").append(encode(orderType))
                .append("&quantity=").append(quantity)
                .append("&validity=DAY");
        if ("LIMIT".equalsIgnoreCase(orderType) && price != null && !price.isBlank()) {
            body.append("&price=").append(encode(price));
        }

        HttpRequest req = authorizedRequest(ORDERS_REGULAR_URL + "/" + encode(orderId))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();

        JSONObject data = execute(req, "modify order").getJSONObject("data");
        return data.optString("order_id", orderId);
    }

    /**
     * DELETE /orders/regular/{order_id} — cancels an open order.
     */
    public String cancelRegularOrder(String orderId) {
        HttpRequest req = authorizedRequest(ORDERS_REGULAR_URL + "/" + encode(orderId))
                .DELETE()
                .build();
        JSONObject data = execute(req, "cancel order").getJSONObject("data");
        return data.optString("order_id", orderId);
    }

    /**
     * GET /orders/{order_id} — returns latest order state entry from Kite order history.
     */
    public JSONObject getLatestOrderState(String orderId) {
        HttpRequest req = authorizedRequest(ORDERS_URL + "/" + encode(orderId)).GET().build();
        JSONArray history = execute(req, "get order history").optJSONArray("data");
        if (history == null || history.isEmpty()) {
            throw new RuntimeException("No order history returned for Kite order " + orderId);
        }
        return history.getJSONObject(history.length() - 1);
    }

}
