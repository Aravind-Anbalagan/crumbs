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
    subtitle: "Daily OAuth · NFO / MCX / NSE",
  },
  {
    key: "ANGELONE",
    label: "Angel One SmartAPI",
    shortCode: "ANGEL",
    accent: "angel",
    subtitle: "Static-IP Proxy · NFO / MCX / NSE",
  },
];

// ---------- Formatting Helpers ----------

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
  return Number(val).toLocaleString("en-IN", {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  });
};

const formatOI = (val) => {
  if (val === null || val === undefined || Number.isNaN(Number(val))) return "—";
  const num = Number(val);
  if (num === 0) return "0";
  if (Math.abs(num) >= 1e7) return `${(num / 1e7).toFixed(2)}Cr`;
  if (Math.abs(num) >= 1e5) return `${(num / 1e5).toFixed(2)}L`;
  if (Math.abs(num) >= 1e3) return `${(num / 1e3).toFixed(1)}K`;
  return String(Math.round(num));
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

const pctDiff = (base, curr) => {
  const b = Number(base);
  const c = Number(curr);
  if (!b || Number.isNaN(b) || Number.isNaN(c)) return null;
  return ((c - b) / b) * 100;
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

const healthRank = (status) => {
  switch ((status || "OK").toUpperCase()) {
    case "CRITICAL": return 4;
    case "WARNING": return 3;
    case "WATCH": return 2;
    default: return 1;
  }
};

const cleanStrategyLabel = (label) =>
  label ? label.replace(/_/g, " ") : "UNCLASSIFIED";

const shortLegTag = (leg) => {
  const strike = leg.recommendedStrike != null ? Number(leg.recommendedStrike) : "";
  const type = leg.optionType || leg.instrumentType || "";
  return `${strike}${type}`.trim() || leg.tradingsymbol;
};

// ---------- Multi-Leg Strategy Grouping (Same Stock + Expiry -> 1 Position) ----------

function groupBrokerPositions(rawRows, viewMode) {
  const buckets = new Map();

  for (const row of rawRows) {
    const broker = (row.broker || "").toUpperCase();
    const symbol = (row.symbol || row.tradingsymbol || "").toUpperCase();
    const expiry = row.expiryDate || "SPOT";
    // For CLOSED history, also key by close date so separate days' trades stay distinct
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
    // Sort legs predictably: SELL first, then CE before PE, then strike asc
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
    const primary =
      sortedLegs.find((l) => l.side === "SELL") || sortedLegs[0];

    // Combined Strategy Label
    const shortLegs = sortedLegs.filter((l) => l.side === "SELL");
    const longLegs = sortedLegs.filter((l) => l.side === "BUY");
    const shortCe = shortLegs.filter((l) => l.optionType === "CE");
    const shortPe = shortLegs.filter((l) => l.optionType === "PE");
    const longCe = longLegs.filter((l) => l.optionType === "CE");
    const longPe = longLegs.filter((l) => l.optionType === "PE");

    let strategyLabel = primary.strategyLabel || "UNCLASSIFIED";
    if (isMulti) {
      if (
        shortCe.length > 0 &&
        shortPe.length > 0 &&
        longCe.length > 0 &&
        longPe.length > 0
      ) {
        strategyLabel = "IRON_CONDOR_OR_FLY";
      } else if (
        shortCe.length > 0 &&
        shortPe.length > 0 &&
        longLegs.length === 0
      ) {
        const sameStrike =
          Number(shortCe[0].recommendedStrike) ===
          Number(shortPe[0].recommendedStrike);
        strategyLabel = sameStrike ? "SHORT_STRADDLE" : "SHORT_STRANGLE";
      } else if (
        longCe.length > 0 &&
        longPe.length > 0 &&
        shortLegs.length === 0
      ) {
        const sameStrike =
          Number(longCe[0].recommendedStrike) ===
          Number(longPe[0].recommendedStrike);
        strategyLabel = sameStrike ? "LONG_STRADDLE" : "LONG_STRANGLE";
      } else {
        const nonLong = sortedLegs.find(
          (l) => l.strategyLabel && l.strategyLabel !== "LONG_OPTION"
        );
        if (nonLong) strategyLabel = nonLong.strategyLabel;
      }
    }

    // Hedged: true only if every leg in the group is hedged
    const hedged = sortedLegs.every((l) => l.hedged === true);

    // Combined Net Premium (SELL sum - BUY sum for credit/straddle; BUY sum if all BUY)
    const allBuy = sortedLegs.every((l) => l.side === "BUY");
    let netEntry = 0;
    let netLive = 0;
    for (const l of sortedLegs) {
      const ePx = Number(l.entryPremium) || 0;
      const cPx =
        Number(viewMode === "OPEN" ? l.currentPremium : l.exitPremium) || 0;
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
    const displayEntry = Math.abs(netEntry);
    const displayLive = isNetSell ? netLive : Math.abs(netLive);

    // Combined P&L & bleed
    const netPnl = sortedLegs.reduce(
      (acc, l) =>
        acc +
        (Number(viewMode === "OPEN" ? l.unrealizedPnl : l.realizedPnl) || 0),
      0
    );
    const maxBleed = Math.max(
      0,
      ...sortedLegs.map((l) => Number(l.consecutiveBleedCount) || 0)
    );

    // Worst health across legs
    let worstHealth = "OK";
    for (const l of sortedLegs) {
      const h = (l.healthStatus || "OK").toUpperCase();
      if (healthRank(h) > healthRank(worstHealth)) worstHealth = h;
    }

    // Earliest entryDate, latest timestamp, max daysInPosition
    const entryDates = sortedLegs.map((l) => l.entryDate).filter(Boolean).sort();
    const timestamps = sortedLegs.map((l) => l.timestamp).filter(Boolean).sort();
    const maxDays = Math.max(
      0,
      ...sortedLegs.map((l) => Number(l.daysInPosition) || 0)
    );

    // Shared market context (prefer first non-null across legs)
    const pick = (field) => {
      for (const l of sortedLegs) {
        if (l[field] !== null && l[field] !== undefined && l[field] !== "") {
          return l[field];
        }
      }
      return null;
    };

    // Deduplicated advisory findings across legs
    const seenReasons = new Set();
    const combinedFindings = [];
    for (const l of sortedLegs) {
      const text = (l.reasoning || "").trim();
      if (!text || text.startsWith("Healthy")) continue;
      for (const part of text.split("|").map((s) => s.trim()).filter(Boolean)) {
        if (!seenReasons.has(part)) {
          seenReasons.add(part);
          combinedFindings.push(
            isMulti ? `[${shortLegTag(l)}] ${part}` : part
          );
        }
      }
    }

    // Display Contract Title & Subtitle
    let displayTitle = primary.tradingsymbol;
    let legsSummary = "";
    if (isMulti) {
      displayTitle = primary.symbol || primary.tradingsymbol;
      if (strategyLabel === "SHORT_STRADDLE" || strategyLabel === "LONG_STRADDLE") {
        const strike = Number(primary.recommendedStrike);
        legsSummary = `${strike} CE + PE`;
      } else {
        legsSummary = sortedLegs.map(shortLegTag).join(" · ");
      }
    }

    // Side & Quantity display
    const uniqueQtys = [
      ...new Set(sortedLegs.map((l) => Math.abs(l.quantity || 0)).filter(Boolean)),
    ];
    let sideBadgeText;
    if (!isMulti) {
      const q = Math.abs(primary.quantity || 0);
      sideBadgeText = `${primary.side || "—"}${q > 0 ? ` ${q}` : ""}`;
    } else if (allBuy) {
      sideBadgeText =
        uniqueQtys.length === 1
          ? `BUY ${uniqueQtys[0]}×${sortedLegs.length}`
          : `BUY ${sortedLegs.length} LEGS`;
    } else if (longLegs.length === 0) {
      sideBadgeText =
        uniqueQtys.length === 1
          ? `SELL ${uniqueQtys[0]}×${sortedLegs.length}`
          : `SELL ${sortedLegs.length} LEGS`;
    } else {
      sideBadgeText =
        uniqueQtys.length === 1
          ? `NET ${isNetSell ? "SELL" : "BUY"} ${uniqueQtys[0]}`
          : `${sortedLegs.length} LEGS`;
    }

    // First available spread hedge suggestion across legs
    const firstSuggestion =
      sortedLegs.map((l) => l.suggestion).find((s) => Boolean(parseSuggestion(s))) ||
      null;

    grouped.push({
      groupKey,
      isMulti,
      legs: sortedLegs,
      broker: primary.broker,
      exchange: primary.exchange,
      product: primary.product,
      symbol: primary.symbol,
      expiryDate: primary.expiryDate,
      displayTitle,
      legsSummary,
      sideBadgeText,
      isNetSell,
      hedged,
      strategyLabel,
      healthStatus: worstHealth,
      entryDate: entryDates[0] || primary.entryDate,
      timestamp: timestamps[timestamps.length - 1] || primary.timestamp,
      daysInPosition: maxDays || primary.daysInPosition,
      entryPremium: displayEntry,
      livePremium: displayLive,
      entrySpotPrice: pick("entrySpotPrice"),
      spotPrice: pick("spotPrice"),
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
      reasoning:
        combinedFindings.length > 0
          ? combinedFindings.join(" | ")
          : primary.reasoning || "Healthy — thesis and hedge structure intact.",
      suggestion: firstSuggestion,
    });
  }

  return grouped;
}

// ---------- Inline Icons (Zero External Deps) ----------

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
    <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
  </svg>
);

const ShieldIcon = () => (
  <svg
    className="bpm-icon"
    viewBox="0 0 24 24"
    fill="none"
    stroke="currentColor"
    strokeWidth="2"
    strokeLinecap="round"
    strokeLinejoin="round"
  >
    <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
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

  // Filters
  const [searchQuery, setSearchQuery] = useState("");
  const [healthFilter, setHealthFilter] = useState("ALL"); // ALL | CRITICAL | WARNING | NAKED

  // Modals & Drawers
  const [selectedGroup, setSelectedGroup] = useState(null);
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
      // Non-blocking on initial load
    }
  }, []);

  // Visibility-aware polling
  useEffect(() => {
    const handleVisibility = () => {
      const visible = !document.hidden;
      setTabVisible(visible);
      if (visible && viewMode === "OPEN") {
        fetchPositions(true);
      }
    };
    document.addEventListener("visibilitychange", handleVisibility);
    return () => document.removeEventListener("visibilitychange", handleVisibility);
  }, [fetchPositions, viewMode]);

  useEffect(() => {
    fetchPositions(false);
    fetchConfig();
  }, [fetchPositions, fetchConfig]);

  useEffect(() => {
    if (!tabVisible || viewMode !== "OPEN") return;
    const id = setInterval(() => {
      fetchPositions(true);
    }, POLL_INTERVAL_MS);
    return () => clearInterval(id);
  }, [tabVisible, viewMode, fetchPositions]);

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

  // Group multi-leg positions (same stock + expiry) into single strategy rows
  const allGroupedPositions = useMemo(
    () => groupBrokerPositions(positions, viewMode),
    [positions, viewMode]
  );

  // Per-broker tab summaries (counts grouped positions + total underlying legs)
  const brokerSummaries = useMemo(() => {
    const init = () => ({ count: 0, legCount: 0, pnl: 0, naked: 0, critical: 0 });
    const summary = { ZERODHA: init(), ANGELONE: init() };

    for (const g of allGroupedPositions) {
      const b = (g.broker || "").toUpperCase();
      if (!summary[b]) continue;
      summary[b].count++;
      summary[b].legCount += g.legs.length;
      summary[b].pnl += g.netPnl;
      if (g.hedged === false) summary[b].naked++;
      if (g.healthStatus === "CRITICAL") summary[b].critical++;
    }
    return summary;
  }, [allGroupedPositions]);

  // Grouped positions for the selected broker tab
  const activeBrokerGroups = useMemo(() => {
    return allGroupedPositions.filter(
      (g) => (g.broker || "").toUpperCase() === activeBroker
    );
  }, [allGroupedPositions, activeBroker]);

  // Filtered & sorted grouped rows
  const visibleGroups = useMemo(() => {
    const q = searchQuery.trim().toUpperCase();
    return activeBrokerGroups
      .filter((g) => {
        if (q) {
          const matchGroup =
            (g.displayTitle || "").toUpperCase().includes(q) ||
            (g.symbol || "").toUpperCase().includes(q) ||
            (g.strategyLabel || "").toUpperCase().includes(q) ||
            g.legs.some((l) =>
              (l.tradingsymbol || "").toUpperCase().includes(q)
            );
          if (!matchGroup) return false;
        }
        if (viewMode === "OPEN") {
          if (healthFilter === "CRITICAL") return g.healthStatus === "CRITICAL";
          if (healthFilter === "WARNING")
            return g.healthStatus === "WARNING" || g.healthStatus === "CRITICAL";
          if (healthFilter === "NAKED") return g.hedged === false;
        }
        return true;
      })
      .sort((a, b) => {
        if (viewMode === "CLOSED") {
          const tA = new Date(a.timestamp || 0).getTime() || 0;
          const tB = new Date(b.timestamp || 0).getTime() || 0;
          return tB - tA;
        }
        const diff = healthRank(b.healthStatus) - healthRank(a.healthStatus);
        if (diff !== 0) return diff;
        return a.netPnl - b.netPnl;
      });
  }, [activeBrokerGroups, searchQuery, healthFilter, viewMode]);

  // KPI metrics
  const kpis = useMemo(() => {
    const totalPnl =
      brokerSummaries.ZERODHA.pnl + brokerSummaries.ANGELONE.pnl;
    let hedgedCount = 0;
    let nakedCount = 0;
    let criticalCount = 0;
    let warningCount = 0;
    let watchCount = 0;
    let totalLegs = 0;

    for (const g of activeBrokerGroups) {
      totalLegs += g.legs.length;
      if (g.hedged) hedgedCount++;
      else nakedCount++;

      if (g.healthStatus === "CRITICAL") criticalCount++;
      else if (g.healthStatus === "WARNING") warningCount++;
      else if (g.healthStatus === "WATCH") watchCount++;
    }

    return {
      totalPnl,
      zerodhaPnl: brokerSummaries.ZERODHA.pnl,
      angelPnl: brokerSummaries.ANGELONE.pnl,
      totalCount: activeBrokerGroups.length,
      totalLegs,
      hedgedCount,
      nakedCount,
      criticalCount,
      warningCount,
      watchCount,
      okCount: Math.max(
        0,
        activeBrokerGroups.length - criticalCount - warningCount - watchCount
      ),
    };
  }, [activeBrokerGroups, brokerSummaries]);

  const activeBrokerMeta =
    BROKERS.find((b) => b.key === activeBroker) || BROKERS[0];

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

      {/* Header */}
      <header className="bpm-header">
        <div className="bpm-title-block">
          <div className="bpm-title-row">
            <span className="bpm-live-indicator">
              <span
                className={`bpm-dot ${
                  tabVisible && config?.enabled !== false
                    ? "bpm-dot-live"
                    : "bpm-dot-paused"
                }`}
              />
              {tabVisible ? "LIVE MONITOR" : "PAUSED (TAB HIDDEN)"}
            </span>
            {config && (
              <span className="bpm-interval-chip">
                {config.intervalMinutes}m / {config.criticalIntervalMinutes}m crit
              </span>
            )}
          </div>
          <h1 className="bpm-title">Multi-Broker Position Risk Radar</h1>
        </div>

        <div className="bpm-header-actions">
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
            <span>{syncing ? "Syncing..." : "Sync Brokers"}</span>
          </button>
        </div>
      </header>

      {/* Top KPI Tiles */}
      <section className="bpm-kpi-grid">
        <div className="bpm-kpi-card">
          <div className="bpm-kpi-label">
            {viewMode === "OPEN" ? "Combined Live MTM" : "Combined Realized P&L"}
          </div>
          <div
            className={`bpm-kpi-value bpm-num ${
              kpis.totalPnl >= 0 ? "bpm-pos" : "bpm-neg"
            }`}
          >
            {formatINR(kpis.totalPnl, true)}
          </div>
          <div className="bpm-kpi-sub bpm-num">
            <span>Kite: {formatINR(kpis.zerodhaPnl, true)}</span>
            <span className="bpm-sep">·</span>
            <span>Angel: {formatINR(kpis.angelPnl, true)}</span>
          </div>
        </div>

        <div className="bpm-kpi-card">
          <div className="bpm-kpi-label">
            {activeBrokerMeta.shortCode} · Exposure &amp; Hedge
          </div>
          <div className="bpm-kpi-value bpm-num">
            {kpis.totalCount}{" "}
            <span className="bpm-kpi-unit">
              {kpis.totalCount === 1 ? "Position" : "Positions"}
              {kpis.totalLegs > kpis.totalCount ? ` (${kpis.totalLegs} legs)` : ""}
            </span>
          </div>
          <div className="bpm-kpi-pills">
            <span className="bpm-pill bpm-pill-hedged">
              <ShieldIcon /> {kpis.hedgedCount} Hedged
            </span>
            <span
              className={`bpm-pill ${
                kpis.nakedCount > 0 ? "bpm-pill-naked" : "bpm-pill-muted"
              }`}
            >
              {kpis.nakedCount} Naked
            </span>
          </div>
        </div>

        <div className="bpm-kpi-card">
          <div className="bpm-kpi-label">
            {activeBrokerMeta.shortCode} · Risk Health
          </div>
          <div className="bpm-health-summary">
            <div className="bpm-health-item">
              <span className="bpm-badge bpm-badge-CRITICAL">CRIT</span>
              <strong className="bpm-num">{kpis.criticalCount}</strong>
            </div>
            <div className="bpm-health-item">
              <span className="bpm-badge bpm-badge-WARNING">WARN</span>
              <strong className="bpm-num">{kpis.warningCount}</strong>
            </div>
            <div className="bpm-health-item">
              <span className="bpm-badge bpm-badge-WATCH">WATCH</span>
              <strong className="bpm-num">{kpis.watchCount}</strong>
            </div>
            <div className="bpm-health-item">
              <span className="bpm-badge bpm-badge-OK">OK</span>
              <strong className="bpm-num">{kpis.okCount}</strong>
            </div>
          </div>
        </div>

        <div className="bpm-kpi-card bpm-kpi-status">
          <div className="bpm-kpi-label">Last Refresh</div>
          <div className="bpm-kpi-value bpm-kpi-time bpm-num">
            {lastUpdated ? formatTime(lastUpdated) : "—"}
          </div>
          <div className="bpm-kpi-sub">
            {viewMode === "OPEN"
              ? "Auto-polls every 30s when tab active"
              : "Closed today & earlier (newest first)"}
          </div>
        </div>
      </section>

      {/* Two Broker Tabs */}
      <div className="bpm-broker-tabs" role="tablist" aria-label="Select broker">
        {BROKERS.map((brokerMeta) => {
          const summary = brokerSummaries[brokerMeta.key];
          const isSelected = activeBroker === brokerMeta.key;
          return (
            <button
              key={brokerMeta.key}
              type="button"
              role="tab"
              aria-selected={isSelected}
              className={`bpm-broker-tab bpm-tab-${brokerMeta.accent} ${
                isSelected ? "active" : ""
              }`}
              onClick={() => setActiveBroker(brokerMeta.key)}
            >
              <div className="bpm-tab-left">
                <span className={`bpm-broker-tag bpm-tag-${brokerMeta.accent}`}>
                  {brokerMeta.shortCode}
                </span>
                <div className="bpm-tab-titles">
                  <span className="bpm-tab-name">{brokerMeta.label}</span>
                  <span className="bpm-tab-meta">
                    {summary.count} {summary.count === 1 ? "pos" : "pos"}
                    {summary.legCount > summary.count
                      ? ` (${summary.legCount} legs)`
                      : ""}
                    {viewMode === "OPEN" && summary.naked > 0
                      ? ` · ${summary.naked} naked`
                      : ""}
                  </span>
                </div>
              </div>

              <div className="bpm-tab-right bpm-num">
                {viewMode === "OPEN" && summary.critical > 0 && (
                  <span className="bpm-badge bpm-badge-CRITICAL">
                    {summary.critical} CRIT
                  </span>
                )}
                <span
                  className={`bpm-tab-pnl ${
                    summary.pnl >= 0 ? "bpm-pos" : "bpm-neg"
                  }`}
                >
                  {formatINR(summary.pnl, true)}
                </span>
              </div>
            </button>
          );
        })}
      </div>

      {/* Toolbar */}
      <section className="bpm-toolbar">
        <div className="bpm-toolbar-left">
          <div className="bpm-segmented">
            <button
              className={viewMode === "OPEN" ? "active" : ""}
              onClick={() => {
                setViewMode("OPEN");
                setHealthFilter("ALL");
              }}
            >
              Open Positions
            </button>
            <button
              className={viewMode === "CLOSED" ? "active" : ""}
              onClick={() => {
                setViewMode("CLOSED");
                setHealthFilter("ALL");
              }}
            >
              Closed History
            </button>
          </div>

          {viewMode === "OPEN" && (
            <div className="bpm-filter-chips">
              {[
                { id: "ALL", label: "All" },
                { id: "CRITICAL", label: `Critical (${kpis.criticalCount})` },
                {
                  id: "WARNING",
                  label: `Alerts (${kpis.criticalCount + kpis.warningCount})`,
                },
                { id: "NAKED", label: `Naked (${kpis.nakedCount})` },
              ].map((chip) => (
                <button
                  key={chip.id}
                  className={`bpm-chip ${
                    healthFilter === chip.id ? "active" : ""
                  }`}
                  onClick={() => setHealthFilter(chip.id)}
                >
                  {chip.label}
                </button>
              ))}
            </div>
          )}
        </div>

        <div className="bpm-toolbar-right">
          <input
            type="text"
            className="bpm-search"
            placeholder={`Filter ${activeBrokerMeta.shortCode} symbol, strike...`}
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
          />
        </div>
      </section>

      {error && (
        <div className="bpm-error-banner">
          <span>Unable to reach monitor API: {error}</span>
          <button
            className="bpm-btn bpm-btn-ghost"
            onClick={() => fetchPositions(false)}
          >
            Retry
          </button>
        </div>
      )}

      {/* Active Broker Table */}
      <main className="bpm-single-broker-view">
        <BrokerTableCard
          meta={activeBrokerMeta}
          groups={visibleGroups}
          loading={loading}
          viewMode={viewMode}
          onSelectGroup={setSelectedGroup}
        />
      </main>

      {/* Slide-Over Detail Drawer (Supports Both Single-Leg & Multi-Leg Strategies) */}
      {selectedGroup && (
        <PositionDetailDrawer
          group={selectedGroup}
          viewMode={viewMode}
          onClose={() => setSelectedGroup(null)}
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

// ---------- Broker Table Card (Grouped Strategy Rows + Expandable Legs) ----------

function BrokerTableCard({ meta, groups, loading, viewMode, onSelectGroup }) {
  const [expanded, setExpanded] = useState({});

  const toggleExpand = (e, key) => {
    e.stopPropagation();
    setExpanded((prev) => ({ ...prev, [key]: !prev[key] }));
  };

  const stats = useMemo(() => {
    let pnl = 0;
    let naked = 0;
    let critical = 0;
    for (const g of groups) {
      pnl += g.netPnl;
      if (!g.hedged) naked++;
      if (g.healthStatus === "CRITICAL") critical++;
    }
    return { pnl, naked, critical };
  }, [groups]);

  return (
    <section
      className={`bpm-broker-card bpm-accent-${meta.accent}`}
      role="tabpanel"
    >
      <div className="bpm-broker-header">
        <div className="bpm-broker-identity">
          <span className={`bpm-broker-tag bpm-tag-${meta.accent}`}>
            {meta.shortCode}
          </span>
          <div>
            <h2 className="bpm-broker-name">{meta.label}</h2>
            <p className="bpm-broker-sub">
              {meta.subtitle} ·{" "}
              {viewMode === "OPEN" ? "Live Open Positions" : "Closed Trade History"}
            </p>
          </div>
        </div>

        <div className="bpm-broker-metrics">
          <div className="bpm-broker-counts">
            <span className="bpm-mini-stat">
              {groups.length} {groups.length === 1 ? "position" : "positions"}
            </span>
            {viewMode === "OPEN" && stats.naked > 0 && (
              <span className="bpm-mini-stat bpm-mini-naked">
                {stats.naked} naked
              </span>
            )}
            {viewMode === "OPEN" && stats.critical > 0 && (
              <span className="bpm-mini-stat bpm-mini-crit">
                {stats.critical} critical
              </span>
            )}
          </div>
          <div
            className={`bpm-broker-pnl bpm-num ${
              stats.pnl >= 0 ? "bpm-pos" : "bpm-neg"
            }`}
          >
            {formatINR(stats.pnl, true)}
          </div>
        </div>
      </div>

      <div className="bpm-table-wrap">
        {loading ? (
          <div className="bpm-empty-state">
            Loading {meta.label} positions...
          </div>
        ) : groups.length === 0 ? (
          <div className="bpm-empty-state">
            <p>
              No {viewMode === "OPEN" ? "open" : "closed"} positions found for{" "}
              <strong>{meta.label}</strong>.
            </p>
            {meta.key === "ZERODHA" && viewMode === "OPEN" && (
              <a
                href={ZERODHA_LOGIN_URL}
                target="_blank"
                rel="noreferrer"
                className="bpm-inline-link"
              >
                Ensure today&apos;s Zerodha OAuth login is active &rarr;
              </a>
            )}
          </div>
        ) : (
          <table className="bpm-table bpm-table-blocks">
            <thead>
              <tr>
                <th>Contract</th>
                <th>Side &amp; Strategy</th>
                <th>Entry Snapshot</th>
                <th>{viewMode === "OPEN" ? "Current State" : "Exit State"}</th>
                <th className="bpm-align-right">
                  {viewMode === "OPEN" ? "MTM" : "Realized P&L"}
                </th>
                <th>Health &amp; Advisory</th>
              </tr>
            </thead>
            <tbody>
              {groups.map((grp) => {
                const isOpenExpand = Boolean(expanded[grp.groupKey]);
                const pxMovePct = pctDiff(grp.entryPremium, grp.livePremium);
                const pxFavorable =
                  pxMovePct === null
                    ? null
                    : grp.isNetSell
                    ? pxMovePct <= 0
                    : pxMovePct >= 0;
                const spotMovePct = pctDiff(grp.entrySpotPrice, grp.spotPrice);
                const hasSuggestion = Boolean(parseSuggestion(grp.suggestion));
                const health = grp.healthStatus;
                const singleLeg = !grp.isMulti ? grp.legs[0] : null;
                const singleOiDelta =
                  singleLeg && singleLeg.oiChangePctVsEntry != null
                    ? Number(singleLeg.oiChangePctVsEntry)
                    : null;

                return (
                  <React.Fragment key={grp.groupKey}>
                    {/* Primary Combined Position Row */}
                    <tr
                      className={`bpm-row ${
                        viewMode === "OPEN" ? `bpm-row-${health}` : ""
                      }`}
                      onClick={() => onSelectGroup(grp)}
                      title="Click for full breakdown and hedge details"
                    >
                      {/* 1. Contract */}
                      <td>
                        <div className="bpm-contract-head">
                          {grp.isMulti && (
                            <button
                              type="button"
                              className={`bpm-expand-btn ${
                                isOpenExpand ? "open" : ""
                              }`}
                              onClick={(e) => toggleExpand(e, grp.groupKey)}
                              title={
                                isOpenExpand
                                  ? "Hide individual legs"
                                  : "Expand individual legs"
                              }
                            >
                              ▸
                            </button>
                          )}
                          <div>
                            <div className="bpm-sym-primary">
                              {grp.displayTitle}
                              {grp.isMulti && (
                                <span className="bpm-legs-pill">
                                  {grp.legs.length} LEGS
                                </span>
                              )}
                            </div>
                            {grp.isMulti && (
                              <div className="bpm-legs-strikes bpm-num">
                                {grp.legsSummary}
                              </div>
                            )}
                          </div>
                        </div>
                        <div className="bpm-sym-meta">
                          <span>{grp.exchange}</span>
                          <span>{grp.product}</span>
                          {grp.expiryDate && <span>{grp.expiryDate}</span>}
                          {viewMode === "CLOSED" ? (
                            <span className="bpm-day-chip">
                              Closed {formatDateTime(grp.timestamp)}
                            </span>
                          ) : grp.daysInPosition ? (
                            <span className="bpm-day-chip">
                              D{grp.daysInPosition}
                            </span>
                          ) : null}
                        </div>
                      </td>

                      {/* 2. Side & Strategy */}
                      <td>
                        <div className="bpm-side-row">
                          <span
                            className={`bpm-side-badge ${
                              grp.isNetSell ? "bpm-side-sell" : "bpm-side-buy"
                            }`}
                          >
                            {grp.sideBadgeText}
                          </span>
                          <span
                            className={`bpm-hedge-badge ${
                              grp.hedged ? "bpm-is-hedged" : "bpm-is-naked"
                            }`}
                          >
                            {grp.hedged ? "HEDGED" : "NAKED"}
                          </span>
                        </div>
                        <div className="bpm-strategy-text">
                          {cleanStrategyLabel(grp.strategyLabel)}
                        </div>
                      </td>

                      {/* 3. Entry Snapshot */}
                      <td className="bpm-num">
                        <div className="bpm-block-cell">
                          <div className="bpm-block-head">
                            <span className="bpm-px-main">
                              {grp.isMulti ? "Net " : ""}₹
                              {formatPrice(grp.entryPremium)}
                            </span>
                            <span className="bpm-time-chip">
                              {formatDateTime(grp.entryDate)}
                            </span>
                          </div>
                          <div className="bpm-block-kv">
                            <span className="bpm-kv-label">Spot</span>
                            <span className="bpm-kv-val">
                              {grp.entrySpotPrice
                                ? formatPrice(grp.entrySpotPrice)
                                : "—"}
                            </span>
                          </div>
                          <div className="bpm-block-kv">
                            <span className="bpm-kv-label">OI</span>
                            <span className="bpm-kv-val">
                              {!grp.isMulti
                                ? formatOI(singleLeg?.entryStrikeOi)
                                : grp.legs
                                    .filter((l) => l.entryStrikeOi != null)
                                    .map(
                                      (l) =>
                                        `${l.optionType || ""} ${formatOI(
                                          l.entryStrikeOi
                                        )}`
                                    )
                                    .join(" · ") || "—"}
                            </span>
                          </div>
                        </div>
                      </td>

                      {/* 4. Current State */}
                      <td className="bpm-num">
                        <div className="bpm-block-cell">
                          <div className="bpm-block-head">
                            <span className="bpm-px-main">
                              {grp.isMulti ? "Net " : ""}₹
                              {formatPrice(grp.livePremium)}
                            </span>
                            {pxMovePct !== null && (
                              <span
                                className={`bpm-delta-chip ${
                                  pxFavorable ? "bpm-pos" : "bpm-neg"
                                }`}
                              >
                                {pxMovePct > 0
                                  ? `+${pxMovePct.toFixed(1)}%`
                                  : `${pxMovePct.toFixed(1)}%`}
                              </span>
                            )}
                          </div>

                          <div className="bpm-block-kv">
                            <span className="bpm-kv-label">Spot</span>
                            <span className="bpm-kv-val">
                              {grp.spotPrice ? formatPrice(grp.spotPrice) : "—"}
                              {spotMovePct !== null && (
                                <span
                                  className={`bpm-inline-delta ${
                                    spotMovePct >= 0 ? "bpm-pos" : "bpm-neg"
                                  }`}
                                >
                                  ({spotMovePct > 0 ? "+" : ""}
                                  {spotMovePct.toFixed(1)}%)
                                </span>
                              )}
                            </span>
                            {grp.dailyTrend && (
                              <span
                                className={`bpm-trend-chip bpm-trend-${grp.dailyTrend.toUpperCase()}`}
                              >
                                {grp.dailyTrend}
                              </span>
                            )}
                          </div>

                          <div className="bpm-block-kv">
                            <span className="bpm-kv-label">OI</span>
                            <span className="bpm-kv-val">
                              {!grp.isMulti ? (
                                <>
                                  <strong>
                                    {formatOI(singleLeg?.currentStrikeOi)}
                                  </strong>
                                  {singleOiDelta !== null && (
                                    <span
                                      className={`bpm-inline-delta ${
                                        singleOiDelta <= -30
                                          ? "bpm-neg"
                                          : singleOiDelta >= 15
                                          ? "bpm-pos"
                                          : "bpm-muted"
                                      }`}
                                    >
                                      (
                                      {singleOiDelta > 0
                                        ? `+${singleOiDelta.toFixed(1)}%`
                                        : `${singleOiDelta.toFixed(1)}%`}
                                      )
                                    </span>
                                  )}
                                </>
                              ) : (
                                grp.legs
                                  .filter((l) => l.currentStrikeOi != null)
                                  .map((l, idx) => {
                                    const d =
                                      l.oiChangePctVsEntry != null
                                        ? Number(l.oiChangePctVsEntry)
                                        : null;
                                    return (
                                      <span
                                        key={l.id || idx}
                                        className="bpm-multi-oi-item"
                                      >
                                        {idx > 0 && (
                                          <span className="bpm-sep">·</span>
                                        )}
                                        {l.optionType || ""}{" "}
                                        <strong>
                                          {formatOI(l.currentStrikeOi)}
                                        </strong>
                                        {d !== null && (
                                          <span
                                            className={`bpm-inline-delta ${
                                              d <= -30
                                                ? "bpm-neg"
                                                : d >= 15
                                                ? "bpm-pos"
                                                : "bpm-muted"
                                            }`}
                                          >
                                            ({d > 0 ? `+${d.toFixed(0)}%` : `${d.toFixed(0)}%`})
                                          </span>
                                        )}
                                      </span>
                                    );
                                  })
                              )}
                              {grp.isMulti &&
                                grp.legs.every(
                                  (l) => l.currentStrikeOi == null
                                ) &&
                                "—"}
                            </span>
                          </div>

                          {(grp.putWallStrike ||
                            grp.callWallStrike ||
                            grp.atr14) && (
                            <div className="bpm-block-foot">
                              {grp.putWallStrike && (
                                <span>PE {Number(grp.putWallStrike)}</span>
                              )}
                              {grp.putWallStrike && grp.callWallStrike && (
                                <span className="bpm-sep">/</span>
                              )}
                              {grp.callWallStrike && (
                                <span>CE {Number(grp.callWallStrike)}</span>
                              )}
                              {grp.atr14 && (
                                <>
                                  <span className="bpm-sep">·</span>
                                  <span>ATR {formatPrice(grp.atr14)}</span>
                                </>
                              )}
                            </div>
                          )}
                        </div>
                      </td>

                      {/* 5. MTM Block */}
                      <td className="bpm-align-right bpm-num">
                        <div
                          className={`bpm-pnl-main bpm-pnl-lg ${
                            grp.netPnl >= 0 ? "bpm-pos" : "bpm-neg"
                          }`}
                        >
                          {formatINR(grp.netPnl, true)}
                        </div>

                        {grp.isMulti ? (
                          <div className="bpm-pnl-stack">
                            {grp.legs.map((l, idx) => {
                              const lp =
                                Number(
                                  viewMode === "OPEN"
                                    ? l.unrealizedPnl
                                    : l.realizedPnl
                                ) || 0;
                              return (
                                <span key={l.id || idx}>
                                  {shortLegTag(l)}{" "}
                                  <strong
                                    className={lp >= 0 ? "bpm-pos" : "bpm-neg"}
                                  >
                                    {formatCompactINR(lp)}
                                  </strong>
                                </span>
                              );
                            })}
                          </div>
                        ) : (
                          <div className="bpm-pnl-stack">
                            {grp.peakPnl != null && (
                              <span>Pk {formatINR(grp.peakPnl)}</span>
                            )}
                            {grp.worstPnl != null &&
                              Number(grp.worstPnl) < 0 && (
                                <span className="bpm-neg">
                                  Min {formatINR(grp.worstPnl)}
                                </span>
                              )}
                          </div>
                        )}

                        {viewMode === "OPEN" &&
                          grp.consecutiveBleedCount >= 2 && (
                            <div className="bpm-bleed-wrap">
                              <span className="bpm-bleed-chip">
                                Bleed ×{grp.consecutiveBleedCount}
                              </span>
                            </div>
                          )}
                      </td>

                      {/* 6. Health & Advisory */}
                      <td>
                        <div className="bpm-health-cell-top">
                          {viewMode === "CLOSED" ? (
                            <span className="bpm-badge bpm-badge-CLOSED">
                              CLOSED
                            </span>
                          ) : (
                            <span className={`bpm-badge bpm-badge-${health}`}>
                              {health}
                            </span>
                          )}
                          {viewMode === "OPEN" && hasSuggestion && (
                            <span className="bpm-hedge-tip">Hedge Ready</span>
                          )}
                        </div>
                        <div className="bpm-reason-multiline">
                          {grp.reasoning}
                        </div>
                      </td>
                    </tr>

                    {/* Optional Inline Expanded Sub-Rows for Individual Legs */}
                    {grp.isMulti &&
                      isOpenExpand &&
                      grp.legs.map((leg, idx) => {
                        const legPnl =
                          Number(
                            viewMode === "OPEN"
                              ? leg.unrealizedPnl
                              : leg.realizedPnl
                          ) || 0;
                        const legLive =
                          viewMode === "OPEN"
                            ? leg.currentPremium
                            : leg.exitPremium;
                        const legMove = pctDiff(leg.entryPremium, legLive);
                        const legSell = leg.side === "SELL";
                        const legFav =
                          legMove === null
                            ? null
                            : legSell
                            ? legMove <= 0
                            : legMove >= 0;
                        const legOiPct =
                          leg.oiChangePctVsEntry != null
                            ? Number(leg.oiChangePctVsEntry)
                            : null;

                        return (
                          <tr
                            key={leg.id || `${grp.groupKey}-leg-${idx}`}
                            className="bpm-subrow"
                            onClick={() => onSelectGroup(grp)}
                          >
                            <td className="bpm-subrow-indent">
                              <div className="bpm-sub-sym">
                                └ {leg.tradingsymbol}
                              </div>
                            </td>
                            <td>
                              <span
                                className={`bpm-side-badge ${
                                  legSell ? "bpm-side-sell" : "bpm-side-buy"
                                }`}
                              >
                                {leg.side} {Math.abs(leg.quantity || 0)}
                              </span>
                            </td>
                            <td className="bpm-num">
                              <div>₹{formatPrice(leg.entryPremium)}</div>
                              <div className="bpm-sub-muted">
                                OI {formatOI(leg.entryStrikeOi)}
                              </div>
                            </td>
                            <td className="bpm-num">
                              <div>
                                ₹{formatPrice(legLive)}{" "}
                                {legMove !== null && (
                                  <span
                                    className={legFav ? "bpm-pos" : "bpm-neg"}
                                  >
                                    (
                                    {legMove > 0
                                      ? `+${legMove.toFixed(1)}%`
                                      : `${legMove.toFixed(1)}%`}
                                    )
                                  </span>
                                )}
                              </div>
                              <div className="bpm-sub-muted">
                                OI {formatOI(leg.currentStrikeOi)}
                                {legOiPct !== null && (
                                  <span className="bpm-inline-delta">
                                    ({legOiPct > 0 ? `+${legOiPct}%` : `${legOiPct}%`})
                                  </span>
                                )}
                              </div>
                            </td>
                            <td className="bpm-align-right bpm-num">
                              <strong
                                className={legPnl >= 0 ? "bpm-pos" : "bpm-neg"}
                              >
                                {formatINR(legPnl, true)}
                              </strong>
                            </td>
                            <td>
                              <span
                                className={`bpm-badge bpm-badge-${(
                                  leg.healthStatus || "OK"
                                ).toUpperCase()}`}
                              >
                                {leg.healthStatus || "OK"}
                              </span>
                            </td>
                          </tr>
                        );
                      })}
                  </React.Fragment>
                );
              })}
            </tbody>
          </table>
        )}
      </div>
    </section>
  );
}

// ---------- Slide-Over Position Detail Drawer ----------

function PositionDetailDrawer({ group, viewMode, onClose }) {
  const suggestion = parseSuggestion(group.suggestion);
  const health = group.healthStatus;

  return (
    <div className="bpm-overlay" onClick={onClose}>
      <aside className="bpm-drawer" onClick={(e) => e.stopPropagation()}>
        <div className="bpm-drawer-header">
          <div>
            <div className="bpm-drawer-badges">
              <span
                className={`bpm-badge ${
                  viewMode === "CLOSED"
                    ? "bpm-badge-CLOSED"
                    : `bpm-badge-${health}`
                }`}
              >
                {viewMode === "CLOSED" ? "CLOSED" : health}
              </span>
              <span className="bpm-pill bpm-pill-muted">{group.broker}</span>
              <span className="bpm-pill bpm-pill-muted">
                {cleanStrategyLabel(group.strategyLabel)}
              </span>
            </div>
            <h3 className="bpm-drawer-title">
              {group.displayTitle}
              {group.isMulti ? ` · ${group.legsSummary}` : ""}
            </h3>
            <p className="bpm-drawer-sub">
              {group.exchange} · {group.product} · Expiry{" "}
              {group.expiryDate || "—"} ·{" "}
              {viewMode === "CLOSED" ? "Closed" : "Updated"}{" "}
              {formatDateTime(group.timestamp)}
            </p>
          </div>
          <button className="bpm-icon-btn" onClick={onClose} aria-label="Close">
            <CloseIcon />
          </button>
        </div>

        <div className="bpm-drawer-body">
          {/* Strategy Summary Grid */}
          <div className="bpm-detail-grid bpm-num">
            <div className="bpm-detail-box">
              <span>
                {viewMode === "OPEN" ? "Net Live MTM" : "Net Realized P&L"}
              </span>
              <strong className={group.netPnl >= 0 ? "bpm-pos" : "bpm-neg"}>
                {formatINR(group.netPnl, true)}
              </strong>
            </div>
            <div className="bpm-detail-box">
              <span>
                {group.isMulti ? "Net Entry → Live" : "Entry → Current"}
              </span>
              <strong>
                ₹{formatPrice(group.entryPremium)} &rarr; ₹
                {formatPrice(group.livePremium)}
              </strong>
            </div>
            <div className="bpm-detail-box">
              <span>Tracked Since</span>
              <strong>{formatDateTime(group.entryDate)}</strong>
            </div>
            <div className="bpm-detail-box">
              <span>Spot (Entry &rarr; Now)</span>
              <strong>
                {formatPrice(group.entrySpotPrice)} &rarr;{" "}
                {formatPrice(group.spotPrice)}
              </strong>
            </div>
          </div>

          {/* Individual Legs Section (especially clear for Straddles / Spreads) */}
          <div className="bpm-drawer-section">
            <h4>
              {group.isMulti
                ? `Constituent Legs (${group.legs.length})`
                : "Leg Details"}
            </h4>
            <div className="bpm-leg-cards bpm-num">
              {group.legs.map((leg, idx) => {
                const lp =
                  Number(
                    viewMode === "OPEN" ? leg.unrealizedPnl : leg.realizedPnl
                  ) || 0;
                const livePx =
                  viewMode === "OPEN" ? leg.currentPremium : leg.exitPremium;
                return (
                  <div key={leg.id || idx} className="bpm-leg-detail-card">
                    <div className="bpm-leg-detail-top">
                      <strong>{leg.tradingsymbol}</strong>
                      <span className={lp >= 0 ? "bpm-pos" : "bpm-neg"}>
                        {formatINR(lp, true)}
                      </span>
                    </div>
                    <div className="bpm-leg-detail-meta">
                      <span>
                        {leg.side} {Math.abs(leg.quantity || 0)}
                      </span>
                      <span>
                        ₹{formatPrice(leg.entryPremium)} &rarr; ₹
                        {formatPrice(livePx)}
                      </span>
                      <span>
                        OI: {formatOI(leg.entryStrikeOi)} &rarr;{" "}
                        {formatOI(leg.currentStrikeOi)}
                        {leg.oiChangePctVsEntry != null
                          ? ` (${Number(leg.oiChangePctVsEntry).toFixed(1)}%)`
                          : ""}
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>
          </div>

          {/* OI Walls & Anchors */}
          <div className="bpm-drawer-section">
            <h4>Institutional Walls &amp; Macro Context</h4>
            <div className="bpm-kv-list bpm-num">
              <div>
                <span>Max Put Wall</span>
                <strong>
                  {group.putWallStrike || "—"} ({formatOI(group.putWallOi)})
                </strong>
              </div>
              <div>
                <span>Max Call Wall</span>
                <strong>
                  {group.callWallStrike || "—"} ({formatOI(group.callWallOi)})
                </strong>
              </div>
              <div>
                <span>14-Day ATR / Daily Trend</span>
                <strong>
                  {formatPrice(group.atr14)} / {group.dailyTrend || "—"}
                </strong>
              </div>
              <div>
                <span>Expiry High / Low Anchor</span>
                <strong>
                  {formatPrice(group.expiryHighAnchor)} /{" "}
                  {formatPrice(group.expiryLowAnchor)}
                </strong>
              </div>
              <div>
                <span>Consecutive Bleed Cycles</span>
                <strong>{group.consecutiveBleedCount || 0}</strong>
              </div>
            </div>
          </div>

          {/* Advisory Rule Findings */}
          <div className="bpm-drawer-section">
            <h4>
              {viewMode === "CLOSED"
                ? "Exit Summary"
                : "Risk Advisory Findings"}
            </h4>
            <ul className="bpm-findings-list">
              {group.findings.length > 0 ? (
                group.findings.map((f, idx) => <li key={idx}>{f}</li>)
              ) : (
                <li>Healthy — thesis and hedge structure intact.</li>
              )}
            </ul>
          </div>

          {/* Suggested Hedge */}
          {suggestion && (
            <div className="bpm-drawer-section bpm-hedge-card">
              <h4>
                Suggested Hedge ({suggestion.spreadType?.replace(/_/g, " ")})
              </h4>
              <div className="bpm-hedge-legs bpm-num">
                {suggestion.sellLeg && (
                  <div className="bpm-leg-box bpm-leg-sell">
                    <span>SELL LEG</span>
                    <strong>
                      {suggestion.sellLeg.strike}{" "}
                      {suggestion.sellLeg.optionType}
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
                    {formatINR(suggestion.maxProfit)} /{" "}
                    {formatINR(suggestion.maxLoss)}
                  </strong>
                </div>
                <div>
                  <span>Breakeven / R:R</span>
                  <strong>
                    {formatPrice(suggestion.breakeven)} /{" "}
                    {suggestion.riskReward}
                  </strong>
                </div>
              </div>
            </div>
          )}
        </div>
      </aside>
    </div>
  );
}

// ---------- Monitor Config Modal ----------

function MonitorConfigModal({ config, setConfig, saving, onClose, onSubmit }) {
  const update = (key, val) => setConfig((prev) => ({ ...prev, [key]: val }));

  return (
    <div className="bpm-overlay" onClick={onClose}>
      <div className="bpm-modal" onClick={(e) => e.stopPropagation()}>
        <div className="bpm-drawer-header">
          <div>
            <h3 className="bpm-drawer-title">
              Monitor Thresholds &amp; Schedule
            </h3>
            <p className="bpm-drawer-sub">
              Applies immediately without restarting Spring Boot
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
                onChange={(e) =>
                  update("crossBrokerGrouping", e.target.checked)
                }
              />
              <span>Cross-Broker Hedge Grouping</span>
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
              Normal Interval (min)
              <input
                type="number"
                min="1"
                value={config.intervalMinutes ?? 15}
                onChange={(e) =>
                  update("intervalMinutes", Number(e.target.value))
                }
              />
            </label>
            <label>
              Critical Interval (min)
              <input
                type="number"
                min="1"
                value={config.criticalIntervalMinutes ?? 3}
                onChange={(e) =>
                  update("criticalIntervalMinutes", Number(e.target.value))
                }
              />
            </label>
            <label>
              Unhedged Loss Warn (₹)
              <input
                type="number"
                value={config.unhedgedLossWarn ?? 5000}
                onChange={(e) =>
                  update("unhedgedLossWarn", Number(e.target.value))
                }
              />
            </label>
            <label>
              Unhedged Loss Critical (₹)
              <input
                type="number"
                value={config.unhedgedLossCritical ?? 10000}
                onChange={(e) =>
                  update("unhedgedLossCritical", Number(e.target.value))
                }
              />
            </label>
            <label>
              Loss Re-Alert Step (₹)
              <input
                type="number"
                value={config.lossStepAlert ?? 3000}
                onChange={(e) =>
                  update("lossStepAlert", Number(e.target.value))
                }
              />
            </label>
            <label>
              OI Unwind Warn (%)
              <input
                type="number"
                step="1"
                value={config.oiUnwindWarnPct ?? 45}
                onChange={(e) =>
                  update("oiUnwindWarnPct", Number(e.target.value))
                }
              />
            </label>
            <label>
              Profit Giveback (%)
              <input
                type="number"
                step="1"
                value={config.profitGivebackPct ?? 40}
                onChange={(e) =>
                  update("profitGivebackPct", Number(e.target.value))
                }
              />
            </label>
            <label>
              Delta Warn Threshold
              <input
                type="number"
                step="0.05"
                value={config.deltaWarnThreshold ?? 0.4}
                onChange={(e) =>
                  update("deltaWarnThreshold", Number(e.target.value))
                }
              />
            </label>
          </div>

          <div className="bpm-modal-footer">
            <button
              type="button"
              className="bpm-btn bpm-btn-ghost"
              onClick={onClose}
            >
              Cancel
            </button>
            <button
              type="submit"
              className="bpm-btn bpm-btn-primary"
              disabled={saving}
            >
              {saving ? "Saving..." : "Apply Changes"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
}
