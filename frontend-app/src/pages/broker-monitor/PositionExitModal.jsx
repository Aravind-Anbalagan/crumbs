import React, { useState, useEffect, useCallback, useMemo } from "react";
import { CloseIcon, RefreshIcon } from "./MonitorVisuals";
import { EXIT_API, formatPrice } from "./monitorUtils";

const legRowKey = (leg, fallbackBroker) =>
    `${(leg.broker || fallbackBroker || "").toUpperCase()}|${(
        leg.tradingsymbol || ""
    ).toUpperCase()}|${(leg.product || "NRML").toUpperCase()}`;

const isExchangeLive = (exchange, marketStatus) => {
    if (!marketStatus) return true;
    const ex = String(exchange || "").toUpperCase();
    if (ex.includes("MCX")) return Boolean(marketStatus.mcxOpen);
    return Boolean(marketStatus.nseOpen);
};

// ---------- Close Position / Exit All Confirmation Modal ----------

export function PositionExitModal({ target, marketStatus, onClose, onJobStarted, showToast }) {
    const isBulk = Boolean(target?.isBulk);

    const [orderType, setOrderType] = useState("LIMIT"); // LIMIT | MARKET
    const [slippageMode, setSlippageMode] = useState("AUTO"); // AUTO | MANUAL
    const [maxSlippagePct, setMaxSlippagePct] = useState(1.0);
    const [timeoutSeconds, setTimeoutSeconds] = useState(35);
    const [onTimeout, setOnTimeout] = useState("HOLD_LIMIT"); // HOLD_LIMIT | CANCEL | MARKET

    const [previews, setPreviews] = useState({});
    const [legErrors, setLegErrors] = useState({});
    const [qtyMap, setQtyMap] = useState({});
    const [loadingDepth, setLoadingDepth] = useState(true);
    const [submitting, setSubmitting] = useState(false);
    const [showBookFor, setShowBookFor] = useState(null);
    const [bulkConfirmed, setBulkConfirmed] = useState(false);

    // Order: live exchanges first, then SHORT exits (SELL -> BUY) before LONG exits (BUY -> SELL)
    const orderedLegs = useMemo(() => {
        const raw = [...(target?.legs || [])];
        return raw.sort((a, b) => {
            const liveA = isExchangeLive(a.exchange, marketStatus) ? 0 : 1;
            const liveB = isExchangeLive(b.exchange, marketStatus) ? 0 : 1;
            if (isBulk && liveA !== liveB) return liveA - liveB;
            const sideA = a.side === "SELL" ? 0 : 1;
            const sideB = b.side === "SELL" ? 0 : 1;
            if (sideA !== sideB) return sideA - sideB;
            return (
                (a.exchange || "").localeCompare(b.exchange || "") ||
                (a.tradingsymbol || "").localeCompare(b.tradingsymbol || "")
            );
        });
    }, [target, marketStatus, isBulk]);

    // Distinct exchanges present (e.g. ["NFO", "NSE", "MCX"])
    const exchangeSummary = useMemo(() => {
        const map = new Map();
        for (const l of orderedLegs) {
            const ex = (l.exchange || "NFO").toUpperCase();
            if (!map.has(ex)) {
                map.set(ex, { exchange: ex, total: 0, live: isExchangeLive(ex, marketStatus) });
            }
            map.get(ex).total += 1;
        }
        return [...map.values()];
    }, [orderedLegs, marketStatus]);

    // Per-leg selection (for Exit All, auto-check only currently LIVE exchanges)
    const [selectedKeys, setSelectedKeys] = useState(() => {
        const initial = new Set();
        for (const leg of orderedLegs) {
            if (!isBulk || isExchangeLive(leg.exchange, marketStatus)) {
                initial.add(legRowKey(leg, target?.broker));
            }
        }
        return initial;
    });

    useEffect(() => {
        setBulkConfirmed(false);
    }, [selectedKeys, orderType, slippageMode]);

    const toggleLeg = (key) => {
        setSelectedKeys((prev) => {
            const next = new Set(prev);
            if (next.has(key)) next.delete(key);
            else next.add(key);
            return next;
        });
    };

    const toggleExchange = (exch) => {
        const matchingKeys = orderedLegs
            .filter((l) => (l.exchange || "NFO").toUpperCase() === exch)
            .map((l) => legRowKey(l, target?.broker));

        setSelectedKeys((prev) => {
            const next = new Set(prev);
            const allOn = matchingKeys.every((k) => next.has(k));
            matchingKeys.forEach((k) => (allOn ? next.delete(k) : next.add(k)));
            return next;
        });
    };

    const selectOnlyLive = () => {
        const next = new Set();
        for (const leg of orderedLegs) {
            if (isExchangeLive(leg.exchange, marketStatus)) {
                next.add(legRowKey(leg, target?.broker));
            }
        }
        setSelectedKeys(next);
    };

    const selectAllLegs = () => {
        setSelectedKeys(new Set(orderedLegs.map((l) => legRowKey(l, target?.broker))));
    };

    const clearSelection = () => setSelectedKeys(new Set());

    const fetchAllDepths = useCallback(async () => {
        if (!orderedLegs.length) return;
        setLoadingDepth(true);
        const nextPreviews = {};
        const nextErrors = {};
        const nextQty = {};

        await Promise.all(
            orderedLegs.map(async (leg) => {
                const key = legRowKey(leg, target?.broker);
                const fallbackQty = Math.abs(leg.quantity || 0);
                nextQty[key] = fallbackQty;

                try {
                    const params = new URLSearchParams({
                        broker: leg.broker || target.broker,
                        exchange: leg.exchange,
                        tradingsymbol: leg.tradingsymbol,
                        underlying: leg.symbol || leg.tradingsymbol,
                        product: leg.product || "NRML",
                    });
                    if (slippageMode === "MANUAL" && Number(maxSlippagePct) > 0) {
                        params.set("maxSlippagePct", String(maxSlippagePct));
                    }

                    const res = await fetch(`${EXIT_API}/depth?${params}`);
                    if (!res.ok) {
                        const rawText = await res.text();
                        let errMsg = rawText || `HTTP ${res.status}`;
                        try {
                            const parsed = JSON.parse(rawText);
                            if (parsed?.message) errMsg = parsed.message;
                        } catch {}
                        throw new Error(errMsg);
                    }

                    const data = await res.json();
                    nextPreviews[key] = data;
                    const absLive = Math.abs(data.liveNetQty || 0);
                    nextQty[key] = absLive > 0 ? absLive : fallbackQty;
                } catch (err) {
                    nextErrors[key] = err.message || "Depth unavailable";
                }
            })
        );

        setPreviews(nextPreviews);
        setLegErrors(nextErrors);
        setQtyMap((prev) => {
            const merged = { ...nextQty };
            for (const k of Object.keys(merged)) {
                if (prev[k] > 0 && prev[k] <= merged[k]) merged[k] = prev[k];
            }
            return merged;
        });
        setLoadingDepth(false);
    }, [orderedLegs, target, slippageMode, maxSlippagePct]);

    useEffect(() => {
        fetchAllDepths();
    }, [fetchAllDepths]);

    const executableLegs = useMemo(
        () =>
            orderedLegs.filter((l) => {
                const key = legRowKey(l, target?.broker);
                if (!selectedKeys.has(key)) return false;
                const p = previews[key];
                return !p || p.liveNetQty !== 0;
            }),
        [orderedLegs, selectedKeys, previews, target]
    );

    const hasShortAndLong =
        executableLegs.some((l) => l.side === "SELL") &&
        executableLegs.some((l) => l.side === "BUY");

    const selectedClosedCount = executableLegs.filter(
        (l) => !isExchangeLive(l.exchange, marketStatus)
    ).length;

    const needsConfirmCheck = isBulk || executableLegs.length > 1;
    const canSubmit =
        !submitting &&
        !loadingDepth &&
        executableLegs.length > 0 &&
        (!needsConfirmCheck || bulkConfirmed);

    const handleConfirmExit = async () => {
        const legsPayload = executableLegs.map((l) => {
            const key = legRowKey(l, target?.broker);
            return {
                broker: l.broker || target.broker,
                exchange: l.exchange,
                tradingsymbol: l.tradingsymbol,
                underlying: l.symbol || l.tradingsymbol,
                product: l.product || "NRML",
                quantity: Number(qtyMap[key]) || Math.abs(l.quantity || 0),
            };
        });

        if (!legsPayload.length) {
            showToast("No open legs selected to exit", "info");
            onClose();
            return;
        }

        setSubmitting(true);
        try {
            const res = await fetch(`${EXIT_API}/close`, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    legs: legsPayload,
                    orderType,
                    maxSlippagePct: slippageMode === "MANUAL" ? Number(maxSlippagePct) || 1.0 : null,
                    timeoutSeconds: Number(timeoutSeconds) || 35,
                    onTimeout,
                    pollIntervalMs: 2000,
                }),
            });
            if (!res.ok) {
                const body = await res.json().catch(() => null);
                throw new Error(body?.message || `Exit failed (HTTP ${res.status})`);
            }
            const job = await res.json();
            onJobStarted(job);
            showToast(
                `${isBulk ? "Exit All" : "Exit"} started (${job.jobId}) · ${legsPayload.length} leg(s) · ${
                    orderType === "LIMIT"
                        ? slippageMode === "AUTO"
                            ? "Auto Depth Limit"
                            : `Manual ${maxSlippagePct}% Limit`
                        : "Market"
                }`,
                "info"
            );
            onClose();
        } catch (err) {
            showToast(err.message || "Failed to submit exit order", "error");
        } finally {
            setSubmitting(false);
        }
    };

    return (
        <div className="bpm-overlay" onClick={onClose}>
            <div
                className={`bpm-modal bpm-exit-modal ${isBulk ? "bpm-exit-modal-wide" : ""}`}
                role="dialog"
                aria-modal="true"
                onClick={(e) => e.stopPropagation()}
            >
                <div className="bpm-dialog-header">
                    <div>
                        <div className="bpm-dialog-badges">
              <span className="bpm-cat-badge bpm-badge-crit">
                {isBulk ? "EXIT ALL POSITIONS" : "CLOSE POSITION"}
              </span>
                            <span className="bpm-meta-chip">{target.broker}</span>
                            <span className="bpm-meta-chip">
                {executableLegs.length} / {orderedLegs.length} Selected
              </span>
                        </div>
                        <h3 className="bpm-dialog-title">{target.title}</h3>
                    </div>
                    <div className="bpm-dialog-actions">
                        <button
                            type="button"
                            className="bpm-icon-btn"
                            onClick={fetchAllDepths}
                            disabled={loadingDepth}
                            title="Refresh live 5-level depth"
                        >
                            <RefreshIcon spinning={loadingDepth} />
                        </button>
                        <button type="button" className="bpm-icon-btn" onClick={onClose} aria-label="Close">
                            <CloseIcon />
                        </button>
                    </div>
                </div>

                <div className="bpm-exit-body">
                    {/* Exchange Scope Bar (NSE / NFO / MCX) */}
                    {(isBulk || exchangeSummary.length > 1) && (
                        <div className="bpm-exit-scope">
                            <div className="bpm-exit-exch-chips">
                                {exchangeSummary.map(({ exchange, total, live }) => {
                                    const selCount = orderedLegs.filter(
                                        (l) =>
                                            (l.exchange || "NFO").toUpperCase() === exchange &&
                                            selectedKeys.has(legRowKey(l, target?.broker))
                                    ).length;
                                    const allSelected = selCount === total && total > 0;
                                    return (
                                        <button
                                            key={exchange}
                                            type="button"
                                            className={`bpm-exch-toggle ${allSelected ? "is-active" : ""} ${
                                                live ? "is-live" : "is-closed"
                                            }`}
                                            onClick={() => toggleExchange(exchange)}
                                        >
                                            <span className="bpm-dot" />
                                            <strong>{exchange}</strong>
                                            <span className="bpm-num">
                        {selCount}/{total}
                      </span>
                                            <small>{live ? "LIVE" : "CLOSED"}</small>
                                        </button>
                                    );
                                })}
                            </div>
                            <div className="bpm-exit-quick-links">
                                <button type="button" className="bpm-link-btn" onClick={selectOnlyLive}>
                                    Live Only
                                </button>
                                <span className="bpm-sep">·</span>
                                <button type="button" className="bpm-link-btn" onClick={selectAllLegs}>
                                    All
                                </button>
                                <span className="bpm-sep">·</span>
                                <button type="button" className="bpm-link-btn" onClick={clearSelection}>
                                    None
                                </button>
                            </div>
                        </div>
                    )}

                    {hasShortAndLong && (
                        <div className="bpm-exit-notice">
                            Margin-safe sequence: <strong>Short legs (BUY)</strong> close first, then{" "}
                            <strong>Long hedge legs (SELL)</strong> per underlying once its short leg fills.
                        </div>
                    )}

                    {selectedClosedCount > 0 && (
                        <div className="bpm-exit-warn">
                            {selectedClosedCount} selected leg(s) belong to a currently closed exchange and will
                            likely be rejected by the broker unless after-hours testing is intended.
                        </div>
                    )}

                    {/* Per-Leg Depth & Selection Cards */}
                    <div className="bpm-exit-legs bpm-exit-legs-scroll">
                        {orderedLegs.map((leg, idx) => {
                            const key = legRowKey(leg, target?.broker);
                            const prev = previews[key];
                            const depth = prev?.depth;
                            const quote = prev?.initialQuote;
                            const errMsg = legErrors[key];
                            const isFlat = prev && prev.liveNetQty === 0;
                            const isChecked = selectedKeys.has(key) && !isFlat;
                            const liveExch = isExchangeLive(leg.exchange, marketStatus);
                            const exitSide = prev?.exitSide || (leg.side === "SELL" ? "BUY" : "SELL");
                            const maxQty = prev ? Math.abs(prev.liveNetQty) : Math.abs(leg.quantity || 0);
                            const bookOpen = showBookFor === key;

                            return (
                                <div
                                    key={key}
                                    className={`bpm-exit-leg-card ${isFlat ? "is-flat" : ""} ${
                                        !isChecked && !isFlat ? "is-unchecked" : ""
                                    }`}
                                >
                                    <div className="bpm-exit-leg-top">
                                        <div className="bpm-pos-head">
                                            {(isBulk || orderedLegs.length > 1) && (
                                                <input
                                                    type="checkbox"
                                                    className="bpm-leg-check"
                                                    checked={isChecked}
                                                    disabled={isFlat}
                                                    onChange={() => toggleLeg(key)}
                                                    aria-label={`Select ${leg.tradingsymbol}`}
                                                />
                                            )}
                                            {orderedLegs.length > 1 && <span className="bpm-seq-num">#{idx + 1}</span>}
                                            <span
                                                className={`bpm-side-pill ${
                                                    exitSide === "BUY" ? "bpm-side-buy" : "bpm-side-sell"
                                                }`}
                                            >
                        {exitSide}
                      </span>
                                            <strong>{leg.tradingsymbol}</strong>
                                            <span
                                                className={`bpm-exch-chip ${
                                                    String(leg.exchange || "").toUpperCase().includes("MCX")
                                                        ? "bpm-exch-mcx"
                                                        : "bpm-exch-nse"
                                                }`}
                                            >
                        {leg.exchange}
                      </span>
                                            <span className="bpm-dte">{leg.product}</span>
                                            {!liveExch && <span className="bpm-mkt-closed-tag">CLOSED</span>}
                                        </div>

                                        {isFlat ? (
                                            <span className="bpm-muted">Already flat (0)</span>
                                        ) : (
                                            <label className="bpm-qty-input bpm-num">
                                                <span>Qty</span>
                                                <input
                                                    type="number"
                                                    min="1"
                                                    max={maxQty || undefined}
                                                    disabled={!isChecked}
                                                    value={qtyMap[key] ?? maxQty}
                                                    onChange={(e) =>
                                                        setQtyMap((m) => ({
                                                            ...m,
                                                            [key]: Math.max(
                                                                1,
                                                                Math.min(maxQty || 999999, Number(e.target.value) || 0)
                                                            ),
                                                        }))
                                                    }
                                                />
                                                <small>/ {maxQty}</small>
                                            </label>
                                        )}
                                    </div>

                                    {loadingDepth && !prev && !errMsg ? (
                                        <div className="bpm-exit-depth-loading">Fetching live market depth...</div>
                                    ) : errMsg ? (
                                        <div className="bpm-exit-leg-err">Depth warning: {errMsg}</div>
                                    ) : depth ? (
                                        <>
                                            <div className="bpm-depth-strip bpm-num">
                                                <div>
                                                    <span>Best Bid</span>
                                                    <strong className="bpm-pos">₹{formatPrice(depth.bestBid)}</strong>
                                                    <small>({depth.bestBidQty})</small>
                                                </div>
                                                <div>
                                                    <span>Best Ask</span>
                                                    <strong className="bpm-neg">₹{formatPrice(depth.bestAsk)}</strong>
                                                    <small>({depth.bestAskQty})</small>
                                                </div>
                                                <div>
                                                    <span>Spread</span>
                                                    <strong>₹{formatPrice(depth.spread)}</strong>
                                                    {quote?.tier && (
                                                        <span className={`bpm-tier-pill bpm-tier-${quote.tier.toLowerCase()}`}>
                              {quote.tier}
                            </span>
                                                    )}
                                                </div>
                                                <div>
                                                    <span>LTP</span>
                                                    <strong>₹{formatPrice(depth.ltp)}</strong>
                                                </div>
                                            </div>

                                            {orderType === "LIMIT" && quote && !isFlat && (
                                                <div className="bpm-quote-line bpm-num">
                          <span>
                            Initial Limit: <strong>₹{formatPrice(quote.targetPrice)}</strong> ·
                            Cap: <strong>₹{formatPrice(quote.limitCap)}</strong>{" "}
                              <small className="bpm-muted">
                              ({quote.autoSlippage ? "Auto" : "Manual"} ±₹
                                  {formatPrice(quote.slippageBuffer)} / {quote.effectiveSlippagePct}%)
                            </small>
                          </span>
                                                    <button
                                                        type="button"
                                                        className="bpm-link-btn"
                                                        onClick={() => setShowBookFor(bookOpen ? null : key)}
                                                    >
                                                        {bookOpen ? "Hide Depth" : "5-Level Book"}
                                                    </button>
                                                </div>
                                            )}

                                            {orderType === "LIMIT" && quote?.rationale && !isFlat && (
                                                <div className="bpm-quote-rationale">{quote.rationale}</div>
                                            )}

                                            {bookOpen && (
                                                <div className="bpm-depth-book bpm-num">
                                                    <div>
                                                        <div className="bpm-book-hdr bpm-pos">BIDS (Qty)</div>
                                                        {(depth.bids || []).slice(0, 5).map((b, i) => (
                                                            <div key={i} className="bpm-book-row">
                                                                <span>₹{formatPrice(b.price)}</span>
                                                                <span>{b.quantity}</span>
                                                            </div>
                                                        ))}
                                                    </div>
                                                    <div>
                                                        <div className="bpm-book-hdr bpm-neg">ASKS (Qty)</div>
                                                        {(depth.asks || []).slice(0, 5).map((a, i) => (
                                                            <div key={i} className="bpm-book-row">
                                                                <span>₹{formatPrice(a.price)}</span>
                                                                <span>{a.quantity}</span>
                                                            </div>
                                                        ))}
                                                    </div>
                                                </div>
                                            )}
                                        </>
                                    ) : null}
                                </div>
                            );
                        })}
                    </div>

                    {/* Execution Controls */}
                    <div className="bpm-exit-controls">
                        <div className="bpm-exit-mode-row">
                            <span className="bpm-ctrl-label">Execution Mode</span>
                            <div className="bpm-segmented">
                                <button
                                    type="button"
                                    className={orderType === "LIMIT" ? "active" : ""}
                                    onClick={() => setOrderType("LIMIT")}
                                >
                                    Smart Limit (Auto-Chase)
                                </button>
                                <button
                                    type="button"
                                    className={orderType === "MARKET" ? "active" : ""}
                                    onClick={() => setOrderType("MARKET")}
                                >
                                    Market
                                </button>
                            </div>
                        </div>

                        {orderType === "LIMIT" ? (
                            <div className="bpm-exit-grid">
                                <label>
                                    Slippage Cap
                                    {slippageMode === "MANUAL" ? (
                                        <div className="bpm-inline-inputs">
                                            <select
                                                value={slippageMode}
                                                onChange={(e) => setSlippageMode(e.target.value)}
                                            >
                                                <option value="AUTO">Auto</option>
                                                <option value="MANUAL">Manual %</option>
                                            </select>
                                            <input
                                                type="number"
                                                step="0.25"
                                                min="0.05"
                                                max="20"
                                                value={maxSlippagePct}
                                                onChange={(e) => setMaxSlippagePct(Number(e.target.value))}
                                            />
                                        </div>
                                    ) : (
                                        <select
                                            value={slippageMode}
                                            onChange={(e) => setSlippageMode(e.target.value)}
                                        >
                                            <option value="AUTO">Auto (Live Depth)</option>
                                            <option value="MANUAL">Manual %</option>
                                        </select>
                                    )}
                                </label>
                                <label>
                                    Chase Timeout (sec)
                                    <input
                                        type="number"
                                        min="10"
                                        max="180"
                                        value={timeoutSeconds}
                                        onChange={(e) => setTimeoutSeconds(Number(e.target.value))}
                                    />
                                </label>
                                <label>
                                    On Timeout
                                    <select value={onTimeout} onChange={(e) => setOnTimeout(e.target.value)}>
                                        <option value="HOLD_LIMIT">Leave at Limit (Safest)</option>
                                        <option value="CANCEL">Auto-Cancel Order</option>
                                        <option value="MARKET">Convert to Market</option>
                                    </select>
                                </label>
                            </div>
                        ) : (
                            <div className="bpm-exit-warn">
                                Market orders are blocked by brokers on illiquid stock &amp; commodity options —
                                prefer Smart Limit unless closing liquid NSE cash or index futures/ATM options.
                            </div>
                        )}

                        {needsConfirmCheck && (
                            <label className="bpm-confirm-check">
                                <input
                                    type="checkbox"
                                    checked={bulkConfirmed}
                                    disabled={executableLegs.length === 0}
                                    onChange={(e) => setBulkConfirmed(e.target.checked)}
                                />
                                <span>
                  I confirm placing <strong>{orderType}</strong> exit orders for{" "}
                                    <strong>{executableLegs.length}</strong> selected leg(s) on{" "}
                                    <strong>{target.broker}</strong>.
                </span>
                            </label>
                        )}
                    </div>

                    <div className="bpm-modal-footer">
                        <button type="button" className="bpm-btn bpm-btn-ghost" onClick={onClose}>
                            Cancel
                        </button>
                        <button
                            type="button"
                            className="bpm-btn bpm-btn-danger"
                            disabled={!canSubmit}
                            onClick={handleConfirmExit}
                        >
                            {submitting
                                ? "Submitting..."
                                : `Confirm ${
                                    isBulk ? "Exit All" : orderType === "LIMIT" ? "Smart Limit" : "Market"
                                } (${executableLegs.length})`}
                        </button>
                    </div>
                </div>
            </div>
        </div>
    );
}

// ---------- Live Non-Blocking Exit Jobs Tracker Bar ----------

export function ActiveExitJobsBar({ jobs, onCancelJob, onForceMarket, onDismissJob }) {
    const [expandedLog, setExpandedLog] = useState({});
    if (!jobs.length) return null;

    return (
        <section className="bpm-jobs-wrap" aria-label="Active exit orders">
            {jobs.map((job) => {
                const isRunning = job.status === "RUNNING";
                const logOpen = Boolean(expandedLog[job.jobId]);

                return (
                    <div key={job.jobId} className={`bpm-job-card bpm-job-${job.status.toLowerCase()}`}>
                        <div className="bpm-job-head">
                            <div className="bpm-pos-head">
                <span
                    className={`bpm-cat-badge ${
                        isRunning
                            ? "bpm-badge-alert"
                            : job.status === "COMPLETED"
                                ? "bpm-badge-ok"
                                : "bpm-badge-crit"
                    }`}
                >
                  {isRunning ? "CHASING" : job.status}
                </span>
                                <strong className="bpm-num">{job.jobId}</strong>
                                <span className="bpm-muted">
                  {job.orderType} ·{" "}
                                    {job.maxSlippagePct != null ? `Cap ${job.maxSlippagePct}%` : "Auto Depth Cap"}
                </span>
                            </div>

                            <div className="bpm-job-actions">
                                <button
                                    type="button"
                                    className="bpm-link-btn"
                                    onClick={() => setExpandedLog((p) => ({ ...p, [job.jobId]: !p[job.jobId] }))}
                                >
                                    {logOpen ? "Hide Log" : `Log (${job.events?.length || 0})`}
                                </button>
                                {isRunning ? (
                                    <>
                                        <button
                                            type="button"
                                            className="bpm-btn-xs bpm-btn-xs-warn"
                                            disabled={job.forceMarketRequested}
                                            onClick={() => onForceMarket(job.jobId)}
                                        >
                                            {job.forceMarketRequested ? "Converting..." : "Force Market"}
                                        </button>
                                        <button
                                            type="button"
                                            className="bpm-btn-xs bpm-btn-xs-danger"
                                            disabled={job.cancelRequested}
                                            onClick={() => onCancelJob(job.jobId)}
                                        >
                                            {job.cancelRequested ? "Cancelling..." : "Cancel"}
                                        </button>
                                    </>
                                ) : (
                                    <button
                                        type="button"
                                        className="bpm-icon-btn"
                                        onClick={() => onDismissJob(job.jobId)}
                                        title="Dismiss"
                                    >
                                        <CloseIcon />
                                    </button>
                                )}
                            </div>
                        </div>

                        <div className="bpm-job-legs bpm-num">
                            {(job.legs || []).map((l, i) => (
                                <div key={`${l.tradingsymbol}-${i}`} className="bpm-job-leg">
                  <span
                      className={`bpm-side-pill ${
                          l.transactionType === "BUY" ? "bpm-side-buy" : "bpm-side-sell"
                      }`}
                  >
                    {l.transactionType || "—"}
                  </span>
                                    <strong>{l.tradingsymbol}</strong>
                                    <span className="bpm-dte">{l.status}</span>
                                    <span>
                    Fill {l.filledQty}/{l.requestedQty}
                  </span>
                                    {l.status === "FILLED" ? (
                                        <strong className="bpm-pos">@ ₹{formatPrice(l.avgFillPrice)}</strong>
                                    ) : l.currentLimitPrice ? (
                                        <span>
                      Limit <strong>₹{formatPrice(l.currentLimitPrice)}</strong>
                    </span>
                                    ) : null}
                                    {l.bestBid > 0 && l.bestAsk > 0 && (
                                        <span className="bpm-muted">
                      ({formatPrice(l.bestBid)} / {formatPrice(l.bestAsk)})
                    </span>
                                    )}
                                    {l.modifyCount > 0 && <span className="bpm-meta-chip">Mod #{l.modifyCount}</span>}
                                    {l.message && <span className="bpm-job-msg">{l.message}</span>}
                                </div>
                            ))}
                        </div>

                        {logOpen && job.events?.length > 0 && (
                            <div className="bpm-job-log bpm-num">
                                {job.events.map((ev, idx) => (
                                    <div key={idx}>{ev}</div>
                                ))}
                            </div>
                        )}
                    </div>
                );
            })}
        </section>
    );
}
