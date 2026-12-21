package com.example.mybot.core.ui

import android.content.Context

/**
 * Self-contained Binance-Pro dark HTML renderer backed by bundled official
 * TradingView Lightweight Charts™ v4.2.1 (`assets/lightweight-charts.standalone.production.js`).
 *
 * Works 100% offline/online with zero CDN dependency, synchronized canvas ICT/OTE pullback zone
 * overlays, interactive layer toggle pills, pan/zoom preservation, and 150ms incremental tick updates.
 */
object TradingViewLightweightHtml {

    const val BASE_URL: String = "https://appassets.quantterminal.local"
    private const val ASSET_FILE_NAME: String = "lightweight-charts.standalone.production.js"

    @Volatile
    private var cachedJs: String? = null

    private fun loadBundledLibraryJs(context: Context): String {
        cachedJs?.let { return it }
        synchronized(this) {
            cachedJs?.let { return it }
            val loaded = context.applicationContext.assets
                .open(ASSET_FILE_NAME)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
                .replace("</script>", "<\\/script>", ignoreCase = true)
            cachedJs = loaded
            return loaded
        }
    }

    fun sanitizeJsonForJs(json: String): String =
        json
            .replace("</", "<\\/")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    fun buildHtml(context: Context, initialPayloadJson: String? = null): String {
        val bundledJs = loadBundledLibraryJs(context)
        val inlineBootstrap = if (!initialPayloadJson.isNullOrBlank()) {
            "window.quantSetFullData(${sanitizeJsonForJs(initialPayloadJson)});"
        } else {
            ""
        }
        return """
<!DOCTYPE html>
<html lang="vi">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
  <style>
    html, body {
      margin: 0;
      padding: 0;
      width: 100%;
      height: 100%;
      background: #0B0E11;
      overflow: hidden;
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      -webkit-tap-highlight-color: transparent;
      user-select: none;
    }
    #chartRoot {
      position: relative;
      width: 100%;
      height: 100%;
      background: #0B0E11;
      overflow: hidden;
    }
    #tvLwChart {
      width: 100%;
      height: 100%;
    }
    #zoneOverlay {
      position: absolute;
      left: 0;
      top: 0;
      width: 100%;
      height: 100%;
      pointer-events: none;
      z-index: 4;
    }
    #hudWrapper {
      position: absolute;
      left: 8px;
      top: 6px;
      right: 64px;
      z-index: 6;
      pointer-events: none;
    }
    #hudSummaryBar {
      display: inline-flex;
      align-items: center;
      gap: 6px;
      max-width: 100%;
      background: rgba(11, 14, 17, 0.86);
      border: 1px solid #2B3139;
      border-radius: 6px;
      padding: 3px 8px;
      color: #EAECEF;
      font-size: 10.5px;
      font-weight: 600;
      line-height: 1.35;
      white-space: nowrap;
      overflow: hidden;
    }
    #hudSummaryText {
      overflow: hidden;
      text-overflow: ellipsis;
      white-space: nowrap;
    }
    #liveTickBadge {
      display: inline-block;
      flex-shrink: 0;
      padding: 1px 5px;
      border-radius: 999px;
      background: rgba(14, 203, 129, 0.14);
      border: 1px solid rgba(14, 203, 129, 0.45);
      color: #0ECB81;
      font-size: 9px;
      font-weight: 700;
      letter-spacing: 0.2px;
      transition: background 180ms ease, border-color 180ms ease, color 180ms ease;
    }
    #liveTickBadge.tick-flash {
      background: rgba(14, 203, 129, 0.36);
      border-color: #0ECB81;
      color: #FFFFFF;
    }
    #layerPills {
      display: flex;
      flex-wrap: wrap;
      gap: 4px;
      margin-top: 4px;
      pointer-events: auto;
    }
    .layer-pill {
      background: rgba(22, 26, 30, 0.88);
      border: 1px solid #F0B90B;
      border-radius: 999px;
      padding: 2px 7px;
      color: #F0B90B;
      font-size: 9.5px;
      font-weight: 700;
      cursor: pointer;
      line-height: 1.3;
    }
    .layer-pill.off {
      border-color: #2B3139;
      color: #848E9C;
      background: rgba(18, 22, 28, 0.78);
    }
  </style>
</head>
<body>
  <div id="chartRoot">
    <div id="tvLwChart"></div>
    <canvas id="zoneOverlay"></canvas>
    <div id="hudWrapper">
      <div id="hudSummaryBar"><span id="liveTickBadge">● LIVE</span><span id="hudSummaryText">🤖 Đang tải cấu trúc xu hướng chính &amp; nhịp hồi...</span></div>
      <div id="layerPills">
        <span id="pillEmaSt" class="layer-pill" data-layer="emaSt">EMA/ST</span>
        <span id="pillSwings" class="layer-pill" data-layer="swings">Đỉnh-Đáy</span>
        <span id="pillZones" class="layer-pill" data-layer="zones">ICT/OTE</span>
        <span id="pillLines" class="layer-pill" data-layer="lines">Entry/SL/TP</span>
      </div>
    </div>
  </div>
  <script>$bundledJs</script>
  <script>
    (function() {
      var rootEl = document.getElementById('chartRoot');
      var containerEl = document.getElementById('tvLwChart');
      var canvasEl = document.getElementById('zoneOverlay');
      var hudTextEl = document.getElementById('hudSummaryText');
      var liveTickBadgeEl = document.getElementById('liveTickBadge');

      var state = {
        hasInitialData: false,
        lastFitKey: '',
        lastBarTime: 0,
        firstBarTime: 0,
        lastBar: null,
        lastPrice: 0,
        timeframeSec: 0,
        pendingLiveTick: null,
        livePriceLine: null,
        tickFlashTimer: null,
        showEmaSt: true,
        showSwings: true,
        showZones: true,
        showLines: true,
        markers: [],
        zones: [],
        priceLinesData: [],
        activePriceLines: [],
        rafPending: false
      };

      var chart = LightweightCharts.createChart(containerEl, {
        width: rootEl.clientWidth || 360,
        height: rootEl.clientHeight || 264,
        layout: {
          background: { type: 'solid', color: '#0B0E11' },
          textColor: '#848E9C',
          fontSize: 11
        },
        grid: {
          vertLines: { color: '#1C222B' },
          horzLines: { color: '#1C222B' }
        },
        crosshair: {
          mode: LightweightCharts.CrosshairMode ? LightweightCharts.CrosshairMode.Normal : 0
        },
        rightPriceScale: {
          borderColor: '#2B3139',
          scaleMargins: { top: 0.18, bottom: 0.10 }
        },
        timeScale: {
          borderColor: '#2B3139',
          timeVisible: true,
          secondsVisible: false,
          rightOffset: 6,
          barSpacing: 8
        }
      });

      var candleSeries = chart.addCandlestickSeries({
        upColor: '#0ECB81',
        downColor: '#F6465D',
        borderUpColor: '#0ECB81',
        borderDownColor: '#F6465D',
        wickUpColor: '#0ECB81',
        wickDownColor: '#F6465D'
      });

      var ema200Series = chart.addLineSeries({
        color: '#3B82F6',
        lineWidth: 2,
        priceLineVisible: false,
        lastValueVisible: false,
        crosshairMarkerVisible: false
      });

      var ema50Series = chart.addLineSeries({
        color: '#F0B90B',
        lineWidth: 1,
        priceLineVisible: false,
        lastValueVisible: false,
        crosshairMarkerVisible: false
      });

      var ema21Series = chart.addLineSeries({
        color: '#00E5FF',
        lineWidth: 1,
        priceLineVisible: false,
        lastValueVisible: false,
        crosshairMarkerVisible: false
      });

      var supertrendSeries = chart.addLineSeries({
        color: '#0ECB81',
        lineWidth: 2,
        priceLineVisible: false,
        lastValueVisible: false,
        crosshairMarkerVisible: false
      });

      var swingZigZagSeries = chart.addLineSeries({
        color: '#F0B90B',
        lineWidth: 2,
        lineStyle: LightweightCharts.LineStyle ? LightweightCharts.LineStyle.Dashed : 2,
        priceLineVisible: false,
        lastValueVisible: false,
        crosshairMarkerVisible: true
      });

      function resolveLineStyle(styleName) {
        var LS = LightweightCharts.LineStyle || { Solid: 0, Dotted: 1, Dashed: 2 };
        if (styleName === 'dotted') return LS.Dotted;
        if (styleName === 'dashed') return LS.Dashed;
        return LS.Solid;
      }

      function applyPriceFormat(precision, minMove) {
        var fmt = { type: 'price', precision: precision, minMove: minMove };
        candleSeries.applyOptions({ priceFormat: fmt });
        ema200Series.applyOptions({ priceFormat: fmt });
        ema50Series.applyOptions({ priceFormat: fmt });
        ema21Series.applyOptions({ priceFormat: fmt });
        supertrendSeries.applyOptions({ priceFormat: fmt });
        swingZigZagSeries.applyOptions({ priceFormat: fmt });
      }

      function clearPriceLines() {
        for (var i = 0; i < state.activePriceLines.length; i++) {
          try {
            candleSeries.removePriceLine(state.activePriceLines[i]);
          } catch (err) {
            console.warn('removePriceLine warning', err);
          }
        }
        state.activePriceLines = [];
      }

      function rebuildPriceLines() {
        clearPriceLines();
        if (!state.showLines || !Array.isArray(state.priceLinesData)) return;
        for (var i = 0; i < state.priceLinesData.length; i++) {
          var pl = state.priceLinesData[i];
          if (!pl || typeof pl.price !== 'number' || !isFinite(pl.price) || pl.price <= 0) continue;
          var created = candleSeries.createPriceLine({
            price: pl.price,
            color: pl.color || '#60A5FA',
            lineWidth: pl.lineWidth || 1,
            lineStyle: resolveLineStyle(pl.lineStyle),
            axisLabelVisible: pl.axisLabelVisible !== false,
            title: pl.title || ''
          });
          state.activePriceLines.push(created);
        }
      }

      function drawZones() {
        state.rafPending = false;
        var cssW = rootEl.clientWidth || 0;
        var cssH = rootEl.clientHeight || 0;
        if (cssW <= 0 || cssH <= 0) return;

        var dpr = window.devicePixelRatio || 1;
        var targetW = Math.round(cssW * dpr);
        var targetH = Math.round(cssH * dpr);
        if (canvasEl.width !== targetW || canvasEl.height !== targetH) {
          canvasEl.width = targetW;
          canvasEl.height = targetH;
        }

        var ctx = canvasEl.getContext('2d');
        if (!ctx) return;
        ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
        ctx.clearRect(0, 0, cssW, cssH);

        if (!state.showZones || !state.hasInitialData || !Array.isArray(state.zones) || state.zones.length === 0) {
          return;
        }

        var rightAxisW = 58;
        try {
          var ps = chart.priceScale('right');
          if (ps && typeof ps.width === 'function' && ps.width() > 0) {
            rightAxisW = ps.width();
          }
        } catch (err) {
          rightAxisW = 58;
        }
        var plotW = Math.max(0, cssW - rightAxisW);
        if (plotW <= 16) return;

        ctx.save();
        ctx.beginPath();
        ctx.rect(0, 0, plotW, cssH);
        ctx.clip();

        var ts = chart.timeScale();
        for (var i = 0; i < state.zones.length; i++) {
          var z = state.zones[i];
          if (!z || !isFinite(z.low) || !isFinite(z.high) || z.high <= z.low) continue;
          var yHigh = candleSeries.priceToCoordinate(z.high);
          var yLow = candleSeries.priceToCoordinate(z.low);
          if (yHigh === null || yLow === null) continue;

          var topY = Math.min(yHigh, yLow);
          var botY = Math.max(yHigh, yLow);
          if (botY < 0 || topY > cssH) continue;

          var xCoord = z.startTime ? ts.timeToCoordinate(z.startTime) : null;
          var xStart = (xCoord !== null && isFinite(xCoord)) ? Math.max(0, xCoord) : 0;
          var boxW = Math.max(0, plotW - xStart);
          if (boxW <= 4) continue;
          var boxH = Math.max(2, botY - topY);

          ctx.fillStyle = z.fillColor || 'rgba(240, 185, 11, 0.14)';
          ctx.fillRect(xStart, topY, boxW, boxH);

          ctx.strokeStyle = z.borderColor || '#F0B90B';
          ctx.lineWidth = 1;
          ctx.beginPath();
          ctx.moveTo(xStart, topY);
          ctx.lineTo(plotW, topY);
          ctx.moveTo(xStart, botY);
          ctx.lineTo(plotW, botY);
          ctx.stroke();

          if (z.label) {
            ctx.font = '700 9.5px -apple-system, BlinkMacSystemFont, sans-serif';
            ctx.fillStyle = z.borderColor || '#F0B90B';
            ctx.textAlign = 'right';
            ctx.textBaseline = 'top';
            var labelY = Math.max(4, Math.min(cssH - 14, topY + 2));
            ctx.fillText(z.label, plotW - 6, labelY);
          }
        }
        ctx.restore();
      }

      function scheduleDrawZones() {
        if (state.rafPending) return;
        state.rafPending = true;
        window.requestAnimationFrame(drawZones);
      }

      function updateHud(summary, priceText) {
        var prefix = summary || 'Đang đồng bộ cấu trúc...';
        var suffix = priceText ? (' • Giá: ' + priceText) : '';
        if (hudTextEl) {
          hudTextEl.textContent = prefix + suffix;
        }
      }

      function formatClockFromDisplaySec(displaySec) {
        var sec = (typeof displaySec === 'number' && isFinite(displaySec) && displaySec > 0)
          ? Math.floor(displaySec)
          : (Math.floor(Date.now() / 1000) + 25200);
        var d = new Date(sec * 1000);
        var hh = String(d.getUTCHours()).padStart(2, '0');
        var mm = String(d.getUTCMinutes()).padStart(2, '0');
        var ss = String(d.getUTCSeconds()).padStart(2, '0');
        return hh + ':' + mm + ':' + ss;
      }

      function flashLiveTickBadge(displaySec) {
        if (!liveTickBadgeEl) return;
        liveTickBadgeEl.textContent = '● LIVE ' + formatClockFromDisplaySec(displaySec);
        liveTickBadgeEl.classList.add('tick-flash');
        if (state.tickFlashTimer) {
          window.clearTimeout(state.tickFlashTimer);
        }
        state.tickFlashTimer = window.setTimeout(function() {
          if (liveTickBadgeEl) {
            liveTickBadgeEl.classList.remove('tick-flash');
          }
        }, 280);
      }

      function updateLivePriceLine(price, prevPrice) {
        if (typeof price !== 'number' || !isFinite(price) || price <= 0) return;
        var lineColor = (prevPrice > 0 && price < prevPrice) ? '#F6465D' : '#0ECB81';
        try {
          if (!state.livePriceLine) {
            state.livePriceLine = candleSeries.createPriceLine({
              price: price,
              color: lineColor,
              lineWidth: 1,
              lineStyle: resolveLineStyle('dotted'),
              axisLabelVisible: true,
              title: 'LIVE'
            });
          } else {
            state.livePriceLine.applyOptions({
              price: price,
              color: lineColor
            });
          }
        } catch (err) {
          console.warn('updateLivePriceLine warning', err);
        }
      }

      function clearLivePriceLine() {
        if (!state.livePriceLine) return;
        try {
          candleSeries.removePriceLine(state.livePriceLine);
        } catch (err) {
          console.warn('clearLivePriceLine warning', err);
        }
        state.livePriceLine = null;
      }

      function inferTimeframeSec(candles, explicitTfSec) {
        if (typeof explicitTfSec === 'number' && isFinite(explicitTfSec) && explicitTfSec >= 60) {
          return Math.floor(explicitTfSec);
        }
        if (Array.isArray(candles) && candles.length >= 2) {
          var diff = candles[candles.length - 1].time - candles[candles.length - 2].time;
          if (isFinite(diff) && diff >= 60) {
            return Math.floor(diff);
          }
        }
        return state.timeframeSec || 0;
      }

      function syncLayerVisibilities() {
        ema200Series.applyOptions({ visible: state.showEmaSt });
        ema50Series.applyOptions({ visible: state.showEmaSt });
        ema21Series.applyOptions({ visible: state.showEmaSt });
        supertrendSeries.applyOptions({ visible: state.showEmaSt });
        swingZigZagSeries.applyOptions({ visible: state.showSwings });
        candleSeries.setMarkers(state.showSwings ? state.markers : []);
        rebuildPriceLines();
        scheduleDrawZones();
      }

      function bindPillToggle(id, propName) {
        var el = document.getElementById(id);
        if (!el) return;
        el.addEventListener('click', function(ev) {
          ev.stopPropagation();
          state[propName] = !state[propName];
          if (state[propName]) {
            el.classList.remove('off');
          } else {
            el.classList.add('off');
          }
          syncLayerVisibilities();
        });
      }

      bindPillToggle('pillEmaSt', 'showEmaSt');
      bindPillToggle('pillSwings', 'showSwings');
      bindPillToggle('pillZones', 'showZones');
      bindPillToggle('pillLines', 'showLines');

      chart.timeScale().subscribeVisibleLogicalRangeChange(function() {
        scheduleDrawZones();
      });

      if (typeof ResizeObserver !== 'undefined') {
        var ro = new ResizeObserver(function(entries) {
          if (!entries || !entries.length) return;
          var w = rootEl.clientWidth;
          var h = rootEl.clientHeight;
          if (w > 0 && h > 0) {
            chart.applyOptions({ width: w, height: h });
            scheduleDrawZones();
          }
        });
        ro.observe(rootEl);
      } else {
        window.addEventListener('resize', function() {
          var w = rootEl.clientWidth;
          var h = rootEl.clientHeight;
          if (w > 0 && h > 0) {
            chart.applyOptions({ width: w, height: h });
            scheduleDrawZones();
          }
        });
      }

      function applyNormalizedLiveTick(tick) {
        if (!tick) return;
        if (!state.hasInitialData) {
          state.pendingLiveTick = tick;
          return;
        }
        if (tick.chartKey && state.lastFitKey && tick.chartKey !== state.lastFitKey) {
          return;
        }

        var price = (typeof tick.livePrice === 'number' && isFinite(tick.livePrice) && tick.livePrice > 0)
          ? tick.livePrice
          : ((tick.lastBar && typeof tick.lastBar.close === 'number' && isFinite(tick.lastBar.close)) ? tick.lastBar.close : 0);
        var tfSec = (typeof tick.timeframeSec === 'number' && isFinite(tick.timeframeSec) && tick.timeframeSec >= 60)
          ? Math.floor(tick.timeframeSec)
          : state.timeframeSec;
        var nowSec = (typeof tick.nowSec === 'number' && isFinite(tick.nowSec) && tick.nowSec > 0)
          ? Math.floor(tick.nowSec)
          : (Math.floor(Date.now() / 1000) + 25200);

        if (price > 0 && state.lastBar) {
          if (tick.lastBar && typeof tick.lastBar.time === 'number' && tick.lastBar.time > state.lastBar.time) {
            var incomingNext = {
              time: tick.lastBar.time,
              open: tick.lastBar.open,
              high: Math.max(tick.lastBar.high, price),
              low: Math.min(tick.lastBar.low, price),
              close: price
            };
            candleSeries.update(incomingNext);
            state.lastBar = incomingNext;
            state.lastBarTime = incomingNext.time;
          } else {
            var rolledOver = false;
            if (tfSec >= 60) {
              var utcNowSec = nowSec - 25200;
              var barTime = Math.floor(utcNowSec / tfSec) * tfSec + 25200;
              if (barTime > state.lastBar.time && (barTime - state.lastBar.time) <= tfSec * 4) {
                var freshBar = {
                  time: barTime,
                  open: state.lastBar.close,
                  high: Math.max(state.lastBar.close, price),
                  low: Math.min(state.lastBar.close, price),
                  close: price
                };
                candleSeries.update(freshBar);
                state.lastBar = freshBar;
                state.lastBarTime = barTime;
                rolledOver = true;
              }
            }
            if (!rolledOver) {
              var baseBar = (tick.lastBar && typeof tick.lastBar.time === 'number' && tick.lastBar.time === state.lastBar.time)
                ? tick.lastBar
                : state.lastBar;
              var updatedBar = {
                time: baseBar.time,
                open: baseBar.open,
                high: Math.max(baseBar.high, price),
                low: Math.min(baseBar.low, price),
                close: price
              };
              candleSeries.update(updatedBar);
              state.lastBar = updatedBar;
              state.lastBarTime = updatedBar.time;
            }
          }
          updateLivePriceLine(price, state.lastPrice);
          state.lastPrice = price;
        } else if (tick.lastBar && typeof tick.lastBar.time === 'number' && tick.lastBar.time >= state.lastBarTime) {
          candleSeries.update(tick.lastBar);
          state.lastBar = Object.assign({}, tick.lastBar);
          state.lastBarTime = tick.lastBar.time;
          if (tick.lastBar.close > 0) {
            updateLivePriceLine(tick.lastBar.close, state.lastPrice);
            state.lastPrice = tick.lastBar.close;
          }
        }

        if (Array.isArray(tick.priceLines)) {
          state.priceLinesData = tick.priceLines;
          rebuildPriceLines();
        }
        if (tick.hudSummary || tick.livePriceText) {
          updateHud(tick.hudSummary, tick.livePriceText);
        }
        flashLiveTickBadge(nowSec);
        scheduleDrawZones();
      }

      window.quantSetFullData = function(rawPayload) {
        try {
          var payload = (typeof rawPayload === 'string') ? JSON.parse(rawPayload) : rawPayload;
          if (!payload) return;

          if (typeof payload.pricePrecision === 'number' && typeof payload.minMove === 'number') {
            applyPriceFormat(payload.pricePrecision, payload.minMove);
          }

          var candles = Array.isArray(payload.candles) ? payload.candles : [];
          var incomingKey = (typeof payload.chartKey === 'string') ? payload.chartKey : '';
          var keyChanged = Boolean(incomingKey && incomingKey !== state.lastFitKey);
          if (keyChanged || candles.length === 0) {
            clearLivePriceLine();
            state.lastPrice = 0;
            if (candles.length === 0 || (state.lastFitKey && keyChanged)) {
              state.pendingLiveTick = null;
            }
          }
          candleSeries.setData(candles);
          state.timeframeSec = inferTimeframeSec(candles, payload.timeframeSec);
          if (candles.length > 0) {
            var tail = candles[candles.length - 1];
            state.firstBarTime = candles[0].time;
            state.lastBarTime = tail.time;
            state.lastBar = Object.assign({}, tail);
            state.hasInitialData = true;
            var initPrice = (typeof payload.livePrice === 'number' && isFinite(payload.livePrice) && payload.livePrice > 0)
              ? payload.livePrice
              : tail.close;
            updateLivePriceLine(initPrice, state.lastPrice);
            state.lastPrice = initPrice;
          } else {
            state.hasInitialData = false;
            state.lastBarTime = 0;
            state.lastBar = null;
            if (keyChanged) {
              state.lastFitKey = '';
            }
          }

          ema21Series.setData(Array.isArray(payload.ema21) ? payload.ema21 : []);
          ema50Series.setData(Array.isArray(payload.ema50) ? payload.ema50 : []);
          ema200Series.setData(Array.isArray(payload.ema200) ? payload.ema200 : []);
          supertrendSeries.setData(Array.isArray(payload.supertrend) ? payload.supertrend : []);
          swingZigZagSeries.setData(Array.isArray(payload.swingZigZag) ? payload.swingZigZag : []);

          state.markers = Array.isArray(payload.markers) ? payload.markers : [];
          candleSeries.setMarkers(state.showSwings ? state.markers : []);

          state.zones = Array.isArray(payload.zones) ? payload.zones : [];
          state.priceLinesData = Array.isArray(payload.priceLines) ? payload.priceLines : [];
          rebuildPriceLines();
          updateHud(payload.hudSummary, payload.livePriceText);
          if (candles.length > 0) {
            flashLiveTickBadge(payload.nowSec);
          }

          if (candles.length > 0 && incomingKey && incomingKey !== state.lastFitKey) {
            state.lastFitKey = incomingKey;
            chart.timeScale().fitContent();
          }

          if (state.hasInitialData && state.pendingLiveTick) {
            var buffered = state.pendingLiveTick;
            state.pendingLiveTick = null;
            var bufferedKeyOk = (!buffered.chartKey || !incomingKey || buffered.chartKey === incomingKey);
            var bufferedFreshOk = (!payload.nowSec || (typeof buffered.nowSec === 'number' && buffered.nowSec >= payload.nowSec));
            if (bufferedKeyOk && bufferedFreshOk) {
              applyNormalizedLiveTick(buffered);
            } else {
              scheduleDrawZones();
            }
          } else {
            scheduleDrawZones();
          }
        } catch (err) {
          console.error('quantSetFullData failed', err);
        }
      };

      window.quantRenderChart = window.quantSetFullData;

      window.quantUpdateLiveTick = function(rawTickOrPrice, nowSecArg, timeframeSecArg) {
        try {
          var tick = null;
          if (typeof rawTickOrPrice === 'number') {
            if (!isFinite(rawTickOrPrice) || rawTickOrPrice <= 0) return;
            tick = {
              livePrice: rawTickOrPrice,
              nowSec: (typeof nowSecArg === 'number' && isFinite(nowSecArg) && nowSecArg > 0) ? nowSecArg : 0,
              timeframeSec: (typeof timeframeSecArg === 'number' && isFinite(timeframeSecArg) && timeframeSecArg > 0) ? timeframeSecArg : 0
            };
          } else if (typeof rawTickOrPrice === 'string') {
            var trimmed = rawTickOrPrice.trim();
            var asNum = Number(trimmed);
            if (trimmed !== '' && !trimmed.startsWith('{') && isFinite(asNum) && asNum > 0) {
              tick = {
                livePrice: asNum,
                nowSec: (typeof nowSecArg === 'number' && isFinite(nowSecArg) && nowSecArg > 0) ? nowSecArg : 0,
                timeframeSec: (typeof timeframeSecArg === 'number' && isFinite(timeframeSecArg) && timeframeSecArg > 0) ? timeframeSecArg : 0
              };
            } else {
              tick = JSON.parse(trimmed);
            }
          } else if (rawTickOrPrice && typeof rawTickOrPrice === 'object') {
            tick = rawTickOrPrice;
          }
          if (!tick) return;
          applyNormalizedLiveTick(tick);
        } catch (err) {
          console.error('quantUpdateLiveTick failed', err);
        }
      };
      $inlineBootstrap
    })();
  </script>
</body>
</html>
        """.trimIndent()
    }
}
