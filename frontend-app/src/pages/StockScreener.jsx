import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import './StockScreener.css';

// Centralized configuration
const CONFIG = {
    API_BASE: '/api/stock-engine',
    CHART_PATH: '/intraday.html',
    AUTO_REFRESH_MS: 60_000,
    LIVE_STALE_MS: 75 * 60 * 1000,
    PAGE_SIZES: [50, 100, 200],
    INITIAL_FILTERS: {
        search: '',
        segment: 'ALL',     // ALL | FNO | CASH
        sector: 'ALL',
        trend: 'ALL',       // ALL | BULLISH | BEARISH | CHOP | CONFLUENCE
        cpr: 'ALL',         // ALL | ABOVE_CPR | INSIDE_CPR | BELOW_CPR
        superTrend: 'ALL',  // ALL | BUY | SELL
        vwap: 'ALL',        // ALL | ABOVE | BELOW
        rsi: 'ALL',         // ALL | GT70 | 55_70 | 30_45 | LT30
    },
};

const toNum = (v) => {
    if (v === null || v === undefined || v === '') return null;
    const n = Number(v);
    return Number.isFinite(n) ? n : null;
};

const fmtPrice = (v, digits = 2) => {
    const n = toNum(v);
    return n === null
        ? '—'
        : n.toLocaleString('en-IN', { minimumFractionDigits: digits, maximumFractionDigits: digits });
};

const fmtPct = (v) => {
    const n = toNum(v);
    if (n === null) return '—';
    const sign = n > 0 ? '+' : '';
    return `${sign}${n.toFixed(2)}%`;
};

const fmtVol = (v) => {
    const n = toNum(v);
    if (n === null || n === 0) return '—';
    if (n >= 1e9) return `${(n / 1e9).toFixed(2)}B`;
    if (n >= 1e6) return `${(n / 1e6).toFixed(2)}M`;
    if (n >= 1e3) return `${(n / 1e3).toFixed(1)}K`;
    return String(Math.round(n));
};

const parseCapturedAt = (val) => {
    if (!val) return null;
    if (Array.isArray(val) && val.length >= 3) {
        const [y, m, d, hh = 0, mm = 0, ss = 0] = val;
        const dt = new Date(y, m - 1, d, hh, mm, ss);
        return Number.isNaN(dt.getTime()) ? null : dt;
    }
    const dt = new Date(val);
    return Number.isNaN(dt.getTime()) ? null : dt;
};

const fmtTime = (dt) => {
    if (!dt) return '—';
    return dt.toLocaleString('en-IN', {
        day: '2-digit',
        month: 'short',
        hour: '2-digit',
        minute: '2-digit',
        hour12: false,
    });
};

const getChangePct = (s) => {
    const ltp = toNum(s.ltp);
    const pc = toNum(s.prevClose);
    if (ltp === null || pc === null || pc <= 0) return null;
    return ((ltp - pc) / pc) * 100;
};

const isBullConfluence = (s) =>
    s.trendSignal === 'BULLISH' &&
    s.cprSignal === 'ABOVE_CPR' &&
    s.superTrendSignal === 'BUY' &&
    s.vwapSignal === 'ABOVE';

const isBearConfluence = (s) =>
    s.trendSignal === 'BEARISH' &&
    s.cprSignal === 'BELOW_CPR' &&
    s.superTrendSignal === 'SELL' &&
    s.vwapSignal === 'BELOW';

const isFullConfluence = (s) => isBullConfluence(s) || isBearConfluence(s);

const cprShortLabel = (sig) => {
    if (sig === 'ABOVE_CPR') return 'ABOVE';
    if (sig === 'INSIDE_CPR') return 'INSIDE';
    if (sig === 'BELOW_CPR') return 'BELOW';
    return '—';
};

const trendRank = (sig) => {
    if (sig === 'BULLISH') return 3;
    if (sig === 'CHOP') return 2;
    if (sig === 'BEARISH') return 1;
    return 0;
};

const cprRank = (sig) => {
    if (sig === 'ABOVE_CPR') return 3;
    if (sig === 'INSIDE_CPR') return 2;
    if (sig === 'BELOW_CPR') return 1;
    return 0;
};

const rsiClass = (v) => {
    const n = toNum(v);
    if (n === null) return '';
    if (n >= 70) return 'ss-rsi-hot';
    if (n >= 55) return 'ss-rsi-bull';
    if (n <= 30) return 'ss-rsi-cold';
    if (n <= 45) return 'ss-rsi-bear';
    return 'ss-rsi-neutral';
};

const openChart = (symbol, timeFrame) => {
    const url = `${CONFIG.CHART_PATH}?name=${encodeURIComponent(symbol)}&timeFrame=${encodeURIComponent(timeFrame)}`;
    window.open(url, '_blank', 'noopener,noreferrer');
};

const csvCell = (val) => {
    const str = val === null || val === undefined ? '' : String(val);
    return /[",\n]/.test(str) ? `"${str.replace(/"/g, '""')}"` : str;
};

const buildLadder = (s) => {
    if (!s) return [];
    const ltp = toNum(s.ltp);
    const raw = [
        { key: 'R1', label: 'R1', price: toNum(s.r1), tone: 'res' },
        { key: 'EXP_H', label: 'Expiry High', price: toNum(s.expiryHigh), tone: 'exp-res' },
        { key: 'TC', label: 'CPR TC', price: toNum(s.cprTc), tone: 'cpr' },
        { key: 'PIVOT', label: 'Pivot', price: toNum(s.pivot), tone: 'cpr' },
        { key: 'BC', label: 'CPR BC', price: toNum(s.cprBc), tone: 'cpr' },
        { key: 'EXP_L', label: 'Expiry Low', price: toNum(s.expiryLow), tone: 'exp-sup' },
        { key: 'S1', label: 'S1', price: toNum(s.s1), tone: 'sup' },
        { key: 'MA20', label: '20 MA', price: toNum(s.ma20), tone: 'ma' },
        { key: 'MA50', label: '50 MA', price: toNum(s.ma50), tone: 'ma' },
        { key: 'ST', label: `SuperTrend (${s.superTrendSignal || '—'})`, price: toNum(s.superTrend), tone: s.superTrendSignal === 'BUY' ? 'sup' : 'res' },
        { key: 'VWAP', label: 'VWAP', price: toNum(s.vwap), tone: 'vwap' },
        { key: 'LTP', label: 'LTP (Current)', price: ltp, tone: 'ltp' },
    ].filter((item) => item.price !== null);

    return raw
        .map((item) => ({
            ...item,
            distPct: item.key !== 'LTP' && ltp && ltp > 0 ? ((item.price - ltp) / ltp) * 100 : null,
        }))
        .sort((a, b) => b.price - a.price);
};

export default function StockScreener() {
    const [snapshots, setSnapshots] = useState([]);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState(null);
    const [actionBusy, setActionBusy] = useState(null); // 'refresh' | 'seed' | 'eod' | 'symbols' | null
    const [toast, setToast] = useState(null);           // { type: 'ok' | 'err', text: string }
    const [autoRefresh, setAutoRefresh] = useState(false);
    const [menuOpen, setMenuOpen] = useState(false);

    const [filters, setFilters] = useState(CONFIG.INITIAL_FILTERS);
    const [sort, setSort] = useState({ key: 'changePct', dir: 'desc' });
    const [page, setPage] = useState(1);
    const [pageSize, setPageSize] = useState(50);
    const [selectedSymbol, setSelectedSymbol] = useState(null);

    const menuRef = useRef(null);
    const toastTimerRef = useRef(null);
    const fetchingRef = useRef(false);

    const showToast = useCallback((type, text) => {
        clearTimeout(toastTimerRef.current);
        setToast({ type, text });
        toastTimerRef.current = setTimeout(() => setToast(null), 4000);
    }, []);

    const loadSnapshots = useCallback(async ({ silent = false } = {}) => {
        if (fetchingRef.current) return;
        fetchingRef.current = true;
        if (!silent) setLoading(true);
        try {
            const res = await fetch(`${CONFIG.API_BASE}/snapshots`);
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
            const data = await res.json();
            setSnapshots(Array.isArray(data) ? data : []);
            setError(null);
        } catch (err) {
            if (!silent) setError(`Failed to load snapshots: ${err.message}`);
            else showToast('err', `Poll failed: ${err.message}`);
        } finally {
            fetchingRef.current = false;
            if (!silent) setLoading(false);
        }
    }, [showToast]);

    // Initial load
    useEffect(() => {
        loadSnapshots();
        return () => clearTimeout(toastTimerRef.current);
    }, [loadSnapshots]);

    // Visibility-aware auto-refresh (pauses when tab is hidden)
    useEffect(() => {
        if (!autoRefresh) return undefined;

        const timer = setInterval(() => {
            if (!document.hidden) loadSnapshots({ silent: true });
        }, CONFIG.AUTO_REFRESH_MS);

        const onVisibility = () => {
            if (!document.hidden) loadSnapshots({ silent: true });
        };
        document.addEventListener('visibilitychange', onVisibility);

        return () => {
            clearInterval(timer);
            document.removeEventListener('visibilitychange', onVisibility);
        };
    }, [autoRefresh, loadSnapshots]);

    // Outside click closes Engine Actions menu
    useEffect(() => {
        const onDocClick = (e) => {
            if (menuRef.current && !menuRef.current.contains(e.target)) {
                setMenuOpen(false);
            }
        };
        document.addEventListener('click', onDocClick);
        return () => document.removeEventListener('click', onDocClick);
    }, []);

    // Escape closes Drawer or Actions menu
    useEffect(() => {
        const onKeyDown = (e) => {
            if (e.key === 'Escape') {
                setSelectedSymbol(null);
                setMenuOpen(false);
            }
        };
        window.addEventListener('keydown', onKeyDown);
        return () => window.removeEventListener('keydown', onKeyDown);
    }, []);

    const runEngineAction = async (kind, endpoint, { confirmMsg, reloadAfter = true } = {}) => {
        setMenuOpen(false);
        if (actionBusy) return;
        if (confirmMsg && !window.confirm(confirmMsg)) return;

        setActionBusy(kind);
        try {
            const res = await fetch(`${CONFIG.API_BASE}${endpoint}`, { method: 'POST' });
            const text = await res.text();
            if (!res.ok) throw new Error(text || `HTTP ${res.status}`);
            showToast('ok', text || 'Action completed');
            if (reloadAfter) await loadSnapshots({ silent: true });
        } catch (err) {
            showToast('err', `Action failed: ${err.message}`);
        } finally {
            setActionBusy(null);
        }
    };

    // Enrich rows once with numeric changePct & confluence flag
    const enriched = useMemo(
        () =>
            snapshots.map((s) => ({
                ...s,
                _changePct: getChangePct(s),
                _bullConf: isBullConfluence(s),
                _bearConf: isBearConfluence(s),
                _fullConf: isFullConfluence(s),
            })),
        [snapshots]
    );

    // Header metadata: latest timestamp & DB Cached vs Live status
    const meta = useMemo(() => {
        let latestDt = null;
        let hasIntradayHL = false;
        let fnoCount = 0;
        let bullish = 0;
        let bearish = 0;
        let chop = 0;
        let bullConf = 0;
        let bearConf = 0;

        for (const s of enriched) {
            if (s.fno) fnoCount += 1;
            if (s.trendSignal === 'BULLISH') bullish += 1;
            else if (s.trendSignal === 'BEARISH') bearish += 1;
            else chop += 1;

            if (s._bullConf) bullConf += 1;
            if (s._bearConf) bearConf += 1;
            if (toNum(s.high) !== null || toNum(s.low) !== null) hasIntradayHL = true;

            const dt = parseCapturedAt(s.capturedAt);
            if (dt && (!latestDt || dt > latestDt)) latestDt = dt;
        }

        const isFresh = latestDt && Date.now() - latestDt.getTime() < CONFIG.LIVE_STALE_MS;
        const isDbCached = enriched.length > 0 && (!hasIntradayHL || !isFresh);

        return {
            total: enriched.length,
            fnoCount,
            bullish,
            bearish,
            chop,
            confluence: bullConf + bearConf,
            bullConf,
            bearConf,
            latestDt,
            isDbCached,
        };
    }, [enriched]);

    // Auto-populated sector dropdown with counts
    const sectorOptions = useMemo(() => {
        const counts = new Map();
        for (const s of enriched) {
            const sec = s.sector && s.sector.trim() ? s.sector.trim() : 'Unknown';
            counts.set(sec, (counts.get(sec) || 0) + 1);
        }
        return Array.from(counts.entries()).sort((a, b) => a[0].localeCompare(b[0]));
    }, [enriched]);

    // Filtered & sorted rows
    const filteredRows = useMemo(() => {
        const q = filters.search.trim().toUpperCase();

        const list = enriched.filter((s) => {
            if (q) {
                const symMatch = (s.symbol || '').toUpperCase().includes(q);
                const secMatch = (s.sector || '').toUpperCase().includes(q);
                if (!symMatch && !secMatch) return false;
            }
            if (filters.segment === 'FNO' && !s.fno) return false;
            if (filters.segment === 'CASH' && s.fno) return false;
            if (filters.sector !== 'ALL' && (s.sector || 'Unknown').trim() !== filters.sector) return false;

            if (filters.trend === 'CONFLUENCE') {
                if (!s._fullConf) return false;
            } else if (filters.trend !== 'ALL' && s.trendSignal !== filters.trend) {
                return false;
            }

            if (filters.cpr !== 'ALL' && s.cprSignal !== filters.cpr) return false;
            if (filters.superTrend !== 'ALL' && s.superTrendSignal !== filters.superTrend) return false;
            if (filters.vwap !== 'ALL' && s.vwapSignal !== filters.vwap) return false;

            if (filters.rsi !== 'ALL') {
                const r = toNum(s.rsi14);
                if (r === null) return false;
                if (filters.rsi === 'GT70' && r <= 70) return false;
                if (filters.rsi === '55_70' && (r < 55 || r > 70)) return false;
                if (filters.rsi === '30_45' && (r < 30 || r > 45)) return false;
                if (filters.rsi === 'LT30' && r >= 30) return false;
            }
            return true;
        });

        const mult = sort.dir === 'asc' ? 1 : -1;
        const numericVal = (row, key) => {
            switch (key) {
                case 'ltp': return toNum(row.ltp);
                case 'changePct': return toNum(row._changePct);
                case 'ma20': return toNum(row.ma20);
                case 'expiryHigh': return toNum(row.expiryHigh);
                case 'rsi14': return toNum(row.rsi14);
                case 'atr14': return toNum(row.atr14);
                case 'superTrend': return toNum(row.superTrend);
                case 'vwap': return toNum(row.vwap);
                case 'tradeVolume': return toNum(row.tradeVolume);
                case 'trendSignal': return trendRank(row.trendSignal);
                case 'cprSignal': return cprRank(row.cprSignal);
                default: return null;
            }
        };

        list.sort((a, b) => {
            if (sort.key === 'symbol') {
                return (a.symbol || '').localeCompare(b.symbol || '') * mult;
            }
            const av = numericVal(a, sort.key);
            const bv = numericVal(b, sort.key);
            if (av === null && bv === null) return (a.symbol || '').localeCompare(b.symbol || '');
            if (av === null) return 1; // keep missing values at bottom
            if (bv === null) return -1;
            return (av - bv) * mult || (a.symbol || '').localeCompare(b.symbol || '');
        });

        return list;
    }, [enriched, filters, sort]);

    // Reset pagination when filters/sort/pageSize change
    useEffect(() => {
        setPage(1);
    }, [filters, sort, pageSize]);

    const totalPages = Math.max(1, Math.ceil(filteredRows.length / pageSize));
    const safePage = Math.min(page, totalPages);
    const pageRows = useMemo(() => {
        const start = (safePage - 1) * pageSize;
        return filteredRows.slice(start, start + pageSize);
    }, [filteredRows, safePage, pageSize]);

    const selectedStock = useMemo(
        () => (selectedSymbol ? enriched.find((s) => s.symbol === selectedSymbol) || null : null),
        [enriched, selectedSymbol]
    );

    const ladder = useMemo(() => buildLadder(selectedStock), [selectedStock]);

    const updateFilter = (key, val) => setFilters((prev) => ({ ...prev, [key]: val }));
    const toggleChip = (key, val) =>
        setFilters((prev) => ({ ...prev, [key]: prev[key] === val ? 'ALL' : val }));

    const resetFilters = () => setFilters(CONFIG.INITIAL_FILTERS);

    const handleSort = (key) => {
        setSort((prev) =>
            prev.key === key
                ? { key, dir: prev.dir === 'desc' ? 'asc' : 'desc' }
                : { key, dir: key === 'symbol' ? 'asc' : 'desc' }
        );
    };

    const sortIndicator = (key) => {
        if (sort.key !== key) return <span className="ss-sort-icon">↕</span>;
        return <span className="ss-sort-icon active">{sort.dir === 'asc' ? '↑' : '↓'}</span>;
    };

    const handleExportCsv = () => {
        if (!filteredRows.length) {
            showToast('err', 'No rows to export');
            return;
        }
        const headers = [
            'Symbol', 'Sector', 'FnO', 'LTP', 'Change%', 'PrevClose', 'TrendSignal',
            'FullConfluence', 'MA20', 'MA50', 'ExpiryHigh', 'ExpiryLow', 'RSI14', 'ATR14',
            'CPRSignal', 'Pivot', 'CPR_BC', 'CPR_TC', 'R1', 'S1',
            'SuperTrendSignal', 'SuperTrend', 'VWAPSignal', 'VWAP', 'Volume', 'CapturedAt',
        ];
        const rows = filteredRows.map((s) => [
            s.symbol, s.sector, s.fno ? 'Y' : 'N', s.ltp,
            s._changePct !== null ? s._changePct.toFixed(2) : '',
            s.prevClose, s.trendSignal,
            s._bullConf ? 'BULL' : s._bearConf ? 'BEAR' : 'NO',
            s.ma20, s.ma50, s.expiryHigh, s.expiryLow, s.rsi14, s.atr14,
            s.cprSignal, s.pivot, s.cprBc, s.cprTc, s.r1, s.s1,
            s.superTrendSignal, s.superTrend, s.vwapSignal, s.vwap,
            s.tradeVolume, s.capturedAt,
        ]);
        const csv = [headers, ...rows].map((r) => r.map(csvCell).join(',')).join('\n');
        const blob = new Blob([csv], { type: 'text/csv;charset=utf-8;' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = `nifty500_3pillar_${new Date().toISOString().slice(0, 10)}.csv`;
        a.click();
        URL.revokeObjectURL(url);
        showToast('ok', `Exported ${filteredRows.length} rows`);
    };

    const pctDistFrom = (ltp, level) => {
        const p = toNum(ltp);
        const l = toNum(level);
        if (p === null || l === null || l === 0) return null;
        return ((p - l) / l) * 100;
    };

    return (
        <div className="ss-page">
            {/* ── Sticky Header ── */}
            <header className="ss-header">
                <div className="ss-header-left">
                    <div className="ss-title-row">
                        <h1 className="ss-title">3-Pillar Stock Screener</h1>
                        <span className={`ss-status-pill ${meta.isDbCached ? 'cached' : 'live'}`}>
              <span className="ss-status-dot" />
                            {meta.total === 0 ? 'Empty' : meta.isDbCached ? 'DB Cached' : 'Live'}
            </span>
                    </div>
                    <div className="ss-subtitle">
                        <span>{meta.total} stocks ({meta.fnoCount} F&amp;O)</span>
                        <span className="ss-dot-sep">·</span>
                        <span>Last snapshot: {fmtTime(meta.latestDt)}</span>
                        <span className="ss-dot-sep">·</span>
                        <span>Showing {filteredRows.length}</span>
                    </div>
                </div>

                <div className="ss-header-actions">
                    <button
                        type="button"
                        className={`ss-btn ss-btn-ghost ${autoRefresh ? 'active' : ''}`}
                        onClick={() => setAutoRefresh((v) => !v)}
                        title="Auto-polls /snapshots every 60s when this tab is visible"
                    >
                        <span className={`ss-auto-dot ${autoRefresh ? 'on' : ''}`} />
                        {autoRefresh ? 'Auto 60s: ON' : 'Auto 60s: OFF'}
                    </button>

                    <button
                        type="button"
                        className="ss-btn ss-btn-primary"
                        disabled={!!actionBusy}
                        onClick={() => runEngineAction('refresh', '/refresh?rollEod=false')}
                    >
                        {actionBusy === 'refresh' ? 'Refreshing…' : 'Refresh Quotes'}
                    </button>

                    <div className="ss-menu-wrap" ref={menuRef}>
                        <button
                            type="button"
                            className="ss-btn ss-btn-ghost"
                            disabled={!!actionBusy}
                            onClick={() => setMenuOpen((o) => !o)}
                        >
                            Engine Actions ▾
                        </button>
                        {menuOpen && (
                            <div className="ss-dropdown-menu">
                                <button
                                    type="button"
                                    onClick={() =>
                                        runEngineAction('seed', '/seed', {
                                            confirmMsg:
                                                'Seed missing or stale daily baselines via Angel One historical API? This only fetches symbols behind the last trading day.',
                                        })
                                    }
                                >
                                    Seed Missing Baselines
                                </button>
                                <button
                                    type="button"
                                    onClick={() =>
                                        runEngineAction('eod', '/refresh?rollEod=true', {
                                            confirmMsg:
                                                'Run EOD Roll-Forward now? Use this after 3:30 PM IST to lock today’s H/L/C into stock_daily_state for tomorrow.',
                                        })
                                    }
                                >
                                    Run EOD Roll (rollEod=true)
                                </button>
                                <button
                                    type="button"
                                    onClick={() =>
                                        runEngineAction('symbols', '/symbols/refresh', { reloadAfter: false })
                                    }
                                >
                                    Refresh Symbol Cache
                                </button>
                            </div>
                        )}
                    </div>
                </div>
            </header>

            {/* ── Toast Notification ── */}
            {toast && (
                <div className={`ss-toast ${toast.type}`}>
                    <span>{toast.text}</span>
                    <button type="button" onClick={() => setToast(null)}>×</button>
                </div>
            )}

            {/* ── Market Breadth KPI Strip (1-Click Preset Filters) ── */}
            <section className="ss-kpi-grid">
                <button
                    type="button"
                    className={`ss-kpi-card ${filters.trend === 'ALL' ? 'active' : ''}`}
                    onClick={() => updateFilter('trend', 'ALL')}
                >
                    <span className="ss-kpi-label">Universe</span>
                    <strong className="ss-kpi-value">{meta.total}</strong>
                    <span className="ss-kpi-sub">{meta.fnoCount} F&amp;O · {meta.total - meta.fnoCount} Cash</span>
                </button>

                <button
                    type="button"
                    className={`ss-kpi-card bull ${filters.trend === 'BULLISH' ? 'active' : ''}`}
                    onClick={() => toggleChip('trend', 'BULLISH')}
                >
                    <span className="ss-kpi-label">Bullish (3-Pillar)</span>
                    <strong className="ss-kpi-value">{meta.bullish}</strong>
                    <span className="ss-kpi-sub">&gt; 20MA · &gt; 50MA · &gt; ExpH</span>
                </button>

                <button
                    type="button"
                    className={`ss-kpi-card bear ${filters.trend === 'BEARISH' ? 'active' : ''}`}
                    onClick={() => toggleChip('trend', 'BEARISH')}
                >
                    <span className="ss-kpi-label">Bearish (3-Pillar)</span>
                    <strong className="ss-kpi-value">{meta.bearish}</strong>
                    <span className="ss-kpi-sub">&lt; 20MA · &lt; 50MA · &lt; ExpL</span>
                </button>

                <button
                    type="button"
                    className={`ss-kpi-card chop ${filters.trend === 'CHOP' ? 'active' : ''}`}
                    onClick={() => toggleChip('trend', 'CHOP')}
                >
                    <span className="ss-kpi-label">Chop / Mixed</span>
                    <strong className="ss-kpi-value">{meta.chop}</strong>
                    <span className="ss-kpi-sub">Awaiting alignment</span>
                </button>

                <button
                    type="button"
                    className={`ss-kpi-card conf ${filters.trend === 'CONFLUENCE' ? 'active' : ''}`}
                    onClick={() => toggleChip('trend', 'CONFLUENCE')}
                >
                    <span className="ss-kpi-label">Full Confluence</span>
                    <strong className="ss-kpi-value">{meta.confluence}</strong>
                    <span className="ss-kpi-sub">{meta.bullConf} Bull · {meta.bearConf} Bear</span>
                </button>
            </section>

            {/* ── Multi-Facet Filter Bar ── */}
            <section className="ss-filters-panel">
                <div className="ss-filter-row">
                    <input
                        type="text"
                        className="ss-input"
                        placeholder="Search symbol or sector…"
                        value={filters.search}
                        onChange={(e) => updateFilter('search', e.target.value)}
                    />

                    <div className="ss-seg-group">
                        {[
                            { id: 'ALL', label: 'All' },
                            { id: 'FNO', label: 'F&O' },
                            { id: 'CASH', label: 'Cash' },
                        ].map((seg) => (
                            <button
                                key={seg.id}
                                type="button"
                                className={`ss-seg-btn ${filters.segment === seg.id ? 'active' : ''}`}
                                onClick={() => updateFilter('segment', seg.id)}
                            >
                                {seg.label}
                            </button>
                        ))}
                    </div>

                    <select
                        className="ss-select"
                        value={filters.sector}
                        onChange={(e) => updateFilter('sector', e.target.value)}
                    >
                        <option value="ALL">All Sectors ({sectorOptions.length})</option>
                        {sectorOptions.map(([sec, count]) => (
                            <option key={sec} value={sec}>
                                {sec} ({count})
                            </option>
                        ))}
                    </select>

                    <select
                        className="ss-select"
                        value={filters.rsi}
                        onChange={(e) => updateFilter('rsi', e.target.value)}
                    >
                        <option value="ALL">RSI: Any</option>
                        <option value="GT70">RSI &gt; 70 (Overbought)</option>
                        <option value="55_70">RSI 55–70 (Strong)</option>
                        <option value="30_45">RSI 30–45 (Weak)</option>
                        <option value="LT30">RSI &lt; 30 (Oversold)</option>
                    </select>

                    <div className="ss-filter-spacer" />

                    <button type="button" className="ss-btn ss-btn-ghost ss-btn-sm" onClick={resetFilters}>
                        Reset
                    </button>
                    <button type="button" className="ss-btn ss-btn-ghost ss-btn-sm" onClick={handleExportCsv}>
                        Export CSV
                    </button>
                </div>

                <div className="ss-chip-row">
                    <div className="ss-chip-group">
                        <span className="ss-chip-lbl">CPR</span>
                        {[
                            { id: 'ABOVE_CPR', label: 'Above' },
                            { id: 'INSIDE_CPR', label: 'Inside' },
                            { id: 'BELOW_CPR', label: 'Below' },
                        ].map((c) => (
                            <button
                                key={c.id}
                                type="button"
                                className={`ss-chip ${filters.cpr === c.id ? 'active' : ''}`}
                                onClick={() => toggleChip('cpr', c.id)}
                            >
                                {c.label}
                            </button>
                        ))}
                    </div>

                    <div className="ss-chip-group">
                        <span className="ss-chip-lbl">SuperTrend</span>
                        {['BUY', 'SELL'].map((st) => (
                            <button
                                key={st}
                                type="button"
                                className={`ss-chip ${st === 'BUY' ? 'bull' : 'bear'} ${filters.superTrend === st ? 'active' : ''}`}
                                onClick={() => toggleChip('superTrend', st)}
                            >
                                {st}
                            </button>
                        ))}
                    </div>

                    <div className="ss-chip-group">
                        <span className="ss-chip-lbl">VWAP</span>
                        {['ABOVE', 'BELOW'].map((vw) => (
                            <button
                                key={vw}
                                type="button"
                                className={`ss-chip ${vw === 'ABOVE' ? 'bull' : 'bear'} ${filters.vwap === vw ? 'active' : ''}`}
                                onClick={() => toggleChip('vwap', vw)}
                            >
                                {vw === 'ABOVE' ? 'Above' : 'Below'}
                            </button>
                        ))}
                    </div>
                </div>
            </section>

            {/* ── Table Area ── */}
            <section className="ss-table-card">
                {loading ? (
                    <div className="ss-state-box">Loading stock snapshots…</div>
                ) : error ? (
                    <div className="ss-state-box error">
                        <p>{error}</p>
                        <button type="button" className="ss-btn ss-btn-primary" onClick={() => loadSnapshots()}>
                            Retry
                        </button>
                    </div>
                ) : !pageRows.length ? (
                    <div className="ss-state-box">
                        {meta.total === 0
                            ? 'No snapshots yet. Run "Seed Missing Baselines" once, then "Refresh Quotes".'
                            : 'No stocks match your current filters.'}
                    </div>
                ) : (
                    <div className="ss-table-scroll">
                        <table className="ss-table">
                            <thead>
                            <tr>
                                <th onClick={() => handleSort('symbol')}>Symbol {sortIndicator('symbol')}</th>
                                <th className="num" onClick={() => handleSort('ltp')}>LTP / Chg% {sortIndicator('ltp')}</th>
                                <th onClick={() => handleSort('trendSignal')}>3-Pillar {sortIndicator('trendSignal')}</th>
                                <th className="num" onClick={() => handleSort('ma20')}>MA 20 / 50 {sortIndicator('ma20')}</th>
                                <th className="num" onClick={() => handleSort('expiryHigh')}>Expiry H / L {sortIndicator('expiryHigh')}</th>
                                <th className="num" onClick={() => handleSort('rsi14')}>RSI / ATR {sortIndicator('rsi14')}</th>
                                <th onClick={() => handleSort('cprSignal')}>CPR {sortIndicator('cprSignal')}</th>
                                <th className="num" onClick={() => handleSort('superTrend')}>SuperTrend {sortIndicator('superTrend')}</th>
                                <th className="num" onClick={() => handleSort('vwap')}>VWAP {sortIndicator('vwap')}</th>
                                <th className="num" onClick={() => handleSort('tradeVolume')}>Volume {sortIndicator('tradeVolume')}</th>
                                <th className="center">S/R Chart</th>
                            </tr>
                            </thead>
                            <tbody>
                            {pageRows.map((s) => {
                                const ltp = toNum(s.ltp);
                                const ma20 = toNum(s.ma20);
                                const ma50 = toNum(s.ma50);
                                const expH = toNum(s.expiryHigh);
                                const expL = toNum(s.expiryLow);

                                const above20 = ltp !== null && ma20 !== null ? ltp > ma20 : null;
                                const above50 = ltp !== null && ma50 !== null ? ltp > ma50 : null;
                                const expStatus =
                                    ltp !== null && expH !== null && ltp > expH
                                        ? 'bull'
                                        : ltp !== null && expL !== null && ltp < expL
                                            ? 'bear'
                                            : 'neutral';

                                const cprTitle = [
                                    `S1: ${fmtPrice(s.s1)}`,
                                    `BC: ${fmtPrice(s.cprBc)}`,
                                    `P: ${fmtPrice(s.pivot)}`,
                                    `TC: ${fmtPrice(s.cprTc)}`,
                                    `R1: ${fmtPrice(s.r1)}`,
                                ].join(' | ');

                                const isSelected = selectedSymbol === s.symbol;

                                return (
                                    <tr
                                        key={s.symbol}
                                        className={`${isSelected ? 'selected' : ''} ${s._fullConf ? 'conf-row' : ''}`}
                                        onClick={() => setSelectedSymbol(s.symbol)}
                                    >
                                        {/* Symbol */}
                                        <td>
                                            <div className="ss-sym-cell">
                                                <div className="ss-sym-top">
                                                    <span className="ss-sym-name">{s.symbol}</span>
                                                    {s.fno && <span className="ss-fno-pill">F&amp;O</span>}
                                                    {s._fullConf && (
                                                        <span
                                                            className={`ss-conf-star ${s._bullConf ? 'bull' : 'bear'}`}
                                                            title="All 4 signals aligned (3-Pillar + CPR + SuperTrend + VWAP)"
                                                        >
                                ★
                              </span>
                                                    )}
                                                </div>
                                                <span className="ss-sym-sector">{s.sector || 'Unknown'}</span>
                                            </div>
                                        </td>

                                        {/* LTP / Chg% */}
                                        <td className="num">
                                            <div className="ss-stack">
                                                <span className="ss-ltp">{fmtPrice(s.ltp)}</span>
                                                <span
                                                    className={`ss-chg ${
                                                        s._changePct === null ? '' : s._changePct >= 0 ? 'up' : 'down'
                                                    }`}
                                                >
                            {fmtPct(s._changePct)}
                          </span>
                                            </div>
                                        </td>

                                        {/* 3-Pillar + mini dots */}
                                        <td>
                                            <div className="ss-pillar-cell">
                          <span className={`ss-badge trend-${(s.trendSignal || 'CHOP').toLowerCase()}`}>
                            {s.trendSignal || 'CHOP'}
                          </span>
                                                <div className="ss-dots" title="20MA · 50MA · Expiry H/L alignment">
                                                    <span className={`ss-dot ${above20 === null ? '' : above20 ? 'bull' : 'bear'}`}>20</span>
                                                    <span className={`ss-dot ${above50 === null ? '' : above50 ? 'bull' : 'bear'}`}>50</span>
                                                    <span className={`ss-dot ${expStatus === 'neutral' ? '' : expStatus}`}>E</span>
                                                </div>
                                            </div>
                                        </td>

                                        {/* MA 20 / 50 */}
                                        <td className="num">
                                            <div className="ss-stack mono">
                          <span className={above20 === null ? 'muted' : above20 ? 'up' : 'down'}>
                            {fmtPrice(s.ma20)}
                          </span>
                                                <span className={`sub ${above50 === null ? 'muted' : above50 ? 'up' : 'down'}`}>
                            {fmtPrice(s.ma50)}
                          </span>
                                            </div>
                                        </td>

                                        {/* Expiry H / L */}
                                        <td className="num">
                                            <div className="ss-stack mono">
                          <span className={expStatus === 'bull' ? 'up bold' : 'muted'}>
                            {fmtPrice(s.expiryHigh)}
                          </span>
                                                <span className={`sub ${expStatus === 'bear' ? 'down bold' : 'muted'}`}>
                            {fmtPrice(s.expiryLow)}
                          </span>
                                            </div>
                                        </td>

                                        {/* RSI / ATR */}
                                        <td className="num">
                                            <div className="ss-stack">
                          <span className={`ss-rsi-pill ${rsiClass(s.rsi14)}`}>
                            {fmtPrice(s.rsi14, 1)}
                          </span>
                                                <span className="sub mono muted">ATR {fmtPrice(s.atr14, 1)}</span>
                                            </div>
                                        </td>

                                        {/* CPR */}
                                        <td>
                        <span
                            className={`ss-badge cpr-${(s.cprSignal || 'none').toLowerCase()}`}
                            title={cprTitle}
                        >
                          {cprShortLabel(s.cprSignal)}
                        </span>
                                        </td>

                                        {/* SuperTrend */}
                                        <td className="num">
                                            <div className="ss-stack">
                          <span className={`ss-badge mini ${s.superTrendSignal === 'BUY' ? 'buy' : s.superTrendSignal === 'SELL' ? 'sell' : ''}`}>
                            {s.superTrendSignal || '—'}
                          </span>
                                                <span className="sub mono muted">{fmtPrice(s.superTrend)}</span>
                                            </div>
                                        </td>

                                        {/* VWAP */}
                                        <td className="num">
                                            <div className="ss-stack">
                          <span className={`ss-badge mini ${s.vwapSignal === 'ABOVE' ? 'buy' : s.vwapSignal === 'BELOW' ? 'sell' : ''}`}>
                            {s.vwapSignal || '—'}
                          </span>
                                                <span className="sub mono muted">{fmtPrice(s.vwap)}</span>
                                            </div>
                                        </td>

                                        {/* Volume */}
                                        <td className="num mono">{fmtVol(s.tradeVolume)}</td>

                                        {/* Chart Buttons */}
                                        <td className="center" onClick={(e) => e.stopPropagation()}>
                                            <div className="ss-chart-btns">
                                                <button type="button" onClick={() => openChart(s.symbol, 'ONE_DAY')}>1D</button>
                                                <button type="button" onClick={() => openChart(s.symbol, 'FIFTEEN_MINUTE')}>15m</button>
                                                <button type="button" onClick={() => openChart(s.symbol, 'MULTI')}>Multi</button>
                                            </div>
                                        </td>
                                    </tr>
                                );
                            })}
                            </tbody>
                        </table>
                    </div>
                )}

                {/* ── Pagination Bar ── */}
                {filteredRows.length > 0 && (
                    <div className="ss-pagination">
                        <div className="ss-page-info">
                            Showing {(safePage - 1) * pageSize + 1}–{Math.min(safePage * pageSize, filteredRows.length)} of{' '}
                            {filteredRows.length}
                        </div>
                        <div className="ss-page-controls">
                            <select
                                className="ss-select sm"
                                value={pageSize}
                                onChange={(e) => setPageSize(Number(e.target.value))}
                            >
                                {CONFIG.PAGE_SIZES.map((sz) => (
                                    <option key={sz} value={sz}>{sz} / page</option>
                                ))}
                            </select>
                            <button
                                type="button"
                                className="ss-btn ss-btn-ghost ss-btn-sm"
                                disabled={safePage <= 1}
                                onClick={() => setPage((p) => Math.max(1, p - 1))}
                            >
                                ← Prev
                            </button>
                            <span className="ss-page-num">
                {safePage} / {totalPages}
              </span>
                            <button
                                type="button"
                                className="ss-btn ss-btn-ghost ss-btn-sm"
                                disabled={safePage >= totalPages}
                                onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
                            >
                                Next →
                            </button>
                        </div>
                    </div>
                )}
            </section>

            {/* ── Slide-Over Level-Ladder Drawer ── */}
            {selectedStock && (
                <>
                    <div className="ss-drawer-backdrop" onClick={() => setSelectedSymbol(null)} />
                    <aside className="ss-drawer">
                        <div className="ss-drawer-head">
                            <div>
                                <div className="ss-drawer-title">
                                    <h2>{selectedStock.symbol}</h2>
                                    {selectedStock.fno && <span className="ss-fno-pill">F&amp;O</span>}
                                    <span className={`ss-badge trend-${(selectedStock.trendSignal || 'CHOP').toLowerCase()}`}>
                    {selectedStock.trendSignal || 'CHOP'}
                  </span>
                                </div>
                                <p className="ss-drawer-sub">
                                    {selectedStock.sector || 'Unknown'} · {selectedStock.tradingSymbol || selectedStock.symbol}
                                </p>
                            </div>
                            <button
                                type="button"
                                className="ss-drawer-close"
                                onClick={() => setSelectedSymbol(null)}
                                aria-label="Close"
                            >
                                ×
                            </button>
                        </div>

                        <div className="ss-drawer-ltp-box">
                            <div>
                                <span className="ss-drawer-ltp">{fmtPrice(selectedStock.ltp)}</span>
                                <span
                                    className={`ss-drawer-chg ${
                                        selectedStock._changePct === null ? '' : selectedStock._changePct >= 0 ? 'up' : 'down'
                                    }`}
                                >
                  {fmtPct(selectedStock._changePct)}
                </span>
                            </div>
                            <div className="ss-drawer-rsi">
                                <span>RSI {fmtPrice(selectedStock.rsi14, 1)}</span>
                                <span>ATR {fmtPrice(selectedStock.atr14, 1)}</span>
                            </div>
                        </div>

                        {/* Session OHLC */}
                        <div className="ss-ohlc-grid">
                            <div><span>Open</span><strong>{fmtPrice(selectedStock.open)}</strong></div>
                            <div><span>High</span><strong>{fmtPrice(selectedStock.high)}</strong></div>
                            <div><span>Low</span><strong>{fmtPrice(selectedStock.low)}</strong></div>
                            <div><span>Prev Close</span><strong>{fmtPrice(selectedStock.prevClose)}</strong></div>
                        </div>

                        {/* Distance from Key Anchors */}
                        <div className="ss-dist-grid">
                            {[
                                { label: 'vs 20MA', val: pctDistFrom(selectedStock.ltp, selectedStock.ma20) },
                                { label: 'vs 50MA', val: pctDistFrom(selectedStock.ltp, selectedStock.ma50) },
                                { label: 'vs Pivot', val: pctDistFrom(selectedStock.ltp, selectedStock.pivot) },
                            ].map((d) => (
                                <div key={d.label} className="ss-dist-card">
                                    <span>{d.label}</span>
                                    <strong className={d.val === null ? '' : d.val >= 0 ? 'up' : 'down'}>
                                        {fmtPct(d.val)}
                                    </strong>
                                </div>
                            ))}
                        </div>

                        {/* Price Level Ladder */}
                        <div className="ss-ladder-section">
                            <h3>Price Level Ladder</h3>
                            <div className="ss-ladder">
                                {ladder.map((lvl) => (
                                    <div key={lvl.key} className={`ss-ladder-row ${lvl.tone}`}>
                                        <span className="ss-ladder-label">{lvl.label}</span>
                                        <span className="ss-ladder-price mono">{fmtPrice(lvl.price)}</span>
                                        <span className={`ss-ladder-dist mono ${lvl.distPct === null ? '' : lvl.distPct >= 0 ? 'up' : 'down'}`}>
                      {lvl.key === 'LTP' ? 'NOW' : fmtPct(lvl.distPct)}
                    </span>
                                    </div>
                                ))}
                            </div>
                        </div>

                        {/* Direct S/R Chart Launches */}
                        <div className="ss-drawer-charts">
                            <h3>Open On-Demand S/R Chart</h3>
                            <div className="ss-drawer-chart-grid">
                                <button type="button" onClick={() => openChart(selectedStock.symbol, 'ONE_DAY')}>1D Positional</button>
                                <button type="button" onClick={() => openChart(selectedStock.symbol, 'ONE_HOUR')}>1H Swing</button>
                                <button type="button" onClick={() => openChart(selectedStock.symbol, 'FIFTEEN_MINUTE')}>15m Intraday</button>
                                <button type="button" onClick={() => openChart(selectedStock.symbol, 'MULTI')}>Multi (1m–1M)</button>
                            </div>
                        </div>
                    </aside>
                </>
            )}
        </div>
    );
}
