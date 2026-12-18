package com.crumbs.trade.broker;

import com.crumbs.trade.entity.Brokers;
import com.crumbs.trade.repo.BrokersRepo;

import in.samco.api.QuoteApi;
import in.samco.api.update.MultiQuoteAPI;
import in.samco.model.IndexDetailsResponse;
import in.samco.model.MultiQuoteResponse;
import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class Samco {

    private static final Logger logger         = LoggerFactory.getLogger(Samco.class);
    private static final String BASE_URL       = "https://tradeapi.samco.in";
    private static final String BROKER_NAME    = "SAMCO";
    private static final int    MAX_RETRIES    = 3;
    private static final int    RETRY_DELAY_MS = 2000;

    @Autowired
    private BrokersRepo brokersRepository;

    /**
     * Everything in this class connects DIRECTLY (sendDirect), including session auth.
     * Samco ORDER calls (place / modify / cancel), when added, must use
     * proxyClient.sendOrder(...). The Samco SDK classes (QuoteApi, MultiQuoteAPI)
     * use their own HTTP client and connect directly.
     */
    @Autowired
    private BrokerProxyClient proxyClient;

    // -------------------------------------------------------------------------
    // LOAD BROKER CONFIG FROM DB
    // -------------------------------------------------------------------------

    private Brokers getBrokerConfig() {
        return brokersRepository.findByBrokername(BROKER_NAME)
                .orElseThrow(() -> new RuntimeException(
                        "Broker config not found in DB for: " + BROKER_NAME));
    }

    // -------------------------------------------------------------------------
    // ONE-TIME SETUP  (done via Samco Trade API Web Dashboard)
    //
    //  Step 1: Log in to https://tradeapi.samco.in/app/api-keys
    //          and create an OAuth App to get your API Key (emailed) and API Secret (modal).
    //
    //  Step 2: Register your server's Static IP(s) at https://tradeapi.samco.in/app/static-ips
    //          (required for order APIs; verify with GET /admin/samco/whoami).
    //
    //  Step 3: Save both credentials to the Brokers table via
    //          POST /admin/samco/save-credentials (or saveApiCredentials).
    //
    //  After Step 3, daily auth is fully automatic — no OTP or password needed.
    // -------------------------------------------------------------------------

    /**
     * Saves the API Key and API Secret (from the Samco Web Dashboard) to DB.
     * Strips any accidental whitespace or line breaks copied from email.
     */
    public void saveApiCredentials(String apiKey, String apiSecret) {
        String cleanKey    = apiKey    == null ? "" : apiKey.replaceAll("\\s+", "");
        String cleanSecret = apiSecret == null ? "" : apiSecret.replaceAll("\\s+", "");

        if (cleanKey.isEmpty() || cleanSecret.isEmpty()) {
            throw new IllegalArgumentException("API key and API secret must not be blank");
        }

        Brokers broker = getBrokerConfig();
        broker.setApikey(cleanKey);
        broker.setApisecret(cleanSecret);
        brokersRepository.save(broker);
        logger.info("API Key and API Secret saved to DB for broker: {}", BROKER_NAME);
    }

    // -------------------------------------------------------------------------
    // DAILY AUTH  (Session Token Direct — POST /session/token)
    // -------------------------------------------------------------------------

    /**
     * Generates a fresh session token using apiKey and apiSecret via POST /session/token.
     * Token remains valid until 08:00 IST the next day.
     *
     * @return sessionToken — pass this as x-session-token to all subsequent APIs
     */
    public String getSamcoSession() {
        Brokers broker = getBrokerConfig();

        String apiKey    = broker.getApikey()    == null ? "" : broker.getApikey().replaceAll("\\s+", "");
        String apiSecret = broker.getApisecret() == null ? "" : broker.getApisecret().replaceAll("\\s+", "");

        if (apiKey.isEmpty() || apiSecret.isEmpty() || "NA".equalsIgnoreCase(apiSecret)) {
            throw new RuntimeException(
                    "API Key or API Secret not set. Generate them at https://tradeapi.samco.in/app/api-keys " +
                            "and save them via saveApiCredentials(apiKey, apiSecret).");
        }

        String sessionBody = new JSONObject()
                .put("apiKey", apiKey)
                .put("apiSecret", apiSecret)
                .toString();

        JSONObject sessionResponse = post("/session/token", sessionBody, null);
        String sessionToken = sessionResponse.optString("sessionToken");

        if (!"Success".equalsIgnoreCase(sessionResponse.optString("status")) || sessionToken.isEmpty()) {
            throw new RuntimeException("Samco session token generation failed: " + sessionResponse);
        }

        logger.info("Samco session created via /session/token for {} (srcIp={}, primaryIp={})",
                BROKER_NAME,
                sessionResponse.optString("srcIp"),
                sessionResponse.optString("primaryIp"));
        return sessionToken;
    }

    /**
     * Diagnostic check via GET /ip/whoami to confirm the source IP Samco sees
     * and compare it against your dashboard-registered Static IPs.
     */
    public String whoAmI(String sessionToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + "/ip/whoami"))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("x-session-token", sessionToken)
                    .GET()
                    .build();

            HttpResponse<String> response = proxyClient.sendDirect(request);
            if (response.statusCode() != 200) {
                throw new RuntimeException("HTTP " + response.statusCode() + " from /ip/whoami: " + response.body());
            }
            return response.body();
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("GET /ip/whoami failed: " + e.getMessage(), e);
        }
    }

    // -------------------------------------------------------------------------
    // MARKET DATA
    // -------------------------------------------------------------------------

    public BigDecimal getIndexPrice(String sessionToken, String indexName) {
        QuoteApi quoteApi = new QuoteApi();
        if ("NIFTY".equalsIgnoreCase(indexName)) {
            indexName = "NIFTY 50";
        } else if ("BANKNIFTY".equalsIgnoreCase(indexName)) {
            indexName = "NIFTY BANK";
        }
        IndexDetailsResponse indexQuote = quoteApi.getIndexQuote(sessionToken, indexName);

        if (indexQuote == null) {
            throw new RuntimeException("IndexQuote API returned null response for " + indexName);
        }
        if (!"Success".equals(indexQuote.getStatus())) {
            throw new RuntimeException("IndexQuote API failed for " + indexName + ": " + indexQuote.getStatusMessage());
        }
        if (indexQuote.getIndexDetails() == null || indexQuote.getIndexDetails().isEmpty()) {
            throw new RuntimeException("No index details in response for " + indexName);
        }

        BigDecimal price = BigDecimal.valueOf(indexQuote.getIndexDetails().get(0).getSpotPrice());
        logger.info("{} spot price: {}", indexName, price);
        return price;
    }

    public BigDecimal getLtp(String sessionToken, String exchange, String symbol) {
        Exception lastException = null;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                Map<String, List<String>> req = new HashMap<>();
                req.put(exchange, Arrays.asList(symbol));
                MultiQuoteResponse response = new MultiQuoteAPI().postMultiQuote(sessionToken, req);
                if (response == null)
                    throw new RuntimeException("MultiQuote API returned null response");
                BigDecimal ltp = extractLtpFromJson(response.toString());
                logger.info("LTP [{}/{}] {}:{} = {}", attempt, MAX_RETRIES, exchange, symbol, ltp);
                return ltp;
            } catch (Exception e) {
                lastException = e;
                logger.warn("getLtp attempt {}/{} failed for {}:{} — {}",
                        attempt, MAX_RETRIES, exchange, symbol, e.getMessage());
                if (attempt < MAX_RETRIES) {
                    try { Thread.sleep(RETRY_DELAY_MS); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                }
            }
        }
        throw new RuntimeException(
                "getLtp failed for " + exchange + ":" + symbol + " after " + MAX_RETRIES + " attempts",
                lastException);
    }

    public String getIntradayCandleData(String sessionToken, String symbol, String exchange,
                                        String fromDate, String toDate, String interval) {
        logger.info("Initiating Samco Candle fetch -> Symbol: {}, Exchange: {}, From: {}, To: {}, Interval: {}",
                symbol, exchange, fromDate, toDate, interval);
        try {
            StringBuilder queryParams = new StringBuilder();
            queryParams.append("?symbolName=").append(URLEncoder.encode(symbol, StandardCharsets.UTF_8));
            if (exchange != null && !exchange.trim().isEmpty()) {
                queryParams.append("&exchange=").append(URLEncoder.encode(exchange, StandardCharsets.UTF_8));
            }
            if (fromDate != null && !fromDate.trim().isEmpty()) {
                queryParams.append("&fromDate=").append(URLEncoder.encode(fromDate, StandardCharsets.UTF_8).replace("+", "%20"));
            }
            if (toDate != null && !toDate.trim().isEmpty()) {
                queryParams.append("&toDate=").append(URLEncoder.encode(toDate, StandardCharsets.UTF_8).replace("+", "%20"));
            }
            if (interval != null && !interval.trim().isEmpty()) {
                queryParams.append("&interval=").append(URLEncoder.encode(interval, StandardCharsets.UTF_8));
            }

            String endpoint = BASE_URL + "/intraday/candleData" + queryParams.toString();
            logger.info("Constructed Samco URL: {}", endpoint);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .header("Accept", "application/json")
                    .header("x-session-token", sessionToken)
                    .GET()
                    .build();

            HttpResponse<String> response = proxyClient.sendDirect(request);
            if (response.statusCode() != 200) {
                logger.error("Samco API HTTP {} Error. Body: {}", response.statusCode(), response.body());
                throw new RuntimeException("HTTP " + response.statusCode() + " from candle API: " + response.body());
            }

            logger.info("Successfully fetched {}-min candles for {}:{}. Response length: {} chars",
                    interval, exchange, symbol, response.body().length());
            return response.body();
        } catch (Exception e) {
            logger.error("REST getIntradayCandleData failed for {}: {}", symbol, e.getMessage());
            throw new RuntimeException("REST getIntradayCandleData failed for " + symbol, e);
        }
    }

    public String getOptionChain(String sessionToken, String exchange,
                                 String symbol, String expiryDate, String strikePrice,
                                 String optionType) {
        logger.info("Initiating Samco Option Chain fetch -> Exchange: {}, Symbol: {}, Expiry: {}, Strike: {}, Type: {}",
                exchange, symbol, expiryDate, strikePrice, optionType);
        try {
            StringBuilder queryParams = new StringBuilder();
            queryParams.append("?exchange=").append(URLEncoder.encode(exchange, StandardCharsets.UTF_8));
            queryParams.append("&searchSymbolName=").append(URLEncoder.encode(symbol, StandardCharsets.UTF_8));
            if (strikePrice != null && !strikePrice.trim().isEmpty()) {
                queryParams.append("&strikePrice=").append(URLEncoder.encode(strikePrice, StandardCharsets.UTF_8));
            }
            if (optionType != null && !optionType.trim().isEmpty()) {
                queryParams.append("&optionType=").append(URLEncoder.encode(optionType, StandardCharsets.UTF_8));
            }
            if (expiryDate != null && !expiryDate.trim().isEmpty()) {
                queryParams.append("&expiryDate=").append(URLEncoder.encode(expiryDate, StandardCharsets.UTF_8));
            }

            String endpoint = BASE_URL + "/option/optionChain" + queryParams.toString();
            logger.info("Constructed Option Chain URL: {}", endpoint);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .header("Accept", "application/json")
                    .header("x-session-token", sessionToken)
                    .GET()
                    .build();

            HttpResponse<String> response = proxyClient.sendDirect(request);
            if (response.statusCode() != 200) {
                logger.error("Samco API HTTP {} Error on Option Chain. Body: {}", response.statusCode(), response.body());
                throw new RuntimeException("HTTP " + response.statusCode() + " from option chain API: " + response.body());
            }

            logger.info("Successfully fetched Option Chain for {}:{}:{}. Response length: {} chars",
                    symbol, strikePrice, optionType, response.body().length());
            return response.body();
        } catch (Exception e) {
            logger.error("REST getOptionChain failed for {}: {}", symbol, e.getMessage());
            throw new RuntimeException("REST getOptionChain failed for " + symbol, e);
        }
    }

    // -------------------------------------------------------------------------
    // PRIVATE HELPERS
    // -------------------------------------------------------------------------

    private JSONObject post(String path, String jsonBody, String sessionToken) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(BASE_URL + path))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
            if (sessionToken != null) {
                builder.header("x-session-token", sessionToken);
            }
            HttpResponse<String> resp = proxyClient.sendDirect(builder.build());
            if (resp.statusCode() != 200 && resp.statusCode() != 201) {
                throw new RuntimeException(
                        "HTTP " + resp.statusCode() + " from " + path + ": " + resp.body());
            }
            return new JSONObject(resp.body());
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("POST " + path + " failed: " + e.getMessage(), e);
        }
    }

    private BigDecimal extractLtpFromJson(String jsonResponse) {
        JSONObject root = new JSONObject(jsonResponse);
        JSONArray quotes = root.getJSONArray("multiQuotes");
        if (quotes.length() == 0)
            throw new RuntimeException("No quote data available");
        BigDecimal ltp = new BigDecimal(quotes.getJSONObject(0).getString("lastTradePrice"));
        logger.info("LTP fetched: {}", ltp);
        return ltp;
    }
}
