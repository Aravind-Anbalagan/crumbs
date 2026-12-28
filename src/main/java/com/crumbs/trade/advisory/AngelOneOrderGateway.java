package com.crumbs.trade.advisory;

import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.service.AngelOneService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.crumbs.trade.advisory.BrokerMonitorUtils.normalizeExpiry;
import static com.crumbs.trade.advisory.BrokerMonitorUtils.parseBd;
import static com.crumbs.trade.advisory.BrokerMonitorUtils.weeklyMonthCode;

@Slf4j
@Component
@RequiredArgsConstructor
public class AngelOneOrderGateway implements BrokerOrderGateway {

    // Zerodha tradingsymbol patterns (NFO / BFO / MCX)
    private static final Pattern KITE_MONTHLY_OPT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(\\d+(?:\\.\\d+)?)(CE|PE)$");
    private static final Pattern KITE_MONTHLY_FUT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(FUT)$");
    private static final Pattern KITE_WEEKLY_OPT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([1-9OND])(\\d{2})(\\d+(?:\\.\\d+)?)(CE|PE)$");

    // Angel One DB symbol / expiry patterns
    private static final Pattern ANGEL_OPT_SYMBOL =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(\\d{2})(\\d+(?:\\.\\d+)?)(CE|PE)$");
    private static final Pattern DD_MMM_YYYY =
            Pattern.compile("^(\\d{2})[- ]?([A-Z]{3})[- ]?(\\d{4})$");
    private static final Pattern DD_MMM_YY =
            Pattern.compile("^(\\d{2})[- ]?([A-Z]{3})[- ]?(\\d{2})$");

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    // SmartAPI rate-limit guards (getPosition & getOrderBook are strictly 1 req/sec)
    private static final long POSITIONS_CACHE_TTL_MS   = 2_500L;
    private static final long POSITIONS_STALE_MAX_MS   = 15_000L;
    private static final long POSITIONS_MIN_GAP_MS     = 1_150L;
    private static final long ORDERBOOK_CACHE_TTL_MS   = 1_000L;
    private static final long ORDERBOOK_MIN_GAP_MS     = 1_150L;
    private static final long QUOTE_MIN_GAP_MS         = 250L;

    private static final Map<String, String> MONTHS = Map.ofEntries(
            Map.entry("JAN", "01"), Map.entry("FEB", "02"), Map.entry("MAR", "03"),
            Map.entry("APR", "04"), Map.entry("MAY", "05"), Map.entry("JUN", "06"),
            Map.entry("JUL", "07"), Map.entry("AUG", "08"), Map.entry("SEP", "09"),
            Map.entry("OCT", "10"), Map.entry("NOV", "11"), Map.entry("DEC", "12")
    );

    private final AngelOneService angelOneService;
    private final IndexesRepo indexesRepo;
    private final SpreadAdaptivePricer pricer;

    private final Map<String, String> tokenCache = new ConcurrentHashMap<>();

    private final Object positionsLock = new Object();
    private volatile JSONObject cachedPositionsRaw;
    private volatile long cachedPositionsAtMs = 0L;
    private long lastPositionsAttemptMs = 0L;

    private final Object orderBookLock = new Object();
    private volatile JSONArray cachedOrderBook;
    private volatile long cachedOrderBookAtMs = 0L;
    private long lastOrderBookAttemptMs = 0L;

    private final Object quoteLock = new Object();
    private long lastQuoteAttemptMs = 0L;

    @Override
    public String brokerName() {
        return "ANGELONE";
    }

    @Override
    public MarketDepth fetchDepth(OrderTarget target) {
        String token = resolveSymbolToken(target);
        return fetchDepthByToken(target.exchange(), target.underlying(), token);
    }

    /**
     * Fetches free 5-level Angel One market depth for a Zerodha-formatted tradingsymbol
     * across NSE, BSE, NFO, BFO, and MCX.
     */
    public MarketDepth fetchDepthForExternalSymbol(String exchange, String underlying, String externalSymbol) {
        String exch = normalizeExchange(exchange);
        String sym = externalSymbol != null ? externalSymbol.trim().toUpperCase() : "";
        String key = cacheKey(exch, sym);

        String token = tokenCache.get(key);
        if (token == null || token.isBlank()) {
            token = resolveTokenFromIndexes(exch, underlying, sym);
            if (token != null && !token.isBlank()) {
                tokenCache.put(key, token);
                log.debug("Mapped external {}:{} -> Angel token {}", exch, sym, token);
            }
        }
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("Could not map " + exch + ":" + sym + " to an Angel One symboltoken");
        }
        return fetchDepthByToken(exch, underlying != null ? underlying : sym, token);
    }

    private MarketDepth fetchDepthByToken(String exchange, String underlying, String symbolToken) {
        String exch = normalizeExchange(exchange);
        JSONObject q = fetchQuoteWithRateGuard(exch, symbolToken);
        if (q == null) {
            throw new IllegalStateException("Angel One market depth returned null for " + exch + ":" + symbolToken);
        }

        BigDecimal ltp = toBd(q.optDouble("ltp", 0.0));
        JSONObject depthObj = q.optJSONObject("depth");

        List<DepthLevel> bids = parseLevels(depthObj != null ? depthObj.optJSONArray("buy") : null, true);
        List<DepthLevel> asks = parseLevels(depthObj != null ? depthObj.optJSONArray("sell") : null, false);

        List<DepthLevel> all = new ArrayList<>(bids.size() + asks.size());
        all.addAll(bids);
        all.addAll(asks);
        BigDecimal tickSize = pricer.resolveTickSize(exch, underlying, all);

        BigDecimal bestBid = bids.isEmpty() ? BigDecimal.ZERO : bids.get(0).price();
        int bestBidQty = bids.isEmpty() ? 0 : bids.get(0).quantity();
        BigDecimal bestAsk = asks.isEmpty() ? BigDecimal.ZERO : asks.get(0).price();
        int bestAskQty = asks.isEmpty() ? 0 : asks.get(0).quantity();
        BigDecimal spread = (bestBid.compareTo(BigDecimal.ZERO) > 0 && bestAsk.compareTo(bestBid) >= 0)
                ? bestAsk.subtract(bestBid) : BigDecimal.ZERO;

        return new MarketDepth(ltp, bestBid, bestBidQty, bestAsk, bestAskQty, spread, tickSize, bids, asks);
    }

    @Override
    public int fetchLiveNetQty(OrderTarget target) {
        JSONObject raw = getPositionsSnapshot();
        if (raw == null) {
            throw new IllegalStateException("Angel One positions API returned null (rate limit or session issue)");
        }
        JSONArray data = raw.optJSONArray("data");
        if (data == null) return 0;

        for (int i = 0; i < data.length(); i++) {
            JSONObject o = data.getJSONObject(i);
            String sym = o.optString("tradingsymbol", "");
            String exch = o.optString("exchange", "");
            String prod = o.optString("producttype", "");

            boolean symMatch = target.tradingsymbol().equalsIgnoreCase(sym);
            boolean exchMatch = target.exchange() == null || target.exchange().isBlank()
                    || exchangeMatches(target.exchange(), exch);
            boolean prodMatch = target.product() == null || target.product().isBlank()
                    || target.product().equalsIgnoreCase(prod);
            if (symMatch && exchMatch && prodMatch) {
                return parseInt(o.optString("netqty", "0"));
            }
        }
        return 0;
    }

    @Override
    public String placeOrder(OrderCommand cmd) {
        String token = resolveSymbolToken(cmd.target());
        String priceStr = ("LIMIT".equalsIgnoreCase(cmd.orderType()) && cmd.price() != null)
                ? cmd.price().setScale(2, RoundingMode.HALF_UP).toPlainString()
                : "0";
        String orderId = angelOneService.placeGenericOrder(
                normalizeExchange(cmd.target().exchange()),
                cmd.target().tradingsymbol().trim().toUpperCase(),
                token,
                cmd.transactionType().trim().toUpperCase(),
                cmd.orderType().trim().toUpperCase(),
                cmd.target().product().trim().toUpperCase(),
                cmd.quantity(),
                priceStr
        );
        // Invalidate caches so subsequent checks see the newly placed order/position
        cachedPositionsAtMs = 0L;
        cachedOrderBookAtMs = 0L;
        return orderId;
    }

    @Override
    public void modifyOrder(String orderId, OrderCommand updated) {
        String token = resolveSymbolToken(updated.target());
        String priceStr = ("LIMIT".equalsIgnoreCase(updated.orderType()) && updated.price() != null)
                ? updated.price().setScale(2, RoundingMode.HALF_UP).toPlainString()
                : "0";
        angelOneService.modifyOrder(
                orderId,
                normalizeExchange(updated.target().exchange()),
                updated.target().tradingsymbol().trim().toUpperCase(),
                token,
                updated.orderType().trim().toUpperCase(),
                updated.target().product().trim().toUpperCase(),
                updated.quantity(),
                priceStr
        );
        cachedOrderBookAtMs = 0L;
    }

    @Override
    public void cancelOrder(String orderId, OrderTarget target) {
        angelOneService.cancelOrder(orderId);
        cachedOrderBookAtMs = 0L;
    }

    @Override
    public OrderStatusSnapshot fetchOrderStatus(String orderId, OrderTarget target) {
        JSONArray book = getOrderBookSnapshot();
        for (int i = 0; i < book.length(); i++) {
            JSONObject row = book.getJSONObject(i);
            if (orderId.equalsIgnoreCase(row.optString("orderid", ""))) {
                String raw = row.optString("orderstatus", row.optString("status", "")).toLowerCase();
                NormalizedOrderState norm;
                if (raw.contains("complete")) {
                    norm = NormalizedOrderState.COMPLETE;
                } else if (raw.contains("reject")) {
                    norm = NormalizedOrderState.REJECTED;
                } else if (raw.contains("cancel")) {
                    norm = NormalizedOrderState.CANCELLED;
                } else if (raw.isBlank()) {
                    norm = NormalizedOrderState.UNKNOWN;
                } else {
                    norm = NormalizedOrderState.OPEN;
                }

                return new OrderStatusSnapshot(
                        orderId,
                        norm,
                        raw.toUpperCase(),
                        parseInt(row.optString("filledshares", "0")),
                        parseInt(row.optString("unfilledshares", "0")),
                        toBd(row.optDouble("averageprice", 0.0)),
                        toBd(row.optDouble("price", 0.0)),
                        row.optString("text", "")
                );
            }
        }
        return new OrderStatusSnapshot(
                orderId, NormalizedOrderState.UNKNOWN, "NOT_FOUND",
                0, 0, BigDecimal.ZERO, BigDecimal.ZERO, "Order not yet visible in Angel order book"
        );
    }

    // =========================================================================
    // SINGLE-FLIGHT RATE-LIMIT GUARDS (SMARTAPI 1 REQ/SEC PROTECTION)
    // =========================================================================

    private JSONObject getPositionsSnapshot() {
        long now = System.currentTimeMillis();
        if (cachedPositionsRaw != null && (now - cachedPositionsAtMs) < POSITIONS_CACHE_TTL_MS) {
            return cachedPositionsRaw;
        }

        synchronized (positionsLock) {
            now = System.currentTimeMillis();
            if (cachedPositionsRaw != null && (now - cachedPositionsAtMs) < POSITIONS_CACHE_TTL_MS) {
                return cachedPositionsRaw;
            }

            for (int attempt = 0; attempt < 2; attempt++) {
                long waitMs = POSITIONS_MIN_GAP_MS - (System.currentTimeMillis() - lastPositionsAttemptMs);
                if (waitMs > 0) {
                    sleepQuietly(waitMs);
                }
                lastPositionsAttemptMs = System.currentTimeMillis();
                JSONObject raw = angelOneService.getRawPositions();
                if (raw != null) {
                    cachedPositionsRaw = raw;
                    cachedPositionsAtMs = System.currentTimeMillis();
                    warmTokenCacheFromPositions(raw);
                    return raw;
                }
                log.warn("Angel getRawPositions returned null (attempt {}/2) — pacing for SmartAPI 1 req/s limit", attempt + 1);
            }

            if (cachedPositionsRaw != null && (System.currentTimeMillis() - cachedPositionsAtMs) < POSITIONS_STALE_MAX_MS) {
                log.warn("Reusing recent Angel positions snapshot after transient rate-limit rejection");
                return cachedPositionsRaw;
            }
            return null;
        }
    }

    private JSONArray getOrderBookSnapshot() {
        long now = System.currentTimeMillis();
        if (cachedOrderBook != null && (now - cachedOrderBookAtMs) < ORDERBOOK_CACHE_TTL_MS) {
            return cachedOrderBook;
        }

        synchronized (orderBookLock) {
            now = System.currentTimeMillis();
            if (cachedOrderBook != null && (now - cachedOrderBookAtMs) < ORDERBOOK_CACHE_TTL_MS) {
                return cachedOrderBook;
            }

            long waitMs = ORDERBOOK_MIN_GAP_MS - (System.currentTimeMillis() - lastOrderBookAttemptMs);
            if (waitMs > 0) {
                sleepQuietly(waitMs);
            }
            lastOrderBookAttemptMs = System.currentTimeMillis();
            JSONArray book = angelOneService.getOrderBookRaw();
            if (book != null) {
                cachedOrderBook = book;
                cachedOrderBookAtMs = System.currentTimeMillis();
                return book;
            }
            return cachedOrderBook != null ? cachedOrderBook : new JSONArray();
        }
    }

    private JSONObject fetchQuoteWithRateGuard(String exchange, String symbolToken) {
        RuntimeException lastEx = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            synchronized (quoteLock) {
                long waitMs = QUOTE_MIN_GAP_MS - (System.currentTimeMillis() - lastQuoteAttemptMs);
                if (waitMs > 0) {
                    sleepQuietly(waitMs);
                }
                lastQuoteAttemptMs = System.currentTimeMillis();
            }
            try {
                return angelOneService.getMarketDepth(exchange, symbolToken);
            } catch (RuntimeException ex) {
                lastEx = ex;
                if (attempt == 0) {
                    log.warn("Angel market depth failed for {}:{} ({}) — retrying once after backoff",
                            exchange, symbolToken, ex.getMessage());
                    sleepQuietly(700L);
                }
            }
        }
        throw lastEx != null ? lastEx : new IllegalStateException("Angel market depth failed for " + exchange + ":" + symbolToken);
    }

    private void warmTokenCacheFromPositions(JSONObject raw) {
        JSONArray data = raw != null ? raw.optJSONArray("data") : null;
        if (data == null) return;
        for (int i = 0; i < data.length(); i++) {
            JSONObject o = data.getJSONObject(i);
            String sym = o.optString("tradingsymbol", "");
            String exch = o.optString("exchange", "");
            String tok = o.optString("symboltoken", "");
            if (!sym.isBlank() && !tok.isBlank()) {
                tokenCache.put(cacheKey(exch, sym), tok);
            }
        }
    }

    // =========================================================================
    // SYMBOL -> TOKEN RESOLUTION (NSE / BSE / NFO / BFO / MCX)
    // =========================================================================

    private String resolveSymbolToken(OrderTarget target) {
        if (target.symbolToken() != null && !target.symbolToken().isBlank()) {
            return target.symbolToken().trim();
        }
        String key = cacheKey(target.exchange(), target.tradingsymbol());
        String cached = tokenCache.get(key);
        if (cached != null && !cached.isBlank()) {
            return cached;
        }

        // 1. Live Angel positions (via rate-guarded snapshot) carry the authoritative symboltoken
        try {
            JSONObject raw = getPositionsSnapshot();
            if (raw != null) {
                String fromWarmCache = tokenCache.get(key);
                if (fromWarmCache != null && !fromWarmCache.isBlank()) {
                    return fromWarmCache;
                }
            }
        } catch (Exception e) {
            log.debug("Could not resolve token from Angel positions for {}: {}", target.tradingsymbol(), e.getMessage());
        }

        // 2. Fallback to IndexesRepo master
        String fromDb = resolveTokenFromIndexes(target.exchange(), target.underlying(), target.tradingsymbol());
        if (fromDb != null && !fromDb.isBlank()) {
            tokenCache.put(key, fromDb);
            return fromDb;
        }

        throw new IllegalStateException("Cannot resolve Angel One symboltoken for " + target.tradingsymbol());
    }

    private String resolveTokenFromIndexes(String exchange, String underlyingHint, String tradingsymbol) {
        String exch = normalizeExchange(exchange);
        String sym = tradingsymbol != null ? tradingsymbol.trim().toUpperCase() : "";
        if (sym.isBlank()) return null;

        boolean isCash = "NSE".equals(exch) || "BSE".equals(exch);
        String baseCashSym = stripCashSeriesSuffix(sym);

        String parsedUnderlying = (underlyingHint != null && !underlyingHint.isBlank())
                ? stripCashSeriesSuffix(underlyingHint.trim().toUpperCase())
                : baseCashSym;
        String expiryPrefix = "";
        boolean isExactExpiry = false;
        BigDecimal targetStrike = null;
        String targetType = isCash ? "EQ" : "";

        if (!isCash) {
            Matcher m = KITE_MONTHLY_OPT.matcher(sym);
            if (m.matches() && MONTHS.containsKey(m.group(3))) {
                parsedUnderlying = m.group(1);
                expiryPrefix = "20" + m.group(2) + "-" + MONTHS.get(m.group(3));
                targetStrike = new BigDecimal(m.group(4)).stripTrailingZeros();
                targetType = m.group(5);
            } else {
                m = KITE_MONTHLY_FUT.matcher(sym);
                if (m.matches() && MONTHS.containsKey(m.group(3))) {
                    parsedUnderlying = m.group(1);
                    expiryPrefix = "20" + m.group(2) + "-" + MONTHS.get(m.group(3));
                    targetType = "FUT";
                } else {
                    m = KITE_WEEKLY_OPT.matcher(sym);
                    if (m.matches()) {
                        parsedUnderlying = m.group(1);
                        expiryPrefix = "20" + m.group(2) + "-" + weeklyMonthCode(m.group(3)) + "-" + m.group(4);
                        isExactExpiry = true;
                        targetStrike = new BigDecimal(m.group(5)).stripTrailingZeros();
                        targetType = m.group(6);
                    }
                }
            }
        }

        String direct = tryDirectLookup(exch, parsedUnderlying, sym, isCash, baseCashSym);
        if (direct != null) {
            return direct;
        }

        List<Indexes> candidates = indexesRepo.findByName(parsedUnderlying);
        if ((candidates == null || candidates.isEmpty()) && isCash && !baseCashSym.equals(parsedUnderlying)) {
            candidates = indexesRepo.findByName(baseCashSym);
        }
        if (candidates == null || candidates.isEmpty()) {
            log.warn("Angel token lookup missed for {}:{} — findByName('{}') returned 0 rows",
                    exch, sym, parsedUnderlying);
            return null;
        }

        // --- Cash segment (NSE / BSE) ---
        if (isCash) {
            Indexes exactMatch = null;
            Indexes eqSeriesMatch = null;
            Indexes prefixSeriesMatch = null;

            for (Indexes idx : candidates) {
                if (isBlankToken(idx) || !exchangeMatches(exch, idx.getExchange())) continue;
                String idxSym = idx.getSymbol() != null ? idx.getSymbol().trim().toUpperCase() : "";
                if (idxSym.equals(sym)) {
                    exactMatch = idx;
                    break;
                }
                if (idxSym.equals(baseCashSym + "-EQ")) {
                    eqSeriesMatch = idx;
                } else if (idxSym.equals(baseCashSym) || idxSym.startsWith(baseCashSym + "-")) {
                    if (prefixSeriesMatch == null) prefixSeriesMatch = idx;
                }
            }

            Indexes chosen = exactMatch != null ? exactMatch
                    : (eqSeriesMatch != null ? eqSeriesMatch : prefixSeriesMatch);
            if (chosen != null) {
                return chosen.getToken().trim();
            }
            logMiss(exch, sym, parsedUnderlying, expiryPrefix, targetStrike, targetType, candidates);
            return null;
        }

        // --- Derivatives segment (NFO / BFO / MCX) ---
        String todayIso = LocalDate.now(IST).toString();
        Indexes bestMonthMatch = null;
        String bestMonthExpiry = null;
        Indexes nearestActiveFallback = null;
        String nearestActiveExpiry = null;

        for (Indexes idx : candidates) {
            if (isBlankToken(idx) || !exchangeMatches(exch, idx.getExchange())) continue;

            String idxSym = idx.getSymbol() != null ? idx.getSymbol().trim().toUpperCase() : "";
            if (idxSym.equals(sym)) {
                return idx.getToken().trim();
            }

            String idxExpiry = normalizeAngelExpiry(idx.getExpiry());

            if ("FUT".equals(targetType)) {
                if (!idxSym.endsWith("FUT")) continue;
                if (expiryPrefix.isBlank() || idxExpiry.startsWith(expiryPrefix)) {
                    if (bestMonthExpiry == null || idxExpiry.compareTo(bestMonthExpiry) > 0) {
                        bestMonthMatch = idx;
                        bestMonthExpiry = idxExpiry;
                    }
                } else if (!idxExpiry.isBlank() && idxExpiry.compareTo(todayIso) >= 0) {
                    if (nearestActiveExpiry == null || idxExpiry.compareTo(nearestActiveExpiry) < 0) {
                        nearestActiveFallback = idx;
                        nearestActiveExpiry = idxExpiry;
                    }
                }
                continue;
            }

            if (("CE".equals(targetType) || "PE".equals(targetType)) && idxSym.endsWith(targetType)) {
                if (targetStrike == null || !optionStrikeMatches(idx, idxSym, targetStrike)) {
                    continue;
                }

                if (isExactExpiry) {
                    if (idxExpiry.equals(expiryPrefix)) {
                        return idx.getToken().trim();
                    }
                    continue;
                }

                if (expiryPrefix.isBlank() || idxExpiry.startsWith(expiryPrefix)) {
                    if (bestMonthExpiry == null || idxExpiry.compareTo(bestMonthExpiry) > 0) {
                        bestMonthMatch = idx;
                        bestMonthExpiry = idxExpiry;
                    }
                } else if (!idxExpiry.isBlank() && idxExpiry.compareTo(todayIso) >= 0) {
                    if (nearestActiveExpiry == null || idxExpiry.compareTo(nearestActiveExpiry) < 0) {
                        nearestActiveFallback = idx;
                        nearestActiveExpiry = idxExpiry;
                    }
                }
            }
        }

        if (bestMonthMatch != null) {
            return bestMonthMatch.getToken().trim();
        }
        if (nearestActiveFallback != null) {
            log.info("Angel token fallback matched {}:{} -> {} (expiry={}, token={})",
                    exch, sym, nearestActiveFallback.getSymbol(), nearestActiveExpiry, nearestActiveFallback.getToken());
            return nearestActiveFallback.getToken().trim();
        }

        logMiss(exch, sym, parsedUnderlying, expiryPrefix, targetStrike, targetType, candidates);
        return null;
    }

    private String tryDirectLookup(String exch, String name, String sym, boolean isCash, String baseCashSym) {
        if (isCash) {
            String eqSym = sym.endsWith("-EQ") ? sym : baseCashSym + "-EQ";
            Indexes eq = indexesRepo.findByNameAndSymbol(name, eqSym);
            if (!isBlankToken(eq) && exchangeMatches(exch, eq.getExchange())) {
                return eq.getToken().trim();
            }
        }
        Indexes exact = indexesRepo.findByNameAndSymbol(name, sym);
        if (!isBlankToken(exact) && exchangeMatches(exch, exact.getExchange())) {
            return exact.getToken().trim();
        }
        return null;
    }

    private static boolean optionStrikeMatches(Indexes idx, String idxSym, BigDecimal targetStrike) {
        if (strikeMatches(idx.getStrike(), targetStrike)) {
            return true;
        }
        Matcher am = ANGEL_OPT_SYMBOL.matcher(idxSym);
        if (am.matches()) {
            try {
                BigDecimal symStrike = new BigDecimal(am.group(5)).stripTrailingZeros();
                return symStrike.compareTo(targetStrike) == 0;
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static boolean strikeMatches(String rawIdxStrike, BigDecimal targetStrike) {
        if (rawIdxStrike == null || rawIdxStrike.isBlank() || targetStrike == null) return false;
        BigDecimal parsed = parseBd(rawIdxStrike);
        if (parsed.compareTo(BigDecimal.ZERO) <= 0) return false;
        if (parsed.compareTo(targetStrike) == 0) return true;
        return parsed.divide(new BigDecimal("100"), 4, RoundingMode.HALF_UP).compareTo(targetStrike) == 0;
    }

    private static String normalizeAngelExpiry(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.trim().toUpperCase();
        int spaceIdx = cleaned.indexOf(' ');
        if (spaceIdx > 0 && cleaned.contains(":")) {
            cleaned = cleaned.substring(0, spaceIdx);
        }
        if (cleaned.matches("^\\d{4}-\\d{2}-\\d{2}.*")) {
            return cleaned.substring(0, 10);
        }
        Matcher m4 = DD_MMM_YYYY.matcher(cleaned);
        if (m4.matches() && MONTHS.containsKey(m4.group(2))) {
            return m4.group(3) + "-" + MONTHS.get(m4.group(2)) + "-" + m4.group(1);
        }
        Matcher m2 = DD_MMM_YY.matcher(cleaned);
        if (m2.matches() && MONTHS.containsKey(m2.group(2))) {
            return "20" + m2.group(3) + "-" + MONTHS.get(m2.group(2)) + "-" + m2.group(1);
        }
        return normalizeExpiry(raw);
    }

    private static String normalizeExchange(String exchange) {
        if (exchange == null || exchange.isBlank()) return "";
        String ex = exchange.trim().toUpperCase();
        if (ex.contains("MCX")) return "MCX";
        return ex;
    }

    private static boolean exchangeMatches(String targetExch, String idxExch) {
        String a = normalizeExchange(targetExch);
        String b = normalizeExchange(idxExch);
        return a.isBlank() || b.isBlank() || a.equals(b);
    }

    private static String stripCashSeriesSuffix(String sym) {
        if (sym == null) return "";
        if (sym.endsWith("-EQ") || sym.endsWith("-BE") || sym.endsWith("-BZ") || sym.endsWith("-BL") || sym.endsWith("-SM")) {
            return sym.substring(0, sym.length() - 3);
        }
        return sym;
    }

    private static boolean isBlankToken(Indexes idx) {
        return idx == null || idx.getToken() == null || idx.getToken().isBlank();
    }

    private void logMiss(String exch, String sym, String underlying, String expiryPrefix,
                         BigDecimal strike, String type, List<Indexes> candidates) {
        String samples = candidates.stream()
                .limit(3)
                .map(i -> String.format("[exch=%s, sym=%s, exp=%s, strike=%s, tok=%s]",
                        i.getExchange(), i.getSymbol(), i.getExpiry(), i.getStrike(), i.getToken()))
                .reduce((a, b) -> a + ", " + b)
                .orElse("none");
        log.warn("Angel token lookup missed for {}:{} (underlying={}, expiryPrefix={}, strike={}, type={}, candidates={}) | samples: {}",
                exch, sym, underlying, expiryPrefix, strike, type, candidates.size(), samples);
    }

    private static String cacheKey(String exchange, String tradingsymbol) {
        return normalizeExchange(exchange) + "|" + (tradingsymbol != null ? tradingsymbol.trim().toUpperCase() : "");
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

    private static int parseInt(String s) {
        try {
            return (s == null || s.isBlank()) ? 0 : (int) Double.parseDouble(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
