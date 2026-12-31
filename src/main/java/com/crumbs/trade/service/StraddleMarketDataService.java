package com.crumbs.trade.service;

import java.math.BigDecimal;
import java.text.ParseException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.json.JSONArray;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.angelbroking.smartapi.SmartConnect;
import com.angelbroking.smartapi.http.exceptions.SmartAPIException;
import com.crumbs.trade.dto.StraddlePremiumDto;
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.utility.ConditionalLogger;
import com.crumbs.trade.utility.NSEWorkingDays;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class StraddleMarketDataService {

    private static final Logger baseLogger = LoggerFactory.getLogger(StraddleMarketDataService.class);
    private final ConditionalLogger logger = new ConditionalLogger(baseLogger);

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final BigDecimal DAY_RANGE_LOW_FACTOR = new BigDecimal("0.99");
    private static final BigDecimal DAY_RANGE_HIGH_FACTOR = new BigDecimal("1.01");
    private static final BigDecimal CORRIDOR_LOW_FACTOR = new BigDecimal("0.97");
    private static final BigDecimal CORRIDOR_HIGH_FACTOR = new BigDecimal("1.03");

    private final PredictionService predictionService;

    // Rate Limiting State
    private static final long CANDLE_API_DELAY_MS = 500;
    private final Object rateLimitLock = new Object();
    private long nextAllowedCallMs = 0;

    private static final int MAX_RETRY_ATTEMPTS = 2;
    private static final long INITIAL_RETRY_DELAY_MS = 1000;

    // Last known valid exchange VWAP (avgPrice) per token — reset daily
    private final Map<String, BigDecimal> lastValidVwapMap = new ConcurrentHashMap<>();
    private final Object vwapCacheLock = new Object();
    private volatile LocalDate vwapCacheDate;

    public List<StraddlePremiumDto> getPriceForAllTheStrikesBatch(List<StraddlePremiumDto> strikeList, SmartConnect smartconnect, String exchange) {
        final int BATCH_SIZE = 50;
        resetVwapCacheIfNewDay();

        try {
            List<String> tokens = new ArrayList<>();
            for (StraddlePremiumDto dto : strikeList) {
                if (dto.getCeToken() != null) tokens.add(dto.getCeToken().getToken());
                if (dto.getPeToken() != null) tokens.add(dto.getPeToken().getToken());
            }
            if (tokens.isEmpty()) {
                logger.warn("No tokens to fetch prices for");
                return strikeList;
            }

            int totalTokens = tokens.size();
            logger.info("Fetching prices for {} tokens in batches of {}", totalTokens, BATCH_SIZE);

            Map<String, BigDecimal> ltpMap = new HashMap<>(totalTokens);
            Map<String, BigDecimal> openMap = new HashMap<>(totalTokens);
            Map<String, BigDecimal> oIMap = new HashMap<>(totalTokens);
            Map<String, BigDecimal> volumeMap = new HashMap<>(totalTokens);
            Map<String, BigDecimal> highMap = new HashMap<>(totalTokens);
            Map<String, BigDecimal> lowMap = new HashMap<>(totalTokens);
            Map<String, BigDecimal> avgPriceMap = new HashMap<>(totalTokens);

            for (int start = 0; start < totalTokens; start += BATCH_SIZE) {
                int end = Math.min(start + BATCH_SIZE, totalTokens);
                List<String> batchTokens = tokens.subList(start, end);

                JSONObject payload = new JSONObject();
                payload.put("mode", "FULL");
                JSONObject map = new JSONObject();
                map.put(exchange, batchTokens);
                payload.put("exchangeTokens", map);

                JSONObject response = predictionService.callMarketDataWithRetry(smartconnect, payload);
                if (response == null) {
                    logger.error("Null response from market data API for batch {}-{}", start, end);
                    continue;
                }

                JSONArray fetched = response.optJSONArray("fetched");
                if (fetched == null || fetched.length() == 0) {
                    logger.error("No data fetched from market API for batch {}-{}", start, end);
                    continue;
                }

                logger.info("Received {} price records for batch {}-{}", fetched.length(), start, end);

                for (int i = 0; i < fetched.length(); i++) {
                    JSONObject item = fetched.getJSONObject(i);
                    String token = item.optString("symbolToken", null);
                    if (token != null) {
                        ltpMap.put(token, item.optBigDecimal("ltp", BigDecimal.ZERO));
                        openMap.put(token, item.optBigDecimal("open", BigDecimal.ZERO));
                        oIMap.put(token, item.optBigDecimal("opnInterest", BigDecimal.ZERO));
                        volumeMap.put(token, item.optBigDecimal("tradeVolume", BigDecimal.ZERO));
                        highMap.put(token, item.optBigDecimal("high", BigDecimal.ZERO));
                        lowMap.put(token, item.optBigDecimal("low", BigDecimal.ZERO));
                        avgPriceMap.put(token, item.optBigDecimal("avgPrice", BigDecimal.ZERO));
                    }
                }
            }

            for (StraddlePremiumDto dto : strikeList) {
                if (dto.getCeToken() != null) {
                    String t = dto.getCeToken().getToken();
                    BigDecimal ceLtp = ltpMap.get(t);
                    BigDecimal ceAvg = avgPriceMap.get(t);
                    BigDecimal ceHigh = highMap.get(t);
                    BigDecimal ceLow = lowMap.get(t);

                    dto.setCePrice(ceLtp);
                    dto.setCeOpenPrice(openMap.get(t));
                    dto.setCeOI(oIMap.get(t));
                    dto.setCeVolume(volumeMap.get(t));
                    dto.setCeHigh(ceHigh);
                    dto.setCeLow(ceLow);
                    dto.setCeVwap(sanitizeVwap(t, ceAvg, ceLtp, ceHigh, ceLow));
                }
                if (dto.getPeToken() != null) {
                    String t = dto.getPeToken().getToken();
                    BigDecimal peLtp = ltpMap.get(t);
                    BigDecimal peAvg = avgPriceMap.get(t);
                    BigDecimal peHigh = highMap.get(t);
                    BigDecimal peLow = lowMap.get(t);

                    dto.setPePrice(peLtp);
                    dto.setPeOpenPrice(openMap.get(t));
                    dto.setPeOI(oIMap.get(t));
                    dto.setPeVolume(volumeMap.get(t));
                    dto.setPeHigh(peHigh);
                    dto.setPeLow(peLow);
                    dto.setPeVwap(sanitizeVwap(t, peAvg, peLtp, peHigh, peLow));
                }
            }
        } catch (Exception | SmartAPIException e) {
            logger.error("Batch FULL error", e);
        }
        return strikeList;
    }

    private void resetVwapCacheIfNewDay() {
        LocalDate today = LocalDate.now(IST);
        if (today.equals(vwapCacheDate)) {
            return;
        }
        synchronized (vwapCacheLock) {
            if (!today.equals(vwapCacheDate)) {
                lastValidVwapMap.clear();
                vwapCacheDate = today;
            }
        }
    }

    private BigDecimal sanitizeVwap(String token, BigDecimal avgPrice, BigDecimal ltp, BigDecimal dayHigh, BigDecimal dayLow) {
        BigDecimal prevValid = lastValidVwapMap.get(token);

        boolean valid = avgPrice != null && avgPrice.compareTo(BigDecimal.ZERO) > 0;

        // Rule 1: Intraday VWAP must lie inside the day's [low, high] range (with 1% tolerance)
        if (valid && dayLow != null && dayLow.compareTo(BigDecimal.ZERO) > 0
                && avgPrice.compareTo(dayLow.multiply(DAY_RANGE_LOW_FACTOR)) < 0) {
            valid = false;
        }
        if (valid && dayHigh != null && dayHigh.compareTo(BigDecimal.ZERO) > 0
                && avgPrice.compareTo(dayHigh.multiply(DAY_RANGE_HIGH_FACTOR)) > 0) {
            valid = false;
        }

        // Rule 2: Cumulative VWAP can only move toward LTP — reject spikes outside [min(prev, ltp), max(prev, ltp)] +/- 3%
        if (valid && prevValid != null && prevValid.compareTo(BigDecimal.ZERO) > 0) {
            boolean hasLtp = ltp != null && ltp.compareTo(BigDecimal.ZERO) > 0;
            BigDecimal anchorLow = hasLtp ? prevValid.min(ltp) : prevValid;
            BigDecimal anchorHigh = hasLtp ? prevValid.max(ltp) : prevValid;

            BigDecimal minAllowed = anchorLow.multiply(CORRIDOR_LOW_FACTOR);
            BigDecimal maxAllowed = anchorHigh.multiply(CORRIDOR_HIGH_FACTOR);

            if (avgPrice.compareTo(minAllowed) < 0 || avgPrice.compareTo(maxAllowed) > 0) {
                baseLogger.warn("⚠️ Rejected glitched avgPrice={} for token={} (prevVwap={}, ltp={}, dayLow={}, dayHigh={})",
                        avgPrice, token, prevValid, ltp, dayLow, dayHigh);
                valid = false;
            }
        }

        if (valid) {
            lastValidVwapMap.put(token, avgPrice);
            return avgPrice;
        }

        return (prevValid != null) ? prevValid : ltp;
    }

    public void fetchPreviousDayDataForAllStrikes(List<StraddlePremiumDto> strikeList, SmartConnect smartConnect, Strategy strategy, Map<String, Map<String, BigDecimal>> prevHighMap, Map<String, Map<String, BigDecimal>> prevLowMap, Map<String, Map<String, BigDecimal>> prevCloseMap) {
        logger.info("=== FETCHING PREVIOUS DAY OHLC (ONE-TIME FOR {}) ===", strategy.getName());

        prevHighMap.putIfAbsent(strategy.getName(), new ConcurrentHashMap<>());
        prevLowMap.putIfAbsent(strategy.getName(), new ConcurrentHashMap<>());
        prevCloseMap.putIfAbsent(strategy.getName(), new ConcurrentHashMap<>());

        Map<String, BigDecimal> highCache = prevHighMap.get(strategy.getName());
        Map<String, BigDecimal> lowCache = prevLowMap.get(strategy.getName());
        Map<String, BigDecimal> closeCache = prevCloseMap.get(strategy.getName());

        LocalDate today = LocalDate.now(IST);
        LocalDate tradingDate = NSEWorkingDays.isNSEWorkingDay(today) ? today : NSEWorkingDays.getLastWorkingDay(today);
        LocalDate previousWD = NSEWorkingDays.getLastWorkingDay(tradingDate);
        LocalDate dayBeforePrevWD = NSEWorkingDays.getLastWorkingDay(previousWD);

        String fromDate = dayBeforePrevWD + " 15:30";
        String toDate = previousWD + " 15:30";

        logger.info("Prev day date range -> from={} to={}", fromDate, toDate);
        int successCount = 0, failureCount = 0;

        for (StraddlePremiumDto dto : strikeList) {
            if (dto.getCeToken() != null) {
                boolean ok = fetchAndCacheOHLC(smartConnect, strategy, dto.getCeToken().getToken(), fromDate, toDate, highCache, lowCache, closeCache, dto::setCePrevHigh, dto::setCePrevLow, dto::setCePrevClose, "CE", dto.getStrikePrice());
                if (ok) successCount++; else failureCount++;
            }
            if (dto.getPeToken() != null) {
                boolean ok = fetchAndCacheOHLC(smartConnect, strategy, dto.getPeToken().getToken(), fromDate, toDate, highCache, lowCache, closeCache, dto::setPePrevHigh, dto::setPePrevLow, dto::setPePrevClose, "PE", dto.getStrikePrice());
                if (ok) successCount++; else failureCount++;
            }
            if (dto.getCePrevClose() != null && dto.getPePrevClose() != null) {
                dto.setCombinedPrevClose(dto.getCePrevClose().add(dto.getPePrevClose()));
            }
            if (dto.getCePrevLow() != null && dto.getPePrevLow() != null) {
                dto.setCombinedPrevLow(dto.getCePrevLow().add(dto.getPePrevLow()));
            }
        }
        logger.info("Prev day OHLC fetch complete for {}: Success={}, Failure={}", strategy.getName(), successCount, failureCount);
    }

    private boolean fetchAndCacheOHLC(SmartConnect smartConnect, Strategy strategy, String token, String fromDate, String toDate, Map<String, BigDecimal> highCache, Map<String, BigDecimal> lowCache, Map<String, BigDecimal> closeCache, java.util.function.Consumer<BigDecimal> highSetter, java.util.function.Consumer<BigDecimal> lowSetter, java.util.function.Consumer<BigDecimal> closeSetter, String optionType, BigDecimal strikePrice) {
        try {
            JSONObject req = new JSONObject();
            req.put("exchange", strategy.getExchange());
            req.put("symboltoken", token);
            req.put("interval", "ONE_DAY");
            req.put("fromdate", fromDate);
            req.put("todate", toDate);

            JSONArray candles = fetchCandleWithRetry(smartConnect, req, token);

            if (candles != null && candles.length() > 0) {
                JSONArray last = candles.getJSONArray(candles.length() - 1);
                BigDecimal high = last.getBigDecimal(2);
                BigDecimal low = last.getBigDecimal(3);
                BigDecimal close = last.getBigDecimal(4);

                highCache.put(token, high);
                lowCache.put(token, low);
                closeCache.put(token, close);

                highSetter.accept(high);
                lowSetter.accept(low);
                closeSetter.accept(close);
                return true;
            } else {
                logger.warn("No candle data for {} token: {} (from={} to={})", optionType, token, fromDate, toDate);
                return false;
            }
        } catch (Exception e) {
            logger.error("Failed to fetch {} prev day OHLC for strike {}: {}", optionType, strikePrice, e.getMessage());
            return false;
        }
    }

    public JSONArray fetchLatestOneMinuteCandle(SmartConnect smartConnect, String exchange, String token) throws ParseException {
        int attempt = 0;
        long retryDelay = INITIAL_RETRY_DELAY_MS;

        while (attempt < MAX_RETRY_ATTEMPTS) {
            try {
                enforceRateLimit();
                LocalDate today = LocalDate.now(IST);
                String fromDate, toDate;

                if ("MCX".equalsIgnoreCase(exchange)) {
                    fromDate = today + " 09:00";
                    toDate = today + " 23:55";
                } else {
                    fromDate = today + " 09:15";
                    toDate = today + " 15:30";
                }

                JSONObject req = new JSONObject();
                req.put("exchange", exchange);
                req.put("symboltoken", token);
                req.put("interval", "ONE_MINUTE");
                req.put("fromdate", fromDate);
                req.put("todate", toDate);

                JSONArray result = smartConnect.candleData(req);
                if (result == null) {
                    attempt++;
                    if (attempt < MAX_RETRY_ATTEMPTS) {
                        Thread.sleep(retryDelay);
                        retryDelay *= 2;
                    } else {
                        return null;
                    }
                } else if (result.length() == 0) {
                    return null;
                } else {
                    return result;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                attempt++;
                if (attempt < MAX_RETRY_ATTEMPTS) {
                    try {
                        Thread.sleep(retryDelay);
                        retryDelay *= 2;
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                } else {
                    return null;
                }
            }
        }
        return null;
    }

    public JSONArray fetchCandleWithRetry(SmartConnect smartConnect, JSONObject request, String token) {
        int maxAttempts = 3;
        long delay = 1500;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                enforceRateLimit();
                JSONArray candles = smartConnect.candleData(request);
                if (candles != null && candles.length() > 0) return candles;
                if (candles != null && candles.length() == 0) return null;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                logger.warn("Attempt {}/{} failed for token {}: {}", attempt, maxAttempts, token, e.getMessage());
            }

            if (attempt < maxAttempts) {
                try {
                    Thread.sleep(delay);
                    delay *= 2;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    public void enforceRateLimit() throws InterruptedException {
        long waitTime;
        synchronized (rateLimitLock) {
            long now = System.currentTimeMillis();
            long scheduled = Math.max(now, nextAllowedCallMs);
            waitTime = scheduled - now;
            nextAllowedCallMs = scheduled + CANDLE_API_DELAY_MS;
        }
        if (waitTime > 0) {
            Thread.sleep(waitTime);
        }
    }

    public void sleepQuietly(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
