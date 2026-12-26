package com.crumbs.trade.advisory;

import com.crumbs.trade.advisory.BrokerPositionMonitorService.RawBrokerPos;
import com.crumbs.trade.advisory.BrokerPositionMonitorService.Severity;
import com.crumbs.trade.broker.Zerodha;
import com.crumbs.trade.service.AngelOneService;
import com.crumbs.trade.utility.CycleUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.crumbs.trade.advisory.BrokerMonitorUtils.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class BrokerPositionSyncService {

    private static final int VANISHED_CONFIRM_CYCLES = 2;
    private static final long MIN_BLEED_SAMPLE_SECONDS = 60L;

    private static final Pattern ZERODHA_MONTHLY_OPT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(\\d+(?:\\.\\d+)?)(CE|PE)$");
    private static final Pattern ZERODHA_MONTHLY_FUT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([A-Z]{3})(FUT)$");
    private static final Pattern ZERODHA_WEEKLY_OPT =
            Pattern.compile("^([A-Z0-9&-]+?)(\\d{2})([1-9OND])(\\d{2})(\\d+(?:\\.\\d+)?)(CE|PE)$");

    private static final Map<String, String> MONTHS = Map.ofEntries(
            Map.entry("JAN", "01"), Map.entry("FEB", "02"), Map.entry("MAR", "03"),
            Map.entry("APR", "04"), Map.entry("MAY", "05"), Map.entry("JUN", "06"),
            Map.entry("JUL", "07"), Map.entry("AUG", "08"), Map.entry("SEP", "09"),
            Map.entry("OCT", "10"), Map.entry("NOV", "11"), Map.entry("DEC", "12")
    );

    public record SyncOutcome(Set<String> syncedBrokers, Map<String, Boolean> bleedEligibleByKey) {}

    private final AngelOneService angelOneService;
    private final Zerodha zerodha;
    private final AdvisoryLedgerRepository ledgerRepo;
    private final BrokerAlertService alertService;

    private final Map<String, Integer> missingCycleCounts = new ConcurrentHashMap<>();

    public SyncOutcome syncAllBrokers(LocalDateTime now,
                                      boolean nseActualOpen, boolean mcxActualOpen,
                                      boolean allowAutoCloseVanished, boolean ignoreHours) {
        Set<String> syncedBrokers = new HashSet<>();
        Map<String, Boolean> bleedEligibleByKey = new HashMap<>();

        // 1. Sync Angel One
        try {
            List<RawBrokerPos> angelRows = fetchAngelOneNetPositions();
            if (angelRows != null) {
                syncBroker(BROKER_ANGEL, angelRows, now, nseActualOpen, mcxActualOpen,
                        allowAutoCloseVanished, ignoreHours, bleedEligibleByKey);
                syncedBrokers.add(BROKER_ANGEL);
            }
        } catch (Exception e) {
            log.error("Angel One position sync failed (existing rows kept): {}", e.getMessage());
        }

        // 2. Sync Zerodha (isolated so Angel One continues if daily login is pending)
        try {
            if (!zerodha.isSessionValid()) {
                alertService.sendZerodhaLoginReminderOnce(now.toLocalDate());
            } else {
                List<RawBrokerPos> kiteRows = fetchZerodhaNetPositions();
                if (kiteRows != null) {
                    syncBroker(BROKER_KITE, kiteRows, now, nseActualOpen, mcxActualOpen,
                            allowAutoCloseVanished, ignoreHours, bleedEligibleByKey);
                    syncedBrokers.add(BROKER_KITE);
                }
            }
        } catch (Exception e) {
            log.error("Zerodha position sync failed (existing rows kept): {}", e.getMessage());
        }

        return new SyncOutcome(syncedBrokers, bleedEligibleByKey);
    }

    private List<RawBrokerPos> fetchAngelOneNetPositions() {
        JSONObject raw = angelOneService.getRawPositions();
        if (raw == null) return null; // null = API failure; preserve existing DB rows

        JSONArray data = raw.optJSONArray("data");
        List<RawBrokerPos> rows = new ArrayList<>();
        if (data == null) return rows;

        for (int i = 0; i < data.length(); i++) {
            JSONObject o = data.getJSONObject(i);
            String exch = o.optString("exchange", "").toUpperCase();
            String sym = o.optString("tradingsymbol", "").toUpperCase();
            String underlying = o.optString("symbolname", "").toUpperCase();
            if (underlying.isBlank()) underlying = sym.replace("-EQ", "");
            String prod = o.optString("producttype", "NRML").toUpperCase();
            String optType = o.optString("optiontype", "").toUpperCase();
            String inst = o.optString("instrumenttype", "").toUpperCase();

            String normType;
            if ("CE".equals(optType) || "PE".equals(optType)) {
                normType = optType;
            } else if (inst.contains("FUT") || sym.endsWith("FUT")) {
                normType = "FUT";
            } else {
                normType = "EQ";
            }

            BigDecimal strike = null;
            BigDecimal parsedStrike = parseBd(o.optString("strikeprice", "-1"));
            if (("CE".equals(normType) || "PE".equals(normType)) && parsedStrike.compareTo(BigDecimal.ZERO) > 0) {
                strike = parsedStrike.stripTrailingZeros();
            }

            int netQty = parseInt(o.optString("netqty", "0"));
            BigDecimal avg = parseBd(o.optString("avgnetprice", "0"));
            if (avg.compareTo(BigDecimal.ZERO) == 0 && netQty != 0) {
                avg = parseBd(netQty > 0 ? o.optString("buyavgprice", "0") : o.optString("sellavgprice", "0"));
            }
            BigDecimal ltp = parseBd(o.optString("ltp", "0"));
            String pnlStr = o.optString("pnl", "");
            BigDecimal pnl = pnlStr.isBlank() ? parseBd(o.optString("unrealised", "0")) : parseBd(pnlStr);
            int lotSize = Math.max(1, parseInt(o.optString("lotsize", "1")));
            String expiry = normalizeExpiry(o.optString("expirydate", ""));

            rows.add(new RawBrokerPos(BROKER_ANGEL, exch, sym, underlying, prod,
                    expiry, strike, normType, lotSize, netQty, avg, ltp, pnl));
        }
        return rows;
    }

    private List<RawBrokerPos> fetchZerodhaNetPositions() {
        List<Zerodha.Position> net = zerodha.getNetPositions();
        if (net == null) return null;

        List<RawBrokerPos> rows = new ArrayList<>();
        for (Zerodha.Position p : net) {
            String exch = p.exchange() != null ? p.exchange().toUpperCase() : "";
            String sym = p.tradingsymbol() != null ? p.tradingsymbol().toUpperCase() : "";
            String prod = p.product() != null ? p.product().toUpperCase() : "NRML";

            String underlying = sym.replace("-EQ", "");
            String expiry = "";
            BigDecimal strike = null;
            String normType = (exch.equals("NSE") || exch.equals("BSE")) ? "EQ" : "FUT";

            Matcher m = ZERODHA_MONTHLY_OPT.matcher(sym);
            if (m.matches() && MONTHS.containsKey(m.group(3))) {
                underlying = m.group(1);
                expiry = "20" + m.group(2) + "-" + MONTHS.get(m.group(3));
                strike = new BigDecimal(m.group(4)).stripTrailingZeros();
                normType = m.group(5);
            } else {
                m = ZERODHA_MONTHLY_FUT.matcher(sym);
                if (m.matches() && MONTHS.containsKey(m.group(3))) {
                    underlying = m.group(1);
                    expiry = "20" + m.group(2) + "-" + MONTHS.get(m.group(3));
                    normType = "FUT";
                } else {
                    m = ZERODHA_WEEKLY_OPT.matcher(sym);
                    if (m.matches()) {
                        underlying = m.group(1);
                        expiry = "20" + m.group(2) + "-" + weeklyMonthCode(m.group(3)) + "-" + m.group(4);
                        strike = new BigDecimal(m.group(5)).stripTrailingZeros();
                        normType = m.group(6);
                    }
                }
            }

            rows.add(new RawBrokerPos(
                    BROKER_KITE, exch, sym, underlying, prod, expiry, strike, normType,
                    1, p.quantity(),
                    BigDecimal.valueOf(p.averagePrice()).setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(p.lastPrice()).setScale(2, RoundingMode.HALF_UP),
                    BigDecimal.valueOf(p.pnl()).setScale(2, RoundingMode.HALF_UP)
            ));
        }
        return rows;
    }

    private void syncBroker(String broker, List<RawBrokerPos> netRows, LocalDateTime now,
                            boolean nseActualOpen, boolean mcxActualOpen,
                            boolean allowAutoCloseVanished, boolean ignoreHours,
                            Map<String, Boolean> bleedEligibleByKey) {
        List<AdvisoryLedger> dbOpen = ledgerRepo.findByBrokerAndSourceAndStatus(broker, SOURCE_BROKER, STATUS_OPEN);
        Map<String, AdvisoryLedger> dbByKey = dbOpen.stream()
                .collect(Collectors.toMap(BrokerMonitorUtils::rowKey, r -> r, (a, b) -> a));

        Map<String, RawBrokerPos> netByKey = netRows.stream()
                .collect(Collectors.toMap(RawBrokerPos::rowKey, r -> r, (a, b) -> b));

        List<AdvisoryLedger> toSave = new ArrayList<>();

        // Upsert open positions (netQty != 0)
        for (RawBrokerPos rp : netRows) {
            if (rp.netQty() == 0) continue;

            String key = rp.rowKey();
            missingCycleCounts.remove(key);

            String newSide = rp.netQty() > 0 ? "BUY" : "SELL";
            AdvisoryLedger row = dbByKey.get(key);

            // Detect intraday BUY <-> SELL reversal so entry OI, Greeks, and peak P&L reset cleanly
            if (row != null && row.getSide() != null && !newSide.equalsIgnoreCase(row.getSide())) {
                row.setStatus(STATUS_CLOSED);
                row.setActionTaken("SIDE_REVERSAL");
                row.setQuantity(0);
                row.setExitPremium(rp.ltp());
                row.setRealizedPnl(row.getUnrealizedPnl());
                row.setTimestamp(now);
                row.setHealthStatus(Severity.OK.name());
                row.setReasoning("Position reversed at broker (" + row.getSide() + " → " + newSide + ")");
                toSave.add(row);
                log.info("Closed reversed {} position: {} ({} → {})", broker, rp.tradingsymbol(), row.getSide(), newSide);
                row = null;
            }

            if (row == null) {
                CycleUtils.CycleBoundary cycle = CycleUtils.getCurrentCycleBoundary(now.toLocalDate());
                row = AdvisoryLedger.builder()
                        .source(SOURCE_BROKER)
                        .broker(broker)
                        .exchange(rp.exchange())
                        .tradingsymbol(rp.tradingsymbol())
                        .symbol(rp.underlying())
                        .product(rp.product())
                        .expiryDate(rp.expiryDate())
                        .recommendedStrike(rp.strike())
                        .optionType(("CE".equals(rp.instrumentType()) || "PE".equals(rp.instrumentType())) ? rp.instrumentType() : null)
                        .instrumentType(rp.instrumentType())
                        .lotSize(rp.lotSize())
                        .status(STATUS_OPEN)
                        .actionTaken("NEW_ENTRY")
                        .entryDate(now)
                        .timestamp(now)
                        .cycleStartDate(cycle.startDate())
                        .cycleEndDate(cycle.endDate())
                        .entryPremium(rp.avgPrice())
                        .peakPnl(rp.pnl().max(BigDecimal.ZERO))
                        .worstPnl(rp.pnl().min(BigDecimal.ZERO))
                        .prevPnl(null)
                        .consecutiveBleedCount(0)
                        .healthStatus(Severity.OK.name())
                        .isNewDay(true)
                        .build();
                bleedEligibleByKey.put(key, false);
                log.info("Tracking new {} position: {} ({} {})", broker, rp.tradingsymbol(), newSide, rp.netQty());
            } else {
                boolean enoughTimeElapsed = row.getTimestamp() == null
                        || Duration.between(row.getTimestamp(), now).getSeconds() >= MIN_BLEED_SAMPLE_SECONDS;
                boolean trackBleed = !ignoreHours || enoughTimeElapsed;
                bleedEligibleByKey.put(key, trackBleed);

                // Preserve prior cycle's P&L BEFORE updating to current P&L (skip on rapid manual /run bursts)
                if (trackBleed) {
                    row.setPrevPnl(row.getUnrealizedPnl());
                }
                row.setActionTaken("MAINTAIN");
                row.setEntryPremium(rp.avgPrice());
                if (row.getPeakPnl() == null || rp.pnl().compareTo(row.getPeakPnl()) > 0) row.setPeakPnl(rp.pnl());
                if (row.getWorstPnl() == null || rp.pnl().compareTo(row.getWorstPnl()) < 0) row.setWorstPnl(rp.pnl());
            }

            row.setSide(newSide);
            row.setQuantity(rp.netQty());
            row.setCurrentPremium(rp.ltp());
            row.setUnrealizedPnl(rp.pnl());
            row.setTimestamp(now);
            toSave.add(row);
        }

        // Mark CLOSED once broker netQty == 0 or contract vanishes for 2 consecutive cycles during real market hours
        for (AdvisoryLedger dbRow : dbOpen) {
            String key = rowKey(dbRow);
            RawBrokerPos netMatch = netByKey.get(key);
            boolean closedToday = (netMatch != null && netMatch.netQty() == 0);

            boolean vanished = false;
            if (netMatch == null) {
                if (allowAutoCloseVanished && isExchangeOpen(dbRow.getExchange(), nseActualOpen, mcxActualOpen)) {
                    int misses = missingCycleCounts.merge(key, 1, Integer::sum);
                    if (misses >= VANISHED_CONFIRM_CYCLES) {
                        vanished = true;
                    } else {
                        log.info("Broker position {} missing ({}/{} cycles); deferring auto-close",
                                dbRow.getTradingsymbol(), misses, VANISHED_CONFIRM_CYCLES);
                    }
                }
            } else {
                missingCycleCounts.remove(key);
            }

            if (closedToday || vanished) {
                missingCycleCounts.remove(key);
                BigDecimal finalPnl = closedToday ? netMatch.pnl() : dbRow.getUnrealizedPnl();
                BigDecimal exitLtp = closedToday ? netMatch.ltp() : dbRow.getCurrentPremium();
                dbRow.setStatus(STATUS_CLOSED);
                dbRow.setActionTaken("BROKER_EXIT");
                dbRow.setQuantity(0);
                dbRow.setExitPremium(exitLtp);
                dbRow.setRealizedPnl(finalPnl);
                dbRow.setTimestamp(now);
                dbRow.setHealthStatus(Severity.OK.name());
                dbRow.setReasoning("Closed at broker | Final " + formatSignedInr(finalPnl));
                toSave.add(dbRow);
                log.info("Closed {} position: {} | Final P&L {}", broker, dbRow.getTradingsymbol(), formatSignedInr(finalPnl));
            }
        }

        if (!toSave.isEmpty()) {
            ledgerRepo.saveAll(toSave);
        }
    }
}
