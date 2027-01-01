'use strict';

let allSymbols = [
  { symbol: 'NIFTY',    sector: 'NFO', fno: false, exchange: 'NFO', source: 'STRATEGY' },
  { symbol: 'CRUDEOIL', sector: 'MCX', fno: false, exchange: 'MCX', source: 'STRATEGY' },
];
let visibleSymbols = [];
let activeDropIdx = -1;
let isResolvingKey = false;

// ── Symbol Search Dropdown & URL Sync ─────────────────────────
function syncUrlParams() {
  const url = new URL(window.location.href);
  url.searchParams.set('name', selectedSymbol);
  url.searchParams.set('timeFrame', selectedTimeFrame);
  window.history.replaceState({}, '', url.toString());
  document.title = `${selectedSymbol} · ${TF_SHORT[selectedTimeFrame] || selectedTimeFrame} Chart`;
}

function renderSymbolDropdown(rawQuery) {
  const dd = $('symbolDropdown');
  if (!dd) return;

  const q = (rawQuery || '').trim().toUpperCase();
  const filtered = q
      ? allSymbols
          .filter(item =>
              item.symbol.includes(q)
              || (item.sector && item.sector.toUpperCase().includes(q))
              || ((q === 'F&O' || q === 'FNO') && item.fno)
          )
          .sort((a, b) =>
              a.symbol.startsWith(q) === b.symbol.startsWith(q)
                  ? a.symbol.localeCompare(b.symbol)
                  : a.symbol.startsWith(q) ? -1 : 1
          )
      : allSymbols;

  visibleSymbols = filtered.slice(0, 600);
  activeDropIdx = -1;
  dd.innerHTML = '';

  const header = document.createElement('div');
  header.className = 'sym-header';
  header.textContent = q
      ? `${filtered.length} match${filtered.length === 1 ? '' : 'es'} of ${allSymbols.length}`
      : `${allSymbols.length} unique instruments`;
  dd.appendChild(header);

  if (!visibleSymbols.length) {
    const empty = document.createElement('div');
    empty.className = 'sym-empty';
    empty.textContent = `No match for "${q}" — press Enter to try anyway`;
    dd.appendChild(empty);
    return;
  }

  const frag = document.createDocumentFragment();
  visibleSymbols.forEach((item, idx) => {
    const row = document.createElement('div');
    row.className = 'sym-item' + (item.symbol === selectedSymbol ? ' selected' : '');
    row.dataset.idx = idx;

    const nameSpan = document.createElement('span');
    nameSpan.textContent = item.symbol;

    const badge = document.createElement('span');
    if (item.source === 'STRATEGY') {
      badge.className = 'sym-badge strategy';
      badge.textContent = item.exchange || 'STRAT';
      badge.title = `${item.exchange || 'Strategy'} instrument`;
    } else if (item.fno) {
      badge.className = 'sym-badge fno';
      badge.textContent = 'F&O';
      badge.title = item.sector ? `F&O · ${item.sector}` : 'F&O Equity';
    } else {
      badge.className = 'sym-badge';
      badge.textContent = item.sector || 'NSE';
      badge.title = item.sector || 'NSE Equity';
    }

    row.appendChild(nameSpan);
    row.appendChild(badge);
    row.addEventListener('mousedown', e => {
      e.preventDefault(); // Fires before input blur
      switchSymbol(item.symbol);
    });
    frag.appendChild(row);
  });
  dd.appendChild(frag);
}

function openSymbolDropdown(showAll = false) {
  const dd = $('symbolDropdown');
  if (!dd) return;
  const typed = $('symbolInput').value.trim().toUpperCase();
  renderSymbolDropdown(showAll || typed === selectedSymbol ? '' : typed);
  dd.classList.add('open');
}

function closeSymbolDropdown(restoreValue = true) {
  const dd = $('symbolDropdown');
  if (dd) dd.classList.remove('open');
  activeDropIdx = -1;
  if (restoreValue && $('symbolInput')) {
    $('symbolInput').value = selectedSymbol;
  }
}

function highlightDropItem(nextIdx) {
  const dd = $('symbolDropdown');
  if (!dd || !visibleSymbols.length) return;
  const items = dd.querySelectorAll('.sym-item');
  if (!items.length) return;

  activeDropIdx = (nextIdx + items.length) % items.length;
  items.forEach((el, i) => el.classList.toggle('active', i === activeDropIdx));
  items[activeDropIdx].scrollIntoView({ block: 'nearest' });
}

async function loadSymbolOptions() {
  try {
    const res = await fetch('/api/stock-engine/symbols');
    if (!res.ok) {
      console.warn('[SYMBOLS] HTTP', res.status);
      return;
    }
    const data = await res.json();
    if (!Array.isArray(data) || !data.length) return;

    allSymbols = data
        .map(item => typeof item === 'string'
            ? { symbol: item.trim().toUpperCase(), sector: 'NSE', fno: false, exchange: 'NSE', source: 'EQUITY' }
            : {
              symbol: (item.symbol || '').trim().toUpperCase(),
              sector: item.sector || 'NSE',
              fno: !!item.fno,
              exchange: item.exchange || 'NSE',
              source: item.source || 'EQUITY',
            })
        .filter(item => item.symbol);

    // Refresh immediately if user opened the dropdown before fetch completed
    const dd = $('symbolDropdown');
    if (dd && dd.classList.contains('open')) {
      const typed = $('symbolInput').value.trim().toUpperCase();
      renderSymbolDropdown(typed === selectedSymbol ? '' : typed);
    }
  } catch (e) {
    console.warn('[SYMBOLS] Load failed:', e);
  }
}

function switchSymbol(rawName) {
  const next = (rawName || '').trim().toUpperCase();
  if (!next) return;
  $('symbolInput').value = next;
  closeSymbolDropdown(false);
  if (next === selectedSymbol && chartReady) return;

  selectedSymbol = next;
  ssePrevPrice = null;
  iKeyCurrent = null;
  pendingTicks.length = 0;
  syncUrlParams();
  resolveKey(selectedSymbol);
  syncFreezeState();
  requestReload();
}

// ── SSE ───────────────────────────────────────────────────────
function updateSseBadge() {
  const isOpen = sseSource && sseSource.readyState === EventSource.OPEN;
  if (isOpen && iKeyCurrent) {
    $('sseDot').className = 'live';
    $('sseLabel').textContent = 'Live';
  } else if (isOpen && !isResolvingKey) {
    $('sseDot').className = '';
    $('sseLabel').textContent = 'Poll 30s';
  } else {
    $('sseDot').className = '';
    $('sseLabel').textContent = sseSource ? 'Reconnecting…' : 'Disconnected';
  }
}

async function getInstrumentKey(name) {
  if (Object.prototype.hasOwnProperty.call(iKeyCache, name)) return iKeyCache[name];
  try {
    const res = await fetch('/api/websocket/instrument/key?name=' + encodeURIComponent(name));
    if (!res.ok) { iKeyCache[name] = null; return null; }
    const data = await res.json();
    const key  = data.key || data.instrumentKey || null;
    iKeyCache[name] = key;
    return key;
  } catch (e) {
    console.error('[KEY]', name, e);
    iKeyCache[name] = null;
    return null;
  }
}

async function resolveKey(name) {
  selectedSymbol = (name || $('symbolInput').value || 'NIFTY').trim().toUpperCase();
  const targetSymbol = selectedSymbol;
  iKeyCurrent = null;
  isResolvingKey = true;

  const key = await getInstrumentKey(targetSymbol);
  if (targetSymbol !== selectedSymbol) return; // Ignore stale async response

  iKeyCurrent = key;
  isResolvingKey = false;
  updateSseBadge();

  if (key && pendingTicks.length) {
    pendingTicks.filter(t => t.tickKey === iKeyCurrent).forEach(applyTick);
  }
  pendingTicks.length = 0;
}

function disconnectSSE() {
  clearTimeout(sseReconnectTimer); sseReconnectTimer = null;
  if (sseSource) { sseSource.close(); sseSource = null; }
}

function connectSSE() {
  disconnectSSE();
  if (document.hidden) return;
  sseSource = new EventSource('/api/stream/market');
  sseSource.onopen  = () => updateSseBadge();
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

    if (!iKeyCurrent) {
      if (isResolvingKey && tickKey) pendingTicks.push({ price, tickKey });
      return;
    }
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
  clearLines(expiryLines);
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
  if (r.status === 404) {
    const err = new Error(`Symbol "${selectedSymbol}" not found`);
    err.noRetry = true;
    throw err;
  }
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
    loaderText.textContent = `Loading ${selectedSymbol} (${TF_SHORT[selectedTimeFrame] || selectedTimeFrame})…`;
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
    if (firstLoad && !e.noRetry && retryCount < MAX_RETRY) {
      retryCount++; willRetry = true;
      loaderText.textContent = 'Connection failed. Retrying…';
      retryEl.textContent    = 'Attempt ' + retryCount + ' of ' + MAX_RETRY;
      retryTimer = setTimeout(() => refresh(true), RETRY_DELAY);
    } else if (firstLoad) {
      loaderEl.style.display = 'none'; chartEl.style.display = 'none';
      if (idleScreen) {
        idleScreen.style.display = 'flex';
        idleScreen.querySelector('.idle-msg').textContent = e.noRetry ? 'Instrument not found' : 'Load failed';
        idleScreen.querySelector('.idle-sub').textContent = e.message + ' — pick a symbol and press Refresh';
      }
      errorEl.textContent   = e.noRetry ? e.message : ('Failed after ' + MAX_RETRY + ' attempts: ' + e.message);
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
  const bars = (selectedTimeFrame === 'ONE_MINUTE' || isMultiTF())
      ? 60
      : selectedTimeFrame === 'FIFTEEN_MINUTE' ? 40 : 50;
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
if (chkExpiry) chkExpiry.addEventListener('change', () => drawExpiryLevels());

const ALL_CHKS = ['chkSupport', 'chkResistance', 'chkExpiry', 'chkEma', 'chkVolume', 'chkGrid', 'chkLive'];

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

const symbolInputEl  = $('symbolInput');
const symbolComboEl  = $('symbolCombo');
const symbolToggleEl = $('symbolToggle');

symbolInputEl.addEventListener('focus', () => {
  symbolInputEl.select();
  openSymbolDropdown(true);
});
symbolInputEl.addEventListener('click', () => openSymbolDropdown(true));
symbolInputEl.addEventListener('input', e => {
  renderSymbolDropdown(e.target.value);
  $('symbolDropdown').classList.add('open');
});
symbolInputEl.addEventListener('keydown', e => {
  const isOpen = $('symbolDropdown').classList.contains('open');
  if (e.key === 'ArrowDown') {
    e.preventDefault();
    if (!isOpen) openSymbolDropdown(false);
    highlightDropItem(activeDropIdx + 1);
  } else if (e.key === 'ArrowUp') {
    e.preventDefault();
    if (!isOpen) openSymbolDropdown(false);
    highlightDropItem(activeDropIdx - 1);
  } else if (e.key === 'Enter') {
    e.preventDefault();
    const chosen = activeDropIdx >= 0 ? visibleSymbols[activeDropIdx].symbol : symbolInputEl.value;
    switchSymbol(chosen);
    symbolInputEl.blur();
  } else if (e.key === 'Escape') {
    closeSymbolDropdown(true);
    symbolInputEl.blur();
  }
});

symbolToggleEl.addEventListener('mousedown', e => {
  e.preventDefault();
  if ($('symbolDropdown').classList.contains('open')) {
    closeSymbolDropdown(true);
  } else {
    symbolInputEl.focus();
    openSymbolDropdown(true);
  }
});

$('tfSelect').addEventListener('change', () => {
  selectedTimeFrame = $('tfSelect').value;
  syncUrlParams();
  syncFreezeState();
  updateModeBadge();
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
$('btnRefresh').addEventListener('click', () => {
  const typed = symbolInputEl.value.trim().toUpperCase();
  if (typed && typed !== selectedSymbol) {
    switchSymbol(typed);
    return;
  }
  if (!isRefreshing) startFullReload();
});
$('btnSettings').addEventListener('click', e => { e.stopPropagation(); settingsMenu.classList.toggle('open'); });
document.addEventListener('click', e => {
  if (!$('settingsDropdown').contains(e.target)) settingsMenu.classList.remove('open');
  if (symbolComboEl && !symbolComboEl.contains(e.target)) closeSymbolDropdown(true);
});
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
  loadSymbolOptions();

  const params  = new URLSearchParams(window.location.search);
  const urlName = (params.get('name') || params.get('symbol') || '').trim().toUpperCase();
  const urlTf   = (params.get('timeFrame') || params.get('tf') || '').trim().toUpperCase();

  if (urlName) {
    selectedSymbol = urlName;
    symbolInputEl.value = urlName;
  } else {
    selectedSymbol = symbolInputEl.value.trim().toUpperCase() || 'NIFTY';
  }

  const tfSelect = $('tfSelect');
  if (urlTf && Array.from(tfSelect.options).some(o => o.value === urlTf)) {
    tfSelect.value = urlTf;
  } else if (urlName && urlName !== 'NIFTY' && urlName !== 'CRUDEOIL') {
    tfSelect.value = 'ONE_DAY';
  }
  selectedTimeFrame = tfSelect.value;

  document.title = `${selectedSymbol} · ${TF_SHORT[selectedTimeFrame] || selectedTimeFrame} Chart`;
  updateModeBadge();
  syncFreezeState();
  resolveKey(selectedSymbol).then(connectSSE);

  if (urlName) {
    startFullReload();
  }
});
