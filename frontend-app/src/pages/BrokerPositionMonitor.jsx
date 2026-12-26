import React, { useState, useEffect, useCallback, useMemo, useRef } from "react";
import { useOutletContext } from "react-router-dom";
import "./BrokerPositionMonitor.css";

const API_BASE = import.meta?.env?.VITE_API_BASE_URL || "";
const MONITOR_API = `${API_BASE}/api/advisory/broker-monitor`;
const ZERODHA_LOGIN_URL = `${API_BASE}/api/zerodha/login`;
const POLL_INTERVAL_MS = 30000;

const BROKERS = [
  {
    key: "ZERODHA",
    label: "Zerodha Kite",
    shortCode: "KITE",
    accent: "zerodha",
  },
  {
    key: "ANGELONE",
    label: "Angel One SmartAPI",
    shortCode: "ANGEL",
    accent: "angel",
  },
];

const RISK_CATEGORIES = [
  { key: "CRITICAL", label: "Critical", hint: "In Danger", cls: "crit" },
  { key: "ALERT", label: "Alert", hint: "Needs Attention", cls: "alert" },
  { key: "OK", label: "OK", hint: "Safer", cls: "ok" },
];

// ---------- Market Hours Helpers (IST) ----------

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

  const map = Object.fromEntries(parts.map((p) => [p.type, p.value]));
  const hour = Number(map.hour) === 24 ? 0 : Number(map.hour);
  const minute = Number(map.minute);
  return {
    weekday: map.weekday,
    isoDate: `${map.year}-${map.month}-${map.day}`,
    minutes: hour * 60 + minute,
  };
};

const parseHHMM = (str, fallbackMinutes) => {
  if (!str || typeof str !== "string") return fallbackMinutes;
  const [h, m] = str.trim().split(":").map(Number);
  if (Number.isNaN(h) || Number.isNaN(m)) return fallbackMinutes;
  return h * 60 + m;
};

const isWindowOpenIST = (startStr, endStr, fallbackStart, fallbackEnd, now = new Date()) => {
  const clock = getIstClock(now);
  if (clock.weekday === "Sat" || clock.weekday === "Sun") return false;
  const start = parseHHMM(startStr, fallbackStart);
  const end = parseHHMM(endStr, fallbackEnd);
  return clock.minutes >= start && clock.minutes <= end;
};

const isMcxExchange = (exchange) =>
    String(exchange || "").toUpperCase().includes("MCX");

const getExchangeSegment = (exchange) =>
    isMcxExchange(exchange) ? "MCX" : "NSE";

const computeDte = (expiryStr) => {
  if (!expiryStr || !/^\d{4}-\d{2}-\d{2}$/.test(expiryStr)) return null;
  const todayIso = getIstClock().isoDate;
  const t0 = new Date(`${todayIso}T00:00:00Z`).getTime();
  const t1 = new Date(`${expiryStr}T00:00:00Z`).getTime();
  return Math.round((t1 - t0) / 86400000);
};

// ---------- Formatting & Risk Helpers ----------

const toRiskCategory = (status) => {
  const s = (status || "OK").toUpperCase();
  if (s === "CRITICAL") return "CRITICAL";
  if (s === "WARNING" || s === "WATCH") return "ALERT";
  return "OK";
};

const categoryHint = (cat) => {
  if (cat === "CRITICAL") return "In Danger";
  if (cat === "ALERT") return "Needs Attention";
  return "Safer";
};

const healthRank = (status) => {
  switch ((status || "OK").toUpperCase()) {
    case "CRITICAL": return 4;
    case "WARNING": return 3;
    case "WATCH": return 2;
    default: return 1;
  }
};

const formatINR = (val, showSign = false) => {
  if (val === null || val === undefined || Number.isNaN(Number(val))) return "—";
  const num = Number(val);
  const abs = Math.abs(num).toLocaleString("en-IN", {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  });
  if (num < 0) return `-₹${abs}`;
  if (showSign && num > 0) return `+₹${abs}`;
  return `₹${abs}`;
};

const formatCompactINR = (val) => {
  if (val === null || val === undefined || Number.isNaN(Number(val))) return "—";
  const num = Number(val);
  const sign = num > 0 ? "+" : num < 0 ? "-" : "";
  const abs = Math.abs(num);
  if (abs >= 1e5) return `${sign}₹${(abs / 1e5).toFixed(2)}L`;
  if (abs >= 1e3) return `${sign}₹${(abs / 1e3).toFixed(1)}K`;
  return `${sign}₹${Math.round(abs)}`;
};

const formatPrice = (val) => {
  if (val === null || val === undefined || Number.isNaN(Number(val))) return "—";
  const num = Number(val);
  return num.toLocaleString("en-IN", {
    minimumFractionDigits: Math.abs(num) >= 1000 ? 0 : 2,
    maximumFractionDigits: 2,
  });
};

const formatSignedNum = (val, prefix = "") => {
  if (val === null || val === undefined || Number.isNaN(Number(val))) return "—";
  const num = Number(val);
  const sign = num > 0 ? "+" : num < 0 ? "-" : "";
  const abs = Math.abs(num).toLocaleString("en-IN", {
    minimumFractionDigits: Math.abs(num) >= 1000 ? 0 : 2,
    maximumFractionDigits: 2,
  });
  return `${sign}${prefix}${abs}`;
};

const formatSignedPct = (pct, decimals = 1) => {
  if (pct === null || pct === undefined || Number.isNaN(Number(pct))) return "";
  const num = Number(pct);
  return `${num > 0 ? "+" : ""}${num.toFixed(decimals)}%`;
};

const formatOI = (val, showSign = false) => {
  if (val === null || val === undefined || Number.isNaN(Number(val))) return "—";
  const num = Number(val);
  if (num === 0) return "0";
  const sign = num < 0 ? "-" : showSign && num > 0 ? "+" : "";
  const abs = Math.abs(num);
  if (abs >= 1e7) return `${sign}${(abs / 1e7).toFixed(2)}Cr`;
  if (abs >= 1e5) return `${sign}${(abs / 1e5).toFixed(2)}L`;
  if (abs >= 1e3) return `${sign}${(abs / 1e3).toFixed(1)}K`;
  return `${sign}${Math.round(abs)}`;
};

const formatTime = (iso) => {
  if (!iso) return "—";
  try {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleTimeString("en-IN", {
      hour: "2-digit",
      minute: "2-digit",
      second: "2-digit",
    });
  } catch {
    return "—";
  }
};

const formatDateTime = (iso) => {
  if (!iso) return "—";
  try {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString("en-IN", {
      day: "2-digit",
      month: "short",
      hour: "2-digit",
      minute: "2-digit",
    });
  } catch {
    return "—";
  }
};

const formatExpiryShort = (exp) => {
  if (!exp) return "";
  if (/^\d{4}-\d{2}-\d{2}$/.test(exp)) {
    const d = new Date(`${exp}T00:00:00`);
    if (!Number.isNaN(d.getTime())) {
      return d.toLocaleDateString("en-IN", { day: "2-digit", month: "short" });
    }
  }
  if (/^\d{4}-\d{2}$/.test(exp)) {
    const [y, m] = exp.split("-");
    const d = new Date(Number(y), Number(m) - 1, 1);
    return d.toLocaleDateString("en-IN", { month: "short", year: "2-digit" });
  }
  return exp;
};

const calcDiff = (entry, current) => {
  if (entry === null || entry === undefined || current === null || current === undefined) {
    return { diff: null, pct: null };
  }
  const e = Number(entry);
  const c = Number(current);
  if (Number.isNaN(e) || Number.isNaN(c)) return { diff: null, pct: null };
  const diff = c - e;
  const pct = e !== 0 ? (diff / Math.abs(e)) * 100 : null;
  return { diff, pct };
};

const parseSuggestion = (raw) => {
  if (!raw) return null;
  if (typeof raw === "object") return raw;
  try {
    return JSON.parse(raw);
  } catch {
    return null;
  }
};

const cleanStrategyLabel = (label) => {
  if (!label) return "Position";
  return label
      .replace(/_/g, " ")
      .toLowerCase()
      .replace(/\b\w/g, (c) => c.toUpperCase())
      .replace(/\b(Ce|Pe|Fut)\b/g, (m) => m.toUpperCase());
};

const shortLegTag = (leg) => {
  const strike = leg.recommendedStrike != null ? Number(leg.recommendedStrike) : "";
  const type = leg.optionType || leg.instrumentType || "";
  return `${strike}${type}`.trim() || leg.tradingsymbol;
};

const extractSignalTags = (findings) => {
  const tags = [];
  const seen = new Set();
  const add = (label, tone) => {
    if (!seen.has(label)) {
      seen.add(label);
      tags.push({ label, tone });
    }
  };

  for (const raw of findings) {
    const clean = raw.replace(/^\[[^\]]+\]\s*/, "");
    if (clean.startsWith("Wall:")) add("OI Wall", "danger");
    else if (clean.startsWith("Gamma:")) add("Gamma", "danger");
    else if (clean.startsWith("Loss:")) add("Loss/Bleed", "danger");
    else if (clean.startsWith("OI:")) add("OI Unwind", "warn");
    else if (clean.startsWith("ATR:")) add("ATR Zone", "warn");
    else if (clean.startsWith("Trend:")) add("Trend Flip", "warn");
    else if (clean.startsWith("Delta:")) add("High Δ", "warn");
    else if (clean.startsWith("Peak:") || clean.startsWith("Net Peak:")) add("Giveback", "info");
  }
  return tags.slice(0, 3);
};

// ---------- Multi-Leg Strategy Grouping (Short Strangles, Straddles, Spreads, Condors) ----------

function groupBrokerPositions(rawRows, viewMode) {
  const buckets = new Map();

  for (const row of rawRows) {
    const broker = (row.broker || "").toUpperCase();
    const symbol = (row.symbol || row.tradingsymbol || "").toUpperCase();
    const expiry = row.expiryDate || "SPOT";
    const closeDay =
        viewMode === "CLOSED" && row.timestamp
            ? String(row.timestamp).slice(0, 10)
            : "";
    const key = `${broker}|${symbol}|${expiry}${closeDay ? `|${closeDay}` : ""}`;

    if (!buckets.has(key)) buckets.set(key, []);
    buckets.get(key).push(row);
  }

  const grouped = [];

  for (const [groupKey, legs] of buckets.entries()) {
    const sortedLegs = [...legs].sort((a, b) => {
      const sA = a.side === "SELL" ? 0 : 1;
      const sB = b.side === "SELL" ? 0 : 1;
      if (sA !== sB) return sA - sB;
      const tA = a.optionType || a.instrumentType || "";
      const tB = b.optionType || b.instrumentType || "";
      if (tA !== tB) return tA.localeCompare(tB);
      return (Number(a.recommendedStrike) || 0) - (Number(b.recommendedStrike) || 0);
    });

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
        const same = Number(shortCe[0].recommendedStrike) === Number(shortPe[0].recommendedStrike);
        strategyLabel = same ? "SHORT_STRADDLE" : "SHORT_STRANGLE";
      } else if (longCe.length && longPe.length && !shortLegs.length) {
        const same = Number(longCe[0].recommendedStrike) === Number(longPe[0].recommendedStrike);
        strategyLabel = same ? "LONG_STRADDLE" : "LONG_STRANGLE";
      } else {
        const nonLong = sortedLegs.find((l) => l.strategyLabel && l.strategyLabel !== "LONG_OPTION");
        if (nonLong) strategyLabel = nonLong.strategyLabel;
      }
    }

    const hedged = sortedLegs.every((l) => l.hedged === true);

    // Net entry & live premiums
    const allBuy = sortedLegs.every((l) => l.side === "BUY");
    let netEntry = 0;
    let netLive = 0;
    for (const l of sortedLegs) {
      const ePx = Number(l.entryPremium) || 0;
      const cPx = Number(viewMode === "OPEN" ? l.currentPremium : l.exitPremium) || 0;
      if (allBuy) {
        netEntry += ePx;
        netLive += cPx;
      } else {
        const sign = l.side === "SELL" ? 1 : -1;
        netEntry += sign * ePx;
        netLive += sign * cPx;
      }
    }
    const isNetSell = !allBuy && netEntry >= 0;
    const entryPremium = Math.abs(netEntry);
    const livePremium = isNetSell ? netLive : Math.abs(netLive);
    const priceDelta = calcDiff(entryPremium, livePremium);

    const netPnl = sortedLegs.reduce(
        (acc, l) => acc + (Number(viewMode === "OPEN" ? l.unrealizedPnl : l.realizedPnl) || 0),
        0
    );
    const maxBleed = Math.max(0, ...sortedLegs.map((l) => Number(l.consecutiveBleedCount) || 0));

    let worstHealth = "OK";
    for (const l of sortedLegs) {
      const h = (l.healthStatus || "OK").toUpperCase();
      if (healthRank(h) > healthRank(worstHealth)) worstHealth = h;
    }
    const riskCategory = toRiskCategory(worstHealth);

    const entryDates = sortedLegs.map((l) => l.entryDate).filter(Boolean).sort();
    const timestamps = sortedLegs.map((l) => l.timestamp).filter(Boolean).sort();
    const maxDays = Math.max(0, ...sortedLegs.map((l) => Number(l.daysInPosition) || 0));

    const pick = (field) => {
      for (const l of sortedLegs) {
        if (l[field] !== null && l[field] !== undefined && l[field] !== "") return l[field];
      }
      return null;
    };

    const entrySpotPrice = pick("entrySpotPrice");
    const spotPrice = pick("spotPrice");
    const spotDelta = calcDiff(entrySpotPrice, spotPrice);

    // Strikes list for plotting on the OI Walls vs Spot rail
    const strikePins = sortedLegs
        .filter((l) => l.recommendedStrike != null)
        .map((l) => ({
          strike: Number(l.recommendedStrike),
          optType: l.optionType || l.instrumentType || "",
          side: l.side || "SELL",
          label: shortLegTag(l),
        }));

    // Per-leg OI items for visual OI tracks
    const oiLegs = sortedLegs
        .filter((l) => l.entryStrikeOi != null || l.currentStrikeOi != null)
        .map((l) => {
          const d = calcDiff(l.entryStrikeOi, l.currentStrikeOi);
          const pct =
              l.oiChangePctVsEntry != null ? Number(l.oiChangePctVsEntry) : d.pct;
          return {
            key: l.id || l.tradingsymbol,
            tag: isMulti ? shortLegTag(l) : l.optionType || "OI",
            entryOi: l.entryStrikeOi != null ? Number(l.entryStrikeOi) : null,
            currentOi: l.currentStrikeOi != null ? Number(l.currentStrikeOi) : null,
            diff: d.diff,
            pct,
          };
        });

    const worstOiChangePct = oiLegs.reduce((min, item) => {
      if (item.pct === null || Number.isNaN(item.pct)) return min;
      return min === null ? item.pct : Math.min(min, item.pct);
    }, null);

    // Deduplicated advisory findings across legs
    const seenReasons = new Set();
    const combinedFindings = [];
    for (const l of sortedLegs) {
      const text = (l.reasoning || "").trim();
      if (!text || text.startsWith("Healthy")) continue;
      for (const part of text.split("|").map((s) => s.trim()).filter(Boolean)) {
        if (!seenReasons.has(part)) {
          seenReasons.add(part);
          combinedFindings.push(isMulti ? `[${shortLegTag(l)}] ${part}` : part);
        }
      }
    }

    // Strike summary text
    let strikeSummary = "—";
    if (!isMulti) {
      strikeSummary =
          primary.recommendedStrike != null
              ? `${Number(primary.recommendedStrike).toLocaleString("en-IN")} ${primary.optionType || ""}`.trim()
              : primary.instrumentType || "—";
    } else if (strategyLabel === "SHORT_STRADDLE" || strategyLabel === "LONG_STRADDLE") {
      strikeSummary = `${Number(primary.recommendedStrike).toLocaleString("en-IN")} CE+PE`;
    } else {
      strikeSummary = sortedLegs.map(shortLegTag).join(" · ");
    }

    const instrumentTypes = [
      ...new Set(sortedLegs.map((l) => l.optionType || l.instrumentType || "EQ")),
    ];
    const typeCode =
        instrumentTypes.length === 1 ? instrumentTypes[0] : instrumentTypes.join("+");

    const uniqueQtys = [
      ...new Set(sortedLegs.map((l) => Math.abs(l.quantity || 0)).filter(Boolean)),
    ];
    let sideQtyText;
    if (!isMulti) {
      const q = Math.abs(primary.quantity || 0);
      sideQtyText = `${primary.side || "—"}${q > 0 ? ` ${q}` : ""}`;
    } else if (allBuy) {
      sideQtyText =
          uniqueQtys.length === 1 ? `BUY ${uniqueQtys[0]}×${sortedLegs.length}` : `BUY ${sortedLegs.length}L`;
    } else if (longLegs.length === 0) {
      sideQtyText =
          uniqueQtys.length === 1 ? `SELL ${uniqueQtys[0]}×${sortedLegs.length}` : `SELL ${sortedLegs.length}L`;
    } else {
      sideQtyText =
          uniqueQtys.length === 1
              ? `NET ${isNetSell ? "SELL" : "BUY"} ${uniqueQtys[0]}`
              : `${sortedLegs.length} LEGS`;
    }

    const firstSuggestion =
        sortedLegs.map((l) => l.suggestion).find((s) => Boolean(parseSuggestion(s))) || null;

    grouped.push({
      groupKey,
      isMulti,
      legs: sortedLegs,
      broker: (primary.broker || "").toUpperCase(),
      exchange: (primary.exchange || "").toUpperCase(),
      segment: getExchangeSegment(primary.exchange),
      product: primary.product,
      symbol: primary.symbol || primary.tradingsymbol,
      tradingsymbol: primary.tradingsymbol,
      expiryDate: primary.expiryDate,
      dte: computeDte(primary.expiryDate),
      strikeSummary,
      strikePins,
      typeCode,
      sideQtyText,
      isNetSell,
      hedged,
      strategyLabel,
      healthStatus: worstHealth,
      riskCategory,
      entryDate: entryDates[0] || primary.entryDate,
      timestamp: timestamps[timestamps.length - 1] || primary.timestamp,
      daysInPosition: maxDays || primary.daysInPosition,
      entryPremium,
      livePremium,
      priceDiff: priceDelta.diff,
      priceDiffPct: priceDelta.pct,
      entrySpotPrice,
      spotPrice,
      spotDiff: spotDelta.diff,
      spotDiffPct: spotDelta.pct,
      oiLegs,
      worstOiChangePct,
      dailyTrend: pick("dailyTrend"),
      atr14: pick("atr14"),
      putWallStrike: pick("putWallStrike"),
      putWallOi: pick("putWallOi"),
      callWallStrike: pick("callWallStrike"),
      callWallOi: pick("callWallOi"),
      expiryHighAnchor: pick("expiryHighAnchor"),
      expiryLowAnchor: pick("expiryLowAnchor"),
      netPnl,
      peakPnl: isMulti ? null : primary.peakPnl,
      worstPnl: isMulti ? null : primary.worstPnl,
      consecutiveBleedCount: maxBleed,
      findings: combinedFindings,
      signalTags: extractSignalTags(combinedFindings),
      parsedSuggestion: parseSuggestion(firstSuggestion),
    });
  }

  return grouped;
}

// ---------- Visual Track 1: Price Journey (Entered Here -> Now Here) ----------

function PriceJourneyTrack({ entry, current, diffPct, isNetSell, isMulti }) {
  if (entry === null || entry === undefined || current === null || current === undefined) {
    return <span className="bpm-muted">—</span>;
  }

  const pct = diffPct ?? 0;
  const favorable = isNetSell ? pct <= 0 : pct >= 0;
  const tone = pct === 0 ? "neutral" : favorable ? "pos" : "neg";

  // Center baseline = Entry (50%). Bar extends right if price rose, left if price dropped.
  const span = Math.min(44, Math.max(pct === 0 ? 0 : 8, Math.abs(pct) * 0.45));
  const nowPos = pct >= 0 ? 50 + span : 50 - span;
  const fillLeft = Math.min(50, nowPos);
  const fillWidth = Math.abs(nowPos - 50);

  return (
      <div className="bpm-journey">
        <div className="bpm-j-top bpm-num">
        <span className="bpm-j-entry">
          {isMulti ? "Net " : ""}₹{formatPrice(entry)}
        </span>
          <span className={`bpm-j-pct bpm-tone-${tone}`}>
          {formatSignedPct(pct)}
        </span>
          <strong className="bpm-j-now">₹{formatPrice(current)}</strong>
        </div>
        <div className="bpm-j-rail">
          <div className="bpm-j-midline" />
          {fillWidth > 0 && (
              <div
                  className={`bpm-j-fill bpm-fill-${tone}`}
                  style={{ left: `${fillLeft}%`, width: `${fillWidth}%` }}
              />
          )}
          <span className="bpm-j-dot-entry" style={{ left: "50%" }} />
          <span className={`bpm-j-dot-now bpm-dot-${tone}`} style={{ left: `${nowPos}%` }} />
        </div>
      </div>
  );
}

// ---------- Visual Track 2: OI Journey (Entered Here -> Now Here) ----------

function OiJourneyTrack({ oiLegs }) {
  if (!oiLegs || oiLegs.length === 0) {
    return <span className="bpm-muted">—</span>;
  }

  return (
      <div className="bpm-oi-stack">
        {oiLegs.slice(0, 2).map((leg) => {
          const pct = leg.pct ?? 0;
          const ratio =
              leg.entryOi && leg.currentOi != null && leg.entryOi > 0
                  ? leg.currentOi / leg.entryOi
                  : 1 + pct / 100;

          // Entry baseline sits at 65% of the bar so build-ups up to +50% visually grow past it
          const entryMarkPct = 65;
          const currBarPct = Math.max(4, Math.min(100, ratio * entryMarkPct));
          const tone =
              pct <= -30 ? "neg" : pct <= -12 ? "warn" : pct >= 15 ? "pos" : "neutral";

          return (
              <div key={leg.key} className="bpm-journey bpm-journey-compact">
                <div className="bpm-j-top bpm-num">
              <span className="bpm-j-entry">
                {oiLegs.length > 1 && <em className="bpm-oi-tag">{leg.tag}</em>}
                {formatOI(leg.entryOi)}
              </span>
                  <span className={`bpm-j-pct bpm-tone-${tone}`}>
                {leg.pct !== null ? formatSignedPct(leg.pct, 0) : "—"}
              </span>
                  <strong className="bpm-j-now">{formatOI(leg.currentOi)}</strong>
                </div>
                <div className="bpm-oi-rail">
                  <div
                      className={`bpm-oi-fill bpm-fill-${tone}`}
                      style={{ width: `${currBarPct}%` }}
                  />
                  {currBarPct < entryMarkPct && (
                      <div
                          className="bpm-oi-lost"
                          style={{
                            left: `${currBarPct}%`,
                            width: `${entryMarkPct - currBarPct}%`,
                          }}
                      />
                  )}
                  <span className="bpm-oi-entry-tick" style={{ left: `${entryMarkPct}%` }} />
                </div>
              </div>
          );
        })}
      </div>
  );
}

// ---------- Visual Track 3: OI Walls vs Spot (Entry -> Now) & Your Strike ----------

function SpotWallsVisual({
                           entrySpot,
                           currentSpot,
                           spotDiffPct,
                           putWall,
                           putWallOi,
                           callWall,
                           callWallOi,
                           strikePins,
                           dailyTrend,
                           large = false,
                         }) {
  const sp = currentSpot != null ? Number(currentSpot) : null;
  const ep = entrySpot != null ? Number(entrySpot) : null;
  const pw = putWall != null ? Number(putWall) : null;
  const cw = callWall != null ? Number(callWall) : null;

  const points = [sp, ep, pw, cw, ...(strikePins || []).map((p) => p.strike)].filter(
      (v) => v !== null && !Number.isNaN(v) && v > 0
  );

  if (points.length === 0) {
    return <span className="bpm-muted">—</span>;
  }

  let minV = Math.min(...points);
  let maxV = Math.max(...points);
  if (maxV - minV < (sp || minV) * 0.01) {
    const pad = (sp || minV) * 0.015;
    minV -= pad;
    maxV += pad;
  } else {
    const pad = (maxV - minV) * 0.1;
    minV -= pad;
    maxV += pad;
  }

  const toPct = (v) => Math.max(3, Math.min(97, ((v - minV) / (maxV - minV)) * 100));

  const pwPct = pw !== null ? toPct(pw) : null;
  const cwPct = cw !== null ? toPct(cw) : null;
  const epPct = ep !== null ? toPct(ep) : null;
  const spPct = sp !== null ? toPct(sp) : null;

  const spotUp = ep !== null && sp !== null ? sp >= ep : true;
  const trailLeft = epPct !== null && spPct !== null ? Math.min(epPct, spPct) : null;
  const trailWidth = epPct !== null && spPct !== null ? Math.abs(spPct - epPct) : 0;

  return (
      <div className={`bpm-wall-viz ${large ? "is-large" : ""}`}>
        {/* Top Spot Entry -> Now readout */}
        <div className="bpm-wv-top bpm-num">
          <span className="bpm-j-entry">{ep !== null ? formatPrice(ep) : "—"}</span>
          <span className="bpm-wv-arrow">→</span>
          <strong className="bpm-j-now">{sp !== null ? formatPrice(sp) : "—"}</strong>
          {spotDiffPct !== null && (
              <span className={`bpm-j-pct ${spotDiffPct >= 0 ? "bpm-tone-pos" : "bpm-tone-neg"}`}>
            {formatSignedPct(spotDiffPct)}
          </span>
          )}
          {dailyTrend && dailyTrend !== "UNKNOWN" && (
              <span className={`bpm-trend-pill bpm-trend-${dailyTrend.toUpperCase()}`}>
            {dailyTrend === "BULLISH" ? "▲" : dailyTrend === "BEARISH" ? "▼" : "◆"}
                {large ? ` ${dailyTrend}` : ""}
          </span>
          )}
        </div>

        {/* Horizontal Range Track: Put Wall --- Entry Spot ---> Current Spot --- Your Strike --- Call Wall */}
        <div className="bpm-wv-rail">
          {pwPct !== null && cwPct !== null && cwPct > pwPct && (
              <div
                  className="bpm-wv-zone"
                  style={{ left: `${pwPct}%`, width: `${cwPct - pwPct}%` }}
              />
          )}

          {pwPct !== null && (
              <span className="bpm-wv-wall bpm-wv-putwall" style={{ left: `${pwPct}%` }} />
          )}
          {cwPct !== null && (
              <span className="bpm-wv-wall bpm-wv-callwall" style={{ left: `${cwPct}%` }} />
          )}

          {/* Strike Pin(s) */}
          {(strikePins || []).map((pin, idx) => (
              <span
                  key={`${pin.label}-${idx}`}
                  className={`bpm-wv-strike ${pin.side === "BUY" ? "is-hedge" : "is-short"}`}
                  style={{ left: `${toPct(pin.strike)}%` }}
              />
          ))}

          {/* Spot Movement Trail (Entry -> Now) */}
          {trailLeft !== null && trailWidth > 0.5 && (
              <div
                  className={`bpm-wv-trail ${spotUp ? "bpm-fill-pos" : "bpm-fill-neg"}`}
                  style={{ left: `${trailLeft}%`, width: `${trailWidth}%` }}
              />
          )}

          {epPct !== null && (
              <span className="bpm-wv-spot-entry" style={{ left: `${epPct}%` }} />
          )}
          {spPct !== null && (
              <span className="bpm-wv-spot-now" style={{ left: `${spPct}%` }} />
          )}
        </div>

        {/* Bottom Wall Labels */}
        <div className="bpm-wv-foot bpm-num">
        <span className="bpm-wv-pw-lbl">
          {pw !== null
              ? `PW ${pw.toLocaleString("en-IN")}${large && putWallOi ? ` (${formatOI(putWallOi)})` : ""}`
              : "PW —"}
        </span>
          {large && strikePins?.length > 0 && (
              <span className="bpm-wv-strike-lbl">
            Strike: {strikePins.map((p) => p.label).join(" · ")}
          </span>
          )}
          <span className="bpm-wv-cw-lbl">
          {cw !== null
              ? `CW ${cw.toLocaleString("en-IN")}${large && callWallOi ? ` (${formatOI(callWallOi)})` : ""}`
              : "CW —"}
        </span>
        </div>
      </div>
  );
}

// ---------- Inline Icons ----------

const RefreshIcon = ({ spinning }) => (
    <svg
        className={`bpm-icon ${spinning ? "bpm-spin" : ""}`}
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
    >
      <path d="M21 12a9 9 0 1 1-2.64-6.36" />
      <polyline points="21 3 21 9 15 9" />
    </svg>
);

const SettingsIcon = () => (
    <svg
        className="bpm-icon"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
    >
      <circle cx="12" cy="12" r="3" />
      <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l-.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
    </svg>
);

const CloseIcon = () => (
    <svg
        className="bpm-icon"
        viewBox="0 0 24 24"
        fill="none"
        stroke="currentColor"
        strokeWidth="2"
        strokeLinecap="round"
        strokeLinejoin="round"
    >
      <line x1="18" y1="6" x2="6" y2="18" />
      <line x1="6" y1="6" x2="18" y2="18" />
    </svg>
);

// ---------- Main Component ----------

export default function BrokerPositionMonitor() {
  const outletContext = useOutletContext() || {};
  const theme = outletContext.theme || "dark";

  const [viewMode, setViewMode] = useState("OPEN"); // OPEN | CLOSED
  const [activeBroker, setActiveBroker] = useState("ZERODHA"); // ZERODHA | ANGELONE
  const [positions, setPositions] = useState([]);
  const [loading, setLoading] = useState(true);
  const [syncing, setSyncing] = useState(false);
  const [error, setError] = useState(null);
  const [lastUpdated, setLastUpdated] = useState(null);
  const [tabVisible, setTabVisible] = useState(!document.hidden);
  const [nowTick, setNowTick] = useState(() => new Date());

  // Filters & Sorting
  const [categoryFilter, setCategoryFilter] = useState("ALL"); // ALL | CRITICAL | ALERT | OK
  const [segmentFilter, setSegmentFilter] = useState("ALL"); // ALL | NSE | MCX
  const [sortBy, setSortBy] = useState("RISK"); // RISK | MTM_ASC | MTM_DESC | OI_DROP | NAME
  const [searchQuery, setSearchQuery] = useState("");

  // Centered Dialog & Config Modal
  const [selectedGroupKey, setSelectedGroupKey] = useState(null);
  const [configOpen, setConfigOpen] = useState(false);
  const [config, setConfig] = useState(null);
  const [savingConfig, setSavingConfig] = useState(false);
  const [toast, setToast] = useState(null);

  const toastTimerRef = useRef(null);

  const showToast = useCallback((message, type = "info") => {
    setToast({ message, type });
    if (toastTimerRef.current) clearTimeout(toastTimerRef.current);
    toastTimerRef.current = setTimeout(() => setToast(null), 4000);
  }, []);

  // Live NSE & MCX market status derived from backend config (IST)
  const marketStatus = useMemo(() => {
    const nseStart = config?.nseStart || "09:15";
    const nseEnd = config?.nseEnd || "15:30";
    const mcxStart = config?.mcxStart || "09:00";
    const mcxEnd = config?.mcxEnd || "23:55";

    const nseOpen = isWindowOpenIST(nseStart, nseEnd, 9 * 60 + 15, 15 * 60 + 30, nowTick);
    const mcxOpen = isWindowOpenIST(mcxStart, mcxEnd, 9 * 60, 23 * 60 + 55, nowTick);
    const anyOpen = nseOpen || mcxOpen || Boolean(config?.bypassMarketHours);

    return { nseOpen, mcxOpen, anyOpen, nseStart, nseEnd, mcxStart, mcxEnd };
  }, [config, nowTick]);

  const fetchPositions = useCallback(
      async (silent = false) => {
        if (!silent) setLoading(true);
        try {
          const endpoint =
              viewMode === "OPEN"
                  ? `${MONITOR_API}/positions`
                  : `${MONITOR_API}/positions/closed`;
          const res = await fetch(endpoint);
          if (!res.ok) throw new Error(`HTTP ${res.status} fetching positions`);
          const data = await res.json();
          setPositions(Array.isArray(data) ? data : []);
          setError(null);
          setLastUpdated(new Date());
        } catch (err) {
          setError(err.message || "Failed to load broker positions");
        } finally {
          if (!silent) setLoading(false);
        }
      },
      [viewMode]
  );

  const fetchConfig = useCallback(async () => {
    try {
      const res = await fetch(`${MONITOR_API}/config`);
      if (res.ok) {
        const data = await res.json();
        setConfig(data);
      }
    } catch {
      // Non-blocking
    }
  }, []);

  useEffect(() => {
    const handleVisibility = () => {
      const visible = !document.hidden;
      setTabVisible(visible);
      if (visible) {
        setNowTick(new Date());
        if (viewMode === "OPEN" && marketStatus.anyOpen) {
          fetchPositions(true);
        }
      }
    };
    document.addEventListener("visibilitychange", handleVisibility);
    return () => document.removeEventListener("visibilitychange", handleVisibility);
  }, [fetchPositions, viewMode, marketStatus.anyOpen]);

  useEffect(() => {
    fetchPositions(false);
    fetchConfig();
  }, [fetchPositions, fetchConfig]);

  useEffect(() => {
    if (!tabVisible) return;
    const id = setInterval(() => {
      setNowTick(new Date());
      if (viewMode === "OPEN" && marketStatus.anyOpen) {
        fetchPositions(true);
      }
    }, POLL_INTERVAL_MS);
    return () => clearInterval(id);
  }, [tabVisible, viewMode, marketStatus.anyOpen, fetchPositions]);

  const handleManualSync = async () => {
    setSyncing(true);
    try {
      const res = await fetch(`${MONITOR_API}/run?ignoreHours=true`, {
        method: "POST",
      });
      if (!res.ok) throw new Error(`Sync failed (HTTP ${res.status})`);
      const result = await res.json();
      showToast(
          `${result.message || "Sync completed"} · Open legs: ${result.openPositions ?? 0}, Alerts: ${result.alertsSent ?? 0}`,
          result.anyCritical ? "warn" : "success"
      );
      await fetchPositions(true);
    } catch (err) {
      showToast(err.message || "Failed to sync brokers", "error");
    } finally {
      setSyncing(false);
    }
  };

  const handleSaveConfig = async (e) => {
    e.preventDefault();
    if (!config) return;
    setSavingConfig(true);
    try {
      const res = await fetch(`${MONITOR_API}/config`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(config),
      });
      if (!res.ok) throw new Error(`Save failed (HTTP ${res.status})`);
      const saved = await res.json();
      setConfig(saved);
      setConfigOpen(false);
      showToast(
          `Monitor updated (${saved.intervalMinutes}m normal / ${saved.criticalIntervalMinutes}m critical)`,
          "success"
      );
    } catch (err) {
      showToast(err.message || "Failed to update settings", "error");
    } finally {
      setSavingConfig(false);
    }
  };

  // Group multi-leg strategies (Short Strangle, Short Straddle, Spreads, Condors)
  const allGroupedPositions = useMemo(
      () => groupBrokerPositions(positions, viewMode),
      [positions, viewMode]
  );

  // Per-broker standalone summaries (NO combined totals)
  const brokerSummaries = useMemo(() => {
    const init = () => ({
      total: 0,
      legs: 0,
      pnl: 0,
      CRITICAL: 0,
      ALERT: 0,
      OK: 0,
      naked: 0,
      nseCount: 0,
      mcxCount: 0,
    });
    const map = { ZERODHA: init(), ANGELONE: init() };

    for (const g of allGroupedPositions) {
      const b = map[g.broker];
      if (!b) continue;
      b.total += 1;
      b.legs += g.legs.length;
      b.pnl += g.netPnl;
      b[g.riskCategory] += 1;
      if (!g.hedged) b.naked += 1;
      if (g.segment === "MCX") b.mcxCount += 1;
      else b.nseCount += 1;
    }
    return map;
  }, [allGroupedPositions]);

  const activeBrokerGroups = useMemo(
      () => allGroupedPositions.filter((g) => g.broker === activeBroker),
      [allGroupedPositions, activeBroker]
  );

  const visibleGroups = useMemo(() => {
    const q = searchQuery.trim().toUpperCase();

    return activeBrokerGroups
        .filter((g) => {
          if (segmentFilter !== "ALL" && g.segment !== segmentFilter) return false;
          if (viewMode === "OPEN" && categoryFilter !== "ALL" && g.riskCategory !== categoryFilter) {
            return false;
          }
          if (q) {
            const hit =
                g.symbol.toUpperCase().includes(q) ||
                g.strikeSummary.toUpperCase().includes(q) ||
                g.strategyLabel.toUpperCase().includes(q) ||
                g.legs.some((l) => (l.tradingsymbol || "").toUpperCase().includes(q));
            if (!hit) return false;
          }
          return true;
        })
        .sort((a, b) => {
          if (viewMode === "CLOSED") {
            return (new Date(b.timestamp || 0).getTime() || 0) - (new Date(a.timestamp || 0).getTime() || 0);
          }
          if (sortBy === "MTM_ASC") return a.netPnl - b.netPnl;
          if (sortBy === "MTM_DESC") return b.netPnl - a.netPnl;
          if (sortBy === "OI_DROP") {
            return (a.worstOiChangePct ?? 999) - (b.worstOiChangePct ?? 999);
          }
          if (sortBy === "NAME") return a.symbol.localeCompare(b.symbol);

          const rankDiff = healthRank(b.healthStatus) - healthRank(a.healthStatus);
          if (rankDiff !== 0) return rankDiff;
          return a.netPnl - b.netPnl;
        });
  }, [activeBrokerGroups, segmentFilter, categoryFilter, searchQuery, sortBy, viewMode]);

  // Live-synced dialog selection + keyboard navigation
  const selectedIndex = useMemo(
      () => (selectedGroupKey ? visibleGroups.findIndex((g) => g.groupKey === selectedGroupKey) : -1),
      [visibleGroups, selectedGroupKey]
  );
  const selectedGroup =
      selectedIndex >= 0
          ? visibleGroups[selectedIndex]
          : allGroupedPositions.find((g) => g.groupKey === selectedGroupKey) || null;

  useEffect(() => {
    if (!selectedGroupKey) return;
    const onKeyDown = (e) => {
      if (e.key === "Escape") {
        setSelectedGroupKey(null);
      } else if ((e.key === "ArrowRight" || e.key === "ArrowDown") && selectedIndex >= 0 && selectedIndex < visibleGroups.length - 1) {
        e.preventDefault();
        setSelectedGroupKey(visibleGroups[selectedIndex + 1].groupKey);
      } else if ((e.key === "ArrowLeft" || e.key === "ArrowUp") && selectedIndex > 0) {
        e.preventDefault();
        setSelectedGroupKey(visibleGroups[selectedIndex - 1].groupKey);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [selectedGroupKey, selectedIndex, visibleGroups]);

  const activeBrokerMeta = BROKERS.find((b) => b.key === activeBroker) || BROKERS[0];
  const activeSummary = brokerSummaries[activeBroker];

  const handleCardCategoryClick = (e, brokerKey, catKey) => {
    e.stopPropagation();
    if (activeBroker !== brokerKey) {
      setActiveBroker(brokerKey);
      setCategoryFilter(catKey);
    } else {
      setCategoryFilter((prev) => (prev === catKey ? "ALL" : catKey));
    }
  };

  return (
      <div className={`bpm-page bpm-theme-${theme}`}>
        {toast && (
            <div className={`bpm-toast bpm-toast-${toast.type}`}>
              <span>{toast.message}</span>
              <button onClick={() => setToast(null)} aria-label="Dismiss">
                <CloseIcon />
              </button>
            </div>
        )}

        {/* Top Bar */}
        <header className="bpm-topbar">
          <div className="bpm-topbar-left">
            <h1 className="bpm-title">Position Risk Radar</h1>
            <div className="bpm-market-pills">
            <span
                className={`bpm-mkt-pill ${marketStatus.nseOpen ? "is-open" : "is-closed"}`}
                title={`NSE Hours: ${marketStatus.nseStart} – ${marketStatus.nseEnd} IST`}
            >
              <span className="bpm-dot" />
              NSE {marketStatus.nseOpen ? "LIVE" : "CLOSED"}
            </span>
              <span
                  className={`bpm-mkt-pill ${marketStatus.mcxOpen ? "is-open" : "is-closed"}`}
                  title={`MCX Hours: ${marketStatus.mcxStart} – ${marketStatus.mcxEnd} IST`}
              >
              <span className="bpm-dot" />
              MCX {marketStatus.mcxOpen ? "LIVE" : "CLOSED"}
            </span>
              {config && (
                  <span className="bpm-meta-chip">
                {config.intervalMinutes}m / {config.criticalIntervalMinutes}m crit
              </span>
              )}
            </div>
          </div>

          <div className="bpm-topbar-right">
          <span className="bpm-refresh-stamp bpm-num">
            {!tabVisible
                ? "Paused (tab hidden)"
                : !marketStatus.anyOpen && viewMode === "OPEN"
                    ? `Markets closed · ${lastUpdated ? formatTime(lastUpdated) : "—"}`
                    : `Updated ${lastUpdated ? formatTime(lastUpdated) : "—"}`}
          </span>
            <a
                href={ZERODHA_LOGIN_URL}
                target="_blank"
                rel="noreferrer"
                className="bpm-btn bpm-btn-ghost"
            >
              Kite Login
            </a>
            <button
                className="bpm-btn bpm-btn-ghost"
                onClick={() => {
                  fetchConfig();
                  setConfigOpen(true);
                }}
            >
              <SettingsIcon />
              <span>Config</span>
            </button>
            <button
                className="bpm-btn bpm-btn-primary"
                onClick={handleManualSync}
                disabled={syncing}
            >
              <RefreshIcon spinning={syncing} />
              <span>{syncing ? "Syncing..." : "Sync"}</span>
            </button>
          </div>
        </header>

        {/* Two Standalone Broker Cards (No Combined Data) */}
        <section className="bpm-broker-cards" role="tablist" aria-label="Brokers">
          {BROKERS.map((meta) => {
            const s = brokerSummaries[meta.key];
            const isSelected = activeBroker === meta.key;
            const critPct = s.total > 0 ? Math.round((s.CRITICAL / s.total) * 100) : 0;
            const alertPct = s.total > 0 ? Math.round((s.ALERT / s.total) * 100) : 0;
            const okPct = s.total > 0 ? Math.max(0, 100 - critPct - alertPct) : 0;
            const pctByKey = { CRITICAL: critPct, ALERT: alertPct, OK: okPct };

            return (
                <div
                    key={meta.key}
                    role="tab"
                    tabIndex={0}
                    aria-selected={isSelected}
                    className={`bpm-broker-card bpm-card-${meta.accent} ${isSelected ? "active" : ""}`}
                    onClick={() => {
                      setActiveBroker(meta.key);
                      setCategoryFilter("ALL");
                    }}
                    onKeyDown={(e) => {
                      if (e.key === "Enter" || e.key === " ") {
                        e.preventDefault();
                        setActiveBroker(meta.key);
                        setCategoryFilter("ALL");
                      }
                    }}
                >
                  <div className="bpm-bcard-top">
                    <div className="bpm-bcard-id">
                  <span className={`bpm-broker-tag bpm-tag-${meta.accent}`}>
                    {meta.shortCode}
                  </span>
                      <div>
                        <div className="bpm-bcard-name">{meta.label}</div>
                        <div className="bpm-bcard-sub bpm-num">
                          Total: <strong>{s.total}</strong>{" "}
                          {s.total === 1 ? "Position" : "Positions"}
                          {s.legs > s.total ? ` (${s.legs} legs)` : ""}
                          {viewMode === "OPEN" && s.naked > 0 ? ` · ${s.naked} Naked` : ""}
                        </div>
                      </div>
                    </div>

                    <div className="bpm-bcard-pnl-wrap bpm-num">
                  <span className="bpm-bcard-pnl-label">
                    {viewMode === "OPEN" ? "Live MTM" : "Realized"}
                  </span>
                      <div className={`bpm-bcard-pnl ${s.pnl >= 0 ? "bpm-pos" : "bpm-neg"}`}>
                        {formatINR(s.pnl, true)}
                      </div>
                    </div>
                  </div>

                  {viewMode === "OPEN" && (
                      <>
                        <div className="bpm-share-bar" aria-label="Risk category share">
                          {s.total === 0 ? (
                              <div className="bpm-share-empty" />
                          ) : (
                              <>
                                {s.CRITICAL > 0 && (
                                    <div
                                        className="bpm-share-seg bpm-seg-crit"
                                        style={{ width: `${(s.CRITICAL / s.total) * 100}%` }}
                                    />
                                )}
                                {s.ALERT > 0 && (
                                    <div
                                        className="bpm-share-seg bpm-seg-alert"
                                        style={{ width: `${(s.ALERT / s.total) * 100}%` }}
                                    />
                                )}
                                {s.OK > 0 && (
                                    <div
                                        className="bpm-share-seg bpm-seg-ok"
                                        style={{ width: `${(s.OK / s.total) * 100}%` }}
                                    />
                                )}
                              </>
                          )}
                        </div>

                        <div className="bpm-cat-row">
                          {RISK_CATEGORIES.map((cat) => {
                            const count = s[cat.key];
                            const pct = pctByKey[cat.key];
                            const isCatActive = isSelected && categoryFilter === cat.key;
                            return (
                                <button
                                    key={cat.key}
                                    type="button"
                                    className={`bpm-cat-tile bpm-cat-${cat.cls} ${isCatActive ? "selected" : ""}`}
                                    onClick={(e) => handleCardCategoryClick(e, meta.key, cat.key)}
                                >
                                  <div className="bpm-cat-head">
                                    <span className={`bpm-cat-dot bpm-dot-${cat.cls}`} />
                                    <span className="bpm-cat-name">{cat.label}</span>
                                    <span className="bpm-cat-pct bpm-num">{pct}%</span>
                                  </div>
                                  <div className="bpm-cat-body">
                                    <strong className="bpm-num">{count}</strong>
                                    <span className="bpm-cat-hint">{cat.hint}</span>
                                  </div>
                                </button>
                            );
                          })}
                        </div>
                      </>
                  )}
                </div>
            );
          })}
        </section>

        {/* Filter Bar + Visual Legend */}
        <section className="bpm-toolbar">
          <div className="bpm-toolbar-left">
            <div className="bpm-segmented">
              <button
                  type="button"
                  className={viewMode === "OPEN" ? "active" : ""}
                  onClick={() => {
                    setViewMode("OPEN");
                    setCategoryFilter("ALL");
                  }}
              >
                Open
              </button>
              <button
                  type="button"
                  className={viewMode === "CLOSED" ? "active" : ""}
                  onClick={() => {
                    setViewMode("CLOSED");
                    setCategoryFilter("ALL");
                  }}
              >
                Closed
              </button>
            </div>

            <div className="bpm-segmented">
              {[
                { id: "ALL", label: `All (${activeSummary.total})` },
                { id: "NSE", label: `NSE (${activeSummary.nseCount})` },
                { id: "MCX", label: `MCX (${activeSummary.mcxCount})` },
              ].map((seg) => (
                  <button
                      key={seg.id}
                      type="button"
                      className={segmentFilter === seg.id ? "active" : ""}
                      onClick={() => setSegmentFilter(seg.id)}
                  >
                    {seg.label}
                  </button>
              ))}
            </div>

            {viewMode === "OPEN" && categoryFilter !== "ALL" && (
                <button
                    type="button"
                    className="bpm-clear-filter"
                    onClick={() => setCategoryFilter("ALL")}
                >
                  {categoryFilter} ×
                </button>
            )}
          </div>

          <div className="bpm-toolbar-right">
            <div className="bpm-legend" aria-label="Track legend">
              <span><i className="bpm-leg-ring" /> Entered</span>
              <span><i className="bpm-leg-dot" /> Now</span>
              <span><i className="bpm-leg-strike" /> Your Strike</span>
              <span><i className="bpm-leg-pw" />/<i className="bpm-leg-cw" /> OI Walls</span>
            </div>

            {viewMode === "OPEN" && (
                <select
                    className="bpm-select"
                    value={sortBy}
                    onChange={(e) => setSortBy(e.target.value)}
                    aria-label="Sort positions"
                >
                  <option value="RISK">Sort: Risk First</option>
                  <option value="MTM_ASC">Sort: Worst MTM</option>
                  <option value="MTM_DESC">Sort: Best MTM</option>
                  <option value="OI_DROP">Sort: Max OI Drop</option>
                  <option value="NAME">Sort: Name A–Z</option>
                </select>
            )}
            <input
                type="text"
                className="bpm-search"
                placeholder={`Search ${activeBrokerMeta.shortCode} symbol, strike...`}
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
            />
          </div>
        </section>

        {error && (
            <div className="bpm-error-banner">
              <span>Unable to reach monitor API: {error}</span>
              <button className="bpm-btn bpm-btn-ghost" onClick={() => fetchPositions(false)}>
                Retry
              </button>
            </div>
        )}

        {/* Spacious Visual Journey Table (Click Any Row -> Full Details Dialog) */}
        <main className="bpm-table-card" role="tabpanel">
          {loading ? (
              <div className="bpm-empty-state">
                <span className="bpm-loader" />
                <p>Loading {activeBrokerMeta.label} positions...</p>
              </div>
          ) : visibleGroups.length === 0 ? (
              <div className="bpm-empty-state">
                <p>
                  No {viewMode === "OPEN" ? "open" : "closed"} positions match this view for{" "}
                  <strong>{activeBrokerMeta.label}</strong>.
                </p>
                {activeBrokerMeta.key === "ZERODHA" && viewMode === "OPEN" && (
                    <a
                        href={ZERODHA_LOGIN_URL}
                        target="_blank"
                        rel="noreferrer"
                        className="bpm-inline-link"
                    >
                      Check today&apos;s Zerodha Kite OAuth login &rarr;
                    </a>
                )}
              </div>
          ) : (
              <div className="bpm-table-wrap">
                <table className="bpm-table">
                  <thead>
                  <tr>
                    <th>Position · Strike · Type</th>
                    <th>Price (Entered → Now)</th>
                    <th>OI (Entered → Now)</th>
                    <th>OI Walls vs Spot &amp; Your Strike</th>
                    <th className="bpm-align-right">
                      {viewMode === "OPEN" ? "MTM" : "Realized"}
                    </th>
                    <th>Health &amp; Advise</th>
                  </tr>
                  </thead>
                  <tbody>
                  {visibleGroups.map((grp) => {
                    const isRowMarketOpen =
                        grp.segment === "MCX" ? marketStatus.mcxOpen : marketStatus.nseOpen;
                    const dimClosedRow =
                        viewMode === "OPEN" && marketStatus.anyOpen && !isRowMarketOpen;

                    const catClass =
                        viewMode === "CLOSED"
                            ? "closed"
                            : grp.riskCategory === "CRITICAL"
                                ? "crit"
                                : grp.riskCategory === "ALERT"
                                    ? "alert"
                                    : "ok";

                    return (
                        <tr
                            key={grp.groupKey}
                            className={`bpm-row bpm-row-${catClass} ${dimClosedRow ? "bpm-row-mkt-closed" : ""}`}
                            onClick={() => setSelectedGroupKey(grp.groupKey)}
                        >
                          {/* 1. Position / Strike / Type */}
                          <td>
                            <div className="bpm-pos-head">
                              <span className="bpm-sym-primary">{grp.symbol}</span>
                              {grp.isMulti && (
                                  <span className="bpm-legs-pill">{grp.legs.length} LEGS</span>
                              )}
                              <span className={`bpm-exch-chip bpm-exch-${grp.segment.toLowerCase()}`}>
                            {grp.exchange}
                          </span>
                              {viewMode === "OPEN" && grp.dte !== null && (
                                  <span className={`bpm-dte ${grp.dte <= 2 ? "bpm-dte-urgent" : ""}`}>
                              {grp.dte}D
                            </span>
                              )}
                              {dimClosedRow && (
                                  <span className="bpm-mkt-closed-tag">CLOSED</span>
                              )}
                            </div>

                            <div className="bpm-pos-mid bpm-num">
                              <strong className="bpm-strike-val">{grp.strikeSummary}</strong>
                              <span
                                  className={`bpm-side-pill ${
                                      grp.isNetSell ? "bpm-side-sell" : "bpm-side-buy"
                                  }`}
                              >
                            {grp.sideQtyText}
                          </span>
                            </div>

                            <div className="bpm-pos-foot">
                          <span className={grp.hedged ? "bpm-hedged-txt" : "bpm-naked-txt"}>
                            {grp.hedged ? "Hedged" : "Naked"}
                          </span>
                              <span className="bpm-sep">·</span>
                              <span>{cleanStrategyLabel(grp.strategyLabel)}</span>
                              {grp.expiryDate && (
                                  <>
                                    <span className="bpm-sep">·</span>
                                    <span>{formatExpiryShort(grp.expiryDate)}</span>
                                  </>
                              )}
                            </div>
                          </td>

                          {/* 2. Price Journey Visual */}
                          <td>
                            <PriceJourneyTrack
                                entry={grp.entryPremium}
                                current={grp.livePremium}
                                diffPct={grp.priceDiffPct}
                                isNetSell={grp.isNetSell}
                                isMulti={grp.isMulti}
                            />
                          </td>

                          {/* 3. OI Journey Visual */}
                          <td>
                            <OiJourneyTrack oiLegs={grp.oiLegs} />
                          </td>

                          {/* 4. OI Walls vs Spot & Your Strike (Directly on Screen) */}
                          <td>
                            <SpotWallsVisual
                                entrySpot={grp.entrySpotPrice}
                                currentSpot={grp.spotPrice}
                                spotDiffPct={grp.spotDiffPct}
                                putWall={grp.putWallStrike}
                                putWallOi={grp.putWallOi}
                                callWall={grp.callWallStrike}
                                callWallOi={grp.callWallOi}
                                strikePins={grp.strikePins}
                                dailyTrend={grp.dailyTrend}
                            />
                          </td>

                          {/* 5. MTM */}
                          <td className="bpm-align-right bpm-num">
                            <div
                                className={`bpm-mtm-val ${grp.netPnl >= 0 ? "bpm-pos" : "bpm-neg"}`}
                            >
                              {formatINR(grp.netPnl, true)}
                            </div>
                            {grp.isMulti && (
                                <div className="bpm-mtm-legs">
                                  {grp.legs.slice(0, 2).map((l, idx) => {
                                    const lp =
                                        Number(viewMode === "OPEN" ? l.unrealizedPnl : l.realizedPnl) || 0;
                                    return (
                                        <span key={l.id || idx}>
                                  {shortLegTag(l)}{" "}
                                          <strong className={lp >= 0 ? "bpm-pos" : "bpm-neg"}>
                                    {formatCompactINR(lp)}
                                  </strong>
                                </span>
                                    );
                                  })}
                                </div>
                            )}
                            {viewMode === "OPEN" && grp.consecutiveBleedCount >= 2 && (
                                <div className="bpm-bleed-wrap">
                            <span className="bpm-bleed-chip">
                              Bleed ×{grp.consecutiveBleedCount}
                            </span>
                                </div>
                            )}
                          </td>

                          {/* 6. Health & Advise */}
                          <td>
                            <div className="bpm-health-top">
                          <span className={`bpm-cat-badge bpm-badge-${catClass}`}>
                            {viewMode === "CLOSED" ? "CLOSED" : grp.riskCategory}
                          </span>
                              {viewMode === "OPEN" && grp.parsedSuggestion && (
                                  <span className="bpm-hedge-pill">Hedge Ready</span>
                              )}
                            </div>

                            {viewMode === "OPEN" && grp.signalTags.length > 0 ? (
                                <div className="bpm-signal-chips">
                                  {grp.signalTags.map((t) => (
                                      <span
                                          key={t.label}
                                          className={`bpm-sig-chip bpm-sig-${t.tone}`}
                                      >
                                {t.label}
                              </span>
                                  ))}
                                </div>
                            ) : (
                                <div className="bpm-ok-line">
                                  {viewMode === "CLOSED"
                                      ? formatDateTime(grp.timestamp)
                                      : "Safer · Click for details"}
                                </div>
                            )}
                          </td>
                        </tr>
                    );
                  })}
                  </tbody>
                </table>
              </div>
          )}
        </main>

        {/* Centered Position Details Dialog (All Extra Metrics, Constituent Legs & Hedge Plan) */}
        {selectedGroup && (
            <PositionDetailDialog
                group={selectedGroup}
                viewMode={viewMode}
                hasPrev={selectedIndex > 0}
                hasNext={selectedIndex >= 0 && selectedIndex < visibleGroups.length - 1}
                onPrev={() => setSelectedGroupKey(visibleGroups[selectedIndex - 1].groupKey)}
                onNext={() => setSelectedGroupKey(visibleGroups[selectedIndex + 1].groupKey)}
                onClose={() => setSelectedGroupKey(null)}
            />
        )}

        {/* Live Config Modal */}
        {configOpen && config && (
            <MonitorConfigModal
                config={config}
                setConfig={setConfig}
                saving={savingConfig}
                onClose={() => setConfigOpen(false)}
                onSubmit={handleSaveConfig}
            />
        )}
      </div>
  );
}

// ---------- Centered Position Detail Dialog ----------

function PositionDetailDialog({
                                group,
                                viewMode,
                                hasPrev,
                                hasNext,
                                onPrev,
                                onNext,
                                onClose,
                              }) {
  const suggestion = group.parsedSuggestion;
  const catClass =
      viewMode === "CLOSED"
          ? "closed"
          : group.riskCategory === "CRITICAL"
              ? "crit"
              : group.riskCategory === "ALERT"
                  ? "alert"
                  : "ok";

  const pxFav =
      group.priceDiff === null
          ? null
          : group.isNetSell
              ? group.priceDiff <= 0
              : group.priceDiff >= 0;

  return (
      <div className="bpm-overlay bpm-overlay-center" onClick={onClose}>
        <div
            className="bpm-dialog"
            role="dialog"
            aria-modal="true"
            onClick={(e) => e.stopPropagation()}
        >
          {/* Header */}
          <div className="bpm-dialog-header">
            <div>
              <div className="bpm-dialog-badges">
              <span className={`bpm-cat-badge bpm-badge-${catClass}`}>
                {viewMode === "CLOSED"
                    ? "CLOSED"
                    : `${group.riskCategory} · ${categoryHint(group.riskCategory)}`}
              </span>
                <span className="bpm-meta-chip">{group.broker}</span>
                <span className="bpm-meta-chip">
                {cleanStrategyLabel(group.strategyLabel)}
              </span>
                <span className={`bpm-exch-chip bpm-exch-${group.segment.toLowerCase()}`}>
                {group.exchange}
              </span>
              </div>
              <h3 className="bpm-dialog-title">
                {group.symbol} · {group.strikeSummary}
              </h3>
              <p className="bpm-dialog-sub">
                {group.sideQtyText} · {group.hedged ? "Hedged" : "Naked"} · Expiry{" "}
                {group.expiryDate || "—"}
                {group.dte !== null && viewMode === "OPEN" ? ` (${group.dte} DTE)` : ""} ·
                Tracked since {formatDateTime(group.entryDate)}
              </p>
            </div>

            <div className="bpm-dialog-actions">
              <div className="bpm-dialog-pnl bpm-num">
                <span>{viewMode === "OPEN" ? "Live MTM" : "Realized"}</span>
                <strong className={group.netPnl >= 0 ? "bpm-pos" : "bpm-neg"}>
                  {formatINR(group.netPnl, true)}
                </strong>
              </div>
              <button
                  type="button"
                  className="bpm-icon-btn"
                  disabled={!hasPrev}
                  onClick={onPrev}
                  title="Previous position (←)"
              >
                ‹
              </button>
              <button
                  type="button"
                  className="bpm-icon-btn"
                  disabled={!hasNext}
                  onClick={onNext}
                  title="Next position (→)"
              >
                ›
              </button>
              <button className="bpm-icon-btn" onClick={onClose} aria-label="Close">
                <CloseIcon />
              </button>
            </div>
          </div>

          {/* Body */}
          <div className="bpm-dialog-body">
            {/* Enlarged OI Walls vs Spot & Your Strike Visual */}
            <div className="bpm-dialog-panel">
              <div className="bpm-panel-head">
                <h4>OI Walls vs Spot &amp; Your Strike</h4>
                <div className="bpm-legend">
                  <span><i className="bpm-leg-ring" /> Entry Spot</span>
                  <span><i className="bpm-leg-dot" /> Current Spot</span>
                  <span><i className="bpm-leg-strike" /> Your Strike</span>
                </div>
              </div>
              <SpotWallsVisual
                  entrySpot={group.entrySpotPrice}
                  currentSpot={group.spotPrice}
                  spotDiffPct={group.spotDiffPct}
                  putWall={group.putWallStrike}
                  putWallOi={group.putWallOi}
                  callWall={group.callWallStrike}
                  callWallOi={group.callWallOi}
                  strikePins={group.strikePins}
                  dailyTrend={group.dailyTrend}
                  large
              />
            </div>

            {/* 3 Entered -> Now Summary Cards (Price, Spot, Technical Context) */}
            <div className="bpm-dialog-cards bpm-num">
              <div className="bpm-dcard">
                <h5>Price Journey</h5>
                <div className="bpm-dcard-kv">
                  <span>Entry</span>
                  <strong>₹{formatPrice(group.entryPremium)}</strong>
                </div>
                <div className="bpm-dcard-kv">
                  <span>{viewMode === "OPEN" ? "Current" : "Exit"}</span>
                  <strong>₹{formatPrice(group.livePremium)}</strong>
                </div>
                <div className="bpm-dcard-kv">
                  <span>Diff</span>
                  <strong
                      className={
                        pxFav === null ? "bpm-muted" : pxFav ? "bpm-pos" : "bpm-neg"
                      }
                  >
                    {group.priceDiff !== null
                        ? `${formatSignedNum(group.priceDiff, "₹")} (${formatSignedPct(group.priceDiffPct)})`
                        : "—"}
                  </strong>
                </div>
              </div>

              <div className="bpm-dcard">
                <h5>Spot Journey</h5>
                <div className="bpm-dcard-kv">
                  <span>Entry Spot</span>
                  <strong>{formatPrice(group.entrySpotPrice)}</strong>
                </div>
                <div className="bpm-dcard-kv">
                  <span>Current Spot</span>
                  <strong>{formatPrice(group.spotPrice)}</strong>
                </div>
                <div className="bpm-dcard-kv">
                  <span>Spot Diff</span>
                  <strong
                      className={
                        group.spotDiff === null
                            ? "bpm-muted"
                            : group.spotDiff >= 0
                                ? "bpm-pos"
                                : "bpm-neg"
                      }
                  >
                    {group.spotDiff !== null
                        ? `${formatSignedNum(group.spotDiff)} (${formatSignedPct(group.spotDiffPct)})`
                        : "—"}
                  </strong>
                </div>
              </div>

              <div className="bpm-dcard">
                <h5>Technical &amp; Risk</h5>
                <div className="bpm-dcard-kv">
                  <span>14-Day ATR</span>
                  <strong>{formatPrice(group.atr14)}</strong>
                </div>
                <div className="bpm-dcard-kv">
                  <span>Expiry High / Low</span>
                  <strong>
                    {formatPrice(group.expiryHighAnchor)} / {formatPrice(group.expiryLowAnchor)}
                  </strong>
                </div>
                <div className="bpm-dcard-kv">
                  <span>Bleed / Updated</span>
                  <strong>
                    ×{group.consecutiveBleedCount || 0} · {formatTime(group.timestamp)}
                  </strong>
                </div>
              </div>
            </div>

            {/* Constituent Legs Table (Exact Individual Leg Values) */}
            <div className="bpm-dialog-section">
              <h4>
                {group.isMulti
                    ? `Combined Strategy Legs (${group.legs.length})`
                    : "Contract Exact Details"}
              </h4>
              <div className="bpm-leg-table-wrap">
                <table className="bpm-leg-table bpm-num">
                  <thead>
                  <tr>
                    <th>Contract</th>
                    <th>Side / Qty</th>
                    <th className="bpm-align-right">Price (E → C)</th>
                    <th className="bpm-align-right">OI (E → C / Diff)</th>
                    <th className="bpm-align-right">Peak / Worst</th>
                    <th className="bpm-align-right">Leg MTM</th>
                  </tr>
                  </thead>
                  <tbody>
                  {group.legs.map((leg, idx) => {
                    const lp =
                        Number(viewMode === "OPEN" ? leg.unrealizedPnl : leg.realizedPnl) || 0;
                    const livePx = viewMode === "OPEN" ? leg.currentPremium : leg.exitPremium;
                    const oiD = calcDiff(leg.entryStrikeOi, leg.currentStrikeOi);
                    const oiPct =
                        leg.oiChangePctVsEntry != null
                            ? Number(leg.oiChangePctVsEntry)
                            : oiD.pct;
                    return (
                        <tr key={leg.id || idx}>
                          <td>
                            <strong>{leg.tradingsymbol}</strong>
                            {(leg.entryDelta != null || leg.entryIv != null) && (
                                <div className="bpm-leg-sub">
                                  Δ {leg.entryDelta != null ? Number(leg.entryDelta).toFixed(2) : "—"} · IV{" "}
                                  {leg.entryIv != null ? `${Number(leg.entryIv).toFixed(1)}%` : "—"}
                                </div>
                            )}
                          </td>
                          <td>
                          <span
                              className={`bpm-side-pill ${
                                  leg.side === "SELL" ? "bpm-side-sell" : "bpm-side-buy"
                              }`}
                          >
                            {leg.side} {Math.abs(leg.quantity || 0)}
                          </span>
                          </td>
                          <td className="bpm-align-right">
                            ₹{formatPrice(leg.entryPremium)} → <strong>₹{formatPrice(livePx)}</strong>
                          </td>
                          <td className="bpm-align-right">
                            {formatOI(leg.entryStrikeOi)} → <strong>{formatOI(leg.currentStrikeOi)}</strong>
                            {oiD.diff !== null && (
                                <div
                                    className={`bpm-leg-sub ${
                                        oiPct !== null && oiPct <= -30
                                            ? "bpm-neg"
                                            : oiPct !== null && oiPct >= 15
                                                ? "bpm-pos"
                                                : ""
                                    }`}
                                >
                                  {formatOI(oiD.diff, true)}{" "}
                                  {oiPct !== null ? `(${formatSignedPct(oiPct)})` : ""}
                                </div>
                            )}
                          </td>
                          <td className="bpm-align-right">
                            <span className="bpm-pos">{formatCompactINR(leg.peakPnl)}</span>
                            {" / "}
                            <span className="bpm-neg">{formatCompactINR(leg.worstPnl)}</span>
                          </td>
                          <td className="bpm-align-right">
                            <strong className={lp >= 0 ? "bpm-pos" : "bpm-neg"}>
                              {formatINR(lp, true)}
                            </strong>
                          </td>
                        </tr>
                    );
                  })}
                  </tbody>
                </table>
              </div>
            </div>

            {/* Bottom Split: Risk Advisory Findings + Suggested Hedge */}
            <div className={`bpm-dialog-bottom ${suggestion ? "has-hedge" : ""}`}>
              <div className="bpm-dialog-section">
                <h4>{viewMode === "CLOSED" ? "Exit Summary" : "Risk Advisory Findings"}</h4>
                <ul className="bpm-findings-list">
                  {group.findings.length > 0 ? (
                      group.findings.map((f, idx) => <li key={idx}>{f}</li>)
                  ) : (
                      <li>Safer — thesis and hedge structure intact.</li>
                  )}
                </ul>
              </div>

              {suggestion && (
                  <div className="bpm-hedge-card">
                    <h4>Suggested Hedge ({cleanStrategyLabel(suggestion.spreadType)})</h4>
                    <div className="bpm-hedge-legs bpm-num">
                      {suggestion.sellLeg && (
                          <div className="bpm-leg-box bpm-leg-sell">
                            <span>SELL LEG</span>
                            <strong>
                              {suggestion.sellLeg.strike} {suggestion.sellLeg.optionType}
                            </strong>
                            <small>LTP ₹{formatPrice(suggestion.sellLeg.ltp)}</small>
                          </div>
                      )}
                      {suggestion.buyLeg && (
                          <div className="bpm-leg-box bpm-leg-buy">
                            <span>BUY HEDGE</span>
                            <strong>
                              {suggestion.buyLeg.strike} {suggestion.buyLeg.optionType}
                            </strong>
                            <small>LTP ₹{formatPrice(suggestion.buyLeg.ltp)}</small>
                          </div>
                      )}
                    </div>
                    <div className="bpm-kv-list bpm-num">
                      <div>
                        <span>Net Credit</span>
                        <strong>₹{formatPrice(suggestion.netCredit)}</strong>
                      </div>
                      <div>
                        <span>Max Profit / Max Loss</span>
                        <strong>
                          {formatINR(suggestion.maxProfit)} / {formatINR(suggestion.maxLoss)}
                        </strong>
                      </div>
                      <div>
                        <span>Breakeven / R:R</span>
                        <strong>
                          {formatPrice(suggestion.breakeven)} / {suggestion.riskReward}
                        </strong>
                      </div>
                    </div>
                  </div>
              )}
            </div>
          </div>
        </div>
      </div>
  );
}

// ---------- Monitor Config Modal (Includes NSE & MCX Hours) ----------

function MonitorConfigModal({ config, setConfig, saving, onClose, onSubmit }) {
  const update = (key, val) => setConfig((prev) => ({ ...prev, [key]: val }));

  return (
      <div className="bpm-overlay bpm-overlay-center" onClick={onClose}>
        <div className="bpm-modal" onClick={(e) => e.stopPropagation()}>
          <div className="bpm-dialog-header">
            <div>
              <h3 className="bpm-dialog-title">Monitor Thresholds &amp; Market Hours</h3>
              <p className="bpm-dialog-sub">
                Applies immediately to backend scheduler &amp; live UI clock
              </p>
            </div>
            <button className="bpm-icon-btn" onClick={onClose} aria-label="Close">
              <CloseIcon />
            </button>
          </div>

          <form className="bpm-config-form" onSubmit={onSubmit}>
            <div className="bpm-toggle-grid">
              <label className="bpm-checkbox">
                <input
                    type="checkbox"
                    checked={Boolean(config.enabled)}
                    onChange={(e) => update("enabled", e.target.checked)}
                />
                <span>Scheduler Enabled</span>
              </label>
              <label className="bpm-checkbox">
                <input
                    type="checkbox"
                    checked={Boolean(config.crossBrokerGrouping)}
                    onChange={(e) => update("crossBrokerGrouping", e.target.checked)}
                />
                <span>Cross-Broker Grouping</span>
              </label>
              <label className="bpm-checkbox">
                <input
                    type="checkbox"
                    checked={Boolean(config.bypassMarketHours)}
                    onChange={(e) => update("bypassMarketHours", e.target.checked)}
                />
                <span>Bypass Market Hours</span>
              </label>
            </div>

            <div className="bpm-form-grid">
              <label>
                NSE Start (IST)
                <input
                    type="time"
                    value={config.nseStart ?? "09:15"}
                    onChange={(e) => update("nseStart", e.target.value)}
                />
              </label>
              <label>
                NSE End (IST)
                <input
                    type="time"
                    value={config.nseEnd ?? "15:30"}
                    onChange={(e) => update("nseEnd", e.target.value)}
                />
              </label>
              <label>
                MCX Start (IST)
                <input
                    type="time"
                    value={config.mcxStart ?? "09:00"}
                    onChange={(e) => update("mcxStart", e.target.value)}
                />
              </label>
              <label>
                MCX End (IST)
                <input
                    type="time"
                    value={config.mcxEnd ?? "23:55"}
                    onChange={(e) => update("mcxEnd", e.target.value)}
                />
              </label>

              <label>
                Normal Interval (min)
                <input
                    type="number"
                    min="1"
                    value={config.intervalMinutes ?? 15}
                    onChange={(e) => update("intervalMinutes", Number(e.target.value))}
                />
              </label>
              <label>
                Critical Interval (min)
                <input
                    type="number"
                    min="1"
                    value={config.criticalIntervalMinutes ?? 3}
                    onChange={(e) => update("criticalIntervalMinutes", Number(e.target.value))}
                />
              </label>
              <label>
                Unhedged Loss Warn (₹)
                <input
                    type="number"
                    value={config.unhedgedLossWarn ?? 5000}
                    onChange={(e) => update("unhedgedLossWarn", Number(e.target.value))}
                />
              </label>
              <label>
                Unhedged Loss Critical (₹)
                <input
                    type="number"
                    value={config.unhedgedLossCritical ?? 10000}
                    onChange={(e) => update("unhedgedLossCritical", Number(e.target.value))}
                />
              </label>
              <label>
                Loss Re-Alert Step (₹)
                <input
                    type="number"
                    value={config.lossStepAlert ?? 3000}
                    onChange={(e) => update("lossStepAlert", Number(e.target.value))}
                />
              </label>
              <label>
                OI Unwind Warn (%)
                <input
                    type="number"
                    step="1"
                    value={config.oiUnwindWarnPct ?? 45}
                    onChange={(e) => update("oiUnwindWarnPct", Number(e.target.value))}
                />
              </label>
              <label>
                Profit Giveback (%)
                <input
                    type="number"
                    step="1"
                    value={config.profitGivebackPct ?? 40}
                    onChange={(e) => update("profitGivebackPct", Number(e.target.value))}
                />
              </label>
              <label>
                Delta Warn / Gamma DTE
                <div className="bpm-inline-inputs">
                  <input
                      type="number"
                      step="0.05"
                      value={config.deltaWarnThreshold ?? 0.4}
                      onChange={(e) => update("deltaWarnThreshold", Number(e.target.value))}
                      title="Delta Warn Threshold"
                  />
                  <input
                      type="number"
                      min="0"
                      value={config.gammaDteThreshold ?? 2}
                      onChange={(e) => update("gammaDteThreshold", Number(e.target.value))}
                      title="Gamma DTE Threshold"
                  />
                </div>
              </label>
            </div>

            <div className="bpm-modal-footer">
              <button type="button" className="bpm-btn bpm-btn-ghost" onClick={onClose}>
                Cancel
              </button>
              <button type="submit" className="bpm-btn bpm-btn-primary" disabled={saving}>
                {saving ? "Saving..." : "Apply Changes"}
              </button>
            </div>
          </form>
        </div>
      </div>
  );
}
