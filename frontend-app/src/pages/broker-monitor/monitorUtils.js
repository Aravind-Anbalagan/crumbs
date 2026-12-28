export const API_BASE = import.meta?.env?.VITE_API_BASE_URL || "";
export const MONITOR_API = `${API_BASE}/api/advisory/broker-monitor`;
export const EXIT_API = `${MONITOR_API}/exit`;
export const ZERODHA_LOGIN_URL = `${API_BASE}/api/zerodha/login`;
export const POLL_INTERVAL_MS = 30000;

export const BROKERS = [
    { key: "ZERODHA", label: "Zerodha Kite", shortCode: "KITE", accent: "zerodha" },
    { key: "ANGELONE", label: "Angel One SmartAPI", shortCode: "ANGEL", accent: "angel" },
];

export const RISK_CATEGORIES = [
    { key: "CRITICAL", label: "Critical", hint: "In Danger", cls: "crit" },
    { key: "ALERT", label: "Alert", hint: "Needs Attention", cls: "alert" },
    { key: "OK", label: "OK", hint: "Safer", cls: "ok" },
];

// ---------- Market Hours (IST) ----------

const getIstClock = (date = new Date()) => {
    const parts = new Intl.DateTimeFormat("en-GB", {
        timeZone: "Asia/Kolkata",
        weekday: "short",
        year: "numeric",
        month: "2-digit",
        day: "2-digit",
        hour: "2-digit",
        minute: "2-digit",
        hour12: false,
    }).formatToParts(date);
    const m = Object.fromEntries(parts.map((p) => [p.type, p.value]));
    const hour = Number(m.hour) === 24 ? 0 : Number(m.hour);
    return {
        weekday: m.weekday,
        isoDate: `${m.year}-${m.month}-${m.day}`,
        minutes: hour * 60 + Number(m.minute),
    };
};

const toMins = (str, fallback) => {
    if (!str) return fallback;
    const [h, m] = str.trim().split(":").map(Number);
    return Number.isNaN(h) || Number.isNaN(m) ? fallback : h * 60 + m;
};

export const isWindowOpenIST = (start, end, fbStart, fbEnd, now = new Date()) => {
    const c = getIstClock(now);
    if (c.weekday === "Sat" || c.weekday === "Sun") return false;
    return c.minutes >= toMins(start, fbStart) && c.minutes <= toMins(end, fbEnd);
};

export const getSegment = (exch) =>
    String(exch || "").toUpperCase().includes("MCX") ? "MCX" : "NSE";

export const computeDte = (exp) => {
    if (!exp || !/^\d{4}-\d{2}-\d{2}$/.test(exp)) return null;
    const t0 = new Date(`${getIstClock().isoDate}T00:00:00Z`).getTime();
    return Math.round((new Date(`${exp}T00:00:00Z`).getTime() - t0) / 86400000);
};

// ---------- Risk & Formatting Helpers ----------

export const toRiskCategory = (s = "OK") => {
    const u = s.toUpperCase();
    return u === "CRITICAL" ? "CRITICAL" : u === "WARNING" || u === "WATCH" ? "ALERT" : "OK";
};

export const categoryHint = (cat) =>
    cat === "CRITICAL" ? "In Danger" : cat === "ALERT" ? "Needs Attention" : "Safer";

export const healthRank = (s = "OK") =>
    ({ CRITICAL: 4, WARNING: 3, WATCH: 2 }[s.toUpperCase()] || 1);

const validNum = (v) => v !== null && v !== undefined && !Number.isNaN(Number(v));

export const formatINR = (val, showSign = false) => {
    if (!validNum(val)) return "—";
    const n = Number(val);
    const abs = Math.abs(n).toLocaleString("en-IN", {
        minimumFractionDigits: 2,
        maximumFractionDigits: 2,
    });
    return n < 0 ? `-₹${abs}` : showSign && n > 0 ? `+₹${abs}` : `₹${abs}`;
};

export const formatCompactINR = (val) => {
    if (!validNum(val)) return "—";
    const n = Number(val);
    const abs = Math.abs(n);
    const sign = n > 0 ? "+" : n < 0 ? "-" : "";
    if (abs >= 1e5) return `${sign}₹${(abs / 1e5).toFixed(2)}L`;
    if (abs >= 1e3) return `${sign}₹${(abs / 1e3).toFixed(1)}K`;
    return `${sign}₹${Math.round(abs)}`;
};

export const formatPrice = (val) => {
    if (!validNum(val)) return "—";
    const n = Number(val);
    return n.toLocaleString("en-IN", {
        minimumFractionDigits: Math.abs(n) >= 1000 ? 0 : 2,
        maximumFractionDigits: 2,
    });
};

export const formatSignedNum = (val, prefix = "") => {
    if (!validNum(val)) return "—";
    const n = Number(val);
    return `${n > 0 ? "+" : n < 0 ? "-" : ""}${prefix}${formatPrice(Math.abs(n))}`;
};

export const formatSignedPct = (pct, dec = 1) =>
    validNum(pct) ? `${Number(pct) > 0 ? "+" : ""}${Number(pct).toFixed(dec)}%` : "";

export const formatOI = (val, showSign = false) => {
    if (!validNum(val)) return "—";
    const n = Number(val);
    if (n === 0) return "0";
    const abs = Math.abs(n);
    const sign = n < 0 ? "-" : showSign && n > 0 ? "+" : "";
    if (abs >= 1e7) return `${sign}${(abs / 1e7).toFixed(2)}Cr`;
    if (abs >= 1e5) return `${sign}${(abs / 1e5).toFixed(2)}L`;
    if (abs >= 1e3) return `${sign}${(abs / 1e3).toFixed(1)}K`;
    return `${sign}${Math.round(abs)}`;
};

export const formatTime = (iso) => {
    if (!iso) return "—";
    const d = new Date(iso);
    return Number.isNaN(d.getTime())
        ? iso
        : d.toLocaleTimeString("en-IN", { hour: "2-digit", minute: "2-digit", second: "2-digit" });
};

export const formatDateTime = (iso) => {
    if (!iso) return "—";
    const d = new Date(iso);
    return Number.isNaN(d.getTime())
        ? iso
        : d.toLocaleString("en-IN", { day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" });
};

export const formatExpiryShort = (exp) => {
    if (!exp) return "";
    if (/^\d{4}-\d{2}-\d{2}$/.test(exp)) {
        const d = new Date(`${exp}T00:00:00`);
        return Number.isNaN(d.getTime())
            ? exp
            : d.toLocaleDateString("en-IN", { day: "2-digit", month: "short" });
    }
    if (/^\d{4}-\d{2}$/.test(exp)) {
        const [y, m] = exp.split("-");
        return new Date(Number(y), Number(m) - 1, 1).toLocaleDateString("en-IN", {
            month: "short",
            year: "2-digit",
        });
    }
    return exp;
};

export const calcDiff = (entry, curr) => {
    if (!validNum(entry) || !validNum(curr)) return { diff: null, pct: null };
    const e = Number(entry);
    const diff = Number(curr) - e;
    return { diff, pct: e !== 0 ? (diff / Math.abs(e)) * 100 : null };
};

export const parseSuggestion = (raw) => {
    if (!raw) return null;
    if (typeof raw === "object") return raw;
    try {
        return JSON.parse(raw);
    } catch {
        return null;
    }
};

export const cleanStrategyLabel = (label) =>
    label
        ? label
            .replace(/_/g, " ")
            .toLowerCase()
            .replace(/\b\w/g, (c) => c.toUpperCase())
            .replace(/\b(Ce|Pe|Fut)\b/g, (m) => m.toUpperCase())
        : "Position";

export const shortLegTag = (leg) =>
    `${leg.recommendedStrike != null ? Number(leg.recommendedStrike) : ""}${
        leg.optionType || leg.instrumentType || ""
    }`.trim() || leg.tradingsymbol;

const SIGNAL_RULES = [
    ["Wall:", "OI Wall", "danger"],
    ["Gamma:", "Gamma", "danger"],
    ["Loss:", "Loss/Bleed", "danger"],
    ["OI:", "OI Unwind", "warn"],
    ["ATR:", "ATR Zone", "warn"],
    ["Trend:", "Trend Flip", "warn"],
    ["Delta:", "High Δ", "warn"],
    ["Peak:", "Giveback", "info"],
    ["Net Peak:", "Giveback", "info"],
];

const extractSignalTags = (findings) => {
    const tags = [];
    const seen = new Set();
    for (const raw of findings) {
        const clean = raw.replace(/^\[[^\]]+\]\s*/, "");
        const match = SIGNAL_RULES.find(([prefix]) => clean.startsWith(prefix));
        if (match && !seen.has(match[1])) {
            seen.add(match[1]);
            tags.push({ label: match[1], tone: match[2] });
        }
    }
    return tags.slice(0, 3);
};

// ---------- Multi-Leg Strategy Grouping ----------

export function groupBrokerPositions(rawRows, viewMode) {
    const buckets = new Map();
    for (const row of rawRows) {
        const closeDay =
            viewMode === "CLOSED" && row.timestamp ? `|${String(row.timestamp).slice(0, 10)}` : "";
        const key = `${(row.broker || "").toUpperCase()}|${(
            row.symbol ||
            row.tradingsymbol ||
            ""
        ).toUpperCase()}|${row.expiryDate || "SPOT"}${closeDay}`;
        if (!buckets.has(key)) buckets.set(key, []);
        buckets.get(key).push(row);
    }

    return [...buckets.entries()].map(([groupKey, legs]) => {
        const sortedLegs = [...legs].sort(
            (a, b) =>
                (a.side === "SELL" ? 0 : 1) - (b.side === "SELL" ? 0 : 1) ||
                (a.optionType || a.instrumentType || "").localeCompare(
                    b.optionType || b.instrumentType || ""
                ) ||
                (Number(a.recommendedStrike) || 0) - (Number(b.recommendedStrike) || 0)
        );

        const isMulti = sortedLegs.length > 1;
        const primary = sortedLegs.find((l) => l.side === "SELL") || sortedLegs[0];
        const shortLegs = sortedLegs.filter((l) => l.side === "SELL");
        const longLegs = sortedLegs.filter((l) => l.side === "BUY");
        const shortCe = shortLegs.filter((l) => l.optionType === "CE");
        const shortPe = shortLegs.filter((l) => l.optionType === "PE");
        const longCe = longLegs.filter((l) => l.optionType === "CE");
        const longPe = longLegs.filter((l) => l.optionType === "PE");

        let strategyLabel = primary.strategyLabel || "UNCLASSIFIED";
        if (isMulti) {
            if (shortCe.length && shortPe.length && longCe.length && longPe.length) {
                strategyLabel = "IRON_CONDOR_OR_FLY";
            } else if (shortCe.length && shortPe.length && !longLegs.length) {
                strategyLabel =
                    Number(shortCe[0].recommendedStrike) === Number(shortPe[0].recommendedStrike)
                        ? "SHORT_STRADDLE"
                        : "SHORT_STRANGLE";
            } else if (longCe.length && longPe.length && !shortLegs.length) {
                strategyLabel =
                    Number(longCe[0].recommendedStrike) === Number(longPe[0].recommendedStrike)
                        ? "LONG_STRADDLE"
                        : "LONG_STRANGLE";
            } else {
                strategyLabel =
                    sortedLegs.find((l) => l.strategyLabel && l.strategyLabel !== "LONG_OPTION")
                        ?.strategyLabel || strategyLabel;
            }
        }

        const allBuy = sortedLegs.every((l) => l.side === "BUY");
        let netEntry = 0;
        let netLive = 0;
        for (const l of sortedLegs) {
            const sign = allBuy ? 1 : l.side === "SELL" ? 1 : -1;
            netEntry += sign * (Number(l.entryPremium) || 0);
            netLive += sign * (Number(viewMode === "OPEN" ? l.currentPremium : l.exitPremium) || 0);
        }
        const isNetSell = !allBuy && netEntry >= 0;
        const entryPremium = Math.abs(netEntry);
        const livePremium = isNetSell ? netLive : Math.abs(netLive);
        const priceDelta = calcDiff(entryPremium, livePremium);

        const netPnl = sortedLegs.reduce(
            (s, l) => s + (Number(viewMode === "OPEN" ? l.unrealizedPnl : l.realizedPnl) || 0),
            0
        );
        const worstHealth = sortedLegs.reduce(
            (w, l) => (healthRank(l.healthStatus) > healthRank(w) ? (l.healthStatus || "OK").toUpperCase() : w),
            "OK"
        );
        const pick = (f) =>
            sortedLegs.find((l) => l[f] !== null && l[f] !== undefined && l[f] !== "")?.[f] ?? null;

        const entrySpotPrice = pick("entrySpotPrice");
        const spotPrice = pick("spotPrice");
        const spotDelta = calcDiff(entrySpotPrice, spotPrice);

        const oiLegs = sortedLegs
            .filter((l) => l.entryStrikeOi != null || l.currentStrikeOi != null)
            .map((l) => {
                const d = calcDiff(l.entryStrikeOi, l.currentStrikeOi);
                return {
                    key: l.id || l.tradingsymbol,
                    tag: isMulti ? shortLegTag(l) : l.optionType || "OI",
                    entryOi: l.entryStrikeOi != null ? Number(l.entryStrikeOi) : null,
                    currentOi: l.currentStrikeOi != null ? Number(l.currentStrikeOi) : null,
                    diff: d.diff,
                    pct: l.oiChangePctVsEntry != null ? Number(l.oiChangePctVsEntry) : d.pct,
                };
            });

        const seen = new Set();
        const findings = [];
        for (const l of sortedLegs) {
            const txt = (l.reasoning || "").trim();
            if (!txt || txt.startsWith("Healthy")) continue;
            for (const part of txt.split("|").map((s) => s.trim()).filter(Boolean)) {
                if (!seen.has(part)) {
                    seen.add(part);
                    findings.push(isMulti ? `[${shortLegTag(l)}] ${part}` : part);
                }
            }
        }

        const strikeSummary = !isMulti
            ? primary.recommendedStrike != null
                ? `${Number(primary.recommendedStrike).toLocaleString("en-IN")} ${primary.optionType || ""}`.trim()
                : primary.instrumentType || "—"
            : strategyLabel.endsWith("STRADDLE")
                ? `${Number(primary.recommendedStrike).toLocaleString("en-IN")} CE+PE`
                : sortedLegs.map(shortLegTag).join(" · ");

        const qtys = [...new Set(sortedLegs.map((l) => Math.abs(l.quantity || 0)).filter(Boolean))];
        const sideQtyText = !isMulti
            ? `${primary.side || "—"}${Math.abs(primary.quantity || 0) > 0 ? ` ${Math.abs(primary.quantity)}` : ""}`
            : allBuy
                ? qtys.length === 1
                    ? `BUY ${qtys[0]}×${sortedLegs.length}`
                    : `BUY ${sortedLegs.length}L`
                : !longLegs.length
                    ? qtys.length === 1
                        ? `SELL ${qtys[0]}×${sortedLegs.length}`
                        : `SELL ${sortedLegs.length}L`
                    : qtys.length === 1
                        ? `NET ${isNetSell ? "SELL" : "BUY"} ${qtys[0]}`
                        : `${sortedLegs.length} LEGS`;

        const timestamps = sortedLegs.map((l) => l.timestamp).filter(Boolean).sort();

        return {
            groupKey,
            isMulti,
            legs: sortedLegs,
            broker: (primary.broker || "").toUpperCase(),
            exchange: (primary.exchange || "").toUpperCase(),
            segment: getSegment(primary.exchange),
            product: primary.product,
            symbol: primary.symbol || primary.tradingsymbol,
            expiryDate: primary.expiryDate,
            dte: computeDte(primary.expiryDate),
            strikeSummary,
            sideQtyText,
            isNetSell,
            strikePins: sortedLegs
                .filter((l) => l.recommendedStrike != null)
                .map((l) => ({
                    strike: Number(l.recommendedStrike),
                    side: l.side || "SELL",
                    label: shortLegTag(l),
                })),
            hedged: sortedLegs.every((l) => l.hedged === true),
            strategyLabel,
            healthStatus: worstHealth,
            riskCategory: toRiskCategory(worstHealth),
            entryDate: sortedLegs.map((l) => l.entryDate).filter(Boolean).sort()[0] || primary.entryDate,
            timestamp: timestamps[timestamps.length - 1] || primary.timestamp,
            entryPremium,
            livePremium,
            priceDiff: priceDelta.diff,
            priceDiffPct: priceDelta.pct,
            entrySpotPrice,
            spotPrice,
            spotDiff: spotDelta.diff,
            spotDiffPct: spotDelta.pct,
            oiLegs,
            worstOiChangePct: oiLegs.reduce(
                (min, i) => (i.pct == null ? min : min == null ? i.pct : Math.min(min, i.pct)),
                null
            ),
            dailyTrend: pick("dailyTrend"),
            atr14: pick("atr14"),
            putWallStrike: pick("putWallStrike"),
            putWallOi: pick("putWallOi"),
            callWallStrike: pick("callWallStrike"),
            callWallOi: pick("callWallOi"),
            expiryHighAnchor: pick("expiryHighAnchor"),
            expiryLowAnchor: pick("expiryLowAnchor"),
            netPnl,
            consecutiveBleedCount: Math.max(0, ...sortedLegs.map((l) => Number(l.consecutiveBleedCount) || 0)),
            findings,
            signalTags: extractSignalTags(findings),
            parsedSuggestion: parseSuggestion(sortedLegs.find((l) => parseSuggestion(l.suggestion))?.suggestion),
        };
    });
}
