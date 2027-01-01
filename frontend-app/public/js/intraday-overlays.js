'use strict';

// ── Constants ─────────────────────────────────────────────────
const POSITIONAL_TFS = new Set(['ONE_DAY', 'ONE_WEEK', 'ONE_MONTH']);
const TF_SECS = {
    MULTI: 60,
    ONE_MINUTE: 60, FIVE_MINUTE: 300, FIFTEEN_MINUTE: 900,
    THIRTY_MINUTE: 1800, ONE_HOUR: 3600, ONE_DAY: 86400,
};
const TF_SHORT = {
    MULTI: '1m–1M',
    ONE_MINUTE: '1m', FIVE_MINUTE: '5m', FIFTEEN_MINUTE: '15m',
    THIRTY_MINUTE: '30m', ONE_HOUR: '1H', ONE_DAY: '1D', ONE_WEEK: '1W', ONE_MONTH: '1M',
};
const IST_OFFSET  = 19800;
const MAX_RETRY   = 3;
const RETRY_DELAY = 2000;

// ── Helpers ───────────────────────────────────────────────────
function isPositionalTF(tf = selectedTimeFrame) {
    return POSITIONAL_TFS.has(tf);
}
function isMultiTF(tf = selectedTimeFrame) {
    return tf === 'MULTI';
}
function frozenKey() {
    return 'frozenLines_' + selectedSymbol + '_' + selectedTimeFrame;
}
function toIsoDateIST(epochSec) {
    const d = new Date((epochSec + IST_OFFSET) * 1000);
    return `${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}-${String(d.getUTCDate()).padStart(2, '0')}`;
}
function isoWeekKey(dateStr) {
    const [y, m, day] = dateStr.split('-').map(Number);
    const dt = new Date(Date.UTC(y, m - 1, day));
    const dayNum = dt.getUTCDay() || 7;
    dt.setUTCDate(dt.getUTCDate() + 4 - dayNum);
    const yearStart = new Date(Date.UTC(dt.getUTCFullYear(), 0, 1));
    const weekNo = Math.ceil((((dt - yearStart) / 86400000) + 1) / 7);
    return `${dt.getUTCFullYear()}-W${String(weekNo).padStart(2, '0')}`;
}

// ── State ─────────────────────────────────────────────────────
let chart = null, candleSeries = null, volumeSeries = null;
let ema20Series = null, ema50Series = null;
let emaState = { fastP: 20, slowP: 50, fastPrev: null, fastLast: null, slowPrev: null, slowLast: null };
let selectedSymbol = 'NIFTY', selectedTimeFrame = 'MULTI';
let lastCandles = [], lastData = null;
let isFirstLoad = true, chartReady = false, isRefreshing = false, pendingReload = false;
let refreshTimer = null, retryTimer = null, retryCount = 0;
let drawMode = null, drawnLines = [], drawColor = '#22c55e';
let isFrozen = false;
let ssePrevPrice = null;
let srSupLines = [], srResLines = [], expiryLines = [], srRegistry = {};
let sseSource = null, sseReconnectTimer = null, iKeyCurrent = null;
const iKeyCache = {}, pendingTicks = [];

// ── DOM ───────────────────────────────────────────────────────
const $ = id => document.getElementById(id);
const chartEl       = $('chart');
const loaderEl      = $('loader');
const loaderText    = $('loaderText');
const retryEl       = $('retryCount');
const errorEl       = $('error');
const toastEl       = $('apiErrorToast');
const srTooltip     = $('srTooltip');
const infoPanel     = $('infoPanel');
const ppPrice       = $('ppPrice');
const ppChange      = $('ppChange');
const ppOpen        = $('ppOpen');
const ppHigh        = $('ppHigh');
const ppLow         = $('ppLow');
const ipMode        = $('ipMode');
const ipEma20       = $('ipEma20');
const ipEma50       = $('ipEma50');
const ipNearSup     = $('ipNearSup');
const ipNearRes     = $('ipNearRes');
const ipExpHighRow  = $('ipExpHighRow');
const ipExpLowRow   = $('ipExpLowRow');
const ipExpHigh     = $('ipExpHigh');
const ipExpLow      = $('ipExpLow');
const dpTrendReason = $('dpTrendReason');
const drawIndicator = $('drawIndicator');
const settingsMenu  = $('settingsMenu');
const chkSupport    = $('chkSupport');
const chkResistance = $('chkResistance');
const chkExpiry     = $('chkExpiry');
const chkEma        = $('chkEma');
const chkVolume     = $('chkVolume');
const chkGrid       = $('chkGrid');
const chkLive       = $('chkLive');
const idleScreen    = $('idleScreen');

// ── Clock ─────────────────────────────────────────────────────
let clockTimer = null;
function tickClock() {
    $('liveTime').textContent = new Date().toLocaleTimeString('en-IN', {
        timeZone: 'Asia/Kolkata', hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
    });
}
function startClock() { if (!clockTimer) { tickClock(); clockTimer = setInterval(tickClock, 1000); } }
function stopClock()  { clearInterval(clockTimer); clockTimer = null; }

// ── Freeze helpers ────────────────────────────────────────────
function serializeLines() {
    return drawnLines.map(ld => {
        if (ld.type === 'hline') return { type: 'hline', price: ld.price, color: ld.color };
        if (ld.type === 'vline') return { type: 'vline', time: ld.time, color: ld.color, minP: ld.minP, maxP: ld.maxP };
        return null;
    }).filter(Boolean);
}
function saveLinesToStorage() {
    try { localStorage.setItem(frozenKey(), JSON.stringify(serializeLines())); }
    catch (e) { console.warn('[Freeze] save failed', e); }
}
function loadLinesFromStorage() {
    try { const r = localStorage.getItem(frozenKey()); return r ? JSON.parse(r) : []; }
    catch (e) { return []; }
}
function clearFrozenStorage() { try { localStorage.removeItem(frozenKey()); } catch (e) {} }

function restoreFrozenLines() {
    const saved = loadLinesFromStorage();
    if (!saved.length || !candleSeries || !chart) return;
    saved.forEach(ld => {
        try {
            if (ld.type === 'hline') {
                const line = candleSeries.createPriceLine({
                    price: ld.price, color: ld.color, lineWidth: 2,
                    lineStyle: LightweightCharts.LineStyle.Solid, axisLabelVisible: true, title: '❄',
                });
                drawnLines.push({ type: 'hline', price: ld.price, line, color: ld.color });
            } else if (ld.type === 'vline') {
                const vls = chart.addLineSeries({
                    color: ld.color, lineWidth: 2, lineStyle: 0,
                    priceFormat: { type: 'price' }, lastValueVisible: false, priceLineVisible: false, crosshairMarkerVisible: false,
                });
                vls.setData([{ time: ld.time, value: ld.minP }, { time: ld.time, value: ld.maxP }]);
                drawnLines.push({ type: 'vline', time: ld.time, series: vls, color: ld.color, minP: ld.minP, maxP: ld.maxP });
            }
        } catch (e) { console.warn('[Freeze] restore failed', e); }
    });
}
function applyFreezeUI(on) {
    isFrozen = on;
    $('btnFreeze').classList.toggle('frozen', on);
    $('btnFreeze').title = on ? 'Unfreeze lines (clear saved)' : 'Freeze lines (save to localStorage)';
    $('freezeBadge').classList.toggle('show', on);
}
function toggleFreeze() {
    if (!isFrozen) {
        if (!drawnLines.length) { showToast('No lines to freeze — draw something first'); return; }
        saveLinesToStorage(); applyFreezeUI(true);
        showToast('Lines frozen ❄ — they will reload on Refresh');
    } else {
        clearFrozenStorage(); applyFreezeUI(false);
        showToast('Lines unfrozen — cleared from storage');
    }
}
function syncFreezeState() {
    applyFreezeUI(loadLinesFromStorage().length > 0);
}

// ── Strong S/R & Expiry helpers & drawing ─────────────────────
function srReacted(lvl) {
    return lvl._type === 'support' ? (lvl.bounce || 0) : (lvl.rejection || 0);
}
function srBroken(lvl) {
    return lvl._type === 'support' ? (lvl.breakdown || 0) : (lvl.breakout || 0);
}
function isCounterTrend(type) {
    const allowed = lastData && lastData.trend && lastData.trend.allowedSide;
    return (allowed === 'BUY' && type === 'resistance')
        || (allowed === 'SELL' && type === 'support');
}
function clearLines(arr) {
    arr.forEach(l => { try { candleSeries.removePriceLine(l); } catch (e) {} });
    arr.length = 0;
}
function srTitle(type, lvl) {
    const counter = isCounterTrend(type);
    const tfTag   = lvl.timeFrame ? `[${lvl.timeFrame}]` : '';
    const tag     = tfTag
        ? (counter ? `TP ${tfTag}` : (type === 'support' ? `S ${tfTag}` : `R ${tfTag}`))
        : (counter ? 'TP' : (type === 'support' ? 'STRONG S' : 'STRONG R'));
    const vc      = lvl.heavyVolume ? '*' : '';
    const v       = lvl.visited != null ? `V:${lvl.visited}` : '';
    const r       = srReacted(lvl) > 0  ? `R:${srReacted(lvl)}` : '';
    const b       = srBroken(lvl)  > 0  ? `B:${srBroken(lvl)}`  : '';
    return [tag + vc, v, r, b].filter(Boolean).join(' ');
}
function drawOneSR(type, lvl) {
    if (!candleSeries || !lvl || lvl.price == null) return null;
    const counter = isCounterTrend(type);
    let lineWidth = counter ? 1 : 2;
    let lineStyle = counter ? LightweightCharts.LineStyle.Dashed : LightweightCharts.LineStyle.Solid;
    let color     = counter
        ? (type === 'resistance' ? 'rgba(220,38,38,0.40)' : 'rgba(21,128,61,0.40)')
        : (type === 'support' ? '#15803d' : '#dc2626');

    // Visually distinguish timeframes in MULTI mode while keeping single-TF styling unchanged
    if (lvl.timeFrame) {
        const isPos = /(1D|1W|1M)/.test(lvl.timeFrame);
        const isMid = /(30m|1H)/.test(lvl.timeFrame);
        if (isPos) {
            lineWidth = 2;
            lineStyle = LightweightCharts.LineStyle.Solid;
            color     = counter
                ? (type === 'resistance' ? 'rgba(153,27,27,0.55)' : 'rgba(20,83,45,0.55)')
                : (type === 'support' ? '#14532d' : '#991b1b');
        } else if (isMid) {
            lineWidth = counter ? 1 : 2;
            lineStyle = LightweightCharts.LineStyle.Dashed;
            color     = counter
                ? (type === 'resistance' ? 'rgba(220,38,38,0.45)' : 'rgba(21,128,61,0.45)')
                : (type === 'support' ? '#16a34a' : '#dc2626');
        } else {
            lineWidth = 1;
            lineStyle = LightweightCharts.LineStyle.Dotted;
            color     = counter
                ? (type === 'resistance' ? 'rgba(239,68,68,0.40)' : 'rgba(34,197,94,0.40)')
                : (type === 'support' ? '#22c55e' : '#ef4444');
        }
    }

    srRegistry[Number(lvl.price).toFixed(2) + '_' + type] = { ...lvl, _type: type };
    try {
        return candleSeries.createPriceLine({
            price: Number(lvl.price), color, lineWidth, lineStyle,
            axisLabelVisible: true, title: srTitle(type, lvl),
        });
    } catch (e) { console.warn('[SR]', type, lvl.price, e.message); return null; }
}
function drawSupportLevels() {
    clearLines(srSupLines);
    const levels = (lastData && lastData.supportLevels) || [];
    if (!chkSupport.checked || !candleSeries) { $('supportCount').textContent = ''; return; }
    levels.forEach(lvl => { const l = drawOneSR('support', lvl); if (l) srSupLines.push(l); });
    $('supportCount').textContent = levels.length > 1
        ? `${levels.length} lvls`
        : (levels.length ? Number(levels[0].price).toFixed(1) : '–');
}
function drawResistanceLevels() {
    clearLines(srResLines);
    const levels = (lastData && lastData.resistanceLevels) || [];
    if (!chkResistance.checked || !candleSeries) { $('resistanceCount').textContent = ''; return; }
    levels.forEach(lvl => { const l = drawOneSR('resistance', lvl); if (l) srResLines.push(l); });
    $('resistanceCount').textContent = levels.length > 1
        ? `${levels.length} lvls`
        : (levels.length ? Number(levels[0].price).toFixed(1) : '–');
}
function redrawSR() { srRegistry = {}; drawSupportLevels(); drawResistanceLevels(); }

function drawExpiryLevels() {
    clearLines(expiryLines);
    const countEl = $('expiryCount');
    const exp = lastData && lastData.expiryLevel;
    if ((chkExpiry && !chkExpiry.checked) || !candleSeries || !exp) {
        if (countEl) countEl.textContent = exp ? 'off' : '–';
        return;
    }

    const high = exp.expiryHigh != null ? Number(exp.expiryHigh) : null;
    const low  = exp.expiryLow  != null ? Number(exp.expiryLow)  : null;

    if (high != null && isFinite(high) && high > 0) {
        try {
            expiryLines.push(candleSeries.createPriceLine({
                price: high,
                color: '#7c3aed',
                lineWidth: 2,
                lineStyle: LightweightCharts.LineStyle.LargeDashed,
                axisLabelVisible: true,
                title: 'EXP H',
            }));
        } catch (e) { console.warn('[EXP H]', high, e.message); }
    }

    if (low != null && isFinite(low) && low > 0) {
        try {
            expiryLines.push(candleSeries.createPriceLine({
                price: low,
                color: '#0284c7',
                lineWidth: 2,
                lineStyle: LightweightCharts.LineStyle.LargeDashed,
                axisLabelVisible: true,
                title: 'EXP L',
            }));
        } catch (e) { console.warn('[EXP L]', low, e.message); }
    }

    if (countEl) {
        countEl.textContent = (high && low) ? `${low.toFixed(0)}–${high.toFixed(0)}` : '–';
    }
}

function redrawOverlays() {
    if (!lastData || !candleSeries) return;
    redrawSR();
    drawExpiryLevels();
    redrawUserLines();
}

// ── S/R Hover Tooltip ─────────────────────────────────────────
function findNearestSR(price) {
    const threshold = price * (isPositionalTF() ? 0.008 : 0.003);
    let best = null, bestDist = Infinity;
    Object.values(srRegistry).forEach(lvl => {
        const d = Math.abs(Number(lvl.price) - price);
        if (d <= threshold && d < bestDist) { bestDist = d; best = lvl; }
    });
    return best;
}
function showSRTooltip(lvl, mx, my) {
    const type      = lvl._type;
    const isSupport = type === 'support';
    const price     = Number(lvl.price);
    const v         = lvl.visited || 0;
    const vc        = !!lvl.heavyVolume;
    const r         = srReacted(lvl);
    const b         = srBroken(lvl);

    const typeEl = $('ttType');
    const tfSuffix = lvl.timeFrame ? ` · ${lvl.timeFrame}` : '';
    typeEl.textContent = (isSupport ? 'Strong Support' : 'Strong Resistance') + tfSuffix;
    typeEl.className   = 'tt-type ' + type;

    const priceEl = $('ttPrice');
    priceEl.textContent = price.toFixed(2);
    priceEl.className   = 'tt-price ' + type;

    $('ttVisited').textContent = v;
    $('ttReacted').textContent = r;
    const bEl = $('ttBroken');
    bEl.textContent = b;
    bEl.className   = 'tt-stat-val ' + (b === 0 ? 'green' : b <= 2 ? 'amber' : 'red');

    const hvEl = $('ttHeavyVol');
    hvEl.textContent = vc ? 'Yes' : 'No';
    hvEl.className   = 'tt-stat-val ' + (vc ? 'green' : 'red');

    $('ttReactedLbl').textContent = isSupport ? 'Bounce'    : 'Rejection';
    $('ttBrokenLbl').textContent  = isSupport ? 'Breakdown' : 'Breakout';

    const totalTests = Math.max(r + b, 1);
    $('ttRejBar').style.width = Math.min(100, (r / totalTests) * 100).toFixed(0) + '%';
    $('ttBrkBar').style.width = Math.min(100, (b / totalTests) * 100).toFixed(0) + '%';
    $('ttRejNum').textContent = r;
    $('ttBrkNum').textContent = b;
    $('ttRejBarLbl').textContent = isSupport ? 'Bounces'    : 'Rejections';
    $('ttBrkBarLbl').textContent = isSupport ? 'Breakdowns' : 'Breakouts';

    $('ttVcDot').className = 'tt-vc-dot ' + (vc ? 'on' : 'off');
    const vcTxt = $('ttVcText');
    vcTxt.textContent = vc ? 'Heavy Volume' : 'No Heavy Volume';
    vcTxt.style.color = vc ? '#4ade80' : '#64748b';
    $('ttLast').innerHTML = 'Last: <span>' + (lvl.lastVisited || '&mdash;') + '</span>';

    const rect = chartEl.getBoundingClientRect();
    const ax = rect.left + mx, ay = rect.top + my, W = 276, H = 260;
    let left = ax + 16, top = ay - H / 2;
    if (left + W > window.innerWidth - 16) left = ax - W - 16;
    top = Math.max(8, Math.min(window.innerHeight - H - 8, top));
    srTooltip.style.left = left + 'px';
    srTooltip.style.top  = top  + 'px';
    srTooltip.classList.add('show');
}
function hideSRTooltip() { srTooltip.classList.remove('show'); }
function initSRCrosshair() {
    chart.subscribeCrosshairMove(param => {
        if (!param || !param.point || param.point.x == null) { hideSRTooltip(); return; }
        const price = candleSeries.coordinateToPrice(param.point.y);
        if (price == null) { hideSRTooltip(); return; }
        const lvl = findNearestSR(price);
        if (lvl) showSRTooltip(lvl, param.point.x, param.point.y); else hideSRTooltip();
    });
}

// ── EMA 20 / 50 ───────────────────────────────────────────────
function calcEmaData(candles, period) {
    if (!candles || candles.length < period) return [];
    let sum = 0;
    for (let i = 0; i < period; i++) sum += Number(candles[i].close);
    let val = sum / period;
    const k = 2 / (period + 1);
    const out = [{ time: candles[period - 1].time, value: val }];
    for (let i = period; i < candles.length; i++) {
        val = Number(candles[i].close) * k + val * (1 - k);
        out.push({ time: candles[i].time, value: val });
    }
    return out;
}

function updateEmaSeries() {
    if (!ema20Series || !ema50Series) return;
    const n     = lastCandles.length;
    const fastP = n >= 50 ? 20 : (n >= 21 ? 9 : 20);
    const slowP = n >= 50 ? 50 : (n >= 21 ? 21 : 50);

    const d20 = calcEmaData(lastCandles, fastP);
    const d50 = calcEmaData(lastCandles, slowP);

    ema20Series.setData(d20);
    ema50Series.setData(d50);

    emaState = {
        fastP,
        slowP,
        fastPrev: d20.length >= 2 ? d20[d20.length - 2].value : null,
        fastLast: d20.length >= 1 ? d20[d20.length - 1].value : null,
        slowPrev: d50.length >= 2 ? d50[d50.length - 2].value : null,
        slowLast: d50.length >= 1 ? d50[d50.length - 1].value : null,
    };
}

function updateEmaOnTick(candle, isNewCandle) {
    if (!ema20Series || !ema50Series) return;
    const close = Number(candle.close);

    if (isNewCandle) {
        if (emaState.fastLast !== null) emaState.fastPrev = emaState.fastLast;
        if (emaState.slowLast !== null) emaState.slowPrev = emaState.slowLast;
        if (emaState.fastPrev === null || emaState.slowPrev === null) {
            updateEmaSeries();
            return;
        }
    } else if ((emaState.fastPrev === null && lastCandles.length >= emaState.fastP)
        || (emaState.slowPrev === null && lastCandles.length >= emaState.slowP)) {
        updateEmaSeries();
        if (emaState.fastLast !== null) ipEma20.textContent = emaState.fastLast.toFixed(2);
        if (emaState.slowLast !== null) ipEma50.textContent = emaState.slowLast.toFixed(2);
        return;
    }

    if (emaState.fastPrev !== null) {
        const k = 2 / (emaState.fastP + 1);
        emaState.fastLast = close * k + emaState.fastPrev * (1 - k);
        ema20Series.update({ time: candle.time, value: emaState.fastLast });
        ipEma20.textContent = emaState.fastLast.toFixed(2);
    }
    if (emaState.slowPrev !== null) {
        const k = 2 / (emaState.slowP + 1);
        emaState.slowLast = close * k + emaState.slowPrev * (1 - k);
        ema50Series.update({ time: candle.time, value: emaState.slowLast });
        ipEma50.textContent = emaState.slowLast.toFixed(2);
    }
}

// ── Unified Info Tile (bottom-left) ───────────────────────────
function todayStart() {
    const nowUTC = Math.floor(Date.now() / 1000);
    return Math.floor((nowUTC + IST_OFFSET) / 86400) * 86400 - IST_OFFSET;
}

function updateModeBadge() {
    if (isMultiTF()) {
        ipMode.textContent = 'MULTI · 1m–1M';
        return;
    }
    const mode = isPositionalTF() ? 'POSITIONAL' : 'INTRADAY';
    const tf   = TF_SHORT[selectedTimeFrame] || selectedTimeFrame;
    ipMode.textContent = `${mode} · ${tf}`;
}

function actionClassFor(reason) {
    if (!reason) return 'ip-action';
    const up = reason.toUpperCase();
    if (up.startsWith('BUY NOW'))     return 'ip-action buy-now';
    if (up.startsWith('SELL NOW'))    return 'ip-action sell-now';
    if (up.startsWith('ARMED'))       return 'ip-action armed';
    if (up.startsWith('INVALIDATED')) return 'ip-action invalidated';
    return 'ip-action';
}

function updatePriceInTile(price) {
    if (price == null || !isFinite(price)) return;
    if (ssePrevPrice !== null && price !== ssePrevPrice) {
        ppPrice.classList.remove('flash');
        void ppPrice.offsetWidth;
        ppPrice.classList.add('flash');
    }
    ppPrice.textContent = price.toFixed(2);
    ppPrice.className   = 'ip-price ' + (ssePrevPrice === null || price >= ssePrevPrice ? 'up' : 'down');

    if (!lastCandles.length) return;

    let sessionCandles;
    if (isPositionalTF()) {
        sessionCandles = [lastCandles[lastCandles.length - 1]];
    } else {
        sessionCandles = lastCandles.filter(c => c.time >= todayStart());
        if (!sessionCandles.length) {
            const lastDate = toIsoDateIST(Number(lastCandles[lastCandles.length - 1].time));
            sessionCandles = lastCandles.filter(c => toIsoDateIST(Number(c.time)) === lastDate);
        }
    }
    if (!sessionCandles.length) return;

    const open   = +sessionCandles[0].open;
    const high   = Math.max(...sessionCandles.map(c => +c.high), price);
    const low    = Math.min(...sessionCandles.map(c => +c.low),  price);
    const change = price - open;
    const pct    = open ? ((change / open) * 100).toFixed(2) : '0.00';

    ppChange.innerHTML = (change >= 0 ? '▲' : '▼') + ' ' + Math.abs(change).toFixed(2) + ' (' + Math.abs(pct) + '%)';
    ppChange.className = 'ip-change ' + (change >= 0 ? 'up' : 'down');
    ppOpen.textContent = open.toFixed(2);
    ppHigh.textContent = high.toFixed(2);
    ppLow.textContent  = low.toFixed(2);
}

function refreshPriceInTile() {
    if (!lastCandles.length) return;
    const cp = ssePrevPrice !== null ? ssePrevPrice : +lastCandles[lastCandles.length - 1].close;
    updatePriceInTile(cp);
}

function renderInfoTile(data) {
    updateModeBadge();

    if (!data) {
        infoPanel.className       = 'sideways';
        $('dpTrend').className    = 'ip-trend sideways';
        $('dpTrendBadge').textContent = 'TREND: –';
        $('dpTrendMeta').textContent  = '';
        dpTrendReason.className   = 'ip-action';
        dpTrendReason.textContent = 'Press Refresh to load.';
        $('dpTime').textContent   = '–';
        ipEma20.textContent       = '-';
        ipEma50.textContent       = '-';
        ipNearSup.textContent     = '-';
        ipNearRes.textContent     = '-';
        if (ipExpHighRow) ipExpHighRow.style.display = 'none';
        if (ipExpLowRow)  ipExpLowRow.style.display  = 'none';
        if (ipExpHigh)    ipExpHigh.textContent      = '-';
        if (ipExpLow)     ipExpLow.textContent       = '-';
        return;
    }

    const t = data.trend;
    if (!t || !t.direction) {
        infoPanel.className       = 'sideways';
        $('dpTrend').className    = 'ip-trend sideways';
        $('dpTrendBadge').textContent = 'TREND: –';
        $('dpTrendMeta').textContent  = '';
        dpTrendReason.className   = 'ip-action';
        dpTrendReason.textContent = 'No trend data available.';
        ipEma20.textContent       = emaState.fastLast != null ? emaState.fastLast.toFixed(2) : '-';
        ipEma50.textContent       = emaState.slowLast != null ? emaState.slowLast.toFixed(2) : '-';
    } else {
        const dir  = t.direction.toUpperCase();
        const cls  = dir === 'UP' ? 'up' : dir === 'DOWN' ? 'down' : 'sideways';
        const icon = dir === 'UP' ? '▲' : dir === 'DOWN' ? '▼' : '◆';
        const side = t.allowedSide === 'BUY' ? 'BUY ONLY' : t.allowedSide === 'SELL' ? 'SELL ONLY' : 'WAIT';

        infoPanel.className           = cls;
        $('dpTrend').className        = 'ip-trend ' + cls;
        $('dpTrendBadge').textContent = `${icon} ${dir} · ${side}`;

        const htf = TF_SHORT[t.htfTimeFrame] || t.htfTimeFrame || '';
        const cur = isMultiTF() ? '1m' : (TF_SHORT[selectedTimeFrame] || selectedTimeFrame);
        const tfPart = (htf && htf !== cur)
            ? `${htf}:${t.htfTrend} · ${cur}:${t.tfTrend}`
            : `${cur}:${t.tfTrend}`;
        const adxVal = Number(t.htfAdx != null ? t.htfAdx : (t.adx || 0)).toFixed(1);
        $('dpTrendMeta').textContent = `${tfPart} · ADX ${adxVal}`;

        dpTrendReason.className   = actionClassFor(t.reason);
        dpTrendReason.textContent = t.reason || '';

        const e20 = emaState.fastLast != null ? emaState.fastLast : t.ema20;
        const e50 = emaState.slowLast != null ? emaState.slowLast : t.ema50;
        ipEma20.textContent = e20 ? Number(e20).toFixed(2) : '-';
        ipEma50.textContent = e50 ? Number(e50).toFixed(2) : '-';
    }

    const sups = data.supportLevels    || [];
    const ress = data.resistanceLevels || [];
    ipNearSup.textContent = sups.length ? Number(sups[0].price).toFixed(2) : '-';
    ipNearSup.title       = sups.length && sups[0].timeFrame ? sups[0].timeFrame : '';
    ipNearRes.textContent = ress.length ? Number(ress[0].price).toFixed(2) : '-';
    ipNearRes.title       = ress.length && ress[0].timeFrame ? ress[0].timeFrame : '';

    const exp = data.expiryLevel;
    const expCloseTitle = (exp && exp.expiryClose != null)
        ? `Expiry Close: ${Number(exp.expiryClose).toFixed(2)}` : '';

    if (ipExpHighRow && ipExpHigh) {
        if (exp && exp.expiryHigh != null) {
            ipExpHigh.textContent = Number(exp.expiryHigh).toFixed(2);
            ipExpHighRow.title = expCloseTitle;
            ipExpHighRow.style.display = '';
        } else {
            ipExpHighRow.style.display = 'none';
        }
    }
    if (ipExpLowRow && ipExpLow) {
        if (exp && exp.expiryLow != null) {
            ipExpLow.textContent = Number(exp.expiryLow).toFixed(2);
            ipExpLowRow.title = expCloseTitle;
            ipExpLowRow.style.display = '';
        } else {
            ipExpLowRow.style.display = 'none';
        }
    }

    $('dpTime').textContent = 'Updated ' + new Date().toLocaleTimeString('en-IN', {
        timeZone: 'Asia/Kolkata', hour12: false,
    });
}
