import React from "react";
import { formatOI, formatPrice, formatSignedPct } from "./monitorUtils";

export const RefreshIcon = ({ spinning }) => (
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

export const SettingsIcon = () => (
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

export const CloseIcon = () => (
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

export function PriceJourneyTrack({ entry, current, diffPct, isNetSell, isMulti }) {
    if (entry == null || current == null) return <span className="bpm-muted">—</span>;
    const pct = diffPct ?? 0;
    const tone = pct === 0 ? "neutral" : (isNetSell ? pct <= 0 : pct >= 0) ? "pos" : "neg";
    const span = Math.min(44, Math.max(pct === 0 ? 0 : 8, Math.abs(pct) * 0.45));
    const nowPos = pct >= 0 ? 50 + span : 50 - span;

    return (
        <div className="bpm-journey">
            <div className="bpm-j-top bpm-num">
        <span className="bpm-j-entry">
          {isMulti ? "Net " : ""}₹{formatPrice(entry)}
        </span>
                <span className={`bpm-j-pct bpm-tone-${tone}`}>{formatSignedPct(pct)}</span>
                <strong className="bpm-j-now">₹{formatPrice(current)}</strong>
            </div>
            <div className="bpm-j-rail">
                <div className="bpm-j-midline" />
                {span > 0 && (
                    <div
                        className={`bpm-j-fill bpm-fill-${tone}`}
                        style={{ left: `${Math.min(50, nowPos)}%`, width: `${span}%` }}
                    />
                )}
                <span className="bpm-j-dot-entry" style={{ left: "50%" }} />
                <span className={`bpm-j-dot-now bpm-dot-${tone}`} style={{ left: `${nowPos}%` }} />
            </div>
        </div>
    );
}

export function OiJourneyTrack({ oiLegs }) {
    if (!oiLegs?.length) return <span className="bpm-muted">—</span>;
    const entryMark = 65;

    return (
        <div className="bpm-oi-stack">
            {oiLegs.slice(0, 2).map((leg) => {
                const pct = leg.pct ?? 0;
                const ratio =
                    leg.entryOi > 0 && leg.currentOi != null ? leg.currentOi / leg.entryOi : 1 + pct / 100;
                const currPct = Math.max(4, Math.min(100, ratio * entryMark));
                const tone = pct <= -30 ? "neg" : pct <= -12 ? "warn" : pct >= 15 ? "pos" : "neutral";

                return (
                    <div key={leg.key} className="bpm-journey bpm-journey-compact">
                        <div className="bpm-j-top bpm-num">
              <span className="bpm-j-entry">
                {oiLegs.length > 1 && <em className="bpm-oi-tag">{leg.tag}</em>}
                  {formatOI(leg.entryOi)}
              </span>
                            <span className={`bpm-j-pct bpm-tone-${tone}`}>
                {leg.pct != null ? formatSignedPct(leg.pct, 0) : "—"}
              </span>
                            <strong className="bpm-j-now">{formatOI(leg.currentOi)}</strong>
                        </div>
                        <div className="bpm-oi-rail">
                            <div className={`bpm-oi-fill bpm-fill-${tone}`} style={{ width: `${currPct}%` }} />
                            {currPct < entryMark && (
                                <div
                                    className="bpm-oi-lost"
                                    style={{ left: `${currPct}%`, width: `${entryMark - currPct}%` }}
                                />
                            )}
                            <span className="bpm-oi-entry-tick" style={{ left: `${entryMark}%` }} />
                        </div>
                    </div>
                );
            })}
        </div>
    );
}

export function SpotWallsVisual({
                                    entrySpot,
                                    currentSpot,
                                    spotDiffPct,
                                    putWall,
                                    putWallOi,
                                    callWall,
                                    callWallOi,
                                    strikePins = [],
                                    dailyTrend,
                                    large = false,
                                }) {
    const sp = currentSpot != null ? Number(currentSpot) : null;
    const ep = entrySpot != null ? Number(entrySpot) : null;
    const pw = putWall != null ? Number(putWall) : null;
    const cw = callWall != null ? Number(callWall) : null;
    const pts = [sp, ep, pw, cw, ...strikePins.map((p) => p.strike)].filter((v) => v > 0);
    if (!pts.length) return <span className="bpm-muted">—</span>;

    let minV = Math.min(...pts);
    let maxV = Math.max(...pts);
    const pad = maxV - minV < (sp || minV) * 0.01 ? (sp || minV) * 0.015 : (maxV - minV) * 0.1;
    minV -= pad;
    maxV += pad;
    const toPct = (v) => Math.max(3, Math.min(97, ((v - minV) / (maxV - minV)) * 100));

    const pwPct = pw != null ? toPct(pw) : null;
    const cwPct = cw != null ? toPct(cw) : null;
    const epPct = ep != null ? toPct(ep) : null;
    const spPct = sp != null ? toPct(sp) : null;
    const trailWidth = epPct != null && spPct != null ? Math.abs(spPct - epPct) : 0;

    return (
        <div className={`bpm-wall-viz ${large ? "is-large" : ""}`}>
            <div className="bpm-wv-top bpm-num">
                <span className="bpm-j-entry">{ep != null ? formatPrice(ep) : "—"}</span>
                <span className="bpm-wv-arrow">→</span>
                <strong className="bpm-j-now">{sp != null ? formatPrice(sp) : "—"}</strong>
                {spotDiffPct != null && (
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

            <div className="bpm-wv-rail">
                {pwPct != null && cwPct != null && cwPct > pwPct && (
                    <div className="bpm-wv-zone" style={{ left: `${pwPct}%`, width: `${cwPct - pwPct}%` }} />
                )}
                {pwPct != null && <span className="bpm-wv-wall bpm-wv-putwall" style={{ left: `${pwPct}%` }} />}
                {cwPct != null && <span className="bpm-wv-wall bpm-wv-callwall" style={{ left: `${cwPct}%` }} />}
                {strikePins.map((pin, i) => (
                    <span
                        key={`${pin.label}-${i}`}
                        className={`bpm-wv-strike ${pin.side === "BUY" ? "is-hedge" : "is-short"}`}
                        style={{ left: `${toPct(pin.strike)}%` }}
                    />
                ))}
                {trailWidth > 0.5 && (
                    <div
                        className={`bpm-wv-trail ${sp >= ep ? "bpm-fill-pos" : "bpm-fill-neg"}`}
                        style={{ left: `${Math.min(epPct, spPct)}%`, width: `${trailWidth}%` }}
                    />
                )}
                {epPct != null && <span className="bpm-wv-spot-entry" style={{ left: `${epPct}%` }} />}
                {spPct != null && <span className="bpm-wv-spot-now" style={{ left: `${spPct}%` }} />}
            </div>

            <div className="bpm-wv-foot bpm-num">
        <span className="bpm-wv-pw-lbl">
          {pw != null
              ? `PW ${pw.toLocaleString("en-IN")}${large && putWallOi ? ` (${formatOI(putWallOi)})` : ""}`
              : "PW —"}
        </span>
                {large && strikePins.length > 0 && (
                    <span className="bpm-wv-strike-lbl">
            Strike: {strikePins.map((p) => p.label).join(" · ")}
          </span>
                )}
                <span className="bpm-wv-cw-lbl">
          {cw != null
              ? `CW ${cw.toLocaleString("en-IN")}${large && callWallOi ? ` (${formatOI(callWallOi)})` : ""}`
              : "CW —"}
        </span>
            </div>
        </div>
    );
}
