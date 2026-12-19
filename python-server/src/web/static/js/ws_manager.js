/**
 * WsManager - Active-symbol (@kline + @ticker + @aggTrade) & All-market (!miniTicker@arr)
 * WebSocket manager with generation guards, exponential backoff reconnects, real-time
 * price UI synchronization, and per-symbol SL/TP tick checks.
 *
 * Exposes global API: window.WsManager
 */
(function (global) {
    'use strict';

    const { escapeHtml, formatSmartPrice, formatCompactUsdt, showToast, apiAction } = global.UIHelpers;
    const { CONFIG, state, getOpenPositions, getMatchingRec, isWsActiveFresh } = global.AppState;

    // Internal WebSocket connection tracking (private to WsManager)
    let binanceWs = null;
    let wsConnGen = 0;
    let wsReconnectTimer = null;
    let wsRetryDelay = 1500;
    let wsEndpointIdx = 0;
    let lastUiTickTs = 0;

    let allMarketWs = null;
    let allMarketGen = 0;
    let allMarketReconnectTimer = null;
    let allMarketRetryDelay = 1500;
    let allMarketEndpointIdx = 0;
    let lastSideRenderTs = 0;

    const slTpSyncBusyMap = {};

    let callbacks = {
        fetchStatus: null,
        onRenderOpenPositions: null,
        onRenderMarketTables: null,
        onPatchScannerPrices: null,
        onUpdateEstimatedMargin: null
    };

    function init(cbs) {
        callbacks = Object.assign({}, callbacks, cbs || {});
    }

    // =========================================================================
    // Per-Symbol SL/TP Real-Time Tick Sync
    // =========================================================================
    function scheduleSlTpTickSync(sym, price) {
        if (!sym || !(price > 0) || slTpSyncBusyMap[sym]) return;
        slTpSyncBusyMap[sym] = true;
        apiAction(`/api/action?cmd=sync_tick&symbol=${encodeURIComponent(sym)}&price=${price}`)
            .then((res) => {
                if (res && res.closed) {
                    showToast(res.message || `Vị thế ${sym} đã tự động đóng do chạm SL/TP!`, 'warning', 7000);
                    if (typeof callbacks.fetchStatus === 'function') {
                        callbacks.fetchStatus(false);
                    }
                }
            })
            .finally(() => {
                setTimeout(() => {
                    slTpSyncBusyMap[sym] = false;
                }, CONFIG.SLTP_TICK_COOLDOWN_MS);
            });
    }

    // =========================================================================
    // Real-Time Active Price, Title, Advisor Entry & Position Row Patching
    // =========================================================================
    function updateRealtimePriceAndPositionUI(livePrice, tickSymbol) {
        if (!livePrice || livePrice <= 0) return;
        if (tickSymbol && state.activeSymbol && tickSymbol !== state.activeSymbol) return;
        if (state.settingsUpdateInFlight) return;

        const priceEl = document.getElementById('live-price-top');
        const formatted = formatSmartPrice(livePrice);

        if (priceEl) {
            if (state.lastLivePrice > 0 && livePrice > state.lastLivePrice) {
                priceEl.style.color = 'var(--green)';
                priceEl.style.backgroundColor = 'rgba(14, 203, 129, 0.18)';
                priceEl.textContent = `${formatted} ▲`;
            } else if (state.lastLivePrice > 0 && livePrice < state.lastLivePrice) {
                priceEl.style.color = 'var(--red)';
                priceEl.style.backgroundColor = 'rgba(246, 70, 93, 0.18)';
                priceEl.textContent = `${formatted} ▼`;
            } else if (!priceEl.textContent || priceEl.textContent === '--') {
                priceEl.textContent = formatted;
            } else {
                const arrow = priceEl.textContent.includes('▲') ? ' ▲' : (priceEl.textContent.includes('▼') ? ' ▼' : '');
                priceEl.textContent = `${formatted}${arrow}`;
            }
        }

        state.lastLivePrice = livePrice;
        if (state.activeSymbol && state.exchangePairsMap[state.activeSymbol]) {
            if (state.exchangePairsMap[state.activeSymbol].price !== livePrice) {
                state.exchangePairsMap[state.activeSymbol].prev_price = state.exchangePairsMap[state.activeSymbol].price;
            }
            state.exchangePairsMap[state.activeSymbol].price = livePrice;
        }

        if (state.activeSymbol) {
            document.title = `${formatted} | ${state.activeSymbol} | Binance Quant Terminal`;
        }

        if (typeof callbacks.onUpdateEstimatedMargin === 'function') {
            callbacks.onUpdateEstimatedMargin();
        }

        const rec = getMatchingRec();
        if (rec && rec.recommended_side) {
            if (global.AdvisorView && typeof global.AdvisorView.updateLiveEntry === 'function') {
                global.AdvisorView.updateLiveEntry(livePrice, rec);
            } else {
                const isLong = rec.recommended_side === 'LONG';
                const advEntryEl = document.getElementById('adv-entry');
                if (advEntryEl) {
                    advEntryEl.innerHTML = `<span style="color:${isLong ? 'var(--green)' : 'var(--red)'}">Đánh ${escapeHtml(rec.recommended_side)}</span> @ ${escapeHtml(formatted)}`;
                }
            }
        }

        const openPositions = getOpenPositions(state.currentState);
        if (openPositions.length > 0) {
            if (typeof callbacks.onRenderOpenPositions === 'function') {
                callbacks.onRenderOpenPositions(state.currentState, livePrice);
            }
            if (openPositions.some((p) => p.symbol === state.activeSymbol)) {
                scheduleSlTpTickSync(state.activeSymbol, livePrice);
            }
        }
    }

    // =========================================================================
    // 1. Active-Symbol WebSocket (@aggTrade + @kline + @ticker)
    // =========================================================================
    function closeActiveSymbolWs() {
        wsConnGen += 1;
        state.wsActiveConnected = false;
        if (wsReconnectTimer) {
            clearTimeout(wsReconnectTimer);
            wsReconnectTimer = null;
        }
        if (binanceWs) {
            const oldSock = binanceWs;
            binanceWs = null;
            oldSock.onopen = null;
            oldSock.onmessage = null;
            oldSock.onerror = null;
            oldSock.onclose = null;
            try { oldSock.close(); } catch (_e) {}
        }
    }

    function connectBinanceWebSocket(symbol, timeframe) {
        if (!symbol || !timeframe) return;
        closeActiveSymbolWs();

        const wsBadge = document.getElementById('ws-badge');
        if (state.activePlatform === 'MT5' || !String(symbol).toUpperCase().endsWith('/USDT')) {
            if (wsBadge) {
                if (state.activePlatform === 'MT5') {
                    const feedMode = state.platformInfo && state.platformInfo.mt5_terminal_connected ? 'IPC' : '1S POLL';
                    wsBadge.textContent = `LIVE MT5 FEED (${feedMode})`;
                } else {
                    wsBadge.textContent = `LIVE FEED (${state.activePlatform || '1S POLL'})`;
                }
                wsBadge.className = 'badge badge-green';
            }
            return;
        }

        const myGen = wsConnGen;
        const targetSym = symbol;
        const targetTf = timeframe;
        const streamSymbol = targetSym.replace('/', '').toLowerCase();
        const expectedPrefix = `${streamSymbol}@`;
        const baseWs = CONFIG.SPOT_WS_ENDPOINTS[wsEndpointIdx % CONFIG.SPOT_WS_ENDPOINTS.length];
        const wsUrl = `${baseWs}?streams=${streamSymbol}@kline_${targetTf}/${streamSymbol}@ticker/${streamSymbol}@aggTrade`;

        let socket;
        try {
            socket = new WebSocket(wsUrl);
        } catch (_err) {
            wsReconnectTimer = setTimeout(() => {
                if (myGen === wsConnGen && state.activeSymbol === targetSym) {
                    wsEndpointIdx += 1;
                    connectBinanceWebSocket(state.activeSymbol, state.activeTf);
                }
            }, wsRetryDelay);
            return;
        }

        binanceWs = socket;

        socket.onopen = () => {
            if (myGen !== wsConnGen || targetSym !== state.activeSymbol) {
                try { socket.close(); } catch (_e) {}
                return;
            }
            state.wsActiveConnected = true;
            wsRetryDelay = 1500;
            state.lastWsMessageTs = Date.now();
            if (wsBadge) {
                wsBadge.textContent = `LIVE REAL-TIME (${state.activeMode})`;
                wsBadge.className = 'badge badge-green';
            }
        };

        socket.onmessage = (event) => {
            if (myGen !== wsConnGen || targetSym !== state.activeSymbol) return;

            let payload;
            try {
                payload = JSON.parse(event.data);
            } catch (_e) {
                return;
            }
            if (!payload || !payload.data) return;
            if (payload.stream && !String(payload.stream).toLowerCase().startsWith(expectedPrefix)) return;

            const data = payload.data;
            const now = Date.now();
            state.wsActiveConnected = true;
            state.lastWsMessageTs = now;

            if (data.e === 'kline') {
                const k = data.k;
                const closePrice = parseFloat(k.c);
                const openPrice = parseFloat(k.o);
                const highPrice = parseFloat(k.h);
                const lowPrice = parseFloat(k.l);
                const vol = parseFloat(k.v);
                const candleTime = Math.floor(k.t / 1000);

                if (!state.currentCandleState || candleTime >= state.currentCandleState.time) {
                    state.currentCandleState = {
                        time: candleTime,
                        open: openPrice,
                        high: highPrice,
                        low: lowPrice,
                        close: closePrice,
                        volume: Number.isFinite(vol) ? vol : undefined
                    };
                    if (state.chartInitialized && global.QuantChart) {
                        global.QuantChart.updateLiveCandle(state.currentCandleState);
                    }
                }
                lastUiTickTs = now;
                updateRealtimePriceAndPositionUI(closePrice, targetSym);
            } else if (data.e === 'aggTrade') {
                const tradePrice = parseFloat(data.p);
                if (tradePrice > 0) {
                    if (state.chartInitialized && state.currentCandleState) {
                        state.currentCandleState.close = tradePrice;
                        if (tradePrice > state.currentCandleState.high) state.currentCandleState.high = tradePrice;
                        if (tradePrice < state.currentCandleState.low) state.currentCandleState.low = tradePrice;
                    }
                    if (now - lastUiTickTs >= CONFIG.UI_TICK_THROTTLE_MS) {
                        lastUiTickTs = now;
                        if (state.chartInitialized && state.currentCandleState && global.QuantChart) {
                            global.QuantChart.updateLiveCandle(state.currentCandleState);
                        }
                        updateRealtimePriceAndPositionUI(tradePrice, targetSym);
                    }
                }
            } else if (data.e === '24hrTicker') {
                const pct = parseFloat(data.P);
                const high24 = parseFloat(data.h);
                const low24 = parseFloat(data.l);
                const vol24 = parseFloat(data.q);

                const changeEl = document.getElementById('live-change-24h');
                if (changeEl && Number.isFinite(pct)) {
                    changeEl.textContent = `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
                    changeEl.style.color = pct >= 0 ? 'var(--green)' : 'var(--red)';
                }
                const hEl = document.getElementById('live-high-24h');
                const lEl = document.getElementById('live-low-24h');
                const vEl = document.getElementById('live-vol-24h');
                if (hEl) hEl.textContent = formatSmartPrice(high24);
                if (lEl) lEl.textContent = formatSmartPrice(low24);
                if (vEl) vEl.textContent = formatCompactUsdt(vol24) + ' USDT';
            }
        };

        socket.onerror = () => {
            if (myGen !== wsConnGen) return;
            state.wsActiveConnected = false;
            try { socket.close(); } catch (_e) {}
        };

        socket.onclose = () => {
            if (myGen !== wsConnGen) return;
            state.wsActiveConnected = false;
            if (wsBadge) {
                wsBadge.textContent = 'WS: ĐANG KẾT NỐI LẠI...';
                wsBadge.className = 'badge badge-yellow';
            }
            wsEndpointIdx += 1;
            const delay = wsRetryDelay;
            wsRetryDelay = Math.min(15000, Math.round(wsRetryDelay * 1.6));
            wsReconnectTimer = setTimeout(() => {
                if (myGen === wsConnGen && state.activeSymbol) {
                    connectBinanceWebSocket(state.activeSymbol, state.activeTf);
                }
            }, delay);
        };
    }

    // =========================================================================
    // 2. All-Market MiniTicker WebSocket (!miniTicker@arr)
    // =========================================================================
    function connectAllMarketMiniTicker() {
        allMarketGen += 1;
        const myGen = allMarketGen;

        if (allMarketReconnectTimer) {
            clearTimeout(allMarketReconnectTimer);
            allMarketReconnectTimer = null;
        }
        if (allMarketWs) {
            const oldSock = allMarketWs;
            allMarketWs = null;
            oldSock.onopen = null;
            oldSock.onmessage = null;
            oldSock.onerror = null;
            oldSock.onclose = null;
            try { oldSock.close(); } catch (_e) {}
        }

        const url = CONFIG.ALL_MARKET_WS_ENDPOINTS[allMarketEndpointIdx % CONFIG.ALL_MARKET_WS_ENDPOINTS.length];
        let socket;
        try {
            socket = new WebSocket(url);
        } catch (_e) {
            allMarketReconnectTimer = setTimeout(() => {
                if (myGen === allMarketGen) {
                    allMarketEndpointIdx += 1;
                    connectAllMarketMiniTicker();
                }
            }, allMarketRetryDelay);
            return;
        }

        allMarketWs = socket;

        socket.onopen = () => {
            if (myGen !== allMarketGen) {
                try { socket.close(); } catch (_e) {}
                return;
            }
            allMarketRetryDelay = 1500;
        };

        socket.onmessage = (event) => {
            if (myGen !== allMarketGen) return;
            if (state.activePlatform === 'MT5') return;
            try {
                const arr = JSON.parse(event.data);
                if (!Array.isArray(arr)) return;
                const now = Date.now();
                const activeStreamFresh = isWsActiveFresh();

                for (let i = 0; i < arr.length; i++) {
                    const t = arr[i];
                    const rawSym = t.s;
                    if (!rawSym || !rawSym.endsWith('USDT')) continue;
                    const base = rawSym.slice(0, -4);
                    const sym = `${base}/USDT`;
                    const closeP = parseFloat(t.c);
                    const openP = parseFloat(t.o);
                    const pct = openP > 0 ? ((closeP - openP) / openP) * 100.0 : 0.0;

                    if (sym === state.activeSymbol && activeStreamFresh) {
                        if (state.exchangePairsMap[sym]) {
                            state.exchangePairsMap[sym].change_24h = parseFloat(pct.toFixed(2));
                            state.exchangePairsMap[sym].high_24h = parseFloat(t.h);
                            state.exchangePairsMap[sym].low_24h = parseFloat(t.l);
                            state.exchangePairsMap[sym].volume_usdt = parseFloat(t.q);
                        }
                        continue;
                    }

                    if (state.exchangePairsMap[sym]) {
                        if (closeP !== state.exchangePairsMap[sym].price) {
                            state.exchangePairsMap[sym].prev_price = state.exchangePairsMap[sym].price;
                        }
                        state.exchangePairsMap[sym].price = closeP;
                        state.exchangePairsMap[sym].change_24h = parseFloat(pct.toFixed(2));
                        state.exchangePairsMap[sym].high_24h = parseFloat(t.h);
                        state.exchangePairsMap[sym].low_24h = parseFloat(t.l);
                        state.exchangePairsMap[sym].volume_usdt = parseFloat(t.q);
                    }

                    if (sym === state.activeSymbol && !activeStreamFresh && !state.settingsUpdateInFlight && closeP > 0) {
                        if (state.chartInitialized && state.currentCandleState) {
                            state.currentCandleState.close = closeP;
                            if (closeP > state.currentCandleState.high) state.currentCandleState.high = closeP;
                            if (closeP < state.currentCandleState.low) state.currentCandleState.low = closeP;
                            if (global.QuantChart) {
                                global.QuantChart.updateLiveCandle(state.currentCandleState);
                            }
                        }
                        updateRealtimePriceAndPositionUI(closeP, sym);
                    }
                }

                const openPosList = getOpenPositions(state.currentState);
                if (openPosList.length > 0) {
                    if (typeof callbacks.onRenderOpenPositions === 'function') {
                        callbacks.onRenderOpenPositions(state.currentState, state.lastLivePrice);
                    }
                    const checkedSyms = new Set();
                    for (let i = 0; i < openPosList.length; i++) {
                        const pSym = openPosList[i].symbol;
                        if (!pSym || pSym === state.activeSymbol || checkedSyms.has(pSym)) continue;
                        checkedSyms.add(pSym);
                        const pInfo = state.exchangePairsMap[pSym];
                        if (pInfo && pInfo.price > 0) {
                            scheduleSlTpTickSync(pSym, pInfo.price);
                        }
                    }
                }

                if (now - lastSideRenderTs > CONFIG.SIDE_RENDER_THROTTLE_MS && !state.isPointerDownInTable) {
                    lastSideRenderTs = now;
                    if (typeof callbacks.onRenderMarketTables === 'function') {
                        callbacks.onRenderMarketTables();
                    }
                    if (typeof callbacks.onPatchScannerPrices === 'function') {
                        callbacks.onPatchScannerPrices();
                    }
                }
            } catch (_e) {}
        };

        socket.onerror = () => {
            if (myGen !== allMarketGen) return;
            try { socket.close(); } catch (_e) {}
        };

        socket.onclose = () => {
            if (myGen !== allMarketGen) return;
            allMarketEndpointIdx += 1;
            const delay = allMarketRetryDelay;
            allMarketRetryDelay = Math.min(15000, Math.round(allMarketRetryDelay * 1.6));
            allMarketReconnectTimer = setTimeout(() => {
                if (myGen === allMarketGen) connectAllMarketMiniTicker();
            }, delay);
        };
    }

    global.WsManager = {
        init,
        closeActiveSymbolWs,
        connectBinanceWebSocket,
        connectAllMarketMiniTicker,
        updateRealtimePriceAndPositionUI,
        scheduleSlTpTickSync
    };
})(window);
