/**
 * QuantChart - Dual-mode interactive chart module for Binance Quant Terminal
 *
 * Modes:
 *  - 'tradingview' (default): TradingView Advanced Real-Time Chart widget
 *    (s3.tradingview.com/external-embedding/embed-widget-advanced-chart.js)
 *    with drawing toolbar, top toolbar, dark theme, Vietnamese locale, Asia/Ho_Chi_Minh timezone,
 *    and synced built-in studies (EMA 21/50/200, Supertrend, VWAP, RSI, MACD).
 *  - 'quant': TradingView Lightweight Charts v4.2.0 with live Binance WebSocket candles,
 *    EMA 21/50/200 overlays, volume histogram, active position & bot plan Entry/Pullback/SL/TP1-3 lines,
 *    interactive zoom/pan/crosshair HUD, Fit/Reset button, and ResizeObserver auto-resize.
 *
 * Exposes global API: window.QuantChart
 */
(function (global) {
    'use strict';

    const STORAGE_KEY = 'quant_chart_mode';
    const DEFAULT_MODE = 'tradingview';
    const TV_EMBED_SCRIPT_URL = 'https://s3.tradingview.com/external-embedding/embed-widget-advanced-chart.js';

    const TF_TO_TV = {
        '1m': '1',
        '3m': '3',
        '5m': '5',
        '15m': '15',
        '30m': '30',
        '1h': '60',
        '2h': '120',
        '4h': '240',
        '6h': '360',
        '8h': '480',
        '12h': '720',
        '1d': 'D',
        '3d': '3D',
        '1w': 'W',
        '1M': 'M'
    };

    const state = {
        initialized: false,
        mode: DEFAULT_MODE,
        symbol: 'BTC/USDT',
        timeframe: '4h',
        marketMode: 'FUTURES',
        symbolConfirmed: false,

        // Fullscreen ("Toàn Web") state
        isFullscreen: false,

        // TradingView widget tracking
        renderedTvKey: null,
        tvInitTimer: null,

        // LightweightCharts objects
        lwChart: null,
        candleSeries: null,
        volumeSeries: null,
        ema21Series: null,
        ema50Series: null,
        ema200Series: null,
        priceLines: [],
        resizeObserver: null,
        quantFittedOnce: false,

        // Cached data for re-sync / crosshair fallback / strip fallback
        lastCandleTime: 0,
        lastEmaTimes: { ema21: 0, ema50: 0, ema200: 0 },
        lastBar: null,
        lastEmaValues: { ema21: null, ema50: null, ema200: null },
        candleByTime: new Map(),
        emaByTime: new Map(),
        lastRec: null,
        lastBotState: null,
        lastActiveSymbol: null
    };

    // -------------------------------------------------------------------------
    // Helpers (SSOT delegates to UIHelpers & AppState)
    // -------------------------------------------------------------------------
    const PRICE_LINE_MERGE_PCT = 0.0012; // 0.12% anti-overlap proximity threshold

    function formatPrice(p) {
        return global.UIHelpers.formatSmartPrice(p);
    }

    function getPrecisionForPrice(p, sym) {
        const cleanSym = String(sym || state.symbol || '').toUpperCase();
        if (cleanSym === 'XAG/USD' || cleanSym.endsWith('/JPY')) {
            return { precision: 3, minMove: 0.001 };
        }
        if (/^(EUR|GBP|AUD|NZD)\/USD$|^USD\/(CAD|CHF)$/.test(cleanSym)) {
            return { precision: 5, minMove: 0.00001 };
        }
        const abs = Math.abs(Number(p) || 0);
        if (abs >= 100) return { precision: 2, minMove: 0.01 };
        if (abs >= 1) return { precision: 4, minMove: 0.0001 };
        if (abs >= 0.01) return { precision: 5, minMove: 0.00001 };
        if (abs > 0) return { precision: 7, minMove: 0.0000001 };
        return { precision: 2, minMove: 0.01 };
    }

    function readSavedMode() {
        try {
            const saved = global.localStorage.getItem(STORAGE_KEY);
            if (saved === 'tradingview' || saved === 'quant') return saved;
        } catch (e) {}
        return DEFAULT_MODE;
    }

    function saveMode(mode) {
        try {
            global.localStorage.setItem(STORAGE_KEY, mode);
        } catch (e) {}
    }

    const MT5_TV_SYMBOL_MAP = {
        'XAU/USD': 'OANDA:XAUUSD',
        'XAUUSD': 'OANDA:XAUUSD',
        'XAG/USD': 'OANDA:XAGUSD',
        'XAGUSD': 'OANDA:XAGUSD',
        'WTI/USD': 'TVC:USOIL',
        'WTIUSD': 'TVC:USOIL',
        'USOIL': 'TVC:USOIL',
        'EUR/USD': 'FX:EURUSD',
        'EURUSD': 'FX:EURUSD',
        'GBP/USD': 'FX:GBPUSD',
        'GBPUSD': 'FX:GBPUSD',
        'USD/JPY': 'FX:USDJPY',
        'USDJPY': 'FX:USDJPY',
        'AUD/USD': 'FX:AUDUSD',
        'AUDUSD': 'FX:AUDUSD',
        'USD/CAD': 'FX:USDCAD',
        'USDCAD': 'FX:USDCAD',
        'USD/CHF': 'FX:USDCHF',
        'USDCHF': 'FX:USDCHF',
        'NZD/USD': 'FX:NZDUSD',
        'NZDUSD': 'FX:NZDUSD',
        'EUR/JPY': 'FX:EURJPY',
        'EURJPY': 'FX:EURJPY',
        'GBP/JPY': 'FX:GBPJPY',
        'GBPJPY': 'FX:GBPJPY',
        'US30': 'TVC:DJI',
        'US30/USD': 'TVC:DJI',
        'NAS100': 'NASDAQ:NDX',
        'NAS100/USD': 'NASDAQ:NDX',
        'USTEC': 'NASDAQ:NDX',
        'USTEC/USD': 'NASDAQ:NDX',
        'SPX500': 'FOREXCOM:SPXUSD',
        'SPX500/USD': 'FOREXCOM:SPXUSD',
        'US500': 'FOREXCOM:SPXUSD',
        'US500/USD': 'FOREXCOM:SPXUSD',
        'BTC/USD': 'COINBASE:BTCUSD',
        'BTCUSD': 'COINBASE:BTCUSD',
        'ETH/USD': 'COINBASE:ETHUSD',
        'ETHUSD': 'COINBASE:ETHUSD',
        'SOL/USD': 'COINBASE:SOLUSD',
        'SOLUSD': 'COINBASE:SOLUSD',
        'BNB/USD': 'BINANCE:BNBUSDT',
        'BNBUSD': 'BINANCE:BNBUSDT'
    };

    const CRYPTO_TV_PREFIX = {
        BINANCE: 'BINANCE',
        BYBIT: 'BYBIT',
        OKX: 'OKX',
        BITGET: 'BITGET'
    };

    function resolveTradingViewSymbol(symbol, platform, marketMode) {
        if (!symbol) return 'BINANCE:BTCUSDT';
        const clean = String(symbol).trim().toUpperCase().replace(/[^A-Z0-9/:]/g, '');
        if (!clean) return 'BINANCE:BTCUSDT';
        if (clean.includes(':')) return clean;

        const noSlash = clean.replace('/', '');
        if (MT5_TV_SYMBOL_MAP[clean]) return MT5_TV_SYMBOL_MAP[clean];
        if (MT5_TV_SYMBOL_MAP[noSlash]) return MT5_TV_SYMBOL_MAP[noSlash];

        const activePlat = String(
            platform ||
            (global.AppState && global.AppState.state && global.AppState.state.activePlatform) ||
            'BINANCE'
        ).toUpperCase();

        if ((activePlat === 'MT5' || (clean.endsWith('/USD') && !clean.endsWith('/USDT'))) && noSlash.length === 6) {
            return 'FX:' + noSlash;
        }

        const base = clean.includes('/')
            ? clean.split('/')[0]
            : (clean.endsWith('USDT') ? clean.slice(0, -4) : (clean.endsWith('USD') ? clean.slice(0, -3) : clean));
        const prefix = CRYPTO_TV_PREFIX[activePlat] || 'BINANCE';
        return `${prefix}:${base || 'BTC'}USDT`;
    }

    function mapSymbolToTV(symbol) {
        return resolveTradingViewSymbol(symbol, null, state.marketMode);
    }

    function mapTimeframeToTV(tf) {
        const key = String(tf || '4h').trim();
        return TF_TO_TV[key] || TF_TO_TV[key.toLowerCase()] || '240';
    }

    function setElText(id, text, color) {
        const el = document.getElementById(id);
        if (!el) return;
        el.textContent = text;
        if (color !== undefined) {
            el.style.color = color;
        }
    }

    // -------------------------------------------------------------------------
    // TradingView Advanced Real-Time Chart Widget
    // -------------------------------------------------------------------------
    function buildTradingViewConfig(tvSymbol, tvInterval) {
        return {
            autosize: true,
            symbol: tvSymbol,
            interval: tvInterval,
            timezone: 'Asia/Ho_Chi_Minh',
            theme: 'dark',
            style: '1',
            locale: 'vi_VN',
            backgroundColor: '#151924',
            gridColor: 'rgba(38, 44, 58, 0.55)',
            allow_symbol_change: true,
            hide_top_toolbar: false,
            hide_side_toolbar: false,
            hide_legend: false,
            withdateranges: true,
            save_image: true,
            calendar: false,
            support_host: 'https://www.tradingview.com',
            studies: [
                'STD;EMA',
                'STD;Supertrend',
                'STD;VWAP',
                'STD;RSI',
                'STD;MACD'
            ]
        };
    }

    function clearTvInitTimer() {
        if (state.tvInitTimer) {
            clearTimeout(state.tvInitTimer);
            state.tvInitTimer = null;
        }
    }

    function mountTradingView(force) {
        const container = document.getElementById('tv-chart-container');
        if (!container) return;

        const tvSymbol = mapSymbolToTV(state.symbol);
        const tvInterval = mapTimeframeToTV(state.timeframe);
        const nextKey = tvSymbol + '|' + tvInterval;

        updateToolbarMeta(tvSymbol);

        if (!force && state.renderedTvKey === nextKey && container.childElementCount > 0) {
            return;
        }

        clearTvInitTimer();

        const cfg = buildTradingViewConfig(tvSymbol, tvInterval);

        // Official TradingView Advanced Real-Time Chart dynamic embed
        const wrapper = document.createElement('div');
        wrapper.className = 'tradingview-widget-container';
        wrapper.style.width = '100%';
        wrapper.style.height = '100%';

        const widgetDiv = document.createElement('div');
        widgetDiv.className = 'tradingview-widget-container__widget';
        widgetDiv.style.width = '100%';
        widgetDiv.style.height = '100%';
        wrapper.appendChild(widgetDiv);

        const script = document.createElement('script');
        script.type = 'text/javascript';
        script.src = TV_EMBED_SCRIPT_URL;
        script.async = true;
        script.textContent = JSON.stringify(cfg);
        script.onerror = function () {
            container.innerHTML =
                '<div class="tv-status-box">' +
                '<div class="tv-status-title">Không thể tải TradingView Widget (kiểm tra kết nối mạng)</div>' +
                '<div class="tv-status-sub">Bạn vẫn có thể xem nến Live & vạch SL/TP trực tiếp ở chế độ Quant Overlay.</div>' +
                '<button type="button" class="btn-primary" style="margin-top:10px;" onclick="window.QuantChart.switchMode(\'quant\')">Chuyển sang Quant Overlay</button>' +
                '</div>';
        };
        wrapper.appendChild(script);

        container.innerHTML = '';
        container.appendChild(wrapper);
        state.renderedTvKey = nextKey;
    }

    // -------------------------------------------------------------------------
    // Lightweight Charts (Quant Overlay)
    // -------------------------------------------------------------------------
    function createQuantChart() {
        const container = document.getElementById('chart-container');
        if (!container || state.lwChart) return;
        if (!global.LightweightCharts || typeof global.LightweightCharts.createChart !== 'function') {
            console.error('[QuantChart] LightweightCharts library not loaded.');
            return;
        }

        const viewport = document.getElementById('chart-viewport');
        const initWidth = Math.max(container.clientWidth || (viewport ? viewport.clientWidth : 600), 300);
        const initHeight = Math.max(container.clientHeight || (viewport ? viewport.clientHeight : 500), 360);

        const lwChart = global.LightweightCharts.createChart(container, {
            width: initWidth,
            height: initHeight,
            layout: {
                background: { type: 'solid', color: '#151924' },
                textColor: '#94a3b8'
            },
            grid: {
                vertLines: { color: '#1e2433' },
                horzLines: { color: '#1e2433' }
            },
            crosshair: {
                mode: global.LightweightCharts.CrosshairMode.Normal,
                vertLine: {
                    color: '#475569',
                    width: 1,
                    style: 2,
                    labelBackgroundColor: '#1e293b'
                },
                horzLine: {
                    color: '#475569',
                    width: 1,
                    style: 2,
                    labelBackgroundColor: '#1e293b'
                }
            },
            rightPriceScale: {
                borderColor: '#262c3a',
                scaleMargins: { top: 0.08, bottom: 0.16 }
            },
            timeScale: {
                borderColor: '#262c3a',
                timeVisible: true,
                secondsVisible: false,
                rightOffset: 8,
                barSpacing: 8
            },
            handleScroll: {
                mouseWheel: true,
                pressedMouseMove: true,
                horzTouchDrag: true,
                vertTouchDrag: true
            },
            handleScale: {
                axisPressedMouseMove: { time: true, price: true },
                axisDoubleClickReset: { time: true, price: true },
                mouseWheel: true,
                pinch: true
            }
        });

        const volumeSeries = lwChart.addHistogramSeries({
            priceFormat: { type: 'volume' },
            priceScaleId: 'vol',
            lastValueVisible: false,
            priceLineVisible: false
        });
        lwChart.priceScale('vol').applyOptions({
            scaleMargins: { top: 0.84, bottom: 0 }
        });

        const candleSeries = lwChart.addCandlestickSeries({
            upColor: '#0ecb81',
            downColor: '#f6465d',
            borderVisible: false,
            wickUpColor: '#0ecb81',
            wickDownColor: '#f6465d'
        });

        const ema21Series = lwChart.addLineSeries({
            color: '#00e5ff',
            lineWidth: 1,
            title: 'EMA 21',
            priceLineVisible: false
        });
        const ema50Series = lwChart.addLineSeries({
            color: '#f0b90b',
            lineWidth: 2,
            title: 'EMA 50',
            priceLineVisible: false
        });
        const ema200Series = lwChart.addLineSeries({
            color: '#3b82f6',
            lineWidth: 2,
            title: 'EMA 200',
            priceLineVisible: false
        });

        state.lwChart = lwChart;
        state.volumeSeries = volumeSeries;
        state.candleSeries = candleSeries;
        state.ema21Series = ema21Series;
        state.ema50Series = ema50Series;
        state.ema200Series = ema200Series;

        // Crosshair HUD readout
        lwChart.subscribeCrosshairMove(function (param) {
            if (!param || !param.time || !param.seriesData) {
                renderQuantLegend(state.lastBar, state.lastEmaValues);
                return;
            }
            const bar = param.seriesData.get(candleSeries) || state.candleByTime.get(param.time);
            const e21 = param.seriesData.get(ema21Series);
            const e50 = param.seriesData.get(ema50Series);
            const e200 = param.seriesData.get(ema200Series);
            const cachedEma = state.emaByTime.get(param.time) || {};

            renderQuantLegend(bar || state.lastBar, {
                ema21: e21 && e21.value !== undefined ? e21.value : cachedEma.ema21,
                ema50: e50 && e50.value !== undefined ? e50.value : cachedEma.ema50,
                ema200: e200 && e200.value !== undefined ? e200.value : cachedEma.ema200
            });
        });

        // ResizeObserver for responsive container & tab visibility transitions
        if (typeof global.ResizeObserver === 'function') {
            const target = viewport || container;
            state.resizeObserver = new global.ResizeObserver(function () {
                resizeQuantChart();
            });
            state.resizeObserver.observe(target);
        } else {
            global.addEventListener('resize', resizeQuantChart);
        }
    }

    function resizeQuantChart() {
        if (!state.lwChart) return;
        const container = document.getElementById('chart-container');
        const viewport = document.getElementById('chart-viewport');
        if (!container) return;
        const w = container.clientWidth || (viewport ? viewport.clientWidth : 0);
        const h = container.clientHeight || (viewport ? viewport.clientHeight : 0);
        if (w > 0 && h > 0) {
            state.lwChart.applyOptions({ width: w, height: h });
        }
    }

    function resetQuantSeriesData() {
        state.lastCandleTime = 0;
        state.lastEmaTimes = { ema21: 0, ema50: 0, ema200: 0 };
        state.lastBar = null;
        state.lastEmaValues = { ema21: null, ema50: null, ema200: null };
        state.candleByTime.clear();
        state.emaByTime.clear();
        state.quantFittedOnce = false;
        clearPriceLines();
        if (state.candleSeries) {
            try { state.candleSeries.setData([]); } catch (e) {}
            try { state.volumeSeries.setData([]); } catch (e) {}
            try { state.ema21Series.setData([]); } catch (e) {}
            try { state.ema50Series.setData([]); } catch (e) {}
            try { state.ema200Series.setData([]); } catch (e) {}
        }
        renderQuantLegend(null, null);
    }

    function renderQuantLegend(bar, emas) {
        const el = document.getElementById('quant-crosshair-legend');
        if (!el) return;
        if (!bar) {
            el.innerHTML = '';
            return;
        }
        const isUp = Number(bar.close) >= Number(bar.open);
        const cColor = isUp ? '#0ecb81' : '#f6465d';
        const parts = [
            '<span>O <b style="color:' + cColor + '">' + formatPrice(bar.open) + '</b></span>',
            '<span>H <b style="color:' + cColor + '">' + formatPrice(bar.high) + '</b></span>',
            '<span>L <b style="color:' + cColor + '">' + formatPrice(bar.low) + '</b></span>',
            '<span>C <b style="color:' + cColor + '">' + formatPrice(bar.close) + '</b></span>'
        ];
        if (emas) {
            if (emas.ema21 !== null && emas.ema21 !== undefined) {
                parts.push('<span style="color:#00e5ff;">EMA21 <b>' + formatPrice(emas.ema21) + '</b></span>');
            }
            if (emas.ema50 !== null && emas.ema50 !== undefined) {
                parts.push('<span style="color:#f0b90b;">EMA50 <b>' + formatPrice(emas.ema50) + '</b></span>');
            }
            if (emas.ema200 !== null && emas.ema200 !== undefined) {
                parts.push('<span style="color:#60a5fa;">EMA200 <b>' + formatPrice(emas.ema200) + '</b></span>');
            }
        }
        el.innerHTML = parts.join('');
    }

    function clearPriceLines() {
        if (!state.candleSeries) {
            state.priceLines = [];
            return;
        }
        for (let i = 0; i < state.priceLines.length; i++) {
            try {
                state.candleSeries.removePriceLine(state.priceLines[i]);
            } catch (e) {}
        }
        state.priceLines = [];
    }

    function addPriceLine(price, color, lineWidth, lineStyle, title) {
        if (!state.candleSeries) return;
        const num = Number(price);
        if (!Number.isFinite(num) || num <= 0) return;
        try {
            const line = state.candleSeries.createPriceLine({
                price: num,
                color: color,
                lineWidth: lineWidth,
                lineStyle: lineStyle,
                axisLabelVisible: true,
                title: title
            });
            state.priceLines.push(line);
        } catch (e) {}
    }

    function pushPriceLineCandidate(accepted, candidate) {
        const num = Number(candidate.price);
        if (!Number.isFinite(num) || num <= 0) return;

        for (let i = 0; i < accepted.length; i++) {
            const existing = accepted[i];
            const denom = Math.max(existing.price, num);
            if (denom > 0 && (Math.abs(existing.price - num) / denom) < PRICE_LINE_MERGE_PCT) {
                const tag = String(candidate.shortTag || '').trim();
                if (tag && !existing.mergedTags.includes(tag) && !existing.title.includes(tag)) {
                    existing.mergedTags.push(tag);
                }
                return;
            }
        }

        accepted.push({
            price: num,
            color: candidate.color,
            lineWidth: candidate.lineWidth,
            lineStyle: candidate.lineStyle,
            title: candidate.title,
            mergedTags: []
        });
    }

    // -------------------------------------------------------------------------
    // Toolbar & Bot Plan Strip UI Updates
    // -------------------------------------------------------------------------
    function updateToolbarMeta(tvSymbol) {
        const badge = document.getElementById('chart-tv-badge');
        if (badge) {
            const symLabel = tvSymbol || mapSymbolToTV(state.symbol);
            badge.textContent = symLabel + ' • ' + String(state.timeframe || '4h').toUpperCase();
        }
    }

    function updateFooterNotes() {
        const srcEl = document.getElementById('chart-source-note');
        const legEl = document.getElementById('chart-legend-note');
        if (state.mode === 'tradingview') {
            if (srcEl) {
                srcEl.innerHTML =
                    'Biểu đồ tương tác: <strong>TradingView Advanced Real-Time</strong> (Công cụ vẽ, phóng to/thu nhỏ, thanh chỉ báo đầy đủ)';
            }
            if (legEl) {
                legEl.textContent = 'Chỉ báo: EMA • Supertrend • VWAP • RSI • MACD (EMA 21/50/200 đồng bộ trên dải & Quant Overlay)';
            }
        } else {
            const isMt5 = Boolean(global.AppState && global.AppState.state && global.AppState.state.activePlatform === 'MT5');
            if (srcEl) {
                srcEl.innerHTML = isMt5
                    ? 'Nguồn dữ liệu: <strong>MetaTrader 5 Live Feed (IPC / 1s Poll)</strong> • Cuộn để zoom, kéo để di chuyển'
                    : 'Nguồn dữ liệu: <strong>Binance Mainnet Live (@kline + @aggTrade 250ms)</strong> • Cuộn để zoom, kéo để di chuyển';
            }
            if (legEl) {
                legEl.textContent = 'EMA21 (Xanh Ngọc) | EMA50 (Vàng) | EMA200 (Xanh Dương) | Vạch Entry / Pullback / SL / TP1-3';
            }
        }
    }

    function getOpenPositionsForSymbol(botState, sym) {
        return global.AppState.getOpenPositionsForSymbol(sym, botState);
    }

    function syncFullscreenButtonUI() {
        const fsBtn = document.getElementById('btn-chart-fullscreen');
        if (!fsBtn) return;
        const active = Boolean(state.isFullscreen);
        fsBtn.classList.toggle('active', active);
        fsBtn.setAttribute('aria-pressed', active ? 'true' : 'false');
        fsBtn.textContent = active ? '⤡ Thu Nhỏ' : '⛶ Toàn Màn Hình';
        fsBtn.title = active
            ? 'Thu nhỏ biểu đồ về chế độ thường (Esc để thoát)'
            : 'Mở rộng biểu đồ toàn màn hình web (Esc để thoát)';
    }

    function updateBotPlanStrip(rec, botState, activeSymbol) {
        const sym = activeSymbol || state.symbol;
        const recMatches = Boolean(rec && (!rec.symbol || !sym || rec.symbol === sym));
        const validRec = recMatches ? rec : null;

        // 1. Indicators row (prefer matching rec values, fallback to latest candle EMAs)
        const ema21Val = (validRec && validRec.ema_21 !== undefined && validRec.ema_21 !== null) ? validRec.ema_21 : state.lastEmaValues.ema21;
        const ema50Val = (validRec && validRec.ema_50 !== undefined && validRec.ema_50 !== null) ? validRec.ema_50 : state.lastEmaValues.ema50;
        const ema200Val = (validRec && validRec.ema_200 !== undefined && validRec.ema_200 !== null) ? validRec.ema_200 : state.lastEmaValues.ema200;

        setElText('bps-ema21', formatPrice(ema21Val), '#00e5ff');
        setElText('bps-ema50', formatPrice(ema50Val), '#f0b90b');
        setElText('bps-ema200', formatPrice(ema200Val), '#60a5fa');

        if (validRec && validRec.supertrend_line !== undefined && validRec.supertrend_line !== null) {
            const isBull = validRec.supertrend_dir === 'BULLISH';
            setElText(
                'bps-supertrend',
                (isBull ? '▲ ' : '▼ ') + formatPrice(validRec.supertrend_line),
                isBull ? 'var(--green)' : 'var(--red)'
            );
        } else {
            setElText('bps-supertrend', '--', 'var(--muted)');
        }

        setElText('bps-vwap', validRec && validRec.vwap !== undefined ? formatPrice(validRec.vwap) : '--', '#c084fc');

        // 2. Plan / Active Position levels row
        const symPositions = getOpenPositionsForSymbol(botState, sym);
        const modeTagEl = document.getElementById('bps-mode-tag');

        if (symPositions.length > 0) {
            const primaryPos = symPositions[0];
            const isLong = primaryPos.side === 'LONG';
            if (modeTagEl) {
                modeTagEl.textContent = symPositions.length > 1
                    ? ('VỊ THẾ ' + primaryPos.side + ' (' + symPositions.length + ' lệnh)')
                    : ('VỊ THẾ ' + primaryPos.side);
                modeTagEl.className = 'bps-badge ' + (isLong ? 'bps-badge-long' : 'bps-badge-short');
            }
            setElText('bps-entry-label', 'Entry');
            setElText('bps-entry', formatPrice(primaryPos.entry_price), '#f0b90b');
            setElText('bps-pullback', validRec && validRec.pullback_entry ? formatPrice(validRec.pullback_entry) : '--', '#00e5ff');

            const slText = formatPrice(primaryPos.stop_loss) + (primaryPos.breakeven_activated ? ' 🛡️' : '');
            setElText('bps-sl', slText, primaryPos.breakeven_activated ? '#f0b90b' : 'var(--red)');

            const tp1Val = primaryPos.tp1_price || (validRec ? validRec.tp1_price : null);
            const tp2Val = primaryPos.take_profit || (validRec ? validRec.tp2_price : null);
            const tp3Val = primaryPos.tp3_price || (validRec ? validRec.tp3_price : null);
            setElText('bps-tp1', formatPrice(tp1Val), 'var(--green)');
            setElText('bps-tp2', formatPrice(tp2Val), 'var(--green)');
            setElText('bps-tp3', formatPrice(tp3Val), '#86efac');
        } else if (validRec && validRec.symbol) {
            const side = validRec.recommended_side || 'LONG';
            const isLong = side === 'LONG';
            if (modeTagEl) {
                modeTagEl.textContent = 'PLAN ' + side;
                modeTagEl.className = 'bps-badge ' + (isLong ? 'bps-badge-long' : 'bps-badge-short');
            }
            setElText('bps-entry-label', 'Entry');
            const entryVal = validRec.recommended_entry || validRec.market_entry || validRec.current_price;
            setElText('bps-entry', formatPrice(entryVal), '#f0b90b');
            setElText('bps-pullback', formatPrice(validRec.pullback_entry), '#00e5ff');
            setElText('bps-sl', formatPrice(validRec.stop_loss), 'var(--red)');
            setElText('bps-tp1', formatPrice(validRec.tp1_price), 'var(--green)');
            setElText('bps-tp2', formatPrice(validRec.tp2_price), 'var(--green)');
            setElText('bps-tp3', formatPrice(validRec.tp3_price), '#86efac');
        } else {
            if (modeTagEl) {
                modeTagEl.textContent = 'ĐANG ĐỒNG BỘ';
                modeTagEl.className = 'bps-badge';
            }
            setElText('bps-entry', '--');
            setElText('bps-pullback', '--');
            setElText('bps-sl', '--');
            setElText('bps-tp1', '--');
            setElText('bps-tp2', '--');
            setElText('bps-tp3', '--');
        }
    }

    // -------------------------------------------------------------------------
    // Public API: window.QuantChart
    // -------------------------------------------------------------------------
    const QuantChart = {
        /**
         * Initialize chart tabs, TradingView container, LightweightCharts instance, and ResizeObserver.
         */
        init: function (options) {
            if (state.initialized) return;
            state.initialized = true;

            const opts = options || {};
            if (opts.symbol) {
                state.symbol = opts.symbol;
                state.symbolConfirmed = true;
            }
            if (opts.timeframe) state.timeframe = opts.timeframe;
            if (opts.marketMode) state.marketMode = opts.marketMode;

            state.mode = readSavedMode();

            // Bind tab switcher, fit & fullscreen buttons
            const tabTv = document.getElementById('chart-tab-tradingview');
            const tabQuant = document.getElementById('chart-tab-quant');
            const fitBtn = document.getElementById('btn-chart-fit');
            const fsBtn = document.getElementById('btn-chart-fullscreen');

            if (tabTv) {
                tabTv.addEventListener('click', function () {
                    QuantChart.switchMode('tradingview');
                });
            }
            if (tabQuant) {
                tabQuant.addEventListener('click', function () {
                    QuantChart.switchMode('quant');
                });
            }
            if (fitBtn) {
                fitBtn.addEventListener('click', function () {
                    QuantChart.fitContent();
                });
            }
            if (fsBtn) {
                fsBtn.addEventListener('click', function () {
                    QuantChart.toggleFullscreen();
                });
                syncFullscreenButtonUI();
            }

            // Initialize LightweightCharts eagerly so live WebSocket updates & candles stay ready
            createQuantChart();

            // Apply initial mode UI (defer TV mount briefly so fetchStatus can supply the true symbol first)
            QuantChart.switchMode(state.mode, { skipSave: true, deferTvMount: !state.symbolConfirmed });
        },

        /**
         * Sync active symbol, timeframe, and market mode across both chart views.
         */
        setSymbol: function (symbol, timeframe, marketMode) {
            if (!state.initialized) QuantChart.init();

            const nextSym = symbol || state.symbol || 'BTC/USDT';
            const nextTf = timeframe || state.timeframe || '4h';
            const nextMode = marketMode || state.marketMode || 'FUTURES';

            const symChanged = state.symbolConfirmed && (nextSym !== state.symbol);
            const tfChanged = state.symbolConfirmed && (nextTf !== state.timeframe);

            state.symbol = nextSym;
            state.timeframe = nextTf;
            state.marketMode = nextMode;
            state.symbolConfirmed = true;
            clearTvInitTimer();

            if (symChanged) {
                // Prevent mixing live ticks or stale price lines across different symbols
                resetQuantSeriesData();
                updateBotPlanStrip(null, state.lastBotState, nextSym);
            }

            updateToolbarMeta();

            if (state.mode === 'tradingview') {
                mountTradingView(false);
            } else if (symChanged || tfChanged) {
                // Mark dirty so switching back to TradingView re-mounts with updated symbol/tf
                state.renderedTvKey = null;
            }
        },

        /**
         * Load historical candles and EMA 21/50/200 series into Quant Overlay.
         */
        setCandles: function (candles, shouldFit) {
            if (!state.initialized) QuantChart.init();
            if (!Array.isArray(candles) || candles.length === 0) return;

            const fit = shouldFit !== false;

            const candleData = [];
            const volData = [];
            const ema21Data = [];
            const ema50Data = [];
            const ema200Data = [];

            state.candleByTime.clear();
            state.emaByTime.clear();

            for (let i = 0; i < candles.length; i++) {
                const c = candles[i];
                if (!c || c.time === undefined || c.time === null) continue;
                const bar = {
                    time: c.time,
                    open: Number(c.open),
                    high: Number(c.high),
                    low: Number(c.low),
                    close: Number(c.close)
                };
                candleData.push(bar);
                state.candleByTime.set(bar.time, bar);

                if (c.volume !== undefined && c.volume !== null) {
                    volData.push({
                        time: c.time,
                        value: Number(c.volume),
                        color: bar.close >= bar.open ? 'rgba(14, 203, 129, 0.28)' : 'rgba(246, 70, 93, 0.28)'
                    });
                }

                const eObj = {};
                if (c.ema21 !== null && c.ema21 !== undefined && Number.isFinite(Number(c.ema21))) {
                    const v21 = Number(c.ema21);
                    ema21Data.push({ time: c.time, value: v21 });
                    eObj.ema21 = v21;
                }
                if (c.ema50 !== null && c.ema50 !== undefined && Number.isFinite(Number(c.ema50))) {
                    const v50 = Number(c.ema50);
                    ema50Data.push({ time: c.time, value: v50 });
                    eObj.ema50 = v50;
                }
                if (c.ema200 !== null && c.ema200 !== undefined && Number.isFinite(Number(c.ema200))) {
                    const v200 = Number(c.ema200);
                    ema200Data.push({ time: c.time, value: v200 });
                    eObj.ema200 = v200;
                }
                state.emaByTime.set(bar.time, eObj);
            }

            if (candleData.length === 0) return;

            const lastBar = candleData[candleData.length - 1];
            state.lastBar = lastBar;
            state.lastCandleTime = lastBar.time;
            state.lastEmaValues = {
                ema21: ema21Data.length ? ema21Data[ema21Data.length - 1].value : null,
                ema50: ema50Data.length ? ema50Data[ema50Data.length - 1].value : null,
                ema200: ema200Data.length ? ema200Data[ema200Data.length - 1].value : null
            };
            state.lastEmaTimes = {
                ema21: ema21Data.length ? ema21Data[ema21Data.length - 1].time : 0,
                ema50: ema50Data.length ? ema50Data[ema50Data.length - 1].time : 0,
                ema200: ema200Data.length ? ema200Data[ema200Data.length - 1].time : 0
            };

            if (state.candleSeries) {
                const pf = getPrecisionForPrice(lastBar.close, state.symbol);
                const priceFormat = { type: 'price', precision: pf.precision, minMove: pf.minMove };
                state.candleSeries.applyOptions({ priceFormat: priceFormat });
                state.ema21Series.applyOptions({ priceFormat: priceFormat });
                state.ema50Series.applyOptions({ priceFormat: priceFormat });
                state.ema200Series.applyOptions({ priceFormat: priceFormat });

                state.candleSeries.setData(candleData);
                if (state.volumeSeries && volData.length) {
                    state.volumeSeries.setData(volData);
                }
                state.ema21Series.setData(ema21Data);
                state.ema50Series.setData(ema50Data);
                state.ema200Series.setData(ema200Data);

                if (fit) {
                    if (state.mode === 'quant') {
                        QuantChart.fitContent();
                        state.quantFittedOnce = true;
                    } else {
                        state.quantFittedOnce = false;
                    }
                }
            }

            renderQuantLegend(state.lastBar, state.lastEmaValues);
            if (!state.lastRec || (state.lastRec.symbol && state.lastRec.symbol !== state.symbol)) {
                updateBotPlanStrip(null, state.lastBotState, state.lastActiveSymbol || state.symbol);
            }
        },

        /**
         * Update the latest candlestick bar from Binance live WebSocket or REST poll.
         */
        updateLiveCandle: function (candle) {
            if (!candle || candle.time === undefined || candle.time === null) return;
            const bar = {
                time: candle.time,
                open: Number(candle.open),
                high: Number(candle.high),
                low: Number(candle.low),
                close: Number(candle.close)
            };
            if (!Number.isFinite(bar.close) || bar.time < state.lastCandleTime) return;

            state.lastBar = bar;
            state.lastCandleTime = bar.time;
            state.candleByTime.set(bar.time, bar);

            if (state.candleSeries) {
                try {
                    state.candleSeries.update(bar);
                } catch (e) {}
            }
            if (state.volumeSeries && candle.volume !== undefined && candle.volume !== null) {
                try {
                    state.volumeSeries.update({
                        time: bar.time,
                        value: Number(candle.volume),
                        color: bar.close >= bar.open ? 'rgba(14, 203, 129, 0.28)' : 'rgba(246, 70, 93, 0.28)'
                    });
                } catch (e) {}
            }
            renderQuantLegend(state.lastBar, state.lastEmaValues);
        },

        /**
         * Update the latest EMA 21, EMA 50, EMA 200 data points on Quant Overlay.
         */
        updateEmaPoint: function (time, ema21, ema50, ema200) {
            if (time === undefined || time === null) return;

            const cached = state.emaByTime.get(time) || {};

            if (ema21 !== null && ema21 !== undefined && Number.isFinite(Number(ema21))) {
                const v21 = Number(ema21);
                state.lastEmaValues.ema21 = v21;
                cached.ema21 = v21;
                if (state.ema21Series && time >= state.lastEmaTimes.ema21) {
                    state.lastEmaTimes.ema21 = time;
                    try { state.ema21Series.update({ time: time, value: v21 }); } catch (e) {}
                }
            }
            if (ema50 !== null && ema50 !== undefined && Number.isFinite(Number(ema50))) {
                const v50 = Number(ema50);
                state.lastEmaValues.ema50 = v50;
                cached.ema50 = v50;
                if (state.ema50Series && time >= state.lastEmaTimes.ema50) {
                    state.lastEmaTimes.ema50 = time;
                    try { state.ema50Series.update({ time: time, value: v50 }); } catch (e) {}
                }
            }
            if (ema200 !== null && ema200 !== undefined && Number.isFinite(Number(ema200))) {
                const v200 = Number(ema200);
                state.lastEmaValues.ema200 = v200;
                cached.ema200 = v200;
                if (state.ema200Series && time >= state.lastEmaTimes.ema200) {
                    state.lastEmaTimes.ema200 = time;
                    try { state.ema200Series.update({ time: time, value: v200 }); } catch (e) {}
                }
            }

            state.emaByTime.set(time, cached);
            renderQuantLegend(state.lastBar, state.lastEmaValues);
        },

        /**
         * Update Entry/Pullback/SL/TP1/TP2/TP3 price lines on Quant Overlay
         * AND refresh the Bot Plan & Indicator Strip (visible on both tabs).
         */
        updateLevels: function (rec, botState, activeSymbol) {
            if (!state.initialized) QuantChart.init();

            const sym = activeSymbol || state.symbol;
            const recMatches = Boolean(rec && (!rec.symbol || !sym || rec.symbol === sym));
            const validRec = recMatches ? rec : null;

            state.lastRec = validRec;
            state.lastBotState = botState || null;
            state.lastActiveSymbol = sym;

            clearPriceLines();

            const symPositions = getOpenPositionsForSymbol(botState, sym);
            const acceptedLines = [];

            // Priority 1: Active Open Positions (Entry -> SL -> TP -> TP1 -> TP3)
            if (symPositions.length > 0) {
                const multi = symPositions.length > 1;
                for (let idx = 0; idx < symPositions.length; idx++) {
                    const pos = symPositions[idx];
                    const prefix = multi ? ('#' + (idx + 1) + ' ') : '';
                    const entry = parseFloat(pos.entry_price);
                    const sl = parseFloat(pos.stop_loss);
                    const tp2 = parseFloat(pos.take_profit);
                    const tp1 = parseFloat(pos.tp1_price || 0);
                    const tp3 = parseFloat(pos.tp3_price || 0);

                    pushPriceLineCandidate(acceptedLines, {
                        price: entry,
                        color: '#f0b90b',
                        lineWidth: 2,
                        lineStyle: 0,
                        title: prefix + '📌 Entry Vị Thế ' + (pos.side || ''),
                        shortTag: prefix + 'Entry Vị Thế'
                    });
                    pushPriceLineCandidate(acceptedLines, {
                        price: sl,
                        color: pos.breakeven_activated ? '#f0b90b' : '#f6465d',
                        lineWidth: 2,
                        lineStyle: 0,
                        title: prefix + (pos.breakeven_activated ? '🛡️ SL Hòa Vốn' : '🛑 SL Vị Thế'),
                        shortTag: prefix + (pos.breakeven_activated ? 'SL Hòa Vốn' : 'SL Vị Thế')
                    });
                    pushPriceLineCandidate(acceptedLines, {
                        price: tp2,
                        color: '#0ecb81',
                        lineWidth: 2,
                        lineStyle: 0,
                        title: prefix + '🎯 TP Vị Thế',
                        shortTag: prefix + 'TP Vị Thế'
                    });
                    if (tp1 > 0 && !pos.breakeven_activated) {
                        pushPriceLineCandidate(acceptedLines, {
                            price: tp1,
                            color: '#00e5ff',
                            lineWidth: 1,
                            lineStyle: 2,
                            title: prefix + 'TP1 (SL Hòa Vốn)',
                            shortTag: 'TP1'
                        });
                    }
                    if (tp3 > 0) {
                        pushPriceLineCandidate(acceptedLines, {
                            price: tp3,
                            color: '#86efac',
                            lineWidth: 1,
                            lineStyle: 1,
                            title: prefix + 'TP3 (Gồng Sóng)',
                            shortTag: 'TP3'
                        });
                    }
                }
            }

            // Priority 2: Bot Recommendation Plan (SL -> Entry -> TP2 -> TP1 -> TP3 -> Pullback)
            if (validRec && validRec.stop_loss && validRec.tp2_price) {
                const recEntry = parseFloat(validRec.recommended_entry || validRec.market_entry || 0);
                pushPriceLineCandidate(acceptedLines, {
                    price: validRec.stop_loss,
                    color: '#f6465d',
                    lineWidth: 1,
                    lineStyle: 2,
                    title: 'CẮT LỖ SL',
                    shortTag: 'SL Kế Hoạch'
                });
                if (recEntry > 0) {
                    pushPriceLineCandidate(acceptedLines, {
                        price: recEntry,
                        color: '#f0b90b',
                        lineWidth: 1,
                        lineStyle: 1,
                        title: ('ENTRY ' + (validRec.recommended_side || '')).trim(),
                        shortTag: 'Kế Hoạch'
                    });
                }
                pushPriceLineCandidate(acceptedLines, {
                    price: validRec.tp2_price,
                    color: '#0ecb81',
                    lineWidth: 2,
                    lineStyle: 2,
                    title: 'TP2 (40%)',
                    shortTag: 'TP2'
                });
                if (validRec.tp1_price > 0) {
                    pushPriceLineCandidate(acceptedLines, {
                        price: validRec.tp1_price,
                        color: '#0ecb81',
                        lineWidth: 1,
                        lineStyle: 2,
                        title: 'TP1 (40%)',
                        shortTag: 'TP1'
                    });
                }
                if (validRec.tp3_price > 0) {
                    pushPriceLineCandidate(acceptedLines, {
                        price: validRec.tp3_price,
                        color: '#86efac',
                        lineWidth: 1,
                        lineStyle: 1,
                        title: 'TP3 (20%)',
                        shortTag: 'TP3'
                    });
                }
                if (validRec.pullback_entry > 0) {
                    pushPriceLineCandidate(acceptedLines, {
                        price: validRec.pullback_entry,
                        color: '#00e5ff',
                        lineWidth: 1,
                        lineStyle: 2,
                        title: 'ĐÓN HỒI EMA21/VWAP',
                        shortTag: 'Đón Hồi'
                    });
                }
            }

            for (let i = 0; i < acceptedLines.length; i++) {
                const item = acceptedLines[i];
                const mergedTitle = item.mergedTags.length > 0
                    ? (item.title + ' • ' + item.mergedTags.slice(0, 2).join(' • '))
                    : item.title;
                addPriceLine(item.price, item.color, item.lineWidth, item.lineStyle, mergedTitle);
            }

            updateBotPlanStrip(validRec, botState, sym);
        },

        /**
         * Switch active chart tab between 'tradingview' and 'quant'.
         * Persists user choice to localStorage.
         */
        switchMode: function (mode, opts) {
            const target = mode === 'quant' ? 'quant' : 'tradingview';
            state.mode = target;
            if (!opts || !opts.skipSave) {
                saveMode(target);
            }

            const tabTv = document.getElementById('chart-tab-tradingview');
            const tabQuant = document.getElementById('chart-tab-quant');
            const paneTv = document.getElementById('tv-chart-pane');
            const paneQuant = document.getElementById('quant-chart-pane');
            const fitBtn = document.getElementById('btn-chart-fit');

            if (tabTv) tabTv.classList.toggle('active', target === 'tradingview');
            if (tabQuant) tabQuant.classList.toggle('active', target === 'quant');
            if (paneTv) paneTv.classList.toggle('active', target === 'tradingview');
            if (paneQuant) paneQuant.classList.toggle('active', target === 'quant');
            if (fitBtn) fitBtn.style.display = target === 'quant' ? 'inline-flex' : 'none';

            updateFooterNotes();

            if (target === 'tradingview') {
                if (opts && opts.deferTvMount) {
                    clearTvInitTimer();
                    state.tvInitTimer = setTimeout(function () {
                        if (state.mode === 'tradingview' && !state.renderedTvKey) {
                            mountTradingView(false);
                        }
                    }, 900);
                } else {
                    mountTradingView(false);
                }
            } else {
                clearTvInitTimer();
                createQuantChart();
                requestAnimationFrame(function () {
                    resizeQuantChart();
                    if (!state.quantFittedOnce && state.lastBar) {
                        QuantChart.fitContent();
                        state.quantFittedOnce = true;
                    }
                });
            }
        },

        /**
         * Reset zoom and price scale on Quant Overlay chart.
         */
        fitContent: function () {
            if (!state.lwChart) return;
            try {
                state.lwChart.priceScale('right').applyOptions({ autoScale: true });
                state.lwChart.timeScale().fitContent();
            } catch (e) {}
        },

        /**
         * Get current active chart mode ('tradingview' | 'quant').
         */
        getMode: function () {
            return state.mode;
        },

        /**
         * Trigger manual resize of the Quant Overlay chart.
         */
        resize: function () {
            resizeQuantChart();
        },

        /**
         * Toggle full-web-viewport ("Toàn Màn Hình") chart mode for both TradingView Pro and Quant Overlay.
         */
        toggleFullscreen: function (force) {
            const next = typeof force === 'boolean' ? force : !state.isFullscreen;
            state.isFullscreen = next;

            const card = document.getElementById('chart-card') || document.querySelector('.chart-card');
            if (card) {
                card.classList.toggle('chart-fullscreen', next);
            }
            if (document.body) {
                document.body.classList.toggle('chart-is-fullscreen', next);
            }
            if (document.documentElement) {
                document.documentElement.classList.toggle('chart-is-fullscreen', next);
            }

            syncFullscreenButtonUI();

            // Re-measure & re-fit LightweightCharts after browser applies fullscreen geometry
            requestAnimationFrame(function () {
                QuantChart.resize();
                requestAnimationFrame(function () {
                    QuantChart.resize();
                });
            });

            return state.isFullscreen;
        },

        /**
         * Returns true when chart is expanded to full-web-viewport mode.
         */
        isFullscreen: function () {
            return Boolean(state.isFullscreen);
        },

        /**
         * Resolve any trading symbol (Crypto or MT5 Forex/Gold/Index) to a TradingView widget symbol.
         */
        resolveTradingViewSymbol: resolveTradingViewSymbol
    };

    global.QuantChart = QuantChart;
})(window);
