package com.crumbs.trade.advisory;

import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

@Slf4j
final class BrokerMonitorUtils {

    static final String SOURCE_BROKER = "BROKER";
    static final String STATUS_OPEN   = "OPEN";
    static final String STATUS_CLOSED = "CLOSED";
    static final String BROKER_ANGEL  = "ANGELONE";
    static final String BROKER_KITE   = "ZERODHA";
    static final ZoneId IST           = ZoneId.of("Asia/Kolkata");

    private static final DateTimeFormatter DD_MMM_YYYY =
            DateTimeFormatter.ofPattern("ddMMMyyyy", Locale.ENGLISH);

    private BrokerMonitorUtils() {}

    static String rowKey(AdvisoryLedger r) {
        return r.getBroker() + "|" + r.getTradingsymbol() + "|" + r.getProduct();
    }

    static String validTimeOrFallback(String candidate, String fallback) {
        if (candidate == null || candidate.isBlank()) return fallback;
        try {
            LocalTime.parse(candidate.trim());
            return candidate.trim();
        } catch (Exception e) {
            log.warn("Invalid time '{}' in monitor settings; keeping '{}'", candidate, fallback);
            return fallback;
        }
    }

    static String fmtNum(BigDecimal val) {
        if (val == null) return "—";
        return val.stripTrailingZeros().toPlainString();
    }

    static String formatSignedInr(BigDecimal val) {
        if (val == null) return "₹0";
        double d = val.doubleValue();
        if (d < 0) return String.format(Locale.US, "-₹%,.0f", Math.abs(d));
        if (d > 0) return String.format(Locale.US, "+₹%,.0f", d);
        return "₹0";
    }

    static String formatCompactOi(BigDecimal val) {
        if (val == null) return "—";
        double n = val.doubleValue();
        if (Math.abs(n) >= 1e7) return String.format(Locale.US, "%.2fCr", n / 1e7);
        if (Math.abs(n) >= 1e5) return String.format(Locale.US, "%.1fL", n / 1e5);
        if (Math.abs(n) >= 1e3) return String.format(Locale.US, "%.1fK", n / 1e3);
        return String.valueOf(Math.round(n));
    }

    static String normalizeExpiry(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String t = raw.trim().toUpperCase();
        if (t.matches("^\\d{4}-\\d{2}-\\d{2}$")) return t;
        try {
            return LocalDate.parse(t, DD_MMM_YYYY).toString();
        } catch (Exception ignored) {
            return t;
        }
    }

    static String weeklyMonthCode(String code) {
        return switch (code) {
            case "O" -> "10";
            case "N" -> "11";
            case "D" -> "12";
            default -> "0" + code;
        };
    }

    static boolean isMcx(String exchange) {
        return exchange != null && exchange.toUpperCase().contains("MCX");
    }

    static boolean isBfo(String exchange) {
        return exchange != null && exchange.toUpperCase().contains("BFO");
    }

    static String resolveFnoExchange(String exchange) {
        if (isMcx(exchange)) return "MCX";
        if (isBfo(exchange)) return "BFO";
        return "NFO";
    }

    static boolean isExchangeOpen(String exchange, boolean nseOpen, boolean mcxOpen) {
        return isMcx(exchange) ? mcxOpen : nseOpen;
    }

    static boolean isWindowOpen(String startStr, String endStr) {
        ZonedDateTime now = ZonedDateTime.now(IST);
        return switch (now.getDayOfWeek()) {
            case SATURDAY, SUNDAY -> false;
            default -> {
                LocalTime t = now.toLocalTime();
                yield !t.isBefore(LocalTime.parse(startStr)) && !t.isAfter(LocalTime.parse(endStr));
            }
        };
    }

    static BigDecimal parseBd(String s) {
        try {
            return (s == null || s.isBlank()) ? BigDecimal.ZERO : new BigDecimal(s.trim());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }

    static int parseInt(String s) {
        try {
            return (s == null || s.isBlank()) ? 0 : (int) Double.parseDouble(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
