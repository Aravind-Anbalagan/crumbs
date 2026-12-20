'use strict';

// ── Constants ─────────────────────────────────────────────────
const POSITIONAL_TFS = new Set(['ONE_DAY', 'ONE_WEEK', 'ONE_MONTH']);
const TF_SECS  = {
  ONE_MINUTE: 60, FIVE_MINUTE: 300, FIFTEEN_MINUTE: 900,
  THIRTY_MINUTE: 1800, ONE_HOUR: 3600, ONE_DAY: 86400,
};
const TF_SHORT = {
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
let selectedSymbol = 'NIFTY', selectedTimeFrame = 'FIVE_MINUTE';
let lastCandles = [], lastData = null;
let isFirstLoad = true, chartReady = false, isRefreshing = false, pendingReload = false;
let refreshTimer = null, retryTimer = null, retryCount = 0;
let drawMode = null, drawnLines = [], drawColor = '#22c55e';
let isFrozen = false;
let ssePrevPrice = null;
let srSupLines = [], srResLines = [], srRegistry = {};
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
const dpTrendReason = $('dpTrendReason');
const drawIndicator = $('drawIndicator');
const settingsMenu  = $('settingsMenu');
const chkSupport    = $('chkSupport');
const chkResistance = $('chkResistance');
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

// ── Strong S/R helpers & drawing ──────────────────────────────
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
  const tag     = counter ? 'TP' : (type === 'support' ? 'STRONG S' : 'STRONG R');
  const vc      = lvl.heavyVolume ? '*' : '';
  const v       = lvl.visited != null ? `V:${lvl.visited}` : '';
  const r       = srReacted(lvl) > 0  ? `R:${srReacted(lvl)}` : '';
  const b       = srBroken(lvl)  > 0  ? `B:${srBroken(lvl)}`  : '';
  return [tag + vc, v, r, b].filter(Boolean).join(' ');
}
function drawOneSR(type, lvl) {
  if (!candleSeries || !lvl || lvl.price == null) return null;
  const counter   = isCounterTrend(type);
  const lineWidth = counter ? 1 : 2;
  const lineStyle = counter ? LightweightCharts.LineStyle.Dashed : LightweightCharts.LineStyle.Solid;
  const color     = counter
      ? (type === 'resistance' ? 'rgba(220,38,38,0.40)' : 'rgba(21,128,61,0.40)')
      : (type === 'support' ? '#15803d' : '#dc2626');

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
  $('supportCount').textContent = levels.length ? Number(levels[0].price).toFixed(1) : '–';
}
function drawResistanceLevels() {
  clearLines(srResLines);
  const levels = (lastData && lastData.resistanceLevels) || [];
  if (!chkResistance.checked || !candleSeries) { $('resistanceCount').textContent = ''; return; }
  levels.forEach(lvl => { const l = drawOneSR('resistance', lvl); if (l) srResLines.push(l); });
  $('resistanceCount').textContent = levels.length ? Number(levels[0].price).toFixed(1) : '–';
}
function redrawSR() { srRegistry = {}; drawSupportLevels(); drawResistanceLevels(); }
function redrawOverlays() {
  if (!lastData || !candleSeries) return;
  redrawSR();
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
  typeEl.textContent = isSupport ? 'Strong Support' : 'Strong Resistance';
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
    const cur = TF_SHORT[selectedTimeFrame] || selectedTimeFrame;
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
  ipNearRes.textContent = ress.length ? Number(ress[0].price).toFixed(2) : '-';

  $('dpTime').textContent = 'Updated ' + new Date().toLocaleTimeString('en-IN', {
    timeZone: 'Asia/Kolkata', hour12: false,
  });
}

// ── SSE ───────────────────────────────────────────────────────
async function getInstrumentKey(name) {
  if (iKeyCache[name]) return iKeyCache[name];
  try {
    const res  = await fetch('/api/websocket/instrument/key?name=' + encodeURIComponent(name));
    const data = await res.json();
    const key  = data.key || data.instrumentKey || null;
    if (key) iKeyCache[name] = key;
    return key;
  } catch (e) { console.error('[KEY]', name, e); return null; }
}
async function resolveKey(name) {
  selectedSymbol = name || $('symbolSelect').value; iKeyCurrent = null;
  const key = await getInstrumentKey(selectedSymbol); iKeyCurrent = key;
  if (pendingTicks.length) {
    pendingTicks.filter(t => !t.tickKey || t.tickKey === iKeyCurrent).forEach(applyTick);
    pendingTicks.length = 0;
  }
}
function disconnectSSE() {
  clearTimeout(sseReconnectTimer); sseReconnectTimer = null;
  if (sseSource) { sseSource.close(); sseSource = null; }
}
function connectSSE() {
  disconnectSSE();
  if (document.hidden) return;
  sseSource = new EventSource('/api/stream/market');
  sseSource.onopen  = () => { $('sseDot').className = 'live'; $('sseLabel').textContent = 'Live'; };
  sseSource.onerror = () => {
    $('sseDot').className = ''; $('sseLabel').textContent = 'Reconnecting…';
    disconnectSSE();
    if (!document.hidden) {
      sseReconnectTimer = setTimeout(connectSSE, 3000);
    }
  };
  sseSource.addEventListener('ltp', e => {
    let d; try { d = JSON.parse(e.data); } catch (ex) { return; }
    if (!d || d.price == null) return;
    const price = +d.price, tickKey = d.key ? String(d.key) : null;
    if (!isFinite(price) || price <= 0) return;
    if (tickKey && !iKeyCurrent) { pendingTicks.push({ price, tickKey }); return; }
    if (tickKey !== iKeyCurrent) return;
    applyTick(price);
  });
}

function applyTick(priceOrObj) {
  const price = Number(typeof priceOrObj === 'object' ? priceOrObj.price : priceOrObj);
  if (isNaN(price) || price <= 0) return;
  updatePriceInTile(price);
  ssePrevPrice = price;

  if (!candleSeries || !lastCandles.length) return;
  const last   = lastCandles[lastCandles.length - 1];
  const lTime  = last.time;
  const lOpen  = Number(last.open)   || price;
  const lHigh  = Number(last.high)   || price;
  const lLow   = Number(last.low)    || price;
  const lClose = Number(last.close)  || price;
  const lVol   = Number(last.volume) || 0;

  const nowUTC = Math.floor(Date.now() / 1000);
  let barFloor;
  let isNewCandle = false;

  if (isPositionalTF()) {
    const todayStr = toIsoDateIST(nowUTC);
    barFloor = todayStr;
    if (selectedTimeFrame === 'ONE_DAY') {
      isNewCandle = todayStr > lTime;
    } else if (selectedTimeFrame === 'ONE_WEEK') {
      isNewCandle = isoWeekKey(todayStr) !== isoWeekKey(lTime) && todayStr > lTime;
    } else if (selectedTimeFrame === 'ONE_MONTH') {
      isNewCandle = todayStr.slice(0, 7) !== lTime.slice(0, 7) && todayStr > lTime;
    }
  } else {
    const tfSec = TF_SECS[selectedTimeFrame] || 300;
    barFloor    = Math.floor((nowUTC + IST_OFFSET) / tfSec) * tfSec - IST_OFFSET;
    isNewCandle = barFloor > Number(lTime);
  }

  if (isNewCandle) {
    const nc = { time: barFloor, open: price, high: price, low: price, close: price, volume: 0 };
    try {
      candleSeries.update(nc);
      volumeSeries.update({ time: barFloor, value: 0, color: 'rgba(38,166,154,.5)' });
      lastCandles.push(nc);
      updateEmaOnTick(nc, true);
    } catch (e) { console.warn('Tick new candle error:', e); }
    return;
  }

  const upd = {
    time: lTime, open: lOpen,
    high: Math.max(lHigh, price), low: Math.min(lLow, price), close: price, volume: lVol,
  };
  if (upd.close === lClose && upd.high === lHigh && upd.low === lLow) return;
  try {
    candleSeries.update(upd);
    volumeSeries.update({
      time: upd.time, value: upd.volume,
      color: upd.close >= upd.open ? 'rgba(38,166,154,.5)' : 'rgba(239,83,80,.5)',
    });
    lastCandles[lastCandles.length - 1] = upd;
    updateEmaOnTick(upd, false);
  } catch (e) { console.warn('Tick update error:', e); }
}

// ── Chart ─────────────────────────────────────────────────────
function formatChartTime(time) {
  if (typeof time === 'object' && time !== null && 'year' in time) {
    return {
      dd: String(time.day).padStart(2, '0'),
      mo: String(time.month).padStart(2, '0'),
      yy: time.year, hh: null, mm: null,
    };
  }
  const d = new Date((Number(time) + IST_OFFSET) * 1000);
  return {
    dd: String(d.getUTCDate()).padStart(2, '0'),
    mo: String(d.getUTCMonth() + 1).padStart(2, '0'),
    yy: d.getUTCFullYear(),
    hh: String(d.getUTCHours()).padStart(2, '0'),
    mm: String(d.getUTCMinutes()).padStart(2, '0'),
  };
}

function initChart() {
  if (chart) return;
  const w = chartEl.clientWidth  || (window.innerWidth  - 32);
  const h = chartEl.clientHeight || (window.innerHeight - 32);
  chart = LightweightCharts.createChart(chartEl, {
    width: w, height: h,
    layout: { background: { type: 'solid', color: '#fff' }, textColor: '#000' },
    rightPriceScale: { borderVisible: false, scaleMargins: { top: .1, bottom: .2 } },
    timeScale: {
      timeVisible: true, rightOffset: 30, barSpacing: 6, minBarSpacing: 3, borderColor: '#d1d4dc',
      tickMarkFormatter: (time, tickMarkType) => {
        const o = formatChartTime(time);
        if (o.hh === null
            || tickMarkType === LightweightCharts.TickMarkType.Year
            || tickMarkType === LightweightCharts.TickMarkType.Month
            || tickMarkType === LightweightCharts.TickMarkType.DayOfMonth) {
          return `${o.dd}/${o.mo}`;
        }
        return `${o.hh}:${o.mm}`;
      },
    },
    crosshair: {
      mode: LightweightCharts.CrosshairMode.Normal,
      vertLine: { width: 1, color: '#758696', style: LightweightCharts.LineStyle.Dashed, labelBackgroundColor: '#4a5568' },
      horzLine: { width: 1, color: '#758696', style: LightweightCharts.LineStyle.Dashed, labelBackgroundColor: '#4a5568' },
    },
    grid: {
      vertLines: { visible: chkGrid.checked, color: '#eee' },
      horzLines: { visible: chkGrid.checked, color: '#eee' },
    },
    localization: {
      timeFormatter(ts) {
        const o = formatChartTime(ts);
        return o.hh === null ? `${o.dd}/${o.mo}/${o.yy}` : `${o.dd}/${o.mo}/${o.yy} ${o.hh}:${o.mm}`;
      },
    },
  });
  candleSeries = chart.addCandlestickSeries({
    upColor: '#26a69a', downColor: '#ef5350', borderVisible: false,
    wickUpColor: '#26a69a', wickDownColor: '#ef5350',
  });
  volumeSeries = chart.addHistogramSeries({
    color: 'rgba(38,166,154,.5)', priceFormat: { type: 'volume' },
    priceScaleId: 'volume', lineWidth: 1, visible: chkVolume.checked,
  });
  chart.priceScale('volume').applyOptions({ scaleMargins: { top: .85, bottom: 0 } });

  ema20Series = chart.addLineSeries({
    color: '#2563eb', lineWidth: 2,
    priceLineVisible: false, lastValueVisible: false, crosshairMarkerVisible: true,
    visible: !chkEma || chkEma.checked,
  });
  ema50Series = chart.addLineSeries({
    color: '#9333ea', lineWidth: 2,
    priceLineVisible: false, lastValueVisible: false, crosshairMarkerVisible: true,
    visible: !chkEma || chkEma.checked,
  });

  initSRCrosshair();
  chartReady = true;
}

function destroyChart() {
  hideSRTooltip(); srRegistry = {};
  drawnLines.forEach(ld => {
    try { if (ld.type === 'hline') candleSeries.removePriceLine(ld.line); else chart.removeSeries(ld.series); } catch (e) {}
  });
  drawnLines = [];
  clearLines(srSupLines);
  clearLines(srResLines);
  if (chart) {
    if (candleSeries) { try { chart.removeSeries(candleSeries); } catch (e) {} candleSeries = null; }
    if (volumeSeries) { try { chart.removeSeries(volumeSeries); } catch (e) {} volumeSeries = null; }
    if (ema20Series)  { try { chart.removeSeries(ema20Series);  } catch (e) {} ema20Series  = null; }
    if (ema50Series)  { try { chart.removeSeries(ema50Series);  } catch (e) {} ema50Series  = null; }
    try { chart.remove(); } catch (e) {} chart = null;
  }
  emaState = { fastP: 20, slowP: 50, fastPrev: null, fastLast: null, slowPrev: null, slowLast: null };
  chartReady = false;
}

function vc(c) {
  return Number(c.close) >= Number(c.open) ? 'rgba(38,166,154,.5)' : 'rgba(239,83,80,.5)';
}

function updateChart(data) {
  if (!data || !data.candles || !data.candles.length) return;
  lastData = data;

  const positional = isPositionalTF();
  const seenTimes  = new Set();
  const candles    = [];

  for (const c of data.candles) {
    let t = Number(c.time);
    if (t > 10000000000) t = Math.floor(t / 1000);
    if (isNaN(t)) continue;

    const finalTime = positional ? toIsoDateIST(t) : t;
    if (seenTimes.has(finalTime)) continue;
    seenTimes.add(finalTime);

    candles.push({
      time: finalTime, open: Number(c.open), high: Number(c.high),
      low: Number(c.low), close: Number(c.close), volume: Number(c.volume) || 0,
    });
  }
  candles.sort((a, b) => (typeof a.time === 'string' ? a.time.localeCompare(b.time) : a.time - b.time));

  // Preserve live SSE high/low/close if the 30s poll is slightly behind the live stream
  if (!isFirstLoad && lastCandles.length && candles.length) {
    const live = lastCandles[lastCandles.length - 1];
    const api  = candles[candles.length - 1];
    const sameBar   = live.time === api.time;
    const liveAhead = typeof live.time === 'string' ? live.time > api.time : +live.time > +api.time;

    if (sameBar) {
      const c = ssePrevPrice !== null ? ssePrevPrice : api.close;
      api.high  = Math.max(api.high, live.high, c);
      api.low   = Math.min(api.low,  live.low,  c);
      api.close = c;
    } else if (liveAhead) {
      candles.push(live);
    }
  }

  if (isFirstLoad) {
    candleSeries.setData(candles);
    volumeSeries.setData(candles.map(c => ({ time: c.time, value: c.volume, color: vc(c) })));
    lastCandles = candles.slice();
    updateEmaSeries();
    restoreFrozenLines();
    redrawOverlays();
    refreshPriceInTile();
    chart.timeScale().fitContent();
    isFirstLoad = false;
    return;
  }

  const lastT = lastCandles.length ? lastCandles[lastCandles.length - 1].time : 0;
  if (candles.length < lastCandles.length) {
    candleSeries.setData(candles);
    volumeSeries.setData(candles.map(c => ({ time: c.time, value: c.volume, color: vc(c) })));
    lastCandles = candles.slice();
    setTimeout(redrawOverlays, 50);
  } else {
    const idx     = candles.findIndex(c => c.time === lastT);
    const missing = (idx >= 0 && idx < candles.length - 1) ? candles.slice(idx + 1) : [];
    if (missing.length > 2) {
      candleSeries.setData(candles);
      volumeSeries.setData(candles.map(c => ({ time: c.time, value: c.volume, color: vc(c) })));
      lastCandles = candles.slice();
      setTimeout(redrawOverlays, 50);
    } else if (missing.length > 0) {
      missing.forEach(c => {
        candleSeries.update(c);
        volumeSeries.update({ time: c.time, value: c.volume, color: vc(c) });
      });
      lastCandles = candles.slice();
    } else {
      const nl = candles[candles.length - 1], ol = lastCandles[lastCandles.length - 1];
      if (ol.time === nl.time) {
        if (ol.open !== nl.open || ol.close !== nl.close || ol.high !== nl.high
            || ol.low !== nl.low || ol.volume !== nl.volume) {
          candleSeries.update(nl);
          volumeSeries.update({ time: nl.time, value: nl.volume, color: vc(nl) });
          lastCandles[lastCandles.length - 1] = nl;
        }
      } else if (typeof nl.time === 'string' ? nl.time > ol.time : +nl.time > +ol.time) {
        candleSeries.update(nl);
        volumeSeries.update({ time: nl.time, value: nl.volume, color: vc(nl) });
        lastCandles = candles.slice();
      }
    }
    setTimeout(redrawOverlays, 50);
  }

  updateEmaSeries();
  refreshPriceInTile();
}

// ── Fetch (strictly one request in flight at a time) ──────────
async function fetchData() {
  const url = '/api/intraday?timeFrame=' + encodeURIComponent(selectedTimeFrame)
      + '&name=' + encodeURIComponent(selectedSymbol);
  const r = await fetch(url);
  if (!r.ok) throw new Error('HTTP ' + r.status);
  return r.json();
}
function showToast(msg) {
  toastEl.textContent = '⚠️ ' + msg;
  toastEl.classList.remove('fade-out'); toastEl.classList.add('show');
  setTimeout(() => {
    toastEl.classList.add('fade-out');
    setTimeout(() => toastEl.classList.remove('show', 'fade-out'), 500);
  }, 3000);
}
function setBusyUI(busy) {
  const btn = $('btnRefresh'); if (!btn) return;
  btn.disabled      = busy;
  btn.style.opacity = busy ? '0.6' : '';
  btn.style.cursor  = busy ? 'not-allowed' : 'pointer';
}
function clearTimers() {
  clearTimeout(refreshTimer); refreshTimer = null;
  clearTimeout(retryTimer);   retryTimer   = null;
}
function scheduleNextRefresh() {
  clearTimeout(refreshTimer); refreshTimer = null;
  if (chkLive.checked && chartReady && !document.hidden && !isRefreshing) {
    refreshTimer = setTimeout(() => refresh(false), 30000);
  }
}
function startFullReload() {
  clearTimers(); retryCount = 0;
  destroyChart(); isFirstLoad = true; lastCandles = []; lastData = null;
  renderInfoTile(null);
  refresh(true);
}
function requestReload() {
  if (isRefreshing) {
    pendingReload = true;
    showToast('Waiting for previous request to finish…');
    return;
  }
  startFullReload();
}

async function refresh(firstLoad) {
  if (isRefreshing) return;
  clearTimers();
  isRefreshing = true;
  setBusyUI(true);

  if (idleScreen) idleScreen.style.display = 'none';
  if (firstLoad) {
    loaderEl.style.display = 'flex'; chartEl.style.display = 'none'; errorEl.style.display = 'none';
    loaderText.textContent = 'Loading chart data…';
    retryEl.textContent    = retryCount ? ('Attempt ' + retryCount + ' of ' + MAX_RETRY) : '';
  }

  let willRetry = false;
  try {
    const data = await fetchData();
    if (pendingReload) return;

    chartEl.style.display = 'block';
    if (!chart) initChart();
    updateChart(data);
    renderInfoTile(data);
    loaderEl.style.display = 'none'; errorEl.style.display = 'none'; retryCount = 0;
    if (firstLoad) setTimeout(() => { if (chart) chart.resize(chartEl.clientWidth, chartEl.clientHeight); }, 50);
  } catch (e) {
    if (pendingReload) return;

    renderInfoTile(null);
    if (firstLoad && retryCount < MAX_RETRY) {
      retryCount++; willRetry = true;
      loaderText.textContent = 'Connection failed. Retrying…';
      retryEl.textContent    = 'Attempt ' + retryCount + ' of ' + MAX_RETRY;
      retryTimer = setTimeout(() => refresh(true), RETRY_DELAY);
    } else if (firstLoad) {
      loaderEl.style.display = 'none'; chartEl.style.display = 'none';
      if (idleScreen) {
        idleScreen.style.display = 'flex';
        idleScreen.querySelector('.idle-msg').textContent = 'Load failed';
        idleScreen.querySelector('.idle-sub').textContent = e.message + ' — press Refresh to retry';
      }
      errorEl.textContent   = 'Failed after ' + MAX_RETRY + ' attempts: ' + e.message;
      errorEl.style.display = 'block'; retryCount = 0;
    } else {
      showToast('API Error – Will retry on next cycle');
    }
  } finally {
    isRefreshing = false;
    setBusyUI(false);

    if (pendingReload) {
      pendingReload = false;
      startFullReload();
    } else if (!willRetry) {
      scheduleNextRefresh();
    }
  }
}

function setLiveRefresh(on) {
  clearTimeout(refreshTimer); refreshTimer = null;
  if (on && chartReady && !isRefreshing) scheduleNextRefresh();
}

// ── Drawing ───────────────────────────────────────────────────
function setDrawMode(mode) {
  drawMode = drawMode === mode ? null : mode;
  $('btnHLine').classList.toggle('active', drawMode === 'hline');
  $('btnVLine').classList.toggle('active', drawMode === 'vline');
  chartEl.classList.toggle('drawing-mode', drawMode !== null);
  if (drawMode) {
    drawIndicator.style.display = 'block';
    drawIndicator.textContent   = drawMode === 'hline' ? 'Click to draw horizontal line' : 'Click to draw vertical line';
  } else {
    drawIndicator.style.display = 'none';
  }
}
function onChartClick(e) {
  if (!drawMode || !chart) return;
  const rect = chartEl.getBoundingClientRect(), x = e.clientX - rect.left, y = e.clientY - rect.top;
  if (drawMode === 'hline') {
    const price = candleSeries.coordinateToPrice(y);
    if (price != null) {
      const line = candleSeries.createPriceLine({
        price, color: drawColor, lineWidth: 2, lineStyle: LightweightCharts.LineStyle.Solid,
        axisLabelVisible: true, title: '—',
      });
      drawnLines.push({ type: 'hline', price, line, color: drawColor });
      if (isFrozen) saveLinesToStorage();
    }
  } else if (drawMode === 'vline') {
    const time = chart.timeScale().coordinateToTime(x);
    if (time && lastCandles.length) {
      const lows = lastCandles.map(c => +c.low), highs = lastCandles.map(c => +c.high);
      const pad  = (Math.max(...highs) - Math.min(...lows)) * 0.1;
      const minP = Math.min(...lows) - pad, maxP = Math.max(...highs) + pad;
      const vls  = chart.addLineSeries({
        color: drawColor, lineWidth: 2, lineStyle: 0, priceFormat: { type: 'price' },
        lastValueVisible: false, priceLineVisible: false, crosshairMarkerVisible: false,
      });
      vls.setData([{ time, value: minP }, { time, value: maxP }]);
      drawnLines.push({ type: 'vline', time, series: vls, color: drawColor, minP, maxP });
      if (isFrozen) saveLinesToStorage();
    }
  }
  setDrawMode(null);
}
function redrawUserLines() {
  if (!candleSeries || !chart) return;
  const valid = [];
  drawnLines.forEach(ld => {
    try {
      if (ld.type === 'hline') {
        if (ld.line) { try { candleSeries.removePriceLine(ld.line); } catch (e) {} }
        const nl = candleSeries.createPriceLine({
          price: ld.price, color: ld.color, lineWidth: 2, lineStyle: LightweightCharts.LineStyle.Solid,
          axisLabelVisible: true, title: isFrozen ? '❄' : '—',
        });
        valid.push({ type: 'hline', price: ld.price, line: nl, color: ld.color });
      } else if (ld.type === 'vline') {
        if (ld.series) { try { chart.removeSeries(ld.series); } catch (e) {} }
        const vls = chart.addLineSeries({
          color: ld.color, lineWidth: 2, lineStyle: 0, priceFormat: { type: 'price' },
          lastValueVisible: false, priceLineVisible: false, crosshairMarkerVisible: false,
        });
        vls.setData([{ time: ld.time, value: ld.minP }, { time: ld.time, value: ld.maxP }]);
        valid.push({ type: 'vline', time: ld.time, series: vls, color: ld.color, minP: ld.minP, maxP: ld.maxP });
      }
    } catch (e) {}
  });
  drawnLines = valid;
}

// ── Today Zoom ────────────────────────────────────────────────
function zoomToToday() {
  if (!chart || !lastCandles.length) return;
  if (isPositionalTF()) { chart.timeScale().fitContent(); return; }
  const ts = todayStart(), today = lastCandles.filter(c => c.time >= ts);
  if (!today.length) { chart.timeScale().fitContent(); return; }
  const lastT = today[today.length - 1].time, tfSec = TF_SECS[selectedTimeFrame] || 300;
  const bars  = selectedTimeFrame === 'ONE_MINUTE' ? 60 : selectedTimeFrame === 'FIFTEEN_MINUTE' ? 40 : 50;
  try {
    chart.timeScale().setVisibleRange({ from: Math.max(ts, lastT - bars * tfSec * 0.6), to: lastT + bars * tfSec * 0.4 });
  } catch (e) { chart.timeScale().fitContent(); }
}

// ── Event wiring ──────────────────────────────────────────────
chartEl.addEventListener('click', onChartClick);
if (chkEma) {
  chkEma.addEventListener('change', () => {
    const v = chkEma.checked;
    if (ema20Series) ema20Series.applyOptions({ visible: v });
    if (ema50Series) ema50Series.applyOptions({ visible: v });
  });
}
chkVolume.addEventListener('change', () => { if (volumeSeries) volumeSeries.applyOptions({ visible: chkVolume.checked }); });
chkGrid.addEventListener('change', () => {
  if (chart) chart.applyOptions({ grid: { vertLines: { visible: chkGrid.checked, color: '#eee' }, horzLines: { visible: chkGrid.checked, color: '#eee' } } });
});
chkLive.addEventListener('change',       () => setLiveRefresh(chkLive.checked));
chkSupport.addEventListener('change',    () => redrawSR());
chkResistance.addEventListener('change', () => redrawSR());

const ALL_CHKS = ['chkSupport', 'chkResistance', 'chkEma', 'chkVolume', 'chkGrid', 'chkLive'];

$('btnReset').addEventListener('click', () => {
  ALL_CHKS.forEach(id => { const el = $(id); if (el) el.checked = true; });
  if (chart) chart.applyOptions({ grid: { vertLines: { visible: true, color: '#eee' }, horzLines: { visible: true, color: '#eee' } } });
  if (volumeSeries) volumeSeries.applyOptions({ visible: true });
  if (ema20Series)  ema20Series.applyOptions({ visible: true });
  if (ema50Series)  ema50Series.applyOptions({ visible: true });
  redrawOverlays(); setLiveRefresh(true);
});
$('btnUncheckAll').addEventListener('click', () => {
  ALL_CHKS.forEach(id => { const el = $(id); if (el) el.checked = false; });
  if (chart) chart.applyOptions({ grid: { vertLines: { visible: false, color: '#eee' }, horzLines: { visible: false, color: '#eee' } } });
  if (volumeSeries) volumeSeries.applyOptions({ visible: false });
  if (ema20Series)  ema20Series.applyOptions({ visible: false });
  if (ema50Series)  ema50Series.applyOptions({ visible: false });
  redrawOverlays(); setLiveRefresh(false);
});
$('btnFit').addEventListener('click', () => { if (chart) chart.timeScale().fitContent(); });

$('symbolSelect').addEventListener('change', () => {
  selectedSymbol = $('symbolSelect').value; ssePrevPrice = null; iKeyCurrent = null; pendingTicks.length = 0;
  resolveKey(selectedSymbol); syncFreezeState();
  requestReload();
});
$('tfSelect').addEventListener('change', () => {
  selectedTimeFrame = $('tfSelect').value; syncFreezeState(); updateModeBadge();
  requestReload();
});

$('btnHLine').addEventListener('click',    () => setDrawMode('hline'));
$('btnVLine').addEventListener('click',    () => setDrawMode('vline'));
$('colorPicker').addEventListener('change', e => drawColor = e.target.value);
$('btnFreeze').addEventListener('click',   () => toggleFreeze());
$('btnClearDraw').addEventListener('click', () => {
  drawnLines.forEach(ld => {
    try { if (ld.type === 'hline') candleSeries.removePriceLine(ld.line); else chart.removeSeries(ld.series); } catch (e) {}
  });
  drawnLines = []; setDrawMode(null); if (isFrozen) saveLinesToStorage();
});
$('btnToday').addEventListener('click',   () => zoomToToday());
$('btnRefresh').addEventListener('click', () => { if (!isRefreshing) startFullReload(); });
$('btnSettings').addEventListener('click', e => { e.stopPropagation(); settingsMenu.classList.toggle('open'); });
document.addEventListener('click', e => { if (!$('settingsDropdown').contains(e.target)) settingsMenu.classList.remove('open'); });
window.addEventListener('resize', () => { if (chart) chart.resize(chartEl.clientWidth, chartEl.clientHeight); });

document.addEventListener('visibilitychange', () => {
  if (document.hidden) {
    stopClock(); clearTimeout(refreshTimer); refreshTimer = null;
    disconnectSSE();
  } else {
    startClock(); connectSSE();
    if (chkLive.checked && chartReady && !isRefreshing) refresh(false);
    if (chart) setTimeout(() => chart.resize(chartEl.clientWidth, chartEl.clientHeight), 100);
  }
});

// ── Boot ──────────────────────────────────────────────────────
window.addEventListener('load', () => {
  startClock();
  selectedSymbol    = $('symbolSelect').value;
  selectedTimeFrame = $('tfSelect').value;
  updateModeBadge();
  resolveKey(selectedSymbol).then(connectSSE);
  syncFreezeState();
});
