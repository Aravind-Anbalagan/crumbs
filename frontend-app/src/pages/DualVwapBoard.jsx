import React, { useEffect, useState, useCallback, useRef, useMemo } from 'react';
import { useOutletContext } from 'react-router-dom';
import './DualVwapBoard.css';

const STATUS_LABELS = {
    READY:    'READY (1/2)',
    VOID:     'VOID',
    ENTRY:    'ENTRY LIVE',
    TARGET:   'TARGET HIT',
    SL:       'SL HIT',
    EXIT:     'SIGNAL EXIT',
    SIDEWAYS: 'SIDEWAYS',
    HOLD:     'HOLD',
};

const TAG_COLORS = {
    READY:    '#f59e0b',
    VOID:     '#94a3b8',
    ENTRY:    '#22c55e',
    TARGET:   '#10b981',
    SL:       '#ef4444',
    EXIT:     '#38bdf8',
    SIDEWAYS: '#60a5fa',
    HOLD:     '#a78bfa',
};

const parseMinutesFromIso = (iso) => {
    if (!iso) return null;
    const m = String(iso).match(/T(\d{2}):(\d{2})(?::(\d{2}))?/);
    if (!m) return null;
    return Number(m[1]) * 60 + Number(m[2]) + Number(m[3] || 0) / 60;
};

const parseHHMM = (hhmm) => {
    const [h, m] = String(hhmm).split(':').map(Number);
    return h * 60 + m;
};

const fmtTime = (iso) => {
    if (!iso) return '--:--';
    const m = String(iso).match(/T(\d{2}:\d{2}(?::\d{2})?)/);
    return m ? m[1] : String(iso).slice(11, 19);
};

const fmtPrice = (val) => {
    if (val === null || val === undefined || isNaN(Number(val))) return '--';
    return Number(val).toFixed(2);
};

const buildTicks = (startMin, endMin) => {
    const ticks = [startMin];
    let cur = Math.ceil((startMin + 1) / 60) * 60;
    while (cur < endMin) {
        ticks.push(cur);
        cur += 60;
    }
    if (ticks[ticks.length - 1] !== endMin) ticks.push(endMin);
    return ticks;
};

const fmtMinLabel = (mins) => {
    const h = Math.floor(mins / 60);
    const m = Math.round(mins % 60);
    return `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}`;
};

export default function DualVwapBoard({ apiBase = import.meta.env.VITE_API_BASE_URL || '' }) {
    const outlet = useOutletContext();
    const activeTheme = outlet?.theme || localStorage.getItem('crumbs-theme') || 'dark';
    const isDark = activeTheme === 'dark';

    const [selectedSymbol, setSelectedSymbol] = useState('');
    const [focusedCycleBySymbol, setFocusedCycleBySymbol] = useState({});
    const [board, setBoard] = useState(null);
    const [loading, setLoading] = useState(true);
    const [expanded, setExpanded] = useState({});
    const pollRef = useRef(null);

    const fetchBoard = useCallback(
        async (silent = false) => {
            if (!silent) setLoading(true);
            try {
                const res = await fetch(`${apiBase}/api/dual-vwap/board`);
                if (res.ok) {
                    const data = await res.json();
                    setBoard(data);
                    if (data?.symbols?.length) {
                        setSelectedSymbol((prev) =>
                            data.symbols.some((s) => s.symbol === prev) ? prev : data.symbols[0].symbol
                        );
                    }
                }
            } catch (e) {
                console.error('Dual VWAP board fetch error:', e);
            } finally {
                if (!silent) setLoading(false);
            }
        },
        [apiBase]
    );

    useEffect(() => {
        fetchBoard(false);
    }, [fetchBoard]);

    // Tab-visibility-aware polling when live today
    useEffect(() => {
        const start = () => {
            if (pollRef.current) clearInterval(pollRef.current);
            if (board?.liveToday && !document.hidden) {
                pollRef.current = setInterval(() => fetchBoard(true), 5000);
            }
        };
        start();
        const onVis = () => {
            if (document.hidden && pollRef.current) {
                clearInterval(pollRef.current);
            } else if (!document.hidden && board?.liveToday) {
                fetchBoard(true);
                start();
            }
        };
        document.addEventListener('visibilitychange', onVis);
        return () => {
            document.removeEventListener('visibilitychange', onVis);
            if (pollRef.current) clearInterval(pollRef.current);
        };
    }, [board?.liveToday, fetchBoard]);

    const summary = board?.summary || { ready: 0, entry: 0, voided: 0, target: 0, sl: 0, exit: 0 };
    const symbols = board?.symbols || [];
    const activeBoard = symbols.find((s) => s.symbol === selectedSymbol) || symbols[0] || null;

    const focusedCycleId = activeBoard ? focusedCycleBySymbol[activeBoard.symbol] : null;
    const focusedCard = activeBoard?.cards?.find((c) => c.tradeCycleId === focusedCycleId) || null;

    return (
        <div className={`dv-page ${isDark ? 'dv-dark' : 'dv-light'}`}>
            {loading && (
                <div className="dv-loading-overlay">
                    <div className="dv-loading-box">Loading Dual VWAP timeline...</div>
                </div>
            )}

            {/* Header */}
            <div className="dv-header">
                <div>
                    <div className="dv-title-row">
                        <h2 className="dv-title">DUAL VWAP Signal Timeline</h2>
                        <span className={`dv-mode-pill ${board?.liveToday ? 'dv-live' : 'dv-replay'}`}>
              {board?.liveToday ? '● LIVE' : 'SESSION'} · {board?.tradeDate || '--'} ·{' '}
                            {board?.executionMode || 'OFF'}
            </span>
                    </div>
                    <div className="dv-subtitle">
                        NSE 09:15–15:30 · MCX 16:00–23:30 · Signal Highlights, Strike &amp; Entry vs Current Price
                    </div>
                </div>

                <div className="dv-controls">
                    <button type="button" className="dv-btn" onClick={() => fetchBoard(false)}>
                        Refresh
                    </button>
                </div>
            </div>

            {/* Compact Status Count Strip (No P&L) */}
            <div className="dv-kpi-grid">
                <div className="dv-kpi-card">
                    <div className="dv-kpi-label">READY</div>
                    <div className="dv-kpi-value dv-tone-ready">{summary.ready}</div>
                </div>
                <div className="dv-kpi-card">
                    <div className="dv-kpi-label">ENTRY</div>
                    <div className="dv-kpi-value dv-tone-entry">{summary.entry}</div>
                </div>
                <div className="dv-kpi-card">
                    <div className="dv-kpi-label">VOID</div>
                    <div className="dv-kpi-value dv-tone-void">{summary.voided}</div>
                </div>
                <div className="dv-kpi-card">
                    <div className="dv-kpi-label">TARGET</div>
                    <div className="dv-kpi-value dv-tone-target">{summary.target}</div>
                </div>
                <div className="dv-kpi-card">
                    <div className="dv-kpi-label">SL</div>
                    <div className="dv-kpi-value dv-tone-sl">{summary.sl}</div>
                </div>
                <div className="dv-kpi-card">
                    <div className="dv-kpi-label">EXIT</div>
                    <div className="dv-kpi-value dv-tone-exit">{summary.exit}</div>
                </div>
            </div>

            {/* Symbol Selector Tabs */}
            {symbols.length > 0 && (
                <div className="dv-symbol-tabs">
                    {symbols.map((s) => {
                        const isSel = activeBoard?.symbol === s.symbol;
                        const dotTone = (s.latestStatus || 'READY').toLowerCase();
                        return (
                            <button
                                type="button"
                                key={s.symbol}
                                className={`dv-sym-tab ${isSel ? 'dv-sym-tab-active' : ''}`}
                                onClick={() => setSelectedSymbol(s.symbol)}
                            >
                                <span className={`dv-dot dv-dot-${dotTone}`} />
                                <span className="dv-sym-tab-name">{s.symbol}</span>
                                <span className="dv-sym-tab-seg">{s.segment}</span>
                            </button>
                        );
                    })}
                </div>
            )}

            {/* Empty State */}
            {!loading && !activeBoard && (
                <div className="dv-empty">
                    No TREND_VWAP or VWAP_DOMINANCE signals available in the alert table.
                </div>
            )}

            {/* Active Symbol Time-Series Chart + Setup Cards */}
            {activeBoard && (
                <>
                    <TimeSeriesChartCard
                        symBoard={activeBoard}
                        liveToday={Boolean(board?.liveToday)}
                        focusedCard={focusedCard}
                        onClearFocus={() =>
                            setFocusedCycleBySymbol((prev) => ({ ...prev, [activeBoard.symbol]: null }))
                        }
                    />

                    <div className="dv-section-label">
                        Setups for {activeBoard.symbol} (click a card to highlight its Entry Price on the chart)
                    </div>

                    <div className="dv-cards-grid">
                        {activeBoard.cards.map((card) => (
                            <SetupCard
                                key={card.tradeCycleId}
                                card={card}
                                focused={focusedCycleId === card.tradeCycleId}
                                onSelect={() =>
                                    setFocusedCycleBySymbol((prev) => ({
                                        ...prev,
                                        [activeBoard.symbol]:
                                            prev[activeBoard.symbol] === card.tradeCycleId ? null : card.tradeCycleId,
                                    }))
                                }
                                isOpen={!!expanded[card.tradeCycleId]}
                                onToggle={() =>
                                    setExpanded((prev) => ({
                                        ...prev,
                                        [card.tradeCycleId]: !prev[card.tradeCycleId],
                                    }))
                                }
                            />
                        ))}
                    </div>
                </>
            )}
        </div>
    );
}

/* ============================================================================
   SVG Time-Series Line Chart (Fixed Open Windows: NSE 09:15-15:30 / MCX 16:00-23:30)
   ============================================================================ */
function TimeSeriesChartCard({ symBoard, liveToday, focusedCard, onClearFocus }) {
    const [hoveredMarker, setHoveredMarker] = useState(null);

    const W = 1040;
    const H = 340;
    const PAD = { top: 44, right: 82, bottom: 34, left: 60 };
    const plotW = W - PAD.left - PAD.right;
    const plotH = H - PAD.top - PAD.bottom;

    const startMin = parseHHMM(symBoard.sessionStart || '09:15');
    const endMin = parseHHMM(symBoard.sessionEnd || '15:30');
    const xTicks = useMemo(() => buildTicks(startMin, endMin), [startMin, endMin]);

    const points = useMemo(
        () =>
            (symBoard.chartPoints || [])
                .map((p) => ({
                    ...p,
                    mins: parseMinutesFromIso(p.time),
                    val: Number(p.price),
                }))
                .filter((p) => p.mins !== null && !isNaN(p.val) && p.val > 0),
        [symBoard.chartPoints]
    );

    const markers = useMemo(
        () =>
            (symBoard.chartMarkers || [])
                .map((m) => ({
                    ...m,
                    mins: parseMinutesFromIso(m.time),
                    val: Number(m.price),
                }))
                .filter((m) => m.mins !== null && !isNaN(m.val) && m.val > 0),
        [symBoard.chartMarkers]
    );

    const entryPrice = focusedCard?.entryPrice ?? symBoard.activeEntryPrice;
    const entryStrike = focusedCard?.entryStrike ?? symBoard.activeEntryStrike;
    const tradeAction = focusedCard?.tradeAction ?? symBoard.activeTradeAction;
    const currentPrice = focusedCard?.currentPrice ?? symBoard.currentPrice;

    const { minY, maxY, yTicks } = useMemo(() => {
        const vals = points.map((p) => p.val);
        if (entryPrice != null) vals.push(Number(entryPrice));
        if (currentPrice != null) vals.push(Number(currentPrice));
        if (vals.length === 0) return { minY: 0, maxY: 100, yTicks: [0, 25, 50, 75, 100] };

        let lo = Math.min(...vals);
        let hi = Math.max(...vals);
        const span = hi - lo;
        const pad = span > 0 ? span * 0.18 : Math.max(lo * 0.08, 10);
        lo = Math.max(0, lo - pad);
        hi = hi + pad;

        const steps = 4;
        const arr = [];
        for (let i = 0; i <= steps; i++) {
            arr.push(lo + ((hi - lo) * i) / steps);
        }
        return { minY: lo, maxY: hi, yTicks: arr };
    }, [points, entryPrice, currentPrice]);

    const xScale = useCallback(
        (mins) => {
            const clamped = Math.max(startMin, Math.min(endMin, mins));
            return PAD.left + ((clamped - startMin) / (endMin - startMin)) * plotW;
        },
        [startMin, endMin, PAD.left, plotW]
    );

    const yScale = useCallback(
        (val) => {
            if (maxY === minY) return PAD.top + plotH / 2;
            return PAD.top + ((maxY - val) / (maxY - minY)) * plotH;
        },
        [minY, maxY, PAD.top, plotH]
    );

    const linePath = useMemo(() => {
        if (points.length === 0) return '';
        return points
            .map((p, i) => `${i === 0 ? 'M' : 'L'} ${xScale(p.mins).toFixed(1)} ${yScale(p.val).toFixed(1)}`)
            .join(' ');
    }, [points, xScale, yScale]);

    const areaPath = useMemo(() => {
        if (points.length < 2) return '';
        const firstX = xScale(points[0].mins).toFixed(1);
        const lastX = xScale(points[points.length - 1].mins).toFixed(1);
        const baseY = (PAD.top + plotH).toFixed(1);
        return `${linePath} L ${lastX} ${baseY} L ${firstX} ${baseY} Z`;
    }, [linePath, points, xScale, PAD.top, plotH]);

    // Option selling: lower current price than entry price is favorable
    const priceDiffPts =
        entryPrice != null && currentPrice != null ? Number(currentPrice) - Number(entryPrice) : null;
    const favorableMove = priceDiffPts !== null ? priceDiffPts <= 0 : null;

    const latestPoint = points.length > 0 ? points[points.length - 1] : null;
    const entryY = entryPrice != null ? yScale(Number(entryPrice)) : null;

    return (
        <section className="dv-chart-shell">
            {/* Chart Header Info Bar */}
            <div className="dv-chart-topbar">
                <div className="dv-chart-id">
                    <span className="dv-chart-symbol">{symBoard.symbol}</span>
                    <span className="dv-window-badge">
            {symBoard.segment} · {symBoard.sessionStart} – {symBoard.sessionEnd} IST
          </span>
                    {tradeAction && entryStrike && (
                        <span className={`dv-action-pill ${tradeAction.includes('PE') ? 'dv-pill-bull' : 'dv-pill-bear'}`}>
              {tradeAction} {entryStrike}
            </span>
                    )}
                    {focusedCard && (
                        <button type="button" className="dv-clear-focus" onClick={onClearFocus}>
                            Focused: Setup #{focusedCard.cardNumber} ✕
                        </button>
                    )}
                </div>

                <div className="dv-price-readout">
                    <div className="dv-price-item">
                        <span className="dv-price-lbl">Entry Price</span>
                        <span className="dv-price-val">{fmtPrice(entryPrice)}</span>
                    </div>
                    <div className="dv-price-item">
                        <span className="dv-price-lbl">{liveToday ? 'Current LTP' : 'Last Price'}</span>
                        <span className="dv-price-val dv-price-live">{fmtPrice(currentPrice)}</span>
                    </div>
                    {priceDiffPts !== null && (
                        <div className="dv-price-item">
                            <span className="dv-price-lbl">Move (pts)</span>
                            <span className={`dv-price-val ${favorableMove ? 'dv-move-fav' : 'dv-move-adv'}`}>
                {priceDiffPts > 0 ? '+' : ''}
                                {priceDiffPts.toFixed(2)}
              </span>
                        </div>
                    )}
                </div>
            </div>

            {/* Legend */}
            <div className="dv-legend-row">
                {['READY', 'ENTRY', 'SIDEWAYS', 'EXIT', 'SL', 'TARGET', 'VOID'].map((tag) => (
                    <span key={tag} className="dv-legend-item">
            <span className="dv-legend-dot" style={{ background: TAG_COLORS[tag] }} />
                        {tag}
          </span>
                ))}
            </div>

            {/* SVG Canvas */}
            <div className="dv-svg-wrap">
                <svg viewBox={`0 0 ${W} ${H}`} className="dv-svg" preserveAspectRatio="xMidYMid meet">
                    <defs>
                        <linearGradient id={`dvArea-${symBoard.symbol}`} x1="0" y1="0" x2="0" y2="1">
                            <stop offset="0%" stopColor="#38bdf8" stopOpacity="0.24" />
                            <stop offset="100%" stopColor="#38bdf8" stopOpacity="0.01" />
                        </linearGradient>
                    </defs>

                    {/* Horizontal Y Gridlines */}
                    {yTicks.map((val, idx) => {
                        const y = yScale(val);
                        return (
                            <g key={`y-${idx}`}>
                                <line x1={PAD.left} y1={y} x2={W - PAD.right} y2={y} className="dv-grid-line" />
                                <text x={PAD.left - 8} y={y + 4} textAnchor="end" className="dv-axis-text">
                                    {val.toFixed(1)}
                                </text>
                            </g>
                        );
                    })}

                    {/* Vertical X Session Gridlines */}
                    {xTicks.map((mins) => {
                        const x = xScale(mins);
                        return (
                            <g key={`x-${mins}`}>
                                <line x1={x} y1={PAD.top} x2={x} y2={PAD.top + plotH} className="dv-grid-line dv-grid-v" />
                                <text x={x} y={H - 10} textAnchor="middle" className="dv-axis-text">
                                    {fmtMinLabel(mins)}
                                </text>
                            </g>
                        );
                    })}

                    {/* Chart Border Frame */}
                    <rect
                        x={PAD.left}
                        y={PAD.top}
                        width={plotW}
                        height={plotH}
                        fill="none"
                        className="dv-plot-border"
                    />

                    {/* Area Fill & Main Price Line */}
                    {areaPath && <path d={areaPath} fill={`url(#dvArea-${symBoard.symbol})`} />}
                    {linePath && <path d={linePath} fill="none" className="dv-price-line" />}

                    {/* Horizontal Dashed Entry Price Line */}
                    {entryY !== null && (
                        <g>
                            <line
                                x1={PAD.left}
                                y1={entryY}
                                x2={W - PAD.right}
                                y2={entryY}
                                className="dv-entry-ref-line"
                            />
                            <rect
                                x={W - PAD.right + 4}
                                y={entryY - 10}
                                width={72}
                                height={20}
                                rx={5}
                                className="dv-entry-tag-bg"
                            />
                            <text x={W - PAD.right + 40} y={entryY + 4} textAnchor="middle" className="dv-tag-text-dark">
                                E {Number(entryPrice).toFixed(1)}
                            </text>
                        </g>
                    )}

                    {/* Latest / Live Current Price Dot & Right-Axis Pill */}
                    {latestPoint && (
                        <g>
                            <circle
                                cx={xScale(latestPoint.mins)}
                                cy={yScale(latestPoint.val)}
                                r={liveToday ? 7 : 4}
                                className={liveToday ? 'dv-live-pulse' : 'dv-last-dot'}
                            />
                            <circle
                                cx={xScale(latestPoint.mins)}
                                cy={yScale(latestPoint.val)}
                                r={3.5}
                                fill="#38bdf8"
                            />
                            <rect
                                x={W - PAD.right + 4}
                                y={yScale(latestPoint.val) - 10}
                                width={72}
                                height={20}
                                rx={5}
                                className="dv-live-tag-bg"
                            />
                            <text
                                x={W - PAD.right + 40}
                                y={yScale(latestPoint.val) + 4}
                                textAnchor="middle"
                                className="dv-tag-text-dark"
                            >
                                {latestPoint.val.toFixed(1)}
                            </text>
                        </g>
                    )}

                    {/* Highlighted Signal Markers (with staggered vertical pins & Strike pills) */}
                    {markers.map((m, idx) => {
                        const x = xScale(m.mins);
                        const y = yScale(m.val);
                        const color = TAG_COLORS[m.tag] || '#94a3b8';
                        const isFocused = !focusedCard || m.tradeCycleId === focusedCard.tradeCycleId;
                        const placeAbove = idx % 2 === 0;
                        const stagger = (idx % 3) * 14;
                        const labelY = placeAbove
                            ? Math.max(14, y - 22 - stagger)
                            : Math.min(PAD.top + plotH - 8, y + 26 + stagger);

                        return (
                            <g
                                key={`${m.time}-${m.tag}-${idx}`}
                                className="dv-marker-group"
                                style={{ opacity: isFocused ? 1 : 0.35 }}
                                onMouseEnter={() => setHoveredMarker({ ...m, x, y })}
                                onMouseLeave={() => setHoveredMarker(null)}
                            >
                                <line
                                    x1={x}
                                    y1={PAD.top}
                                    x2={x}
                                    y2={PAD.top + plotH}
                                    stroke={color}
                                    strokeOpacity="0.22"
                                    strokeDasharray="3 3"
                                />
                                <line x1={x} y1={y} x2={x} y2={labelY} stroke={color} strokeWidth="1.2" />
                                <circle cx={x} cy={y} r={5.5} fill={color} stroke="#0b1120" strokeWidth="1.8" />
                                <rect
                                    x={Math.max(PAD.left, Math.min(W - PAD.right - 96, x - 48))}
                                    y={labelY - 10}
                                    width={96}
                                    height={18}
                                    rx={4}
                                    fill={color}
                                />
                                <text
                                    x={Math.max(PAD.left + 48, Math.min(W - PAD.right - 48, x))}
                                    y={labelY + 3}
                                    textAnchor="middle"
                                    className="dv-marker-pill-text"
                                >
                                    {m.tag} · {m.strike}
                                </text>
                            </g>
                        );
                    })}
                </svg>

                {/* Hover Tooltip */}
                {hoveredMarker && (
                    <div className="dv-tooltip">
                        <div className="dv-tooltip-head">
              <span
                  className="dv-tooltip-tag"
                  style={{ background: TAG_COLORS[hoveredMarker.tag] || '#94a3b8' }}
              >
                {hoveredMarker.tag}
              </span>
                            <span className="dv-tooltip-time">{fmtTime(hoveredMarker.time)} IST</span>
                        </div>
                        <div className="dv-tooltip-row">
                            <span>Strike:</span>
                            <strong>
                                {hoveredMarker.strike} ({hoveredMarker.tradeAction || hoveredMarker.signalType})
                            </strong>
                        </div>
                        <div className="dv-tooltip-row">
                            <span>Price:</span>
                            <strong>{fmtPrice(hoveredMarker.price)}</strong>
                        </div>
                        <div className="dv-tooltip-row">
                            <span>Source:</span>
                            <strong>{hoveredMarker.source}</strong>
                        </div>
                        <div className="dv-tooltip-detail">{hoveredMarker.detail}</div>
                    </div>
                )}
            </div>
        </section>
    );
}

/* ============================================================================
   Compact Setup Card (No P&L — Clickable to Focus Chart Entry Line)
   ============================================================================ */
function SetupCard({ card, focused, onSelect, isOpen, onToggle }) {
    const statusKey = (card.status || 'READY').toLowerCase();
    const isVoid = card.status === 'VOID';
    const isClosed = ['SL', 'TARGET', 'EXIT'].includes(card.status);
    const strike = card.entryStrike || card.readyStrike;

    return (
        <article
            className={`dv-card dv-card-${statusKey} ${isVoid ? 'dv-card-muted' : ''} ${
                focused ? 'dv-card-focused' : ''
            }`}
            onClick={onSelect}
        >
            <div className="dv-card-head">
                <div>
                    <div className="dv-card-meta">
                        {card.symbol} · Setup #{card.cardNumber}
                        {card.orderMode && card.orderMode !== 'SIGNAL_ONLY' ? ` · ${card.orderMode}` : ''}
                    </div>
                    <div
                        className={`dv-card-action ${card.bias === 'BULL' ? 'dv-bias-bull' : 'dv-bias-bear'} ${
                            isVoid ? 'dv-strike-through' : ''
                        }`}
                    >
                        {card.tradeAction} {strike}
                    </div>
                    {card.tradingSymbol && <div className="dv-trading-symbol">{card.tradingSymbol}</div>}
                </div>

                <div className="dv-card-badge-col">
          <span className={`dv-status-badge dv-badge-${statusKey}`}>
            {STATUS_LABELS[card.status] || card.status}
          </span>
                    {card.holdingSideways && card.status === 'ENTRY' && (
                        <div className="dv-sideways-tag">⏸ SIDEWAYS — HOLDING</div>
                    )}
                </div>
            </div>

            {/* 3-Stage Lifecycle */}
            <div className="dv-pipeline">
                <StageNode title="1. READY" tone={card.activeStage >= 1 ? 'ready' : 'idle'} sub={fmtTime(card.readyAt)} />
                <span className="dv-arrow">→</span>
                <StageNode
                    title={isVoid ? '2. VOID' : '2. ENTRY'}
                    tone={card.activeStage >= 2 ? (isVoid ? 'void' : 'entry') : 'idle'}
                    sub={isVoid ? fmtTime(card.voidAt) : fmtTime(card.entryAt)}
                />
                <span className="dv-arrow">→</span>
                <StageNode
                    title={isClosed ? `3. ${card.status}` : '3. OUTCOME'}
                    tone={isClosed ? statusKey : 'idle'}
                    sub={isClosed ? fmtTime(card.closedAt) : 'SL / TGT / EXIT'}
                />
            </div>

            {/* Two-Signal Confirmation Lamps */}
            <div className="dv-lamps-grid">
                <SignalLamp lamp={card.trendVwap} />
                <SignalLamp lamp={card.vwapDominance} />
            </div>

            {isVoid && (
                <div className="dv-void-box">
                    <strong>Voided:</strong> {card.voidReason}
                </div>
            )}

            {/* Price-Only Strip (Entry / Current / Exit — No P&L) */}
            {!isVoid && card.status !== 'READY' && (
                <div className="dv-metrics-box">
                    <div className="dv-metrics-row">
            <span>
              Entry: <strong>{fmtPrice(card.entryPrice)}</strong>
            </span>
                        {card.status === 'ENTRY' ? (
                            <span>
                Current: <strong className="dv-tone-exit">{fmtPrice(card.currentPrice)}</strong>
              </span>
                        ) : (
                            <span>
                Exit: <strong>{fmtPrice(card.exitPrice)}</strong>
              </span>
                        )}
                        <span>
              Qty: <strong>{card.quantity ?? '--'}</strong>
            </span>
                    </div>

                    {isClosed && (
                        <div className={`dv-outcome-line dv-tone-${statusKey}`}>
                            {card.status}: {card.outcomeReason}
                        </div>
                    )}
                </div>
            )}

            <button
                type="button"
                className="dv-trail-toggle"
                onClick={(e) => {
                    e.stopPropagation();
                    onToggle();
                }}
            >
                {isOpen ? 'Hide Signal Trail ▲' : `Show Signal Trail (${card.events?.length || 0}) ▼`}
            </button>

            {isOpen && (
                <div className="dv-trail-list" onClick={(e) => e.stopPropagation()}>
                    {(card.events || []).map((ev, idx) => (
                        <div key={idx} className="dv-trail-item">
                            <span className="dv-trail-time">{fmtTime(ev.time)}</span>
                            <span className="dv-trail-text">
                <strong>[{ev.tag}]</strong> {ev.detail}
              </span>
                        </div>
                    ))}
                </div>
            )}
        </article>
    );
}

function StageNode({ title, tone, sub }) {
    return (
        <div className={`dv-stage dv-stage-${tone}`}>
            <div className="dv-stage-title">{title}</div>
            <div className="dv-stage-sub">{sub}</div>
        </div>
    );
}

function SignalLamp({ lamp }) {
    const on = Boolean(lamp?.active);
    return (
        <div className={`dv-lamp ${on ? 'dv-lamp-on' : 'dv-lamp-off'}`}>
            <div className="dv-lamp-name">
                {on ? '✓ ' : '○ '}
                {lamp?.name}
            </div>
            <div className="dv-lamp-detail">
                {on ? `${lamp.signalType} · ${lamp.strike} (${fmtTime(lamp.triggeredAt)})` : 'Waiting...'}
            </div>
        </div>
    );
}