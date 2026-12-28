import React from "react";
import { CloseIcon, SpotWallsVisual } from "./MonitorVisuals";
import {
    calcDiff,
    categoryHint,
    cleanStrategyLabel,
    formatCompactINR,
    formatDateTime,
    formatINR,
    formatOI,
    formatPrice,
    formatSignedNum,
    formatSignedPct,
    formatTime,
} from "./monitorUtils";

export function PositionDetailDialog({
                                         group,
                                         viewMode,
                                         hasPrev,
                                         hasNext,
                                         onPrev,
                                         onNext,
                                         onClose,
                                         onOpenExit,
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
        group.priceDiff == null
            ? null
            : group.isNetSell
                ? group.priceDiff <= 0
                : group.priceDiff >= 0;

    return (
        <div className="bpm-overlay" onClick={onClose}>
            <div
                className="bpm-dialog"
                role="dialog"
                aria-modal="true"
                onClick={(e) => e.stopPropagation()}
            >
                <div className="bpm-dialog-header">
                    <div>
                        <div className="bpm-dialog-badges">
              <span className={`bpm-cat-badge bpm-badge-${catClass}`}>
                {viewMode === "CLOSED"
                    ? "CLOSED"
                    : `${group.riskCategory} · ${categoryHint(group.riskCategory)}`}
              </span>
                            <span className="bpm-meta-chip">{group.broker}</span>
                            <span className="bpm-meta-chip">{cleanStrategyLabel(group.strategyLabel)}</span>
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
                            {group.dte != null && viewMode === "OPEN" ? ` (${group.dte} DTE)` : ""} · Since{" "}
                            {formatDateTime(group.entryDate)}
                        </p>
                    </div>

                    <div className="bpm-dialog-actions">
                        <div className="bpm-dialog-pnl bpm-num">
                            <span>{viewMode === "OPEN" ? "Live MTM" : "Realized"}</span>
                            <strong className={group.netPnl >= 0 ? "bpm-pos" : "bpm-neg"}>
                                {formatINR(group.netPnl, true)}
                            </strong>
                        </div>

                        {viewMode === "OPEN" && onOpenExit && (
                            <button
                                type="button"
                                className="bpm-btn bpm-btn-danger"
                                onClick={() =>
                                    onOpenExit({
                                        title: `${group.symbol} · ${group.strikeSummary}`,
                                        broker: group.broker,
                                        legs: group.legs,
                                    })
                                }
                            >
                                {group.isMulti ? "Exit All Legs" : "Exit"}
                            </button>
                        )}

                        <button
                            type="button"
                            className="bpm-icon-btn"
                            disabled={!hasPrev}
                            onClick={onPrev}
                            title="Previous (←)"
                        >
                            ‹
                        </button>
                        <button
                            type="button"
                            className="bpm-icon-btn"
                            disabled={!hasNext}
                            onClick={onNext}
                            title="Next (→)"
                        >
                            ›
                        </button>
                        <button type="button" className="bpm-icon-btn" onClick={onClose} aria-label="Close">
                            <CloseIcon />
                        </button>
                    </div>
                </div>

                <div className="bpm-dialog-body">
                    <div className="bpm-dialog-panel">
                        <div className="bpm-panel-head">
                            <h4>OI Walls vs Spot &amp; Your Strike</h4>
                            <div className="bpm-legend">
                <span>
                  <i className="bpm-leg-ring" /> Entry
                </span>
                                <span>
                  <i className="bpm-leg-dot" /> Now
                </span>
                                <span>
                  <i className="bpm-leg-strike" /> Strike
                </span>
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
                                <strong className={pxFav == null ? "bpm-muted" : pxFav ? "bpm-pos" : "bpm-neg"}>
                                    {group.priceDiff != null
                                        ? `${formatSignedNum(group.priceDiff, "₹")} (${formatSignedPct(
                                            group.priceDiffPct
                                        )})`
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
                                        group.spotDiff == null
                                            ? "bpm-muted"
                                            : group.spotDiff >= 0
                                                ? "bpm-pos"
                                                : "bpm-neg"
                                    }
                                >
                                    {group.spotDiff != null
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
                                <span>Expiry H / L</span>
                                <strong>
                                    {formatPrice(group.expiryHighAnchor)} / {formatPrice(group.expiryLowAnchor)}
                                </strong>
                            </div>
                            <div className="bpm-dcard-kv">
                                <span>Bleed / Sync</span>
                                <strong>
                                    ×{group.consecutiveBleedCount || 0} · {formatTime(group.timestamp)}
                                </strong>
                            </div>
                        </div>
                    </div>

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
                                    {viewMode === "OPEN" && onOpenExit && (
                                        <th className="bpm-align-right">Action</th>
                                    )}
                                </tr>
                                </thead>
                                <tbody>
                                {group.legs.map((leg, i) => {
                                    const lp =
                                        Number(viewMode === "OPEN" ? leg.unrealizedPnl : leg.realizedPnl) || 0;
                                    const livePx = viewMode === "OPEN" ? leg.currentPremium : leg.exitPremium;
                                    const oiD = calcDiff(leg.entryStrikeOi, leg.currentStrikeOi);
                                    const oiPct =
                                        leg.oiChangePctVsEntry != null ? Number(leg.oiChangePctVsEntry) : oiD.pct;
                                    return (
                                        <tr key={leg.id || i}>
                                            <td>
                                                <strong>{leg.tradingsymbol}</strong>
                                                {(leg.entryDelta != null || leg.entryIv != null) && (
                                                    <div className="bpm-leg-sub">
                                                        Δ {leg.entryDelta != null ? Number(leg.entryDelta).toFixed(2) : "—"} ·
                                                        IV{" "}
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
                                                {formatOI(leg.entryStrikeOi)} →{" "}
                                                <strong>{formatOI(leg.currentStrikeOi)}</strong>
                                                {oiD.diff != null && (
                                                    <div
                                                        className={`bpm-leg-sub ${
                                                            oiPct != null && oiPct <= -30
                                                                ? "bpm-neg"
                                                                : oiPct != null && oiPct >= 15
                                                                    ? "bpm-pos"
                                                                    : ""
                                                        }`}
                                                    >
                                                        {formatOI(oiD.diff, true)}{" "}
                                                        {oiPct != null ? `(${formatSignedPct(oiPct)})` : ""}
                                                    </div>
                                                )}
                                            </td>
                                            <td className="bpm-align-right">
                                                <span className="bpm-pos">{formatCompactINR(leg.peakPnl)}</span> /{" "}
                                                <span className="bpm-neg">{formatCompactINR(leg.worstPnl)}</span>
                                            </td>
                                            <td className="bpm-align-right">
                                                <strong className={lp >= 0 ? "bpm-pos" : "bpm-neg"}>
                                                    {formatINR(lp, true)}
                                                </strong>
                                            </td>
                                            {viewMode === "OPEN" && onOpenExit && (
                                                <td className="bpm-align-right">
                                                    <button
                                                        type="button"
                                                        className="bpm-btn-xs bpm-btn-xs-danger"
                                                        onClick={() =>
                                                            onOpenExit({
                                                                title: leg.tradingsymbol,
                                                                broker: leg.broker || group.broker,
                                                                legs: [leg],
                                                            })
                                                        }
                                                    >
                                                        Exit Leg
                                                    </button>
                                                </td>
                                            )}
                                        </tr>
                                    );
                                })}
                                </tbody>
                            </table>
                        </div>
                    </div>

                    <div className={`bpm-dialog-bottom ${suggestion ? "has-hedge" : ""}`}>
                        <div className="bpm-dialog-section">
                            <h4>{viewMode === "CLOSED" ? "Exit Summary" : "Risk Advisory Findings"}</h4>
                            <ul className="bpm-findings-list">
                                {group.findings.length ? (
                                    group.findings.map((f, i) => <li key={i}>{f}</li>)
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
                                        <span>Max Profit / Loss</span>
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

const CONFIG_FIELDS = [
    ["nseStart", "NSE Start (IST)", "time", "09:15"],
    ["nseEnd", "NSE End (IST)", "time", "15:30"],
    ["mcxStart", "MCX Start (IST)", "time", "09:00"],
    ["mcxEnd", "MCX End (IST)", "time", "23:55"],
    ["intervalMinutes", "Normal Interval (min)", "number", 15, { min: 1 }],
    ["criticalIntervalMinutes", "Critical Interval (min)", "number", 3, { min: 1 }],
    ["unhedgedLossWarn", "Unhedged Loss Warn (₹)", "number", 5000],
    ["unhedgedLossCritical", "Unhedged Loss Critical (₹)", "number", 10000],
    ["lossStepAlert", "Loss Re-Alert Step (₹)", "number", 3000],
    ["oiUnwindWarnPct", "OI Unwind Warn (%)", "number", 45, { step: 1 }],
    ["profitGivebackPct", "Profit Giveback (%)", "number", 40, { step: 1 }],
];

export function MonitorConfigModal({ config, setConfig, saving, onClose, onSubmit }) {
    const set = (k, v) => setConfig((prev) => ({ ...prev, [k]: v }));

    return (
        <div className="bpm-overlay" onClick={onClose}>
            <div className="bpm-modal" onClick={(e) => e.stopPropagation()}>
                <div className="bpm-dialog-header">
                    <div>
                        <h3 className="bpm-dialog-title">Monitor Thresholds &amp; Market Hours</h3>
                        <p className="bpm-dialog-sub">
                            Applies immediately to backend scheduler &amp; live UI clock
                        </p>
                    </div>
                    <button type="button" className="bpm-icon-btn" onClick={onClose} aria-label="Close">
                        <CloseIcon />
                    </button>
                </div>

                <form className="bpm-config-form" onSubmit={onSubmit}>
                    <div className="bpm-toggle-grid">
                        {[
                            ["enabled", "Scheduler Enabled"],
                            ["crossBrokerGrouping", "Cross-Broker Grouping"],
                            ["bypassMarketHours", "Bypass Market Hours"],
                        ].map(([key, label]) => (
                            <label key={key} className="bpm-checkbox">
                                <input
                                    type="checkbox"
                                    checked={Boolean(config[key])}
                                    onChange={(e) => set(key, e.target.checked)}
                                />
                                <span>{label}</span>
                            </label>
                        ))}
                    </div>

                    <div className="bpm-form-grid">
                        {CONFIG_FIELDS.map(([key, label, type, fallback, extra = {}]) => (
                            <label key={key}>
                                {label}
                                <input
                                    type={type}
                                    value={config[key] ?? fallback}
                                    onChange={(e) =>
                                        set(key, type === "number" ? Number(e.target.value) : e.target.value)
                                    }
                                    {...extra}
                                />
                            </label>
                        ))}
                        <label>
                            Delta Warn / Gamma DTE
                            <div className="bpm-inline-inputs">
                                <input
                                    type="number"
                                    step="0.05"
                                    value={config.deltaWarnThreshold ?? 0.4}
                                    onChange={(e) => set("deltaWarnThreshold", Number(e.target.value))}
                                    title="Delta Warn"
                                />
                                <input
                                    type="number"
                                    min="0"
                                    value={config.gammaDteThreshold ?? 2}
                                    onChange={(e) => set("gammaDteThreshold", Number(e.target.value))}
                                    title="Gamma DTE"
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
