package com.crumbs.trade.advisory;

import com.crumbs.trade.dto.CandleRequestDto;
import com.crumbs.trade.entity.Futures;
import com.crumbs.trade.entity.Indexes;
import com.crumbs.trade.entity.PricesIndex;
import com.crumbs.trade.repo.FuturesRepo;
import com.crumbs.trade.repo.IndexesRepo;
import com.crumbs.trade.service.SRService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class BrokerMarketEnricher {

    private static final List<DateTimeFormatter> EXPIRY_FORMATS = List.of(
            DateTimeFormatter.ISO_LOCAL_DATE, // 2027-01-25
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("ddMMMyyyy").toFormatter(Locale.ENGLISH),   // 25JAN2027
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("dd-MMM-yyyy").toFormatter(Locale.ENGLISH), // 25-JAN-2027
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("dd MMM yyyy").toFormatter(Locale.ENGLISH), // 25 JAN 2027
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("ddMMMyy").toFormatter(Locale.ENGLISH),     // 25JAN27
            new DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("dd-MMM-yy").toFormatter(Locale.ENGLISH)    // 25-JAN-27
    );

    private final AdvisoryOiService oiService;
    private final SpreadSuggestionService spreadSuggestionService;
    private final IndexesRepo indexesRepo;
    private final FuturesRepo futuresRepo;
    private final SRService srService;

    public String resolveExactExpiry(String underlying, String fnoExchange, String currentExpiry) {
        if (currentExpiry == null || currentExpiry.isBlank()) return currentExpiry;

        String normCurrent = normalizeExpirySafe(currentExpiry);
        if (normCurrent.matches("^\\d{4}-\\d{2}-\\d{2}$")) return normCurrent;
        if (!normCurrent.matches("^\\d{4}-\\d{2}$")) return normCurrent;

        String sym = underlying != null ? underlying.trim().toUpperCase() : "";
        String exch = fnoExchange != null ? fnoExchange.trim().toUpperCase() : "";

        // 1. Pick the latest expiry date in yyyy-MM for this underlying
        String resolved = findLatestExpiryInMonth(sym, exch, normCurrent);
        if (resolved != null) return resolved;

        // 2. Fallback for NFO/BFO stock options if indexes lacks per-stock derivative rows
        if ("NFO".equals(exch) && !"NIFTY".equals(sym)) {
            resolved = findLatestExpiryInMonth("NIFTY", "NFO", normCurrent);
            if (resolved != null) {
                log.debug("Resolved NFO monthly expiry for {} ({}) via NIFTY fallback -> {}",
                        sym, normCurrent, resolved);
                return resolved;
            }
        } else if ("BFO".equals(exch) && !"SENSEX".equals(sym)) {
            resolved = findLatestExpiryInMonth("SENSEX", "BFO", normCurrent);
            if (resolved != null) {
                log.debug("Resolved BFO monthly expiry for {} ({}) via SENSEX fallback -> {}",
                        sym, normCurrent, resolved);
                return resolved;
            }
        }

        log.warn("Could not resolve exact expiry day for {} {} '{}' from indexes table",
                exch, sym, normCurrent);
        return normCurrent;
    }

    private String findLatestExpiryInMonth(String name, String fnoExchange, String yearMonth) {
        if (name.isBlank() || fnoExchange.isBlank()) return null;
        try {
            List<String> expiries = indexesRepo.findDistinctExpiriesByNameAndExchangeIn(
                    name, List.of(fnoExchange));
            if (expiries == null || expiries.isEmpty()) return null;

            String latestMatch = null;
            for (String raw : expiries) {
                String norm = normalizeExpirySafe(raw);
                if (norm.matches("^\\d{4}-\\d{2}-\\d{2}$") && norm.startsWith(yearMonth)) {
                    if (latestMatch == null || norm.compareTo(latestMatch) > 0) {
                        latestMatch = norm;
                    }
                }
            }
            return latestMatch;
        } catch (Exception e) {
            log.warn("Expiry lookup failed for {} {} {}: {}", fnoExchange, name, yearMonth, e.getMessage());
            return null;
        }
    }

    private static String normalizeExpirySafe(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.trim();

        int spaceIdx = cleaned.indexOf(' ');
        if (spaceIdx > 0 && cleaned.contains(":")) {
            cleaned = cleaned.substring(0, spaceIdx);
        }
        if (cleaned.matches("^\\d{4}-\\d{2}-\\d{2}.*")) {
            return cleaned.substring(0, 10);
        }
        if (cleaned.matches("^\\d{4}-\\d{2}$")) {
            return cleaned;
        }

        for (DateTimeFormatter fmt : EXPIRY_FORMATS) {
            try {
                return LocalDate.parse(cleaned, fmt).toString();
            } catch (DateTimeParseException ignored) {
            }
        }
        return cleaned;
    }

    public AdvisoryOiService.AdvisoryOiData fetchCachedOi(
            Map<String, AdvisoryOiService.AdvisoryOiData> cache, String symbol, String fnoExchange, String expiry) {
        String normalizedExpiry = normalizeExpirySafe(expiry);

        // Avoid silently querying nearest weekly chain when a monthly expiry (yyyy-MM) failed resolution
        if (!normalizedExpiry.isBlank() && !normalizedExpiry.matches("^\\d{4}-\\d{2}-\\d{2}$")) {
            log.warn("Skipping OI fetch for {} {}: unresolved expiry '{}'", fnoExchange, symbol, expiry);
            return null;
        }

        String key = fnoExchange + "|" + symbol + "|" + (!normalizedExpiry.isBlank() ? normalizedExpiry : "NEAREST");
        return cache.computeIfAbsent(key, k -> {
            try {
                String queryExp = !normalizedExpiry.isBlank() ? normalizedExpiry : null;
                return oiService.fetchLiveOiAndGreeks(symbol, fnoExchange, queryExp);
            } catch (Exception e) {
                log.warn("Samco OI fetch failed for {} {}: {}", fnoExchange, symbol, e.getMessage());
                return null;
            }
        });
    }

    public TechContext fetchCachedTech(Map<String, TechContext> cache, String symbol, String fnoExchange) {
        String cacheKey = fnoExchange + "|" + symbol;
        return cache.computeIfAbsent(cacheKey, k -> {
            try {
                Indexes spotIdx = resolveSpotIndex(symbol, fnoExchange);
                if (spotIdx == null) return null;

                CandleRequestDto req = srService.getCandleTiming("ONE_DAY", spotIdx.getExchange());
                List<PricesIndex> candles = srService.getCandleData(req, symbol, spotIdx.getSymbol());
                if (candles == null || candles.isEmpty()) return null;

                BigDecimal spot = null;
                for (int i = candles.size() - 1; i >= 0; i--) {
                    if (candles.get(i).getClose() != null) {
                        spot = candles.get(i).getClose();
                        break;
                    }
                }
                if (spot == null) return null;

                BigDecimal ma20 = candles.size() >= 20 ? avgClose(candles, 20) : null;
                BigDecimal ma50 = candles.size() >= 50 ? avgClose(candles, 50) : null;
                BigDecimal atr = calculateAtr(candles, 14);

                Futures fut = futuresRepo.findFirstByName(symbol); // optional enrichment
                BigDecimal expHigh = fut != null ? fut.getExpiryHigh() : null;
                BigDecimal expLow = fut != null ? fut.getExpiryLow() : null;

                return new TechContext(spot, ma20, ma50, atr, expHigh, expLow);
            } catch (Exception e) {
                log.warn("Tech/ATR fetch failed for {} {}: {}", fnoExchange, symbol, e.getMessage());
                return null;
            }
        });
    }

    public AdvisoryOiService.StrikeDetails findHeldStrike(
            AdvisoryOiService.AdvisoryOiData oiData, String optType, BigDecimal strike) {
        if (oiData == null || strike == null || optType == null) return null;
        List<AdvisoryOiService.StrikeDetails> list =
                "PE".equalsIgnoreCase(optType) ? oiData.allPuts() : ("CE".equalsIgnoreCase(optType) ? oiData.allCalls() : List.of());
        for (AdvisoryOiService.StrikeDetails s : list) {
            if (s.strike() != null && s.strike().compareTo(strike) == 0) return s;
        }
        return null;
    }

    public void enrichMarketFields(AdvisoryLedger pos, AdvisoryOiService.AdvisoryOiData oiData,
                                   AdvisoryOiService.StrikeDetails heldStrike, TechContext tech) {
        if (tech != null) {
            pos.setSpotPrice(tech.spotPrice());
            pos.setAtr14(tech.atr14());
            if (pos.getEntrySpotPrice() == null) pos.setEntrySpotPrice(tech.spotPrice());
            if (pos.getExpiryHighAnchor() == null && tech.expiryHigh() != null) pos.setExpiryHighAnchor(tech.expiryHigh());
            if (pos.getExpiryLowAnchor() == null && tech.expiryLow() != null) pos.setExpiryLowAnchor(tech.expiryLow());
            pos.setDailyTrend(deriveTrend(tech));
        }
        if (oiData != null) {
            if (oiData.putWall() != null) {
                pos.setPutWallStrike(oiData.putWall().strike());
                pos.setPutWallOi(BigDecimal.valueOf(oiData.putWall().openInterest()));
            }
            if (oiData.callWall() != null) {
                pos.setCallWallStrike(oiData.callWall().strike());
                pos.setCallWallOi(BigDecimal.valueOf(oiData.callWall().openInterest()));
            }
        }
        if (heldStrike != null) {
            BigDecimal currentOi = BigDecimal.valueOf(heldStrike.openInterest());
            pos.setCurrentStrikeOi(currentOi);
            if (pos.getEntryStrikeOi() == null && heldStrike.openInterest() > 0) {
                pos.setEntryStrikeOi(currentOi);
            }
            if (pos.getEntryDelta() == null) pos.setEntryDelta(BigDecimal.valueOf(heldStrike.delta()));
            if (pos.getEntryIv() == null) pos.setEntryIv(BigDecimal.valueOf(heldStrike.iv()));
            if (pos.getEntryStrikeOi() != null && pos.getEntryStrikeOi().compareTo(BigDecimal.ZERO) > 0) {
                BigDecimal pct = currentOi.subtract(pos.getEntryStrikeOi())
                        .multiply(new BigDecimal("100"))
                        .divide(pos.getEntryStrikeOi(), 2, RoundingMode.HALF_UP);
                pos.setOiChangePctVsEntry(pct);
            }
        }
    }

    public void attachSpreadSuggestion(AdvisoryLedger pos, AdvisoryOiService.AdvisoryOiData oiData,
                                       AdvisoryOiService.StrikeDetails heldStrike) {
        try {
            List<AdvisoryOiService.StrikeDetails> chain =
                    "PE".equalsIgnoreCase(pos.getOptionType()) ? oiData.allPuts() : oiData.allCalls();
            AdvisoryOiService.StrikeDetails sellLeg = heldStrike != null ? heldStrike
                    : new AdvisoryOiService.StrikeDetails(
                    pos.getRecommendedStrike(), 0L,
                    pos.getCurrentPremium() != null ? pos.getCurrentPremium() : BigDecimal.ZERO,
                    0.0, 0.0, 0.0);
            int totalQty = pos.getQuantity() != null ? Math.abs(pos.getQuantity()) : (pos.getLotSize() != null ? pos.getLotSize() : 1);
            String json = spreadSuggestionService.buildSpreadSuggestionJson(
                    pos.getOptionType(), sellLeg, chain, totalQty, pos.getExpiryDate());
            if (json != null) {
                pos.setSuggestion(json);
            }
        } catch (Exception e) {
            log.debug("Spread suggestion skipped for {}: {}", pos.getTradingsymbol(), e.getMessage());
        }
    }

    private Indexes resolveSpotIndex(String symbol, String fnoExchange) {
        if ("MCX".equalsIgnoreCase(fnoExchange)) {
            List<Indexes> futs = indexesRepo.findByNameAndSymbolContaining(symbol, "FUT");
            if (futs != null && !futs.isEmpty()) return futs.get(0);
        }
        if ("BFO".equalsIgnoreCase(fnoExchange)) {
            try {
                Indexes bse = indexesRepo.findByNameAndExchange(symbol, "BSE");
                if (bse != null) return bse;
            } catch (Exception ignored) {
                // Fall through to NSE / findByName
            }
        }
        try {
            Indexes eq = indexesRepo.findByNameAndExchange(symbol, "NSE");
            if (eq != null) return eq;
        } catch (Exception ignored) {
            // Fall through to findByName if multiple -EQ rows exist
        }

        List<Indexes> all = indexesRepo.findByName(symbol);
        if (all != null && !all.isEmpty()) {
            return all.stream()
                    .filter(i -> i.getSymbol() != null && !i.getSymbol().endsWith("CE") && !i.getSymbol().endsWith("PE"))
                    .findFirst()
                    .orElse(all.get(0));
        }
        return null;
    }

    private static String deriveTrend(TechContext t) {
        if (t.ma20() == null || t.spotPrice() == null) return "UNKNOWN";
        boolean aboveMa = t.spotPrice().compareTo(t.ma20()) > 0 && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) > 0);
        boolean belowMa = t.spotPrice().compareTo(t.ma20()) < 0 && (t.ma50() == null || t.spotPrice().compareTo(t.ma50()) < 0);
        if (aboveMa && (t.expiryHigh() == null || t.spotPrice().compareTo(t.expiryHigh()) > 0)) return "BULLISH";
        if (belowMa && (t.expiryLow() == null || t.spotPrice().compareTo(t.expiryLow()) < 0)) return "BEARISH";
        return "CHOP";
    }

    private static BigDecimal avgClose(List<PricesIndex> candles, int period) {
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (int i = candles.size() - period; i < candles.size(); i++) {
            BigDecimal close = candles.get(i).getClose();
            if (close != null) {
                sum = sum.add(close);
                count++;
            }
        }
        return count > 0 ? sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP) : null;
    }

    private static BigDecimal calculateAtr(List<PricesIndex> candles, int period) {
        if (candles.size() <= period) return null;
        BigDecimal sum = BigDecimal.ZERO;
        int count = 0;
        for (int i = candles.size() - period; i < candles.size(); i++) {
            PricesIndex cur = candles.get(i);
            PricesIndex prev = candles.get(i - 1);
            if (cur.getHigh() == null || cur.getLow() == null || prev.getClose() == null) continue;
            BigDecimal tr = cur.getHigh().subtract(cur.getLow())
                    .max(cur.getHigh().subtract(prev.getClose()).abs())
                    .max(cur.getLow().subtract(prev.getClose()).abs());
            sum = sum.add(tr);
            count++;
        }
        return count > 0 ? sum.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP) : null;
    }
}
