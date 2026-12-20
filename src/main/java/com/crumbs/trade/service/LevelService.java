package com.crumbs.trade.service;

import com.angelbroking.smartapi.smartstream.models.ExchangeType;
import com.crumbs.trade.dto.CandleDTO;
import com.crumbs.trade.dto.ChartDataDTO;
import com.crumbs.trade.dto.SRLevelDTO;
import com.crumbs.trade.dto.TrendDTO;
import com.crumbs.trade.entity.Level;
import com.crumbs.trade.entity.Orders;
import com.crumbs.trade.entity.Strategy;
import com.crumbs.trade.repo.LevelRepository;
import com.crumbs.trade.repo.OrderRepository;
import com.crumbs.trade.repo.StrategyRepo;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class LevelService {

    private final SRService srService;
    private final LevelRepository levelRepository;
    private final OrderRepository orderRepository;
    private final AngelWebSocketService webSocketService;
    private final StrategyRepo strategyRepo;
    private final TelegramService telegramService;

    // =========================================================
    // CONSTANTS
    // =========================================================
    private static final ZoneId            IST                 = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter ALERT_TIME_FMT      = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final String            STRATEGY            = "LEVEL";
    private static final String            TIMEFRAME           = "FIFTEEN_MINUTE";

    private static final BigDecimal        MERGE_BUFFER        = BigDecimal.valueOf(5);
    private static final BigDecimal        MIN_RR              = BigDecimal.valueOf(1.5);
    private static final int               ALERT_COOLDOWN_MINS = 15;
    private static final int               LEVEL_COOLDOWN_MINS = 15;

    // =========================================================
    // IN-MEMORY CACHES (Strategy + Daily Alert/Zone Context)
    // =========================================================
    private final Map<String, Strategy>      strategyCache = new ConcurrentHashMap<>();
    private final Map<String, SymbolContext> contextCache  = new ConcurrentHashMap<>();

    private static class SymbolContext {
        LocalDate     sessionDate;
        String        direction;           // UP, DOWN, SIDEWAYS
        String        allowedSide;         // BUY, SELL, NONE
        BigDecimal    strongSupport;
        BigDecimal    strongResistance;
        BigDecimal    zoneBuffer;
        Level         supportEntity;
        Level         resistanceEntity;
        boolean       touchedSupportZone;
        boolean       touchedResistanceZone;
        String        lastAlertKey;
        LocalDateTime lastAlertAt;

        boolean canAlert(String key) {
            if (!key.equals(lastAlertKey)) return true;
            return lastAlertAt == null
                    || lastAlertAt.isBefore(LocalDateTime.now(IST).minusMinutes(ALERT_COOLDOWN_MINS));
        }

        void markAlerted(String key) {
            this.lastAlertKey = key;
            this.lastAlertAt  = LocalDateTime.now(IST);
        }
    }

    private Strategy getStrategy(String symbol) {
        Strategy cached = strategyCache.get(symbol);
        if (cached != null) return cached;
        Strategy fresh = strategyRepo.findByName(symbol);
        if (fresh != null) strategyCache.put(symbol, fresh);
        return fresh;
    }

    // =========================================================
    // 15-MIN: STRONG LEVEL & TREND GENERATION
    // =========================================================
    public void generateLevels(String symbol) {
        // Refresh cached token/expiry/exchange every 15-min cycle
        strategyCache.remove(symbol);

        ChartDataDTO data = srService.analyzeIntraday(symbol, TIMEFRAME);
        if (data == null) {
            log.warn("[LEVEL] No chart data returned for symbol: {}", symbol);
            return;
        }

        SRLevelDTO supDto = (data.getSupportLevels() != null && !data.getSupportLevels().isEmpty())
                ? data.getSupportLevels().get(0) : null;
        if (supDto != null && supDto.getPrice() == null) supDto = null;

        SRLevelDTO resDto = (data.getResistanceLevels() != null && !data.getResistanceLevels().isEmpty())
                ? data.getResistanceLevels().get(0) : null;
        if (resDto != null && resDto.getPrice() == null) resDto = null;

        TrendDTO trend = data.getTrend();
        String direction   = (trend != null && trend.getDirection() != null)
                ? trend.getDirection().toUpperCase() : "SIDEWAYS";
        String allowedSide = (trend != null && trend.getAllowedSide() != null)
                ? trend.getAllowedSide().toUpperCase() : "NONE";

        BigDecimal refPrice = (data.getCandles() != null && !data.getCandles().isEmpty())
                ? data.getCandles().get(data.getCandles().size() - 1).getClose()
                : BigDecimal.ZERO;
        BigDecimal buf = computeZoneBuffer(data.getCandles(), refPrice);

        // Sync DB so only the current Strong Support & Strong Resistance remain active
        Level supEntity = supDto != null ? upsertLevel(symbol, supDto, "SUPPORT")    : null;
        Level resEntity = resDto != null ? upsertLevel(symbol, resDto, "RESISTANCE") : null;
        deactivateStaleLevels(symbol, supEntity, resEntity);

        // Update session context while preserving zone-touch memory if level didn't move
        LocalDate today = LocalDate.now(IST);
        SymbolContext prev = contextCache.get(symbol);
        SymbolContext ctx  = (prev != null && today.equals(prev.sessionDate)) ? prev : new SymbolContext();

        BigDecimal newSup = supDto != null ? supDto.getPrice() : null;
        BigDecimal newRes = resDto != null ? resDto.getPrice() : null;

        if (!samePrice(ctx.strongSupport, newSup))    ctx.touchedSupportZone    = false;
        if (!samePrice(ctx.strongResistance, newRes)) ctx.touchedResistanceZone = false;

        ctx.sessionDate      = today;
        ctx.direction        = direction;
        ctx.allowedSide      = allowedSide;
        ctx.strongSupport    = newSup;
        ctx.strongResistance = newRes;
        ctx.zoneBuffer       = buf;
        ctx.supportEntity    = supEntity;
        ctx.resistanceEntity = resEntity;

        contextCache.put(symbol, ctx);

        log.info("[LEVEL] {} | Trend: {} ({}) | Strong S: {} | Strong R: {} | Buf: {}",
                symbol, direction, allowedSide, fmt(newSup), fmt(newRes), fmt(buf));
    }

    private Level upsertLevel(String symbol, SRLevelDTO dto, String type) {
        BigDecimal price = dto.getPrice();
        Level existing = levelRepository.findMatchingLevel(symbol, TIMEFRAME, price, MERGE_BUFFER);

        if (existing != null) {
            existing.setType(type);
            existing.setTouches(dto.getVisited());
            existing.setBounce(dto.getBounce());
            existing.setRejection(dto.getRejection());
            existing.setBreakout(dto.getBreakout());
            existing.setBreakdown(dto.getBreakdown());
            existing.setHeavyVolume(dto.isHeavyVolume());
            existing.setLastTouchedAt(LocalDateTime.now(IST));
            existing.setActive(true);
            return levelRepository.save(existing);
        }

        Level level = Level.builder()
                .symbol(symbol)
                .timeframe(TIMEFRAME)
                .price(price)
                .type(type)
                .touches(dto.getVisited())
                .bounce(dto.getBounce())
                .rejection(dto.getRejection())
                .breakout(dto.getBreakout())
                .breakdown(dto.getBreakdown())
                .heavyVolume(dto.isHeavyVolume())
                .lastTouchedAt(LocalDateTime.now(IST))
                .active(true)
                .build();
        return levelRepository.save(level);
    }

    private void deactivateStaleLevels(String symbol, Level keepSup, Level keepRes) {
        List<Level> actives = levelRepository.findActiveLevels(symbol);
        for (Level lvl : actives) {
            boolean keep = (keepSup != null && keepSup.getId() != null && keepSup.getId().equals(lvl.getId()))
                    || (keepRes != null && keepRes.getId() != null && keepRes.getId().equals(lvl.getId()));
            if (!keep) {
                lvl.setActive(false);
                levelRepository.save(lvl);
            }
        }
    }

    // =========================================================
    // 1-MIN: ALERT & TRADE ENGINE
    // =========================================================
    public void processSymbol(String symbol, boolean allowEntry) {
        Strategy strategy = getStrategy(symbol);
        if (strategy == null || strategy.getToken() == null || strategy.getToken().isBlank()) {
            log.warn("[LEVEL] Strategy/token missing for symbol: {}", symbol);
            return;
        }

        ExchangeType exchangeType = resolveExchangeType(strategy, symbol);
        BigDecimal ltp = webSocketService.getLatestLTP(exchangeType, strategy.getToken());
        if (ltp == null || ltp.signum() <= 0) {
            log.warn("[LEVEL] LTP unavailable for {} ({})", symbol, exchangeType);
            return;
        }

        monitorOpenTrades(symbol, ltp);

        if (allowEntry) {
            evaluateAlertsAndEntries(symbol, ltp);
        }
    }

    // =========================================================
    // TREND-LOCKED ALERT & ENTRY EVALUATION
    // =========================================================
    private void evaluateAlertsAndEntries(String symbol, BigDecimal ltp) {
        SymbolContext ctx = contextCache.get(symbol);
        if (ctx == null || !LocalDate.now(IST).equals(ctx.sessionDate)) {
            generateLevels(symbol);
            ctx = contextCache.get(symbol);
            if (ctx == null) return;
        }

        if ("BUY".equals(ctx.allowedSide)) {
            evaluateBuySide(symbol, ltp, ctx);
        } else if ("SELL".equals(ctx.allowedSide)) {
            evaluateSellSide(symbol, ltp, ctx);
        }
        // SIDEWAYS (NONE) -> stay quiet, no alerts or entries
    }

    private void evaluateBuySide(String symbol, BigDecimal ltp, SymbolContext ctx) {
        BigDecimal sup = ctx.strongSupport;
        BigDecimal res = ctx.strongResistance;
        BigDecimal buf = ctx.zoneBuffer != null ? ctx.zoneBuffer : computeZoneBuffer(null, ltp);

        BigDecimal pullbackBuy = sup != null ? sup.add(buf)      : null;
        BigDecimal invalidLow  = sup != null ? sup.subtract(buf) : null;
        BigDecimal breakoutBuy = res != null ? res.add(buf)      : null;

        // 1) Support broken -> invalidate longs, do not flip to SELL
        if (invalidLow != null && ltp.compareTo(invalidLow) < 0) {
            ctx.touchedSupportZone = false;
            String key = "INVALID_BUY_" + fmt(sup);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                sendAlert(symbol, "INVALIDATED",
                        symbol + " LTP " + fmt(ltp) + " broke Strong S " + fmt(sup)
                                + " (< " + fmt(invalidLow) + "). Stay out — no SELL in UP trend.");
            }
            return;
        }

        // 2) Inside Strong Support zone -> ARMED (wait for reclaim above S + buf)
        if (sup != null && ltp.compareTo(pullbackBuy) <= 0 && ltp.compareTo(invalidLow) >= 0) {
            ctx.touchedSupportZone = true;
            String key = "ARMED_BUY_" + fmt(sup);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                BigDecimal tgt = resolveTarget("BUY", pullbackBuy, invalidLow, res);
                sendAlert(symbol, "ARMED BUY",
                        symbol + " entered Strong S " + fmt(sup) + " (LTP " + fmt(ltp)
                                + "). BUY if LTP > " + fmt(pullbackBuy)
                                + " | SL " + fmt(invalidLow) + " | Target " + fmt(tgt));
            }
            return;
        }

        // 3) Pullback Reclaim BUY -> bounced back above S + buf after touching zone
        if (sup != null && ctx.touchedSupportZone
                && ltp.compareTo(pullbackBuy) > 0
                && ltp.compareTo(pullbackBuy.add(buf.multiply(BigDecimal.valueOf(3)))) <= 0) {
            ctx.touchedSupportZone = false;
            BigDecimal sl  = invalidLow;
            BigDecimal tgt = resolveTarget("BUY", ltp, sl, res);
            String key = "BUY_RECLAIM_" + fmt(sup);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                sendAlert(symbol, "BUY NOW (RECLAIM)",
                        symbol + " BUY @ " + fmt(ltp) + " (Reclaimed > " + fmt(pullbackBuy)
                                + ") | SL " + fmt(sl) + " | Target " + fmt(tgt));
                createOrderIfEligible(symbol, "BUY", ctx.supportEntity, ltp, sl, tgt);
            }
            return;
        }

        // 4) Breakout BUY -> crossed above Strong R + buf
        if (breakoutBuy != null
                && ltp.compareTo(breakoutBuy) > 0
                && ltp.compareTo(breakoutBuy.add(buf.multiply(BigDecimal.valueOf(3)))) <= 0) {
            BigDecimal sl  = res.subtract(buf);
            BigDecimal tgt = resolveTarget("BUY", ltp, sl, null);
            String key = "BUY_BREAKOUT_" + fmt(res);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                sendAlert(symbol, "BUY NOW (BREAKOUT)",
                        symbol + " BUY @ " + fmt(ltp) + " (Breakout > " + fmt(breakoutBuy)
                                + ") | SL " + fmt(sl) + " | Target " + fmt(tgt));
                createOrderIfEligible(symbol, "BUY", ctx.resistanceEntity, ltp, sl, tgt);
            }
        }
    }

    private void evaluateSellSide(String symbol, BigDecimal ltp, SymbolContext ctx) {
        BigDecimal sup = ctx.strongSupport;
        BigDecimal res = ctx.strongResistance;
        BigDecimal buf = ctx.zoneBuffer != null ? ctx.zoneBuffer : computeZoneBuffer(null, ltp);

        BigDecimal pullbackSell = res != null ? res.subtract(buf) : null;
        BigDecimal invalidHigh  = res != null ? res.add(buf)      : null;
        BigDecimal breakoutSell = sup != null ? sup.subtract(buf) : null;

        // 1) Resistance broken -> invalidate shorts, do not flip to BUY
        if (invalidHigh != null && ltp.compareTo(invalidHigh) > 0) {
            ctx.touchedResistanceZone = false;
            String key = "INVALID_SELL_" + fmt(res);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                sendAlert(symbol, "INVALIDATED",
                        symbol + " LTP " + fmt(ltp) + " broke Strong R " + fmt(res)
                                + " (> " + fmt(invalidHigh) + "). Stay out — no BUY in DOWN trend.");
            }
            return;
        }

        // 2) Inside Strong Resistance zone -> ARMED (wait for rejection below R - buf)
        if (res != null && ltp.compareTo(pullbackSell) >= 0 && ltp.compareTo(invalidHigh) <= 0) {
            ctx.touchedResistanceZone = true;
            String key = "ARMED_SELL_" + fmt(res);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                BigDecimal tgt = resolveTarget("SELL", pullbackSell, invalidHigh, sup);
                sendAlert(symbol, "ARMED SELL",
                        symbol + " entered Strong R " + fmt(res) + " (LTP " + fmt(ltp)
                                + "). SELL if LTP < " + fmt(pullbackSell)
                                + " | SL " + fmt(invalidHigh) + " | Target " + fmt(tgt));
            }
            return;
        }

        // 3) Pullback Rejection SELL -> rejected back below R - buf after touching zone
        if (res != null && ctx.touchedResistanceZone
                && ltp.compareTo(pullbackSell) < 0
                && ltp.compareTo(pullbackSell.subtract(buf.multiply(BigDecimal.valueOf(3)))) >= 0) {
            ctx.touchedResistanceZone = false;
            BigDecimal sl  = invalidHigh;
            BigDecimal tgt = resolveTarget("SELL", ltp, sl, sup);
            String key = "SELL_REJECT_" + fmt(res);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                sendAlert(symbol, "SELL NOW (REJECT)",
                        symbol + " SELL @ " + fmt(ltp) + " (Rejected < " + fmt(pullbackSell)
                                + ") | SL " + fmt(sl) + " | Target " + fmt(tgt));
                createOrderIfEligible(symbol, "SELL", ctx.resistanceEntity, ltp, sl, tgt);
            }
            return;
        }

        // 4) Breakdown SELL -> crossed below Strong S - buf
        if (breakoutSell != null
                && ltp.compareTo(breakoutSell) < 0
                && ltp.compareTo(breakoutSell.subtract(buf.multiply(BigDecimal.valueOf(3)))) >= 0) {
            BigDecimal sl  = sup.add(buf);
            BigDecimal tgt = resolveTarget("SELL", ltp, sl, null);
            String key = "SELL_BREAKDOWN_" + fmt(sup);
            if (ctx.canAlert(key)) {
                ctx.markAlerted(key);
                sendAlert(symbol, "SELL NOW (BREAKDOWN)",
                        symbol + " SELL @ " + fmt(ltp) + " (Breakdown < " + fmt(breakoutSell)
                                + ") | SL " + fmt(sl) + " | Target " + fmt(tgt));
                createOrderIfEligible(symbol, "SELL", ctx.supportEntity, ltp, sl, tgt);
            }
        }
    }

    // =========================================================
    // MONITOR OPEN TRADES & ORDER TRACKING
    // =========================================================
    private void monitorOpenTrades(String symbol, BigDecimal ltp) {
        List<Orders> openOrders = orderRepository.findOpenOrders(symbol, STRATEGY);

        for (Orders order : openOrders) {
            if (order.getPl() == null || order.getSl() == null) continue;

            boolean hitTarget;
            boolean hitSL;

            if ("BUY".equals(order.getSide())) {
                hitTarget = ltp.compareTo(order.getPl()) >= 0;
                hitSL     = ltp.compareTo(order.getSl()) <= 0;
            } else {
                hitTarget = ltp.compareTo(order.getPl()) <= 0;
                hitSL     = ltp.compareTo(order.getSl()) >= 0;
            }

            if (hitTarget) {
                closeOrder(order, ltp, "TARGET HIT");
            } else if (hitSL) {
                closeOrder(order, ltp, "SL HIT");
            }
        }
    }

    private void createOrderIfEligible(String symbol, String side, Level level,
                                       BigDecimal ltp, BigDecimal sl, BigDecimal target) {
        if (orderRepository.existsBySymbolAndNameAndStatus(symbol, STRATEGY, "OPEN")) {
            log.debug("[LEVEL] Trade already active for {}, alert sent without duplicate order", symbol);
            return;
        }

        if (level != null && level.getLastTradedAt() != null
                && level.getLastTradedAt().isAfter(LocalDateTime.now(IST).minusMinutes(LEVEL_COOLDOWN_MINS))) {
            log.debug("[LEVEL] Cooldown active for level {} on {}", level.getPrice(), symbol);
            return;
        }

        Orders order = new Orders();
        order.setSymbol(symbol);
        order.setStrike(level != null ? level.getPrice() : ltp);
        order.setSide(side);
        order.setAskPrice(ltp);
        order.setPl(target);
        order.setSl(sl);
        order.setName(STRATEGY);
        order.setStatus("OPEN");
        order.setActive(1);
        order.setCreatedOn(LocalDateTime.now(IST));
        orderRepository.save(order);

        if (level != null) {
            level.setLastTradedAt(LocalDateTime.now(IST));
            levelRepository.save(level);
        }

        log.info("[LEVEL] ORDER CREATED — {} {} @ {} | Target: {} SL: {}",
                side, symbol, fmt(ltp), fmt(target), fmt(sl));
    }

    private void closeOrder(Orders order, BigDecimal ltp, String reason) {
        order.setExitPrice(ltp);
        order.setClosedOn(LocalDateTime.now(IST));
        order.setStatus("CLOSED");

        BigDecimal pnl = "BUY".equals(order.getSide())
                ? ltp.subtract(order.getAskPrice())
                : order.getAskPrice().subtract(ltp);
        order.setPl(pnl);
        orderRepository.save(order);

        sendAlert(order.getSymbol(), reason,
                order.getSymbol() + " " + order.getSide() + " CLOSED (" + reason + ") | Entry "
                        + fmt(order.getAskPrice()) + " -> Exit " + fmt(ltp) + " | PnL " + fmt(pnl));
    }

    // =========================================================
    // ALERT DISPATCH (reuses generic TelegramService as-is)
    // =========================================================
    private void sendAlert(String symbol, String eventType, String message) {
        log.info("🚨 [ALERT][{}][{}] {}", symbol, eventType, message);

        // Read live from DB so toggling alert='Y'/'N' takes effect immediately
        Strategy levelStrategy = strategyRepo.findByName(STRATEGY);
        if (levelStrategy == null || !"Y".equalsIgnoreCase(levelStrategy.getAlert())) {
            log.debug("[LEVEL] Alert disabled in strategy table (alert={})",
                    levelStrategy != null ? levelStrategy.getAlert() : "null");
            return;
        }

        try {
            String upper = eventType != null ? eventType.toUpperCase() : "";
            String icon  = upper.startsWith("BUY")    ? "🟢"
                    : upper.startsWith("SELL")   ? "🔴"
                    : upper.startsWith("ARMED")  ? "🟡"
                    : upper.startsWith("TARGET") ? "✅"
                    : upper.startsWith("SL")     ? "❌"
                    : "⛔";

            String timeStr = LocalDateTime.now(IST).format(ALERT_TIME_FMT);

            String html = icon + " <b>" + escapeHtml(eventType) + " — " + escapeHtml(symbol) + "</b>\n"
                    + escapeHtml(message) + "\n"
                    + "<i>🕒 " + timeStr + " IST</i>";

            // Uses primary bot; swap to telegramService.sendToNewChat(html) for your secondary bot
            boolean sent = telegramService.sendMessage(html);
            log.info("[LEVEL] Telegram alert sent [{}][{}]: {}", symbol, eventType, sent);

            // Reuses Overload 2 of saveAlertIfEnabled(strategy, symbol, message, signalType, sent)
            telegramService.saveAlertIfEnabled(STRATEGY, symbol, message, mapSignalType(upper), sent);
        } catch (Exception e) {
            log.error("[LEVEL] Failed to send Telegram alert for {} {}: {}",
                    symbol, eventType, e.getMessage());
        }
    }

    private String mapSignalType(String upperEventType) {
        if (upperEventType.startsWith("BUY"))         return "BUY";
        if (upperEventType.startsWith("SELL"))        return "SELL";
        if (upperEventType.startsWith("ARMED"))       return "ARMED";
        if (upperEventType.startsWith("TARGET"))      return "TARGET";
        if (upperEventType.startsWith("SL"))          return "SL";
        if (upperEventType.startsWith("INVALIDATED")) return "INVALID";
        return "INFO";
    }

    private String escapeHtml(String text) {
        if (text == null) return "-";
        return text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    // =========================================================
    // HELPERS
    // =========================================================
    private ExchangeType resolveExchangeType(Strategy strategy, String symbol) {
        String ex = strategy.getExchange();
        if (ex != null && !ex.isBlank()) {
            return switch (ex.trim().toUpperCase()) {
                case "MCX" -> ExchangeType.MCX_FO;
                case "NSE" -> ExchangeType.NSE_CM;
                default    -> ExchangeType.NSE_FO;
            };
        }
        String sym = symbol != null ? symbol.toUpperCase() : "";
        return (sym.contains("CRUDE") || sym.contains("GOLD") || sym.contains("SILVER") || sym.contains("GAS"))
                ? ExchangeType.MCX_FO
                : ExchangeType.NSE_FO;
    }

    private BigDecimal resolveTarget(String side, BigDecimal entry, BigDecimal sl, BigDecimal oppositeZone) {
        BigDecimal risk = entry.subtract(sl).abs();
        BigDecimal minTargetDist = risk.multiply(MIN_RR);

        if ("BUY".equals(side)) {
            BigDecimal fallback = entry.add(minTargetDist);
            return (oppositeZone != null && oppositeZone.compareTo(fallback) >= 0) ? oppositeZone : fallback;
        } else {
            BigDecimal fallback = entry.subtract(minTargetDist);
            return (oppositeZone != null && oppositeZone.compareTo(fallback) <= 0) ? oppositeZone : fallback;
        }
    }

    private BigDecimal computeZoneBuffer(List<CandleDTO> candles, BigDecimal price) {
        if (price == null || price.signum() <= 0) return BigDecimal.valueOf(5);
        double atr = 0;
        if (candles != null && candles.size() > 1) {
            int n = candles.size();
            int p = Math.min(14, n - 1);
            double sum = 0;
            int valid = 0;
            for (int i = n - p; i < n; i++) {
                CandleDTO cur  = candles.get(i);
                CandleDTO prev = candles.get(i - 1);
                if (cur.getHigh() == null || cur.getLow() == null || prev.getClose() == null) continue;
                double h  = cur.getHigh().doubleValue();
                double l  = cur.getLow().doubleValue();
                double pc = prev.getClose().doubleValue();
                sum += Math.max(h - l, Math.max(Math.abs(h - pc), Math.abs(l - pc)));
                valid++;
            }
            if (valid > 0) atr = sum / valid;
        }
        BigDecimal raw = BigDecimal.valueOf(atr * 0.25);
        BigDecimal min = price.multiply(BigDecimal.valueOf(0.0005));
        BigDecimal max = price.multiply(BigDecimal.valueOf(0.0040));
        return raw.max(min).min(max).setScale(2, RoundingMode.HALF_UP);
    }

    private boolean samePrice(BigDecimal a, BigDecimal b) {
        if (a == null || b == null) return a == b;
        return a.subtract(b).abs().compareTo(MERGE_BUFFER) <= 0;
    }

    private String fmt(BigDecimal v) {
        return v == null ? "-" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
