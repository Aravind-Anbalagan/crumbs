import React, { useState, useEffect, useCallback, useMemo, useRef } from "react";
import { useOutletContext } from "react-router-dom";
import "./BrokerPositionMonitor.css";
import {
  BROKERS,
  EXIT_API,
  MONITOR_API,
  POLL_INTERVAL_MS,
  RISK_CATEGORIES,
  ZERODHA_LOGIN_URL,
  cleanStrategyLabel,
  formatCompactINR,
  formatDateTime,
  formatExpiryShort,
  formatINR,
  formatTime,
  groupBrokerPositions,
  healthRank,
  isWindowOpenIST,
  shortLegTag,
} from "./broker-monitor/monitorUtils";
import {
  CloseIcon,
  OiJourneyTrack,
  PriceJourneyTrack,
  RefreshIcon,
  SettingsIcon,
  SpotWallsVisual,
} from "./broker-monitor/MonitorVisuals";
import { MonitorConfigModal, PositionDetailDialog } from "./broker-monitor/MonitorModals";
import { ActiveExitJobsBar, PositionExitModal } from "./broker-monitor/PositionExitModal";

export default function BrokerPositionMonitor() {
  const { theme = "dark" } = useOutletContext() || {};

  const [viewMode, setViewMode] = useState("OPEN");
  const [activeBroker, setActiveBroker] = useState("ZERODHA");
  const [positions, setPositions] = useState([]);
  const [loading, setLoading] = useState(true);
  const [syncing, setSyncing] = useState(false);
  const [error, setError] = useState(null);
  const [lastUpdated, setLastUpdated] = useState(null);
  const [tabVisible, setTabVisible] = useState(!document.hidden);
  const [nowTick, setNowTick] = useState(() => new Date());

  const [categoryFilter, setCategoryFilter] = useState("ALL");
  const [segmentFilter, setSegmentFilter] = useState("ALL");
  const [sortBy, setSortBy] = useState("RISK");
  const [searchQuery, setSearchQuery] = useState("");

  const [selectedGroupKey, setSelectedGroupKey] = useState(null);
  const [configOpen, setConfigOpen] = useState(false);
  const [config, setConfig] = useState(null);
  const [savingConfig, setSavingConfig] = useState(false);
  const [toast, setToast] = useState(null);
  const toastTimerRef = useRef(null);

  // Exit modal & live chasing jobs state
  const [exitTarget, setExitTarget] = useState(null);
  const [exitJobs, setExitJobs] = useState([]);
  const [dismissedJobs, setDismissedJobs] = useState(() => new Set());
  const prevRunningIdsRef = useRef(new Set());

  const showToast = useCallback((message, type = "info") => {
    setToast({ message, type });
    clearTimeout(toastTimerRef.current);
    toastTimerRef.current = setTimeout(() => setToast(null), 4000);
  }, []);

  useEffect(() => () => clearTimeout(toastTimerRef.current), []);

  const marketStatus = useMemo(() => {
    const nseStart = config?.nseStart || "09:15";
    const nseEnd = config?.nseEnd || "15:30";
    const mcxStart = config?.mcxStart || "09:00";
    const mcxEnd = config?.mcxEnd || "23:55";
    const nseOpen = isWindowOpenIST(nseStart, nseEnd, 555, 930, nowTick);
    const mcxOpen = isWindowOpenIST(mcxStart, mcxEnd, 540, 1435, nowTick);
    return {
      nseOpen,
      mcxOpen,
      anyOpen: nseOpen || mcxOpen || Boolean(config?.bypassMarketHours),
      nseStart,
      nseEnd,
      mcxStart,
      mcxEnd,
    };
  }, [config, nowTick]);

  const fetchPositions = useCallback(
      async (silent = false) => {
        if (!silent) setLoading(true);
        try {
          const res = await fetch(
              viewMode === "OPEN" ? `${MONITOR_API}/positions` : `${MONITOR_API}/positions/closed`
          );
          if (!res.ok) throw new Error(`HTTP ${res.status}`);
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
      if (res.ok) setConfig(await res.json());
    } catch {}
  }, []);

  const fetchExitJobs = useCallback(async () => {
    try {
      const res = await fetch(`${EXIT_API}/jobs/active`);
      if (!res.ok) return;
      const list = await res.json();
      if (!Array.isArray(list)) return;

      const nowRunning = new Set(list.filter((j) => j.status === "RUNNING").map((j) => j.jobId));
      const justFinished = [...prevRunningIdsRef.current].some((id) => !nowRunning.has(id));
      prevRunningIdsRef.current = nowRunning;

      setExitJobs(list);
      if (justFinished) {
        fetchPositions(true);
      }
    } catch {}
  }, [fetchPositions]);

  useEffect(() => {
    fetchPositions(false);
    fetchConfig();
  }, [fetchPositions, fetchConfig]);

  useEffect(() => {
    fetchExitJobs();
  }, [fetchExitJobs]);

  const hasRunningExitJob = exitJobs.some((j) => j.status === "RUNNING");

  useEffect(() => {
    if (!hasRunningExitJob) return;
    const id = setInterval(fetchExitJobs, 2000);
    return () => clearInterval(id);
  }, [hasRunningExitJob, fetchExitJobs]);

  useEffect(() => {
    const onVis = () => {
      const vis = !document.hidden;
      setTabVisible(vis);
      if (vis) {
        setNowTick(new Date());
        if (viewMode === "OPEN" && marketStatus.anyOpen) fetchPositions(true);
        if (hasRunningExitJob) fetchExitJobs();
      }
    };
    document.addEventListener("visibilitychange", onVis);
    return () => document.removeEventListener("visibilitychange", onVis);
  }, [fetchPositions, fetchExitJobs, viewMode, marketStatus.anyOpen, hasRunningExitJob]);

  useEffect(() => {
    if (!tabVisible) return;
    const id = setInterval(() => {
      setNowTick(new Date());
      if (viewMode === "OPEN" && marketStatus.anyOpen) fetchPositions(true);
    }, POLL_INTERVAL_MS);
    return () => clearInterval(id);
  }, [tabVisible, viewMode, marketStatus.anyOpen, fetchPositions]);

  const handleManualSync = async () => {
    setSyncing(true);
    try {
      const res = await fetch(`${MONITOR_API}/run?ignoreHours=true`, { method: "POST" });
      if (!res.ok) throw new Error(`Sync failed (HTTP ${res.status})`);
      const r = await res.json();
      showToast(
          `${r.message || "Sync completed"} · Open legs: ${r.openPositions ?? 0}, Alerts: ${
              r.alertsSent ?? 0
          }`,
          r.anyCritical ? "warn" : "success"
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
          `Monitor updated (${saved.intervalMinutes}m / ${saved.criticalIntervalMinutes}m crit)`,
          "success"
      );
    } catch (err) {
      showToast(err.message || "Failed to update settings", "error");
    } finally {
      setSavingConfig(false);
    }
  };

  const handleExitJobAction = async (jobId, action) => {
    try {
      const res = await fetch(`${EXIT_API}/jobs/${jobId}/${action}`, { method: "POST" });
      if (!res.ok) {
        const body = await res.json().catch(() => null);
        throw new Error(body?.message || `Action failed (HTTP ${res.status})`);
      }
      const updated = await res.json();
      setExitJobs((prev) => prev.map((j) => (j.jobId === jobId ? updated : j)));
    } catch (err) {
      showToast(err.message || "Failed to update exit job", "error");
    }
  };

  const visibleExitJobs = exitJobs.filter(
      (j) => j.status === "RUNNING" || !dismissedJobs.has(j.jobId)
  );

  const allGrouped = useMemo(
      () => groupBrokerPositions(positions, viewMode),
      [positions, viewMode]
  );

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
    for (const g of allGrouped) {
      const b = map[g.broker];
      if (!b) continue;
      b.total++;
      b.legs += g.legs.length;
      b.pnl += g.netPnl;
      b[g.riskCategory]++;
      if (!g.hedged) b.naked++;
      if (g.segment === "MCX") b.mcxCount++;
      else b.nseCount++;
    }
    return map;
  }, [allGrouped]);

  const visibleGroups = useMemo(() => {
    const q = searchQuery.trim().toUpperCase();
    return allGrouped
        .filter((g) => {
          if (g.broker !== activeBroker) return false;
          if (segmentFilter !== "ALL" && g.segment !== segmentFilter) return false;
          if (viewMode === "OPEN" && categoryFilter !== "ALL" && g.riskCategory !== categoryFilter) {
            return false;
          }
          if (!q) return true;
          return (
              g.symbol.toUpperCase().includes(q) ||
              g.strikeSummary.toUpperCase().includes(q) ||
              g.strategyLabel.toUpperCase().includes(q) ||
              g.legs.some((l) => (l.tradingsymbol || "").toUpperCase().includes(q))
          );
        })
        .sort((a, b) => {
          if (viewMode === "CLOSED") {
            return (
                (new Date(b.timestamp || 0).getTime() || 0) -
                (new Date(a.timestamp || 0).getTime() || 0)
            );
          }
          if (sortBy === "MTM_ASC") return a.netPnl - b.netPnl;
          if (sortBy === "MTM_DESC") return b.netPnl - a.netPnl;
          if (sortBy === "OI_DROP") return (a.worstOiChangePct ?? 999) - (b.worstOiChangePct ?? 999);
          if (sortBy === "NAME") return a.symbol.localeCompare(b.symbol);
          return healthRank(b.healthStatus) - healthRank(a.healthStatus) || a.netPnl - b.netPnl;
        });
  }, [allGrouped, activeBroker, segmentFilter, categoryFilter, searchQuery, sortBy, viewMode]);

  // All open legs currently in view for the active broker (used by Exit All)
  const exitAllLegs = useMemo(
      () => (viewMode === "OPEN" ? visibleGroups.flatMap((g) => g.legs) : []),
      [visibleGroups, viewMode]
  );

  const selectedIndex = selectedGroupKey
      ? visibleGroups.findIndex((g) => g.groupKey === selectedGroupKey)
      : -1;
  const selectedGroup =
      selectedIndex >= 0
          ? visibleGroups[selectedIndex]
          : allGrouped.find((g) => g.groupKey === selectedGroupKey) || null;

  useEffect(() => {
    if (!selectedGroupKey || exitTarget || configOpen) return;
    const onKey = (e) => {
      if (e.key === "Escape") setSelectedGroupKey(null);
      else if (
          (e.key === "ArrowRight" || e.key === "ArrowDown") &&
          selectedIndex >= 0 &&
          selectedIndex < visibleGroups.length - 1
      ) {
        e.preventDefault();
        setSelectedGroupKey(visibleGroups[selectedIndex + 1].groupKey);
      } else if ((e.key === "ArrowLeft" || e.key === "ArrowUp") && selectedIndex > 0) {
        e.preventDefault();
        setSelectedGroupKey(visibleGroups[selectedIndex - 1].groupKey);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [selectedGroupKey, selectedIndex, visibleGroups, exitTarget, configOpen]);

  const activeMeta = BROKERS.find((b) => b.key === activeBroker) || BROKERS[0];
  const activeSummary = brokerSummaries[activeBroker];

  const handleOpenExitAll = () => {
    if (!exitAllLegs.length) return;
    const scopeParts = [];
    if (segmentFilter !== "ALL") scopeParts.push(segmentFilter);
    if (categoryFilter !== "ALL") scopeParts.push(categoryFilter);
    if (searchQuery.trim()) scopeParts.push(`"${searchQuery.trim()}"`);
    const scopeSuffix = scopeParts.length ? ` (${scopeParts.join(" · ")})` : " · All Open";

    setExitTarget({
      title: `${activeMeta.label}${scopeSuffix}`,
      broker: activeBroker,
      legs: exitAllLegs,
      isBulk: true,
    });
  };

  return (
      <div className={`bpm-page bpm-theme-${theme}`}>
        {toast && (
            <div className={`bpm-toast bpm-toast-${toast.type}`}>
              <span>{toast.message}</span>
              <button type="button" onClick={() => setToast(null)} aria-label="Dismiss">
                <CloseIcon />
              </button>
            </div>
        )}

        <header className="bpm-topbar">
          <div className="bpm-topbar-left">
            <h1 className="bpm-title">Position Risk Radar</h1>
            <div className="bpm-market-pills">
            <span
                className={`bpm-mkt-pill ${marketStatus.nseOpen ? "is-open" : "is-closed"}`}
                title={`NSE: ${marketStatus.nseStart}–${marketStatus.nseEnd} IST`}
            >
              <span className="bpm-dot" />
              NSE {marketStatus.nseOpen ? "LIVE" : "CLOSED"}
            </span>
              <span
                  className={`bpm-mkt-pill ${marketStatus.mcxOpen ? "is-open" : "is-closed"}`}
                  title={`MCX: ${marketStatus.mcxStart}–${marketStatus.mcxEnd} IST`}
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
                    ? `Markets closed · ${formatTime(lastUpdated)}`
                    : `Updated ${formatTime(lastUpdated)}`}
          </span>
            <a href={ZERODHA_LOGIN_URL} target="_blank" rel="noreferrer" className="bpm-btn bpm-btn-ghost">
              Kite Login
            </a>
            <button
                type="button"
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
                type="button"
                className="bpm-btn bpm-btn-primary"
                onClick={handleManualSync}
                disabled={syncing}
            >
              <RefreshIcon spinning={syncing} />
              <span>{syncing ? "Syncing..." : "Sync"}</span>
            </button>
          </div>
        </header>

        <section className="bpm-broker-cards" role="tablist" aria-label="Brokers">
          {BROKERS.map((meta) => {
            const s = brokerSummaries[meta.key];
            const isSelected = activeBroker === meta.key;
            const critPct = s.total ? Math.round((s.CRITICAL / s.total) * 100) : 0;
            const alertPct = s.total ? Math.round((s.ALERT / s.total) * 100) : 0;
            const pctMap = {
              CRITICAL: critPct,
              ALERT: alertPct,
              OK: s.total ? Math.max(0, 100 - critPct - alertPct) : 0,
            };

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
                      <span className={`bpm-broker-tag bpm-tag-${meta.accent}`}>{meta.shortCode}</span>
                      <div>
                        <div className="bpm-bcard-name">{meta.label}</div>
                        <div className="bpm-bcard-sub bpm-num">
                          Total: <strong>{s.total}</strong> {s.total === 1 ? "Position" : "Positions"}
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
                        <div className="bpm-share-bar">
                          {!s.total ? (
                              <div className="bpm-share-empty" />
                          ) : (
                              RISK_CATEGORIES.map(
                                  (c) =>
                                      s[c.key] > 0 && (
                                          <div
                                              key={c.key}
                                              className={`bpm-share-seg bpm-seg-${c.cls}`}
                                              style={{ width: `${(s[c.key] / s.total) * 100}%` }}
                                          />
                                      )
                              )
                          )}
                        </div>
                        <div className="bpm-cat-row">
                          {RISK_CATEGORIES.map((c) => (
                              <button
                                  key={c.key}
                                  type="button"
                                  className={`bpm-cat-tile bpm-cat-${c.cls} ${
                                      isSelected && categoryFilter === c.key ? "selected" : ""
                                  }`}
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    if (activeBroker !== meta.key) {
                                      setActiveBroker(meta.key);
                                      setCategoryFilter(c.key);
                                    } else {
                                      setCategoryFilter((p) => (p === c.key ? "ALL" : c.key));
                                    }
                                  }}
                              >
                                <div className="bpm-cat-head">
                                  <span className={`bpm-cat-dot bpm-dot-${c.cls}`} />
                                  <span className="bpm-cat-name">{c.label}</span>
                                  <span className="bpm-cat-pct bpm-num">{pctMap[c.key]}%</span>
                                </div>
                                <div className="bpm-cat-body">
                                  <strong className="bpm-num">{s[c.key]}</strong>
                                  <span className="bpm-cat-hint">{c.hint}</span>
                                </div>
                              </button>
                          ))}
                        </div>
                      </>
                  )}
                </div>
            );
          })}
        </section>

        <section className="bpm-toolbar">
          <div className="bpm-toolbar-left">
            <div className="bpm-segmented">
              {["OPEN", "CLOSED"].map((m) => (
                  <button
                      key={m}
                      type="button"
                      className={viewMode === m ? "active" : ""}
                      onClick={() => {
                        setViewMode(m);
                        setCategoryFilter("ALL");
                      }}
                  >
                    {m === "OPEN" ? "Open" : "Closed"}
                  </button>
              ))}
            </div>
            <div className="bpm-segmented">
              {[
                ["ALL", `All (${activeSummary.total})`],
                ["NSE", `NSE (${activeSummary.nseCount})`],
                ["MCX", `MCX (${activeSummary.mcxCount})`],
              ].map(([id, lbl]) => (
                  <button
                      key={id}
                      type="button"
                      className={segmentFilter === id ? "active" : ""}
                      onClick={() => setSegmentFilter(id)}
                  >
                    {lbl}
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
            <div className="bpm-legend">
            <span>
              <i className="bpm-leg-ring" /> Entered
            </span>
              <span>
              <i className="bpm-leg-dot" /> Now
            </span>
              <span>
              <i className="bpm-leg-strike" /> Strike
            </span>
              <span>
              <i className="bpm-leg-pw" />/<i className="bpm-leg-cw" /> Walls
            </span>
            </div>
            {viewMode === "OPEN" && (
                <select
                    className="bpm-select"
                    value={sortBy}
                    onChange={(e) => setSortBy(e.target.value)}
                    aria-label="Sort"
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
                placeholder={`Search ${activeMeta.shortCode} symbol, strike...`}
                value={searchQuery}
                onChange={(e) => setSearchQuery(e.target.value)}
            />
            {viewMode === "OPEN" && exitAllLegs.length > 0 && (
                <button
                    type="button"
                    className="bpm-btn bpm-btn-danger bpm-exit-all-btn"
                    onClick={handleOpenExitAll}
                    title={`Open Exit All review for ${activeMeta.label} (${exitAllLegs.length} legs)`}
                >
                  Exit All ({exitAllLegs.length})
                </button>
            )}
          </div>
        </section>

        {error && (
            <div className="bpm-error-banner">
              <span>Unable to reach monitor API: {error}</span>
              <button type="button" className="bpm-btn bpm-btn-ghost" onClick={() => fetchPositions(false)}>
                Retry
              </button>
            </div>
        )}

        <ActiveExitJobsBar
            jobs={visibleExitJobs}
            onCancelJob={(id) => handleExitJobAction(id, "cancel")}
            onForceMarket={(id) => handleExitJobAction(id, "force-market")}
            onDismissJob={(id) => setDismissedJobs((s) => new Set(s).add(id))}
        />

        <main className="bpm-table-card" role="tabpanel">
          {loading ? (
              <div className="bpm-empty-state">
                <span className="bpm-loader" />
                <p>Loading {activeMeta.label} positions...</p>
              </div>
          ) : !visibleGroups.length ? (
              <div className="bpm-empty-state">
                <p>
                  No {viewMode.toLowerCase()} positions match this view for{" "}
                  <strong>{activeMeta.label}</strong>.
                </p>
                {activeMeta.key === "ZERODHA" && viewMode === "OPEN" && (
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
                    <th className="bpm-align-right">{viewMode === "OPEN" ? "MTM" : "Realized"}</th>
                    <th>Health &amp; Advise</th>
                    {viewMode === "OPEN" && <th className="bpm-align-right">Exit</th>}
                  </tr>
                  </thead>
                  <tbody>
                  {visibleGroups.map((g) => {
                    const rowOpen = g.segment === "MCX" ? marketStatus.mcxOpen : marketStatus.nseOpen;
                    const dimClosed = viewMode === "OPEN" && marketStatus.anyOpen && !rowOpen;
                    const catClass =
                        viewMode === "CLOSED"
                            ? "closed"
                            : g.riskCategory === "CRITICAL"
                                ? "crit"
                                : g.riskCategory === "ALERT"
                                    ? "alert"
                                    : "ok";

                    return (
                        <tr
                            key={g.groupKey}
                            className={`bpm-row bpm-row-${catClass} ${
                                dimClosed ? "bpm-row-mkt-closed" : ""
                            }`}
                            onClick={() => setSelectedGroupKey(g.groupKey)}
                        >
                          <td>
                            <div className="bpm-pos-head">
                              <span className="bpm-sym-primary">{g.symbol}</span>
                              {g.isMulti && <span className="bpm-legs-pill">{g.legs.length} LEGS</span>}
                              <span className={`bpm-exch-chip bpm-exch-${g.segment.toLowerCase()}`}>
                            {g.exchange}
                          </span>
                              {viewMode === "OPEN" && g.dte != null && (
                                  <span className={`bpm-dte ${g.dte <= 2 ? "bpm-dte-urgent" : ""}`}>
                              {g.dte}D
                            </span>
                              )}
                              {dimClosed && <span className="bpm-mkt-closed-tag">CLOSED</span>}
                            </div>
                            <div className="bpm-pos-mid bpm-num">
                              <strong className="bpm-strike-val">{g.strikeSummary}</strong>
                              <span
                                  className={`bpm-side-pill ${
                                      g.isNetSell ? "bpm-side-sell" : "bpm-side-buy"
                                  }`}
                              >
                            {g.sideQtyText}
                          </span>
                            </div>
                            <div className="bpm-pos-foot">
                          <span className={g.hedged ? "bpm-hedged-txt" : "bpm-naked-txt"}>
                            {g.hedged ? "Hedged" : "Naked"}
                          </span>
                              <span className="bpm-sep">·</span>
                              <span>{cleanStrategyLabel(g.strategyLabel)}</span>
                              {g.expiryDate && (
                                  <>
                                    <span className="bpm-sep">·</span>
                                    <span>{formatExpiryShort(g.expiryDate)}</span>
                                  </>
                              )}
                            </div>
                          </td>

                          <td>
                            <PriceJourneyTrack
                                entry={g.entryPremium}
                                current={g.livePremium}
                                diffPct={g.priceDiffPct}
                                isNetSell={g.isNetSell}
                                isMulti={g.isMulti}
                            />
                          </td>
                          <td>
                            <OiJourneyTrack oiLegs={g.oiLegs} />
                          </td>
                          <td>
                            <SpotWallsVisual
                                entrySpot={g.entrySpotPrice}
                                currentSpot={g.spotPrice}
                                spotDiffPct={g.spotDiffPct}
                                putWall={g.putWallStrike}
                                callWall={g.callWallStrike}
                                strikePins={g.strikePins}
                                dailyTrend={g.dailyTrend}
                            />
                          </td>

                          <td className="bpm-align-right bpm-num">
                            <div className={`bpm-mtm-val ${g.netPnl >= 0 ? "bpm-pos" : "bpm-neg"}`}>
                              {formatINR(g.netPnl, true)}
                            </div>
                            {g.isMulti && (
                                <div className="bpm-mtm-legs">
                                  {g.legs.slice(0, 2).map((l, i) => {
                                    const lp =
                                        Number(viewMode === "OPEN" ? l.unrealizedPnl : l.realizedPnl) || 0;
                                    return (
                                        <span key={l.id || i}>
                                  {shortLegTag(l)}{" "}
                                          <strong className={lp >= 0 ? "bpm-pos" : "bpm-neg"}>
                                    {formatCompactINR(lp)}
                                  </strong>
                                </span>
                                    );
                                  })}
                                </div>
                            )}
                            {viewMode === "OPEN" && g.consecutiveBleedCount >= 2 && (
                                <div className="bpm-bleed-wrap">
                            <span className="bpm-bleed-chip">
                              Bleed ×{g.consecutiveBleedCount}
                            </span>
                                </div>
                            )}
                          </td>

                          <td>
                            <div className="bpm-health-top">
                          <span className={`bpm-cat-badge bpm-badge-${catClass}`}>
                            {viewMode === "CLOSED" ? "CLOSED" : g.riskCategory}
                          </span>
                              {viewMode === "OPEN" && g.parsedSuggestion && (
                                  <span className="bpm-hedge-pill">Hedge Ready</span>
                              )}
                            </div>
                            {viewMode === "OPEN" && g.signalTags.length > 0 ? (
                                <div className="bpm-signal-chips">
                                  {g.signalTags.map((t) => (
                                      <span key={t.label} className={`bpm-sig-chip bpm-sig-${t.tone}`}>
                                {t.label}
                              </span>
                                  ))}
                                </div>
                            ) : (
                                <div className="bpm-ok-line">
                                  {viewMode === "CLOSED"
                                      ? formatDateTime(g.timestamp)
                                      : "Safer · Click for details"}
                                </div>
                            )}
                          </td>

                          {viewMode === "OPEN" && (
                              <td className="bpm-align-right">
                                <button
                                    type="button"
                                    className="bpm-btn-xs bpm-btn-xs-danger"
                                    onClick={(e) => {
                                      e.stopPropagation();
                                      setExitTarget({
                                        title: `${g.symbol} · ${g.strikeSummary}`,
                                        broker: g.broker,
                                        legs: g.legs,
                                      });
                                    }}
                                >
                                  Exit
                                </button>
                              </td>
                          )}
                        </tr>
                    );
                  })}
                  </tbody>
                </table>
              </div>
          )}
        </main>

        {selectedGroup && (
            <PositionDetailDialog
                group={selectedGroup}
                viewMode={viewMode}
                hasPrev={selectedIndex > 0}
                hasNext={selectedIndex >= 0 && selectedIndex < visibleGroups.length - 1}
                onPrev={() => setSelectedGroupKey(visibleGroups[selectedIndex - 1].groupKey)}
                onNext={() => setSelectedGroupKey(visibleGroups[selectedIndex + 1].groupKey)}
                onClose={() => setSelectedGroupKey(null)}
                onOpenExit={(t) => {
                  setSelectedGroupKey(null);
                  setExitTarget(t);
                }}
            />
        )}

        {configOpen && config && (
            <MonitorConfigModal
                config={config}
                setConfig={setConfig}
                saving={savingConfig}
                onClose={() => setConfigOpen(false)}
                onSubmit={handleSaveConfig}
            />
        )}

        {exitTarget && (
            <PositionExitModal
                target={exitTarget}
                marketStatus={marketStatus}
                onClose={() => setExitTarget(null)}
                onJobStarted={(job) => {
                  prevRunningIdsRef.current.add(job.jobId);
                  setExitJobs((prev) => [job, ...prev.filter((j) => j.jobId !== job.jobId)]);
                }}
                showToast={showToast}
            />
        )}
      </div>
  );
}
