package com.crumbs.trade.service;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.text.DecimalFormat;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.crumbs.trade.repo.*;
import com.crumbs.trade.broker.BrokerProxyClient;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.angelbroking.smartapi.utils.Constants;
import com.crumbs.trade.broker.AngelOne;
import com.crumbs.trade.dto.Token;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.entity.Orders;
import com.crumbs.trade.entity.Strategy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.transaction.Transactional;


@Service
public class AngelOneService {

    static Logger logger = LoggerFactory.getLogger(AngelOneService.class);

    @Autowired PricesNiftyRepo pricesNiftyRepo;
    @Autowired PricesMcxRepo pricesMcxRepo;
    @Autowired PricesIndexRepo pricesIndexRepo;
    @Autowired PriceHeikinashiNiftyRepo priceHeikinashiNiftyRepo;
    @Autowired PriceHeikinashiMcxRepo priceHeikinashiMcxRepo;
    @Autowired PsarNiftyRepo psarNiftyRepo;
    @Autowired PsarMcxRepo psarMcxRepo;
    @Autowired IndicatorRepo indicatorRepo;
    @Autowired ResultMcxRepo resultMcxRepo;
    @Autowired ResultNiftyRepo resultNiftyRepo;
    @Autowired ResultVixRepo resultVixRepo;
    @Autowired OIRepo oiRepo;
    @Autowired VixRepo vixRepo;
    @Autowired AngelOne angelOne;
    @Autowired StrategyRepo strategyRepo;
    @Autowired TaskService taskService;
    @Autowired OrderRepository orderRepository;
    @Autowired PriceRepo priceRepo;
    @Autowired SignalsRepo signalsRepo;
    @Autowired CPRRepo cprRepo;
    @Autowired StraddleIntradayRepo straddleIntradayRepo;
    @Autowired TradeExecutionRepo tradeExecutionRepo;
    @Autowired PredictionHistoryRepo predictionHistoryRepo;
    @Autowired PreMarketAnalysisRepo preMarketAnalysisRepo;
    @Autowired AlertRepo alertRepo;
    @Autowired OIResultRepo oiResultRepo;
    @Autowired IntradayTradeRepo intradayTradeRepo;
    @Autowired LevelRepository levelRepository;
    @Autowired OptionsGreeksRepo optionsGreeksRepo;
    @Autowired RiskConfigurationRepository riskConfigurationRepository;
    @Autowired OptionPriceRepo optionPriceRepo;
    @Autowired VwapStraddleWatchlistRepo vwapStraddleWatchlistRepo;

    // Telegram service for IP block alerts
    @Autowired TelegramService telegramService;

    // -------------------------------------------------------------------------
    // STATIC-IP PROXY (orders, order book, trade book, positions)
    // -------------------------------------------------------------------------

    /** Order-related REST calls go through proxyClient.sendOrder(...) so Angel sees the static IP. */
    @Autowired
    BrokerProxyClient proxyClient;

    /** Public IP registered with Angel One (sent as X-ClientPublicIP). Falls back to PROXY_HOST. */
    @Value("${STATIC_IP:${PROXY_HOST:127.0.0.1}}")
    private String staticIp;

    private static final String ANGEL_HOST = "https://apiconnect.angelbroking.com";
    private static final String ORDER_PLACE_URL = ANGEL_HOST + "/rest/secure/angelbroking/order/v1/placeOrder";
    private static final String ORDER_BOOK_URL  = ANGEL_HOST + "/rest/secure/angelbroking/order/v1/getOrderBook";
    private static final String TRADE_BOOK_URL  = ANGEL_HOST + "/rest/secure/angelbroking/order/v1/getTradeBook";
    private static final String POSITION_URL    = ANGEL_HOST + "/rest/secure/angelbroking/order/v1/getPosition";
    private static final String ORDER_MODIFY_URL = ANGEL_HOST + "/rest/secure/angelbroking/order/v1/modifyOrder";
    private static final String ORDER_CANCEL_URL = ANGEL_HOST + "/rest/secure/angelbroking/order/v1/cancelOrder";
    private static final String MARKET_QUOTE_URL = ANGEL_HOST + "/rest/secure/angelbroking/market/v1/quote";

    public static class OrderStatusUnknownException extends RuntimeException {
        public OrderStatusUnknownException(String message) {
            super(message);
        }
    }

    private static final int MAX_RETRIES = 2;
    private static final long INITIAL_DELAY_MS = 300;
    private static final long LTP_CACHE_TTL_MS = 2_000L;
    private static final long LTP_FAIL_COOLDOWN_MS = 3_000L;

    private record CachedLtp(BigDecimal price, long fetchedAtMs) {}

    private final Map<String, BigDecimal> lastKnownLtp = new ConcurrentHashMap<>();
    private final Map<String, CachedLtp> ltpTtlCache = new ConcurrentHashMap<>();
    private final Map<String, Long> ltpFailCooldown = new ConcurrentHashMap<>();
    private final Map<String, Object> ltpLocks = new ConcurrentHashMap<>();

    private SmartConnect resolveSmartConnect(SmartConnect provided) {
        try {
            SmartConnect fresh = angelOne.getSmartConnect();
            if (fresh != null) {
                return fresh;
            }
        } catch (Exception e) {
            logger.warn("Unable to resolve fresh SmartConnect from AngelOne: {}", e.getMessage());
        }
        return provided;
    }

    public BigDecimal getcurrentPrice(SmartConnect smartConnect, String exchange, String tradingSymbol, String symboltoken) {
        if (tradingSymbol == null || tradingSymbol.isBlank()) {
            return null;
        }

        String cacheKey = (exchange != null ? exchange : "") + ":" + tradingSymbol;
        long now = System.currentTimeMillis();

        // 1. Short TTL cache hit — prevents concurrent threads from hammering Angel's getLTP API
        CachedLtp cached = ltpTtlCache.get(cacheKey);
        if (cached != null && (now - cached.fetchedAtMs()) < LTP_CACHE_TTL_MS) {
            return cached.price();
        }

        // 2. Failure cooldown — avoids retry storms when Angel returns null for a symbol
        Long lastFail = ltpFailCooldown.get(cacheKey);
        if (lastFail != null && (now - lastFail) < LTP_FAIL_COOLDOWN_MS) {
            return lastKnownLtp.get(tradingSymbol);
        }

        // 3. Per-symbol lock so concurrent callers share a single REST lookup
        Object symbolLock = ltpLocks.computeIfAbsent(cacheKey, k -> new Object());
        synchronized (symbolLock) {
            now = System.currentTimeMillis();

            cached = ltpTtlCache.get(cacheKey);
            if (cached != null && (now - cached.fetchedAtMs()) < LTP_CACHE_TTL_MS) {
                return cached.price();
            }

            lastFail = ltpFailCooldown.get(cacheKey);
            if (lastFail != null && (now - lastFail) < LTP_FAIL_COOLDOWN_MS) {
                return lastKnownLtp.get(tradingSymbol);
            }

            SmartConnect activeConnect = resolveSmartConnect(smartConnect);
            if (activeConnect == null) {
                logger.error("SmartConnect is null for {}", tradingSymbol);
                ltpFailCooldown.put(cacheKey, System.currentTimeMillis());
                return lastKnownLtp.get(tradingSymbol);
            }

            int attempt = 0;
            long delay = INITIAL_DELAY_MS;

            while (attempt < MAX_RETRIES) {
                try {
                    JSONObject jsonObject = activeConnect.getLTP(exchange, tradingSymbol, symboltoken);
                    if (jsonObject == null) {
                        logger.warn("Null response from Angel for {} (attempt {}/{})",
                                tradingSymbol, attempt + 1, MAX_RETRIES);
                    } else if (!jsonObject.has("ltp")) {
                        logger.warn("LTP missing in response for {}: {}", tradingSymbol, jsonObject.toString());
                    } else {
                        BigDecimal ltp = new BigDecimal(jsonObject.get("ltp").toString());
                        if (ltp.compareTo(BigDecimal.ZERO) > 0) {
                            long ts = System.currentTimeMillis();
                            lastKnownLtp.put(tradingSymbol, ltp);
                            ltpTtlCache.put(cacheKey, new CachedLtp(ltp, ts));
                            ltpFailCooldown.remove(cacheKey);
                            return ltp;
                        }
                    }
                } catch (Exception e) {
                    logger.error("Attempt {} failed for {}: {}", attempt + 1, tradingSymbol, e.getMessage());
                }

                attempt++;
                if (attempt < MAX_RETRIES) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    delay *= 2;
                }
            }

            ltpFailCooldown.put(cacheKey, System.currentTimeMillis());

            BigDecimal fallback = lastKnownLtp.get(tradingSymbol);
            if (fallback != null) {
                logger.warn("Using fallback LTP for {}", tradingSymbol);
                return fallback;
            }

            logger.error("All retries failed for {}. Returning null.", tradingSymbol);
            return null;
        }
    }

    @Transactional
    public void deleteOrders() {
        pricesNiftyRepo.deleteAll();
        pricesMcxRepo.deleteAll();
        pricesIndexRepo.deleteAll();
        priceHeikinashiNiftyRepo.deleteAll();
        priceHeikinashiMcxRepo.deleteAll();
        psarMcxRepo.deleteAll();
        psarNiftyRepo.deleteAll();
        resultMcxRepo.deleteAll();
        resultNiftyRepo.deleteAll();
        oiRepo.deleteAll();
        resultVixRepo.deleteAll();
        vixRepo.deleteAll();
        orderRepository.deleteAll();
        priceRepo.deleteAll();
        signalsRepo.deleteAll();
        cprRepo.deleteAll();
        straddleIntradayRepo.deleteAll();
        tradeExecutionRepo.deleteAll();
        predictionHistoryRepo.deleteAll();
        alertRepo.deleteAll();
        intradayTradeRepo.deleteAll();
        levelRepository.deleteAll();
        optionsGreeksRepo.deleteAll();
        riskConfigurationRepository.resetAllTrailingData();
        optionPriceRepo.deleteAll();
        vwapStraddleWatchlistRepo.deleteAll();
    }

    public BigDecimal getcurrentPrice(SmartConnect smartConnect, String exchange, String tradingSymbol, String symboltoken, String keyword) {
        SmartConnect activeConnect = resolveSmartConnect(smartConnect);
        if (activeConnect == null) {
            logger.error("SmartConnect is null when fetching '{}' for {}", keyword, tradingSymbol);
            return BigDecimal.ZERO;
        }

        int maxRetries = 2;
        long delay = 300;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                JSONObject jsonObject = activeConnect.getLTP(exchange, tradingSymbol, symboltoken);
                if (jsonObject != null && jsonObject.has(keyword)) {
                    Object valObj = jsonObject.get(keyword);
                    if (valObj != null) {
                        return new BigDecimal(valObj.toString());
                    }
                }
            } catch (Exception e) {
                logger.warn("Rate limit or error fetching '{}' for {} (Attempt {}/{}): {}",
                        keyword, tradingSymbol, attempt, maxRetries, e.getMessage());
            }

            if (attempt < maxRetries) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                delay *= 2;
            }
        }

        logger.error("Failed to fetch '{}' for {} after {} attempts. Returning 0 to prevent crash.", keyword, tradingSymbol, maxRetries);
        return BigDecimal.ZERO;
    }

    public void createStrategy_modified(SmartConnect smartConnect, String strategyName, int spotPrice, String type, String signal, int breakEven)
            throws SmartAPIException, Exception {
        try {
            smartConnect = angelOne.signIn();
            logger.info("Order placing...");
            Strategy strategy = strategyRepo.findByName("STRANGLE");
            String exchange = strategy.getExchange();
            String tradingSymbol = strategy.getTradingsymbol();
            String symboltoken = strategy.getToken();
            String expiry = strategy.getExpiry();
            BigDecimal currentPrice = getcurrentPrice(smartConnect, exchange, tradingSymbol, symboltoken);

            if (smartConnect != null) {
                Token tokenCE = createSymbol(currentPrice, "CE", smartConnect, expiry, spotPrice, strategy, "SELLER");
                Token tokenPE = createSymbol(currentPrice, "PE", smartConnect, expiry, spotPrice, strategy, "SELLER");

                if (type.equalsIgnoreCase("SELL")) {
                    tokenCE.setProductType(Constants.PRODUCT_CARRYFORWARD);
                    tokenCE.setVariety(Constants.VARIETY_NORMAL);
                    tokenCE.setOrderType(Constants.ORDER_TYPE_MARKET);
                    tokenCE.setTransactionType(Constants.TRANSACTION_TYPE_SELL);
                    tokenCE.setName("STRANGLE");
                    tokenCE.setType(type);
                    tokenCE.setTriggerPrice(new Double(0));
                    tokenCE.setSignal(signal);
                    tokenCE.setExch_seg("NFO");

                    if (strategy.getLive().equalsIgnoreCase("Y")) {
                        placeOrder(smartConnect, tokenCE);
                        if (tokenCE.getPrice() != 0) {
                            tokenCE.setTriggerPrice((((double) 45) / 100) * tokenCE.getPrice() + tokenCE.getPrice());
                            tokenCE.setVariety(Constants.VARIETY_STOPLOSS);
                            tokenCE.setOrderType(Constants.ORDER_TYPE_STOPLOSS_LIMIT);
                            tokenCE.setTransactionType(Constants.TRANSACTION_TYPE_BUY);
                            insertOrder(tokenCE, breakEven);
                            placeOrder(smartConnect, tokenCE);
                        } else {
                            logger.error("Unable to place order : " + type);
                        }
                    } else {
                        if (strategy.getPapertrade().equalsIgnoreCase("Y")) {
                            insertOrder(tokenCE, breakEven);
                        }
                    }
                } else if (type.equalsIgnoreCase("BUY")) {
                    tokenPE.setProductType(Constants.PRODUCT_CARRYFORWARD);
                    tokenPE.setTransactionType(Constants.TRANSACTION_TYPE_SELL);
                    tokenPE.setVariety(Constants.VARIETY_NORMAL);
                    tokenPE.setOrderType(Constants.ORDER_TYPE_MARKET);
                    tokenPE.setName("STRANGLE");
                    tokenPE.setType(type);
                    tokenPE.setTriggerPrice(new Double(0));
                    tokenPE.setSignal(signal);
                    tokenPE.setExch_seg("NFO");

                    if (strategy.getLive().equalsIgnoreCase("Y")) {
                        placeOrder(smartConnect, tokenPE);
                        if (tokenPE.getPrice() != 0) {
                            tokenPE.setTriggerPrice((((double) 45) / 100) * tokenPE.getPrice() + tokenPE.getPrice());
                            tokenPE.setVariety(Constants.VARIETY_STOPLOSS);
                            tokenPE.setOrderType(Constants.ORDER_TYPE_STOPLOSS_LIMIT);
                            tokenPE.setTransactionType(Constants.TRANSACTION_TYPE_BUY);
                            insertOrder(tokenPE, breakEven);
                            placeOrder(smartConnect, tokenPE);
                        } else {
                            logger.error("Unable to place order : " + type);
                        }
                    } else {
                        if (strategy.getPapertrade().equalsIgnoreCase("Y")) {
                            insertOrder(tokenPE, breakEven);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            logger.error("Error in createStrategy_modified", ex);
        }
    }

    @Transactional
    public Orders insertOrder(Token token, int breakEven) throws Exception {
        Orders orders = new Orders();
        orders.setOrderid(token.getOrderId() != null ? token.getOrderId() : "1");
        orders.setCreatedOn(LocalDateTime.now());

        // 1. Entry Price (Unified fallback logic)
        BigDecimal actualPremium = token.getAskPrice() != null ? token.getAskPrice() :
                (token.getEntryPrice() != null ? token.getEntryPrice() :
                        (token.getPrice() != null ? BigDecimal.valueOf(token.getPrice()) : BigDecimal.ZERO));
        orders.setAskPrice(actualPremium);

        Double sl = token.getTriggerPrice();
        orders.setSl(sl != null ? BigDecimal.valueOf(sl) : BigDecimal.ZERO);
        orders.setSymbol(safe(token.getSymbol()));
        orders.setToken(safe(token.getToken()));
        orders.setName(safe(token.getName()));

        if ("CPR_STRATEGY".equalsIgnoreCase(token.getType())) {
            orders.setType("SELL");
        } else {
            orders.setType(safe(token.getType()));
        }

        orders.setExchange(safe(token.getExch_seg()));
        orders.setActive(1);
        orders.setBreakeven(BigDecimal.valueOf(breakEven));

        try {
            orders.setQuantity(token.getQuantity());
        } catch (Exception e) {
            orders.setQuantity(0);
        }

        // 2. Save Strike Price
        if (token.getStrike() != null) {
            orders.setStrike(token.getStrike());
        }

        // 3. Save Stoploss (Overriding the Double trigger price if SL price explicitly set)
        if (token.getSlPrice() != null) {
            orders.setSl(token.getSlPrice());
        }

        // 4. Save Option Type (PE or CE)
        if (token.getSymbol() != null) {
            if (token.getSymbol().endsWith("PE")) orders.setOptionType("PE");
            else if (token.getSymbol().endsWith("CE")) orders.setOptionType("CE");
        }

        return orderRepository.save(orders);
    }

    private String safe(String value) {
        return value == null ? "" : value;
    }

    public Token createSymbol(BigDecimal currentPrice, String type, SmartConnect smartConnect, String expiry, int spotPrice, Strategy strategy, String buyer) throws JsonProcessingException, IOException, AddressException, MessagingException {
        if (type.equalsIgnoreCase("CE")) {
            currentPrice = currentPrice.add(new BigDecimal("500"));
        } else if (type.equalsIgnoreCase("PE")) {
            currentPrice = currentPrice.subtract(new BigDecimal("500"));
        }
        int slot = 0;
        HashMap<Token, Integer> priceMap = new HashMap<>();
        int price = 0;
        if (strategy.getName().contains("SENSEX")) {
            slot = 100;
            price = currentPrice.intValue() % slot;
        } else {
            slot = 50;
            price = currentPrice.intValue() % slot;
        }
        int roundPrice = currentPrice.intValue() - price;

        for (int i = 0; i < 20; i++) {
            Token token = new Token();
            String symbol = strategy.getSymbol() + expiry + roundPrice + type;
            token.setSymbol(symbol);
            token.setExch_seg(strategy.getExchange());
            getTokenBasedOnStrikePrice(token);
            String exchange = strategy.getExchange();
            String tradingSymbol = token.getSymbol();
            String symboltoken = token.getToken();
            BigDecimal strikePrice = getcurrentPrice(smartConnect, exchange, tradingSymbol, symboltoken);

            priceMap.put(token, strikePrice.intValue());
            if (type.equalsIgnoreCase("CE")) {
                roundPrice = roundPrice - slot;
            } else if (type.equalsIgnoreCase("PE")) {
                roundPrice = roundPrice + slot;
            }
        }
        return findNearestPrice(priceMap, spotPrice);
    }

    private Token findNearestPrice(HashMap<Token, Integer> priceMap, int spotPrice) {
        Map<Double, Token> map = new HashMap<>();
        for (Entry<Token, Integer> entry : priceMap.entrySet()) {
            map.put(entry.getValue().doubleValue(), entry.getKey());
        }
        if (spotPrice == 0) {
            return nearestKeys(map, new Long(155));
        } else {
            return nearestKeys(map, new Long(spotPrice));
        }
    }

    public static Token nearestKeys(Map<Double, Token> map, Long target) {
        double minDiff = Double.MAX_VALUE;
        Double nearest = null;
        for (Double key : map.keySet()) {
            double diff = Math.abs((double) target - (double) key);
            if (diff < minDiff) {
                nearest = key;
                minDiff = diff;
            }
        }
        return map.get(nearest);
    }

    @SuppressWarnings("unused")
    public Token getTokenBasedOnStrikePrice(Token token) throws JsonProcessingException, IOException {
        try {
            ObjectMapper objectMapper = new ObjectMapper();
            Indexes indexes = taskService.getIndexChart("NIFTY", token.getSymbol());
            if (indexes != null) {
                token.setToken(indexes.getToken());
                token.setName(indexes.getName());
                token.setExpiry(indexes.getExpiry());
                token.setStrike(new BigDecimal(indexes.getStrike()));
                token.setQuantity(indexes.getLotsize());
            } else {
                logger.error("Unable to get token " + token.getName());
            }
        } catch (Exception ex) {
            logger.error(ex.getMessage());
        }
        return token;
    }

    // -------------------------------------------------------------------------
    // REST helpers (all go through the static-IP proxy)
    // -------------------------------------------------------------------------

    private HttpRequest.Builder angelRequest(String url) {
        String token = angelOne.getAccessToken();
        if (token == null || token.trim().isEmpty() || token.equals("null")) {
            logger.error("FATAL: JWT token is empty or null!");
            throw new IllegalStateException("Angel access token is empty");
        }
        token = token.trim();

        // Never log the token itself. Log only metadata.
        logger.debug("Angel request {} | Authorization=Bearer *** (len={}) | X-ClientPublicIP={}",
                url, token.length(), staticIp);

        return HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-UserType", "USER")
                .header("X-SourceID", "WEB")
                .header("X-ClientLocalIP", "127.0.0.1")
                .header("X-ClientPublicIP", staticIp)
                .header("X-MACAddress", "00:00:00:00:00:00")
                .header("X-PrivateKey", angelOne.getApiKey())
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
    }

    private static String errorCodeOf(String body) {
        try {
            JSONObject j = new JSONObject(body);
            return j.optString("errorCode", j.optString("errorcode", ""));
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isTokenError(String errorCode) {
        return "AG8003".equalsIgnoreCase(errorCode) ||
                "AG8002".equalsIgnoreCase(errorCode);
    }

    /** GET through the proxy; on token errors re-login once and retry. */
    private HttpResponse<String> proxiedGet(String url) throws Exception {
        HttpResponse<String> resp = proxyClient.sendOrder(angelRequest(url).GET().build());
        if (isTokenError(errorCodeOf(resp.body()))) {
            logger.warn("Token error on GET {} -> forcing re-login and retrying once", url);
            angelOne.forceReLogin();
            resp = proxyClient.sendOrder(angelRequest(url).GET().build());
        }
        return resp;
    }

    private static String nz(Object o) {
        return o == null ? "0" : o.toString();
    }

    private static String newOrderTag() {
        return "CR" + Long.toString(System.currentTimeMillis(), 36)
                + UUID.randomUUID().toString().replace("-", "").substring(0, 4);
    }

    private JSONObject buildOrderBody(Token token, String tag) {
        JSONObject b = new JSONObject();

        b.put("variety", token.getVariety());
        b.put("tradingsymbol", token.getSymbol());
        b.put("symboltoken", token.getToken());
        b.put("transactiontype", token.getTransactionType());
        b.put("exchange", token.getExch_seg());
        b.put("ordertype", token.getOrderType());
        b.put("producttype", token.getProductType());
        b.put("duration", Constants.DURATION_DAY);
        b.put("quantity", String.valueOf(token.getQuantity()));
        b.put("ordertag", tag);
        b.put("scripconsent", "yes");

        String price = "0";
        if ("INTRADAY".equalsIgnoreCase(token.getProductType())) {
            b.put("squareoff", nz(token.getSquareoff()));
            b.put("stoploss", nz(token.getStoploss()));
            price = nz(token.getPrice());
        }
        if ("STOPLOSS".equalsIgnoreCase(token.getVariety())) {
            DecimalFormat df = new DecimalFormat("###");
            double trig = Double.valueOf(df.format(token.getTriggerPrice()));
            price = String.valueOf(Double.sum(trig, 0.50));
            b.put("triggerprice", Double.valueOf(trig).toString());
        }
        b.put("price", price);
        return b;
    }

    private String findOrderIdByTag(String tag) {
        for (int check = 1; check <= 2; check++) {
            try {
                Thread.sleep(1500);
                HttpResponse<String> r = proxiedGet(ORDER_BOOK_URL);
                JSONObject json = new JSONObject(r.body());
                if (r.statusCode() != 200 || !json.optBoolean("status", false)) {
                    throw new IllegalStateException("order book HTTP " + r.statusCode() + ": " + r.body());
                }
                JSONArray data = json.optJSONArray("data");
                if (data != null) {
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject row = data.getJSONObject(i);
                        if (tag.equals(row.optString("ordertag", ""))) {
                            return row.optString("orderid", null);
                        }
                    }
                }
                logger.warn("Order tag {} not in order book (check {}/2)", tag, check);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new OrderStatusUnknownException("Interrupted while checking order book for tag " + tag);
            } catch (Exception e) {
                throw new OrderStatusUnknownException("Could not read order book to verify tag " + tag + ": " + e);
            }
        }
        return null;
    }

    public Token placeOrder(SmartConnect smartConnect, Token token) throws SmartAPIException, IOException {
        final String tag = newOrderTag();
        String orderId = null;
        boolean ambiguous = false;

        try {
            JSONObject body = buildOrderBody(token, tag);
            logger.info("Angel order -> {} {} qty={} variety={} type={} tag={} (via static-IP proxy)",
                    token.getTransactionType(), token.getSymbol(), token.getQuantity(),
                    body.optString("variety"), token.getOrderType(), tag);

            HttpRequest req = angelRequest(ORDER_PLACE_URL)
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> resp = proxyClient.sendOrder(req);

            int code = resp.statusCode();
            String text = resp.body();

            if (code >= 200 && code < 300) {
                JSONObject checkJson = new JSONObject(text);
                String errorCode = checkJson.optString("errorCode", checkJson.optString("errorcode", ""));
                String msg = checkJson.optString("message", "");

                // 1. HARD FAIL ON IP BLOCK: Prevent loop & send Telegram alert
                if ("AG7002".equalsIgnoreCase(errorCode) || msg.toLowerCase().contains("not a registered ip")) {
                    String alert = "🚨 Angel IP BLOCK: " + msg + " -> Check DigitalOcean egress routing immediately!";
                    logger.error(alert);
                    try {
                        telegramService.sendMessage(alert);
                    } catch (Exception ignored) {}

                    throw new SmartAPIException("IP_NOT_REGISTERED: " + msg);
                }

                // 2. RETRY ON EXPIRED TOKENS: Re-login only for legitimate expiration
                if ("AG8003".equalsIgnoreCase(errorCode) || "AG8002".equalsIgnoreCase(errorCode)) {
                    logger.warn("⚠️ Angel Token Expired ({}). Forcing fresh login...", errorCode);
                    angelOne.forceReLogin();

                    req = angelRequest(ORDER_PLACE_URL)
                            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                            .build();

                    resp = proxyClient.sendOrder(req);
                    code = resp.statusCode();
                    text = resp.body();
                }
            }

            if (code >= 200 && code < 300) {
                JSONObject json = new JSONObject(text);
                if (json.optBoolean("status", false) || json.optBoolean("success", false)) {
                    JSONObject data = json.optJSONObject("data");
                    logger.info("angelone response : {}", data);
                    String id = data != null ? data.optString("orderid", "") : "";
                    if (id == null || id.isBlank()) {
                        ambiguous = true;
                    } else {
                        orderId = id;
                    }
                } else {
                    logger.error("Angel REJECTED order {} | message={} | errorcode={}",
                            token.getSymbol(), json.optString("message"),
                            json.optString("errorCode", json.optString("errorcode")));
                    return token;
                }
            } else if (code >= 500) {
                logger.error("Angel order HTTP {} (outcome unknown): {}", code, text);
                ambiguous = true;
            } else {
                logger.error("Angel order NOT placed. HTTP {} | errorcode={} | body={}",
                        code, errorCodeOf(text), text);
                return token;
            }

        } catch (HttpConnectTimeoutException | ConnectException e) {
            logger.error("Angel order NOT sent (cannot connect to proxy/Angel): {}", e.toString());
            return token;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            ambiguous = true;
        } catch (Exception e) {
            logger.error("Angel order outcome UNKNOWN: {}", e.toString());
            ambiguous = true;
        }

        if (orderId == null && ambiguous) {
            orderId = findOrderIdByTag(tag);
            if (orderId == null) {
                logger.error("Order tag {} confirmed ABSENT from order book -> treated as not placed", tag);
                return token;
            }
            logger.warn("Order tag {} FOUND in order book despite error -> orderId={}", tag, orderId);
        }

        if (orderId == null) {
            return token;
        }

        token.setOrderId(orderId);
        token.setPrice(getOrderDetails(orderId));
        logger.info("Angel order placed | symbol={} | orderId={}", token.getSymbol(), orderId);
        return token;
    }

    /** Fill price for an order, read from the trade book through the static-IP proxy. */
    public double getOrderDetails(String orderId) {
        double executedPrice = 0;
        try {
            Thread.sleep(2000);
            HttpResponse<String> r = proxiedGet(TRADE_BOOK_URL);
            JSONObject json = new JSONObject(r.body());
            if (!json.optBoolean("status", false)) {
                logger.error("Trade book rejected | message={} | errorcode={}",
                        json.optString("message"), errorCodeOf(r.body()));
                return executedPrice;
            }
            JSONArray rows = json.optJSONArray("data");
            if (rows != null) {
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    if (orderId.equalsIgnoreCase(row.optString("orderid", ""))) {
                        return row.optDouble("fillprice", 0);
                    }
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            logger.error("Error while get order details :" + ex.getMessage());
        }
        return executedPrice;
    }

    /** Positions, read through the static-IP proxy. Returns null on failure. */
    public JSONObject getRawPositions() {
        try {
            HttpResponse<String> r = proxiedGet(POSITION_URL);
            JSONObject json = new JSONObject(r.body());
            if (!json.optBoolean("status", false)) {
                logger.error("Positions rejected | message={} | errorcode={}",
                        json.optString("message"), errorCodeOf(r.body()));
                return null;
            }
            return json;
        } catch (Exception e) {
            logger.error("Failed to fetch raw positions from AngelOne: {}", e.getMessage());
        }
        return null;
    }

    /** POST through the static-IP proxy; handles IP block alert and one-time JWT refresh. */
    private JSONObject proxiedPost(String url, JSONObject body, String operation) {
        try {
            HttpRequest req = angelRequest(url)
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> resp = proxyClient.sendOrder(req);
            String text = resp.body();

            if (text == null || text.isBlank()) {
                throw new RuntimeException("Empty response from Angel during " + operation + " (HTTP " + resp.statusCode() + ")");
            }

            String errCode = errorCodeOf(text);
            if ("AG7002".equalsIgnoreCase(errCode) || text.toLowerCase().contains("not a registered ip")) {
                String alert = "🚨 Angel IP BLOCK during " + operation + " — check static IP proxy!";
                logger.error(alert);
                try { telegramService.sendMessage(alert); } catch (Exception ignored) {}
                throw new RuntimeException("IP_NOT_REGISTERED during " + operation);
            }

            if (isTokenError(errCode)) {
                logger.warn("Token error ({}) on POST {} -> forcing re-login and retrying once", errCode, url);
                angelOne.forceReLogin();
                req = angelRequest(url)
                        .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                        .build();
                resp = proxyClient.sendOrder(req);
                text = resp.body();
            }

            JSONObject json = new JSONObject(text);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300
                    && (json.optBoolean("status", false) || json.optBoolean("success", false))) {
                return json;
            }
            throw new RuntimeException("Angel " + operation + " rejected: " + json.optString("message", text));
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("Angel " + operation + " failed: " + e.getMessage(), e);
        }
    }

    /** Full 5-level market depth quote via SmartAPI /market/v1/quote. */
    public JSONObject getMarketDepth(String exchange, String symbolToken) {
        JSONObject exchangeTokens = new JSONObject();
        exchangeTokens.put(exchange.toUpperCase(), new JSONArray().put(symbolToken));
        JSONObject body = new JSONObject();
        body.put("mode", "FULL");
        body.put("exchangeTokens", exchangeTokens);

        JSONObject resp = proxiedPost(MARKET_QUOTE_URL, body, "market depth");
        JSONObject data = resp.optJSONObject("data");
        JSONArray fetched = data != null ? data.optJSONArray("fetched") : null;
        if (fetched == null || fetched.isEmpty()) {
            throw new RuntimeException("No depth returned by Angel for " + exchange + ":" + symbolToken);
        }
        return fetched.getJSONObject(0);
    }

    /** Generic MARKET/LIMIT order placement supporting CARRYFORWARD, INTRADAY, DELIVERY. */
    public String placeGenericOrder(String exchange, String tradingsymbol, String symbolToken,
                                    String transactionType, String orderType, String productType,
                                    int quantity, String price) {
        JSONObject body = new JSONObject();
        body.put("variety", Constants.VARIETY_NORMAL);
        body.put("tradingsymbol", tradingsymbol);
        body.put("symboltoken", symbolToken);
        body.put("transactiontype", transactionType);
        body.put("exchange", exchange);
        body.put("ordertype", orderType);
        body.put("producttype", productType);
        body.put("duration", Constants.DURATION_DAY);
        body.put("price", "LIMIT".equalsIgnoreCase(orderType) && price != null ? price : "0");
        body.put("squareoff", "0");
        body.put("stoploss", "0");
        body.put("quantity", String.valueOf(quantity));
        body.put("ordertag", newOrderTag());
        body.put("scripconsent", "yes");

        JSONObject resp = proxiedPost(ORDER_PLACE_URL, body, "place generic order");
        JSONObject data = resp.optJSONObject("data");
        String orderId = data != null ? data.optString("orderid", "") : "";
        if (orderId.isBlank()) {
            throw new RuntimeException("Angel returned blank orderid for " + tradingsymbol);
        }
        return orderId;
    }

    /** Modifies an open Angel One order's price / orderType / quantity. */
    public String modifyOrder(String orderId, String exchange, String tradingsymbol, String symbolToken,
                              String orderType, String productType, int quantity, String price) {
        JSONObject body = new JSONObject();
        body.put("variety", Constants.VARIETY_NORMAL);
        body.put("orderid", orderId);
        body.put("ordertype", orderType);
        body.put("producttype", productType);
        body.put("duration", Constants.DURATION_DAY);
        body.put("price", "LIMIT".equalsIgnoreCase(orderType) && price != null ? price : "0");
        body.put("quantity", String.valueOf(quantity));
        body.put("tradingsymbol", tradingsymbol);
        body.put("symboltoken", symbolToken);
        body.put("exchange", exchange);

        JSONObject resp = proxiedPost(ORDER_MODIFY_URL, body, "modify order");
        JSONObject data = resp.optJSONObject("data");
        return data != null ? data.optString("orderid", orderId) : orderId;
    }

    /** Cancels an open Angel One order. */
    public String cancelOrder(String orderId) {
        JSONObject body = new JSONObject();
        body.put("variety", Constants.VARIETY_NORMAL);
        body.put("orderid", orderId);

        JSONObject resp = proxiedPost(ORDER_CANCEL_URL, body, "cancel order");
        JSONObject data = resp.optJSONObject("data");
        return data != null ? data.optString("orderid", orderId) : orderId;
    }

    /** Raw order book array via static-IP proxy for live order status polling. */
    public JSONArray getOrderBookRaw() {
        try {
            HttpResponse<String> r = proxiedGet(ORDER_BOOK_URL);
            JSONObject json = new JSONObject(r.body());
            if (!json.optBoolean("status", false)) {
                throw new RuntimeException("Angel order book rejected: " + json.optString("message", r.body()));
            }
            JSONArray data = json.optJSONArray("data");
            return data != null ? data : new JSONArray();
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("Failed to fetch Angel order book: " + e.getMessage(), e);
        }
    }

}
