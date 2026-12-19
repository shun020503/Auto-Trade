/**
 * app.js - Thin Application Orchestrator for Binance Quant Terminal.
 *
 * Coordinates:
 *  - /api/status polling & staleness monitoring
 *  - Header controls (symbol/timeframe/mode/leverage/env/wallet/auto-bot/scanner)
 *  - Module wiring (UIHelpers, AppState, QuantChart, MarketDrawer, LayoutManager, MenuBar, WsManager, TableRenderers, OrderPanel)
 *  - Delegated DOM events & Escape key layering (Confirm Modal -> MenuBar Dropdown -> Drawer -> Fullscreen Chart)
 *  - Global window bindings for inline HTML handlers
 */
(function (global) {
    'use strict';

    const UI = global.UIHelpers;
    const AppState = global.AppState;
    const { CONFIG, state, getActiveScannerSource, isWsActiveFresh } = AppState;
    const Tables = global.TableRenderers;
    const Order = global.OrderPanel;
    const Ws = global.WsManager;
    const Drawer = global.MarketDrawer;
    const Chart = global.QuantChart;
    const Layout = global.LayoutManager;
    const Menu = global.MenuBar;

    // =========================================================================
    // Header & Environment UI Sync Helpers
    // =========================================================================
    function ensureLeverageOption(levVal) {
        const levSel = document.getElementById('lev-select');
        if (!levSel) return;
        const strVal = String(levVal);
        const exists = Array.from(levSel.options).some((opt) => opt.value === strVal);
        if (!exists && Number(levVal) > 0) {
            const opt = document.createElement('option');
            opt.value = strVal;
            opt.textContent = `Đòn bẩy ${strVal}x`;
            levSel.appendChild(opt);
        }
    }

    function updateEnvironmentCopy(isTestnet) {
        const isMt5 = state.activePlatform === 'MT5';
        const quote = isMt5 ? 'USD' : 'USDT';
        const setTxt = (id, text) => {
            const el = document.getElementById(id);
            if (el) el.textContent = text;
        };
        setTxt('btn-reset-wallet', isTestnet ? `⚖️ Đặt Lại 10,000 ${quote}` : (isMt5 ? '🔄 Làm Mới Ví MT5 Live' : '🔄 Làm Mới Ví Mainnet'));
        setTxt('btn-reset-wallet-tab2', isTestnet ? `⚖️ Đặt Lại 10,000 ${quote}` : (isMt5 ? '🔄 Làm Mới Ví MT5 Live' : '🔄 Làm Mới Ví Sàn Chính'));
        setTxt('mbar-reset-wallet-label', isTestnet ? `⚖️ Đặt Lại 10,000 ${quote}` : (isMt5 ? '🔄 Làm Mới Ví MT5 Live' : '🔄 Làm Mới Ví Mainnet'));
        setTxt('wpill-all', isTestnet ? (isMt5 ? 'Tất cả Tài sản Demo' : 'Tất cả Token Testnet') : 'Tất cả Tài sản');
        setTxt('markets-wallet-col-th', isTestnet ? (isMt5 ? 'Số Dư MT5 Demo' : 'Số Dư Ví Testnet') : (isMt5 ? 'Số Dư MT5 Live' : 'Số Dư Ví Mainnet'));
        setTxt('scanpill-wallet', isTestnet ? (isMt5 ? '💼 Quét Cặp Đang Giữ' : '💼 Quét Coin Ví Testnet') : (isMt5 ? '💼 Quét Cặp Đang Giữ' : '💼 Quét Coin Ví Mainnet'));
        setTxt('w-portfolio-title', isTestnet ? (isMt5 ? 'Tổng Tài Sản MT5 Demo' : 'Tổng Tài Sản Ví Testnet') : (isMt5 ? 'Tổng Tài Sản MT5 Live' : 'Tổng Tài Sản Toàn Sàn (Futures + Spot)'));

        const walletSearch = document.getElementById('wallet-search-input');
        if (walletSearch) {
            walletSearch.placeholder = isMt5
                ? '🔍 Tìm tài sản / cặp trong tài khoản MT5...'
                : (isTestnet ? '🔍 Tìm coin trong ví Testnet...' : '🔍 Tìm coin trong ví Sàn Chính...');
        }
    }

    function updateSyncStalenessUI(isError = false) {
        const label = document.getElementById('last-sync-label');
        const dot = document.getElementById('live-dot');
        if (!label) return;

        if (isError && state.consecutiveStatusErrors >= 3) {
            label.textContent = '⚠️ Mất kết nối Backend (/api/status)';
            label.classList.add('sync-stale');
            if (dot) dot.classList.add('stale');
            return;
        }

        const staleMs = Date.now() - state.lastBackendSyncChangeTs;
        if (state.lastBackendUpdatedAt && staleMs > CONFIG.STALE_THRESHOLD_MS) {
            label.textContent = `⚠️ Sync trễ: ${state.lastBackendUpdatedAt}`;
            label.classList.add('sync-stale');
            if (dot) dot.classList.add('stale');
        } else if (state.lastBackendUpdatedAt) {
            label.textContent = `Live Sync: ${state.lastBackendUpdatedAt}`;
            label.classList.remove('sync-stale');
            if (dot) dot.classList.remove('stale');
        }
    }

    function syncHeaderControls(data, isTestnetNow) {
        const activePlat = String(data.platform || state.activePlatform || 'BINANCE').toUpperCase();
        const platSel = document.getElementById('platform-select');
        if (platSel && document.activeElement !== platSel) {
            platSel.value = activePlat;
        }

        const platMenuMap = {
            BINANCE: 'mbar-plat-binance',
            MT5: 'mbar-plat-mt5',
            BYBIT: 'mbar-plat-bybit',
            OKX: 'mbar-plat-okx',
            BITGET: 'mbar-plat-bitget'
        };
        Object.keys(platMenuMap).forEach((key) => {
            const btn = document.getElementById(platMenuMap[key]);
            if (btn) btn.classList.toggle('active-item', key === activePlat);
        });

        const symInput = document.getElementById('symbol-input');
        if (symInput) {
            symInput.placeholder = activePlat === 'MT5' ? 'VD: XAU/USD, EUR/USD' : 'VD: SOL/USDT';
            if (document.activeElement !== symInput) symInput.value = data.symbol;
        }

        const isMt5Plat = activePlat === 'MT5';
        const mt5Connected = Boolean(state.platformInfo && state.platformInfo.mt5_terminal_connected);
        const mt5GuideBtn = document.getElementById('btn-mt5-guide-toolbar');
        if (mt5GuideBtn) {
            mt5GuideBtn.style.display = isMt5Plat ? 'inline-flex' : 'none';
            mt5GuideBtn.textContent = mt5Connected
                ? '📘 MT5 Live IPC'
                : '📘 Hướng Dẫn & Kết Nối MT5';
            mt5GuideBtn.style.color = mt5Connected ? 'var(--green)' : '#38bdf8';
            mt5GuideBtn.style.borderColor = mt5Connected ? 'rgba(14, 203, 129, 0.55)' : 'rgba(56, 189, 248, 0.55)';
            mt5GuideBtn.style.background = mt5Connected ? 'rgba(14, 203, 129, 0.1)' : 'rgba(56, 189, 248, 0.1)';
        }

        const envSel = document.getElementById('env-select');
        if (envSel) {
            const optTest = envSel.querySelector('option[value="TESTNET"]');
            const optMain = envSel.querySelector('option[value="MAINNET"]');
            if (optTest) {
                optTest.textContent = isMt5Plat ? '🧪 MT5 DEMO ($10k Sim)' : '🧪 TESTNET (Tiền Ảo)';
            }
            if (optMain) {
                optMain.textContent = isMt5Plat ? '🏦 MT5 LIVE (Sàn Thực)' : '🏦 MAINNET (Tiền Thật)';
            }
            if (document.activeElement !== envSel) {
                envSel.value = isTestnetNow ? 'TESTNET' : 'MAINNET';
                envSel.style.color = isTestnetNow ? '#38bdf8' : '#0ecb81';
                envSel.style.borderColor = isTestnetNow ? '#38bdf8' : '#0ecb81';
            }
        }

        const tfSel = document.getElementById('tf-select');
        if (tfSel && document.activeElement !== tfSel) tfSel.value = data.timeframe;

        const mktSel = document.getElementById('market-select');
        if (mktSel && document.activeElement !== mktSel) mktSel.value = data.market_mode;

        const levSel = document.getElementById('lev-select');
        if (levSel && document.activeElement !== levSel) {
            if (data.market_mode === 'SPOT') {
                levSel.value = '1';
                levSel.disabled = true;
            } else {
                const serverLev = Math.max(1, parseInt(data.leverage || state.lastFuturesLeverage || 5, 10));
                state.lastFuturesLeverage = serverLev;
                ensureLeverageOption(serverLev);
                levSel.value = String(serverLev);
                levSel.disabled = false;
            }
        }
    }

    function syncCountBadges(marketsCount, walletTradeableCount, walletTotalCount) {
        if (marketsCount !== null) {
            const txt = String(marketsCount);
            ['side-markets-count', 'trigger-markets-count', 'markets-tab-count'].forEach((id) => {
                const el = document.getElementById(id);
                if (el) el.textContent = txt;
            });
        }
        if (walletTradeableCount !== null) {
            const txt = String(walletTradeableCount);
            ['side-wallet-count', 'trigger-wallet-count'].forEach((id) => {
                const el = document.getElementById(id);
                if (el) el.textContent = txt;
            });
        }
        if (walletTotalCount !== null) {
            const el = document.getElementById('portfolio-tab-count');
            if (el) el.textContent = String(walletTotalCount);
        }
    }

    // =========================================================================
    // Backend Polling (/api/status)
    // =========================================================================
    async function fetchStatus(forceReloadChart = false, opts = {}) {
        if (!forceReloadChart && (state.activeStatusRequests > 0 || state.settingsUpdateInFlight || state.envSwitchInFlight)) {
            return;
        }

        const reqId = ++state.statusReqSeq;
        state.activeStatusRequests += 1;

        try {
            const wsQuery = (!forceReloadChart && state.activeSymbol && state.lastLivePrice > 0)
                ? `?symbol=${encodeURIComponent(state.activeSymbol)}&live_price=${state.lastLivePrice}`
                : '';
            const res = await fetch(`/api/status${wsQuery}`);
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
            const data = await res.json();

            if (reqId < state.latestAppliedReqId) return;
            if (!forceReloadChart && (state.settingsUpdateInFlight || state.envSwitchInFlight)) return;
            state.latestAppliedReqId = reqId;

            state.consecutiveStatusErrors = 0;
            state.lastServerSyncOkTs = Date.now();
            if (data.updated_at && data.updated_at !== state.lastBackendUpdatedAt) {
                state.lastBackendUpdatedAt = data.updated_at;
                state.lastBackendSyncChangeTs = Date.now();
            }
            updateSyncStalenessUI(false);

            const nextPlatform = String(data.platform || (data.platform_info && data.platform_info.platform) || state.activePlatform || 'BINANCE').toUpperCase();
            const platformChanged = state.activePlatform !== nextPlatform;
            state.activePlatform = nextPlatform;
            if (data.platform_info && typeof data.platform_info === 'object') {
                state.platformInfo = Object.assign({}, state.platformInfo, data.platform_info);
            } else {
                state.platformInfo = Object.assign({}, state.platformInfo, {
                    platform: nextPlatform,
                    label: nextPlatform === 'MT5' ? 'MetaTrader 5' : nextPlatform,
                    unit_label: nextPlatform === 'MT5' ? 'Lot' : 'Coin',
                    quote_currency: nextPlatform === 'MT5' ? 'USD' : 'USDT'
                });
            }

            const datalist = document.getElementById('all-symbols-list');
            if (datalist && (datalist.children.length === 0 || platformChanged) && Array.isArray(data.all_symbols)) {
                datalist.innerHTML = data.all_symbols.map((s) => `<option value="${UI.escapeHtml(s)}">`).join('');
            }

            const prevSymbol = state.activeSymbol;
            const symbolChanged = platformChanged || (state.activeSymbol !== data.symbol) || (state.activeTf !== data.timeframe) || (state.activeMode !== data.market_mode) || forceReloadChart;
            state.activeSymbol = data.symbol;
            state.activeTf = data.timeframe;
            state.activeMode = data.market_mode;

            const isTestnetNow = data.is_testnet !== undefined ? Boolean(data.is_testnet) : Boolean(data.account && data.account.is_testnet);
            state.isTestnetEnv = isTestnetNow;
            updateEnvironmentCopy(isTestnetNow);
            syncHeaderControls(data, isTestnetNow);

            const rawRec = data.recommendation;
            const recMatchesSymbol = Boolean(rawRec && rawRec.symbol === data.symbol);
            state.latestRec = recMatchesSymbol ? rawRec : null;
            state.currentState = data.state;
            state.currentAccount = data.account;
            state.currentPortfolio = data.portfolio;
            state.autoTradingEnabled = Boolean(data.auto_trading);
            state.autoTradingStatus = data.auto_trading_status || null;
            if (data.auth_status && global.OnboardingModal && typeof global.OnboardingModal.syncAuthStatus === 'function') {
                global.OnboardingModal.syncAuthStatus(data.auth_status, state.platformInfo);
            }

            if (prevSymbol && prevSymbol !== state.activeSymbol && state.loadedScannerPlan && state.loadedScannerPlan.symbol !== state.activeSymbol && !state.loadedScannerPlan.locked) {
                state.loadedScannerPlan = null;
            }

            const wsIsFresh = !symbolChanged && isWsActiveFresh();

            if (Array.isArray(data.exchange_pairs) && data.exchange_pairs.length > 0) {
                state.exchangePairsList = data.exchange_pairs;
                data.exchange_pairs.forEach((p) => {
                    const existing = state.exchangePairsMap[p.symbol];
                    const effectivePrice = (p.symbol === state.activeSymbol && wsIsFresh && state.lastLivePrice > 0) ? state.lastLivePrice : p.price;
                    const prevP = (existing && existing.price !== effectivePrice) ? existing.price : (existing ? existing.prev_price : effectivePrice);
                    state.exchangePairsMap[p.symbol] = { ...p, prev_price: prevP, price: effectivePrice };
                });
                syncCountBadges(data.exchange_pairs.length, null, null);
                Tables.renderSideMarkets(false);
                Tables.renderFullMarketsTable(false);
            }

            if (state.currentPortfolio && state.currentPortfolio.assets) {
                syncCountBadges(
                    null,
                    state.currentPortfolio.tradeable_assets_count || state.currentPortfolio.assets.length,
                    state.currentPortfolio.assets.length
                );
                Tables.renderSideWallet(false);
                Tables.renderFullPortfolioTable(false);
            }

            const chartTitleEl = document.getElementById('chart-title');
            if (chartTitleEl) chartTitleEl.textContent = `${data.symbol} (${data.timeframe})`;

            const curPairInfo = state.exchangePairsMap[data.symbol];
            if (curPairInfo && (!wsIsFresh || symbolChanged)) {
                const pct = Number(curPairInfo.change_24h || 0);
                const changeEl = document.getElementById('live-change-24h');
                if (changeEl) {
                    changeEl.textContent = `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
                    changeEl.style.color = pct >= 0 ? 'var(--green)' : 'var(--red)';
                }
                const hEl = document.getElementById('live-high-24h');
                const lEl = document.getElementById('live-low-24h');
                const vEl = document.getElementById('live-vol-24h');
                const pairQuote = AppState.getSymbolUnitEconomics(data.symbol, curPairInfo.price, curPairInfo).quoteCurrency;
                if (hEl) hEl.textContent = UI.formatSmartPrice(curPairInfo.high_24h);
                if (lEl) lEl.textContent = UI.formatSmartPrice(curPairInfo.low_24h);
                if (vEl) vEl.textContent = `${UI.formatCompactUsdt(curPairInfo.volume_usdt)} ${pairQuote}`;
            }

            Tables.renderAutoBotStatusHint();

            const candlesMatchSymbol = recMatchesSymbol || (!rawRec || !rawRec.symbol);
            if (symbolChanged) {
                state.lastLivePrice = 0;
                if (Chart) Chart.setSymbol(state.activeSymbol, state.activeTf, state.activeMode);
                if (!candlesMatchSymbol) {
                    state.currentCandleState = null;
                    state.chartInitialized = false;
                }
                Ws.connectBinanceWebSocket(state.activeSymbol, state.activeTf);
            }

            if ((symbolChanged || !state.chartInitialized) && candlesMatchSymbol && Array.isArray(data.candles) && data.candles.length > 0) {
                if (Chart) Chart.setCandles(data.candles, true);
                const lastBar = data.candles[data.candles.length - 1];
                state.currentCandleState = {
                    time: lastBar.time, open: lastBar.open, high: lastBar.high,
                    low: lastBar.low, close: lastBar.close, volume: lastBar.volume
                };
                state.chartInitialized = true;
                Ws.updateRealtimePriceAndPositionUI((state.latestRec && state.latestRec.current_price) || lastBar.close, state.activeSymbol);
            } else if (state.chartInitialized && candlesMatchSymbol && Array.isArray(data.candles) && data.candles.length > 0) {
                const lastC = data.candles[data.candles.length - 1];
                const barTime = (state.currentCandleState && state.currentCandleState.time >= lastC.time) ? state.currentCandleState.time : lastC.time;
                if (Chart) Chart.updateEmaPoint(barTime, lastC.ema21, lastC.ema50, lastC.ema200);
                if (!wsIsFresh) {
                    state.currentCandleState = {
                        time: lastC.time, open: lastC.open, high: lastC.high,
                        low: lastC.low, close: lastC.close, volume: lastC.volume
                    };
                    if (Chart) Chart.updateLiveCandle(state.currentCandleState);
                    if (state.latestRec && state.latestRec.current_price > 0) {
                        Ws.updateRealtimePriceAndPositionUI(state.latestRec.current_price, state.activeSymbol);
                    }
                }
            } else if (symbolChanged && curPairInfo && curPairInfo.price > 0) {
                Ws.updateRealtimePriceAndPositionUI(curPairInfo.price, state.activeSymbol);
            }

            Order.renderAdvisorRecommendation(state.latestRec, state.activeSymbol);
            if (Menu && typeof Menu.syncAdvisorBadge === 'function') {
                Menu.syncAdvisorBadge(state.latestRec);
            }

            const keepPlan = Boolean(opts.keepLoadedPlan) || Boolean(state.loadedScannerPlan && state.loadedScannerPlan.symbol === state.activeSymbol);
            if (recMatchesSymbol && !keepPlan && (!state.userEditedInputs || symbolChanged)) {
                Order.fillRecommendedParams(symbolChanged);
            } else {
                Order.updateEstimatedMargin();
            }
            Order.updateExecutionButtonsUI();
            Order.renderLoadedPlanBanner();

            Tables.renderOpenPositionRow(data.state, state.lastLivePrice > 0 ? state.lastLivePrice : (state.latestRec ? state.latestRec.current_price : 0));

            if (Chart) {
                const levelRec = state.latestRec || (state.loadedScannerPlan && state.loadedScannerPlan.symbol === data.symbol ? state.loadedScannerPlan : null);
                Chart.updateLevels(levelRec, data.state, data.symbol);
            }

            if (Array.isArray(data.scanner) && data.scanner.length > 0) {
                state.cachedScannerList = data.scanner;
                if (state.scannerViewMode === 'dynamic') Tables.renderScannerTable(state.cachedScannerList, false);
            } else if (state.cachedScannerList.length === 0 && state.walletScannerList.length === 0) {
                Tables.renderScannerTable([], false);
            }

            Tables.renderTradeHistory(data.history);
            Tables.renderSystemLogs(data.logs);
            if (Menu && typeof Menu.syncCounts === 'function') Menu.syncCounts();
            if (Menu && typeof Menu.syncViewState === 'function') Menu.syncViewState();
            if (global.BotDocsView && typeof global.BotDocsView.syncLiveTelemetry === 'function') {
                global.BotDocsView.syncLiveTelemetry();
            }
        } catch (_err) {
            state.consecutiveStatusErrors += 1;
            updateSyncStalenessUI(true);
            if (state.consecutiveStatusErrors === 3) {
                UI.showToast('Mất kết nối tạm thời với máy chủ Dashboard (/api/status). Đang tự động thử lại...', 'error', 6000);
            }
        } finally {
            state.activeStatusRequests = Math.max(0, state.activeStatusRequests - 1);
        }
    }

    // =========================================================================
    // Header & Global User Actions
    // =========================================================================
    async function selectSymbol(sym) {
        if (!sym) return;
        if (Drawer) Drawer.close();
        const symInput = document.getElementById('symbol-input');
        if (symInput) symInput.value = sym;
        state.loadedScannerPlan = null;
        state.userEditedInputs = false;
        Order.setOrderValidationMessage('');
        await updateSettings({ keepLoadedPlan: false });
    }

    async function onMarketModeChange() {
        const mode = document.getElementById('market-select').value;
        const levSel = document.getElementById('lev-select');
        if (mode === 'SPOT') {
            const curLev = parseInt(levSel.value || '5', 10);
            if (curLev > 1) state.lastFuturesLeverage = curLev;
            levSel.value = '1';
            levSel.disabled = true;
        } else {
            const restored = Math.max(1, state.lastFuturesLeverage || 5);
            ensureLeverageOption(restored);
            levSel.value = String(restored);
            levSel.disabled = false;
        }
        Order.updateEstimatedMargin();
        Order.updateExecutionButtonsUI();
        await updateSettings();
    }

    async function onLeverageChange() {
        const mode = document.getElementById('market-select').value;
        const lev = Math.max(1, parseInt(document.getElementById('lev-select').value || '5', 10));
        if (mode === 'FUTURES') state.lastFuturesLeverage = lev;
        Order.updateEstimatedMargin();
        await updateSettings();
    }

    async function updateSettings(opts = {}) {
        const symInput = document.getElementById('symbol-input');
        const rawSym = (symInput ? symInput.value : '').trim().toUpperCase();
        if (!rawSym) {
            UI.showToast('Vui lòng nhập tên cặp coin (VD: BTC/USDT hoặc SOL)!', 'warning');
            if (symInput && state.activeSymbol) symInput.value = state.activeSymbol;
            return false;
        }

        const cleanSym = AppState.normalizeTradingSymbol(rawSym);
        if (symInput) symInput.value = cleanSym;

        const tf = document.getElementById('tf-select').value;
        const mode = document.getElementById('market-select').value;
        const levSel = document.getElementById('lev-select');
        const lev = mode === 'SPOT' ? 1 : Math.max(1, parseInt(levSel.value || String(state.lastFuturesLeverage || 5), 10));
        if (mode === 'FUTURES') state.lastFuturesLeverage = lev;

        const switchingSymbol = cleanSym !== state.activeSymbol;
        const keepLoadedPlan = Boolean(opts.keepLoadedPlan);

        if (!keepLoadedPlan) {
            state.userEditedInputs = false;
            state.loadedScannerPlan = null;
        }

        state.settingsUpdateInFlight = true;
        if (switchingSymbol) {
            Ws.closeActiveSymbolWs();
            state.lastLivePrice = 0;
        }

        const switchBtn = document.getElementById('btn-switch-symbol');
        if (switchBtn) switchBtn.disabled = true;

        try {
            const url = `/api/action?cmd=settings&symbol=${encodeURIComponent(cleanSym)}&tf=${encodeURIComponent(tf)}&mode=${encodeURIComponent(mode)}&lev=${encodeURIComponent(lev)}`;
            const data = await UI.apiAction(url);
            if (!data.ok) {
                UI.showToast(data.message || `Không thể chuyển sang ${cleanSym}!`, 'error');
                if (symInput && state.activeSymbol) symInput.value = state.activeSymbol;
                state.settingsUpdateInFlight = false;
                if (switchingSymbol && state.activeSymbol) {
                    Ws.connectBinanceWebSocket(state.activeSymbol, state.activeTf);
                }
                await fetchStatus(false);
                return false;
            }
            if (!keepLoadedPlan) UI.showToast(data.message || `Đã cập nhật ${cleanSym}`, 'success', 3500);
            state.settingsUpdateInFlight = false;
            await fetchStatus(true, { keepLoadedPlan });
            return true;
        } finally {
            state.settingsUpdateInFlight = false;
            if (switchBtn) switchBtn.disabled = false;
        }
    }

    async function scanMarketNow(mode = 'dynamic') {
        if (state.isScanningMarket) {
            UI.showToast('Hệ thống đang quét tín hiệu, vui lòng chờ giây lát...', 'info', 2500);
            return;
        }
        Tables.switchBottomTab('scanner');
        state.isScanningMarket = true;

        const btn = document.getElementById('btn-scan');
        const walletPill = document.getElementById('scanpill-wallet');
        if (btn) {
            btn.disabled = true;
            btn.textContent = '⏳ Đang phân tích 7 lớp...';
        }
        if (walletPill) walletPill.disabled = true;

        try {
            const data = await UI.apiAction(`/api/action?cmd=scan&mode=${encodeURIComponent(mode)}`);
            if (!data.ok) {
                UI.showToast(data.message || 'Lỗi khi quét tín hiệu thị trường!', 'error');
                return;
            }
            if (Array.isArray(data.scanner)) {
                if (mode === 'wallet') {
                    state.scannerViewMode = 'wallet';
                    state.walletScannerList = data.scanner;
                } else {
                    state.scannerViewMode = 'dynamic';
                    state.cachedScannerList = data.scanner;
                }
                Tables.updateScannerPillStates();
                Tables.renderScannerTable(getActiveScannerSource(), true);
            }
            UI.showToast(data.message || 'Đã hoàn tất quét tín hiệu!', 'success');
        } finally {
            state.isScanningMarket = false;
            if (btn) {
                btn.disabled = false;
                btn.textContent = '🔍 Quét Tín Hiệu Ngay';
            }
            if (walletPill) walletPill.disabled = false;
        }
    }

    async function switchTradingPlatform(targetPlatformOpt) {
        if (Menu && typeof Menu.closeAll === 'function') Menu.closeAll();
        const platSel = document.getElementById('platform-select');
        const rawPlat = targetPlatformOpt || (platSel ? platSel.value : '') || 'BINANCE';
        const plat = String(rawPlat).trim().toUpperCase();
        const prevPlat = state.activePlatform || 'BINANCE';

        if (platSel) platSel.value = plat;

        state.envSwitchInFlight = true;
        if (platSel) platSel.disabled = true;
        const envStr = state.isTestnetEnv ? 'TESTNET' : 'MAINNET';
        UI.showToast(`⏳ Đang chuyển sàn giao dịch sang ${plat} (${envStr})...`, 'info', 3500);
        state.userEditedInputs = false;
        state.loadedScannerPlan = null;
        Ws.closeActiveSymbolWs();
        state.lastLivePrice = 0;

        try {
            const data = await UI.apiAction(`/api/action?cmd=switch_platform&platform=${encodeURIComponent(plat)}&env=${encodeURIComponent(envStr)}`);
            if (!data.ok) {
                if (platSel) platSel.value = prevPlat;
                UI.showToast(data.message || `Không thể chuyển sang sàn ${plat}!`, 'error');
                if (plat === 'MT5' && global.OnboardingModal && typeof global.OnboardingModal.openOnboardingModal === 'function') {
                    global.OnboardingModal.openOnboardingModal(
                        'TESTNET',
                        'MT5',
                        UI.escapeHtml(data.message || 'Không thể kết nối MetaTrader 5.'),
                        'error'
                    );
                }
                return false;
            }
            state.activePlatform = plat;
            if (data.platform_info && typeof data.platform_info === 'object') {
                state.platformInfo = Object.assign({}, state.platformInfo, data.platform_info);
            }
            if (data.auto_fallback_to_demo) {
                UI.showToast(
                    data.message || 'Chưa phát hiện MetaTrader 5 Desktop (IPC -10003) — Đã tự động kích hoạt MT5 Demo Engine ($10,000 USD)!',
                    'warning',
                    7500
                );
            } else {
                UI.showToast(data.message || `Đã chuyển sang sàn ${plat} thành công!`, 'success');
            }
        } finally {
            state.envSwitchInFlight = false;
            if (platSel) platSel.disabled = false;
        }
        await fetchStatus(true);
        return true;
    }

    async function switchAccountEnv() {
        const envSel = document.getElementById('env-select');
        if (!envSel) return;
        const targetEnv = envSel.value;
        const prevEnv = state.isTestnetEnv ? 'TESTNET' : 'MAINNET';
        const isMt5 = state.activePlatform === 'MT5';

        if (targetEnv === 'MAINNET' && state.isTestnetEnv) {
            const confirmed = await UI.confirmAction(
                isMt5
                    ? {
                        title: '⚠️ Chuyển sang TÀI KHOẢN MT5 LIVE (Tài Khoản Thực Trên Terminal MT5)?',
                        message: 'Mọi lệnh mở, đóng hoặc Auto Bot trên MT5 LIVE sẽ khớp lệnh TIỀN THẬT trực tiếp qua phần mềm MetaTrader 5 Desktop (Exness / ICMarkets / FTMO...) trên máy tính của bạn.',
                        details: 'Môi trường hiện tại: MT5 DEMO ($10,000 Sim)\nMôi trường đích: MT5 LIVE (Tài Khoản Thực Trên Terminal MT5)',
                        confirmText: 'Xác nhận sang MT5 LIVE',
                        cancelText: 'Giữ MT5 DEMO',
                        danger: true
                    }
                    : {
                        title: '⚠️ Chuyển sang TÀI KHOẢN SÀN CHÍNH (MAINNET)?',
                        message: `Mọi lệnh mở, đóng hoặc Auto Bot trên MAINNET sẽ sử dụng TIỀN THẬT trên tài khoản ${state.activePlatform || 'Binance'} của bạn.`,
                        details: 'Môi trường hiện tại: TESTNET (Tiền Ảo)\nMôi trường đích: MAINNET (Tiền Thật)',
                        confirmText: 'Xác nhận sang MAINNET',
                        cancelText: 'Giữ TESTNET',
                        danger: true
                    }
            );
            if (!confirmed) {
                envSel.value = prevEnv;
                return;
            }
        }

        state.envSwitchInFlight = true;
        envSel.disabled = true;
        const label = isMt5
            ? (targetEnv === 'TESTNET' ? 'Tài Khoản MT5 DEMO ($10k Sim)' : 'Tài Khoản MT5 LIVE (Sàn Thực)')
            : (targetEnv === 'TESTNET' ? 'Tài Khoản Thử Nghiệm (Testnet)' : 'Tài Khoản Sàn Chính (Mainnet)');
        UI.showToast(`⏳ Đang chuyển sang ${label} và đồng bộ số dư...`, 'info', 4000);
        state.userEditedInputs = false;
        state.loadedScannerPlan = null;

        try {
            const data = await UI.apiAction(`/api/action?cmd=switch_env&env=${encodeURIComponent(targetEnv)}`);
            if (!data.ok) {
                envSel.value = targetEnv === 'MAINNET' && isMt5 ? 'TESTNET' : prevEnv;
                UI.showToast(data.message || `Chuyển sang ${targetEnv} thất bại!`, 'error');
                if (targetEnv === 'MAINNET' && isMt5 && global.OnboardingModal && typeof global.OnboardingModal.openOnboardingModal === 'function') {
                    global.OnboardingModal.openOnboardingModal(
                        'MAINNET',
                        'MT5',
                        UI.escapeHtml(data.message || 'Chưa phát hiện kết nối MetaTrader 5 Desktop (IPC -10003). Vui lòng xem hướng dẫn 4 bước bên dưới!'),
                        'error'
                    );
                }
                return;
            }
            if (data.auto_fallback_to_demo) {
                UI.showToast(data.message, 'warning', 7500);
            } else {
                UI.showToast(data.message || `Đã chuyển sang ${label}!`, 'success');
            }
        } finally {
            state.envSwitchInFlight = false;
            envSel.disabled = false;
        }
        await fetchStatus(true);
    }

    async function syncTestnetWalletNow() {
        if (state.isSyncingWallet) return;
        state.isSyncingWallet = true;
        const btns = [document.getElementById('btn-sync-wallet'), document.getElementById('btn-sync-wallet-tab2')];
        btns.forEach((b) => { if (b) b.disabled = true; });
        const platLabel = (state.platformInfo && state.platformInfo.label) || state.activePlatform || 'Binance';
        UI.showToast(`Đang đồng bộ số dư thực tế từ sàn ${platLabel}...`, 'info', 3000);
        try {
            const data = await UI.apiAction('/api/action?cmd=sync_wallet');
            UI.showToast(data.message || (data.ok ? 'Đã đồng bộ ví.' : 'Lỗi đồng bộ ví.'), data.ok ? 'success' : 'error');
            await fetchStatus(false);
        } finally {
            state.isSyncingWallet = false;
            btns.forEach((b) => { if (b) b.disabled = false; });
        }
    }

    async function resetAccountBalance() {
        if (state.isResettingWallet) return;
        if (state.isTestnetEnv) {
            const isMt5 = state.activePlatform === 'MT5';
            const quote = isMt5 ? 'USD' : 'USDT';
            const envName = isMt5 ? 'MT5 Demo' : 'Ví Testnet';
            const confirmed = await UI.confirmAction({
                title: `⚖️ Đặt Lại ${envName} về 10,000 ${quote}?`,
                message: `Thao tác này sẽ cân bằng số dư ${envName} về 10,000 ${quote} và XÓA toàn bộ lịch sử giao dịch thử nghiệm hiện tại.`,
                confirmText: `Đặt lại 10,000 ${quote}`,
                cancelText: 'Hủy bỏ',
                danger: true
            });
            if (!confirmed) return;
        }

        state.isResettingWallet = true;
        const btns = [document.getElementById('btn-reset-wallet'), document.getElementById('btn-reset-wallet-tab2')];
        btns.forEach((b) => { if (b) b.disabled = true; });
        UI.showToast('Đang đồng bộ / cân bằng lại số dư ví...', 'info', 3000);

        try {
            const data = await UI.apiAction('/api/action?cmd=reset_account&target=10000');
            UI.showToast(data.message || (data.ok ? 'Đã cân bằng ví.' : 'Không thể cân bằng ví!'), data.ok ? 'success' : 'error');
            await fetchStatus(false);
        } finally {
            state.isResettingWallet = false;
            btns.forEach((b) => { if (b) b.disabled = false; });
        }
    }

    async function toggleAuto() {
        if (state.isTogglingAuto) return;
        if (!state.autoTradingEnabled) {
            if (global.TradeModals && typeof global.TradeModals.openAutoBotModal === 'function') {
                global.TradeModals.openAutoBotModal();
                return;
            }
        }

        state.isTogglingAuto = true;
        const btn = document.getElementById('btn-toggle-auto');
        if (btn) btn.disabled = true;
        try {
            const data = await UI.apiAction('/api/action?cmd=toggle_auto');
            UI.showToast(data.message || (data.ok ? 'Đã tắt Auto Bot.' : 'Không thể đổi trạng thái Auto Bot!'), data.ok ? 'success' : 'error');
            await fetchStatus(false);
        } finally {
            state.isTogglingAuto = false;
            if (btn) btn.disabled = false;
        }
    }

    function resetLayout() {
        if (Layout && typeof Layout.resetLayout === 'function') {
            return Layout.resetLayout();
        }
        return null;
    }

    function toggleWalletBar(force) {
        if (Layout && typeof Layout.toggleWalletBar === 'function') {
            return Layout.toggleWalletBar(force);
        }
        return false;
    }

    function openAiAdvisorView() {
        if (Menu && typeof Menu.closeAll === 'function') Menu.closeAll();
        if (Drawer && Drawer.isOpen()) Drawer.close();
        if (Chart && Chart.isFullscreen()) Chart.toggleFullscreen(false);
        Tables.switchBottomTab('advisor');
        const bottomEl = document.getElementById('bottom-section');
        if (bottomEl) {
            bottomEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
        }
    }

    function openBotTechDocsView() {
        if (Menu && typeof Menu.closeAll === 'function') Menu.closeAll();
        if (Drawer && Drawer.isOpen()) Drawer.close();
        if (Chart && Chart.isFullscreen()) Chart.toggleFullscreen(false);
        Tables.switchBottomTab('techdocs');
        if (global.BotDocsView && typeof global.BotDocsView.render === 'function') {
            global.BotDocsView.render();
        }
        const bottomEl = document.getElementById('bottom-section');
        if (bottomEl) {
            bottomEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
        }
    }

    // =========================================================================
    // Delegated Event Wiring & Escape Priority Handler
    // =========================================================================
    function bindDelegatedEvents() {
        const symInput = document.getElementById('symbol-input');
        if (symInput) {
            symInput.addEventListener('keydown', (e) => {
                if (e.key === 'Enter') {
                    e.preventDefault();
                    updateSettings();
                }
            });
        }

        // Unified Escape key priority: Confirm Modal -> OnboardingModal -> TradeModals -> MenuBar Dropdown -> Markets/Wallet Drawer -> Chart Fullscreen
        document.addEventListener('keydown', (e) => {
            if (e.key !== 'Escape') return;
            if (UI.isConfirmModalOpen && UI.isConfirmModalOpen()) return;
            if (global.OnboardingModal && typeof global.OnboardingModal.isOpen === 'function' && global.OnboardingModal.isOpen()) {
                e.preventDefault();
                global.OnboardingModal.closeOnboardingModal();
                return;
            }
            if (global.TradeModals && typeof global.TradeModals.isAnyModalOpen === 'function' && global.TradeModals.isAnyModalOpen()) {
                e.preventDefault();
                global.TradeModals.closeAnyOpenModal();
                return;
            }
            if (Menu && typeof Menu.isMenuOpen === 'function' && Menu.isMenuOpen()) {
                e.preventDefault();
                Menu.closeAll();
                return;
            }
            if (Drawer && Drawer.isOpen()) {
                e.preventDefault();
                Drawer.close();
                return;
            }
            if (Chart && Chart.isFullscreen()) {
                e.preventDefault();
                Chart.toggleFullscreen(false);
            }
        });

        // Guard against DOM rebuild click-drops while clicking table rows/buttons
        document.addEventListener('pointerdown', (e) => {
            if (e.target && e.target.closest('tbody')) state.isPointerDownInTable = true;
        }, true);
        const releasePointer = () => { state.isPointerDownInTable = false; };
        document.addEventListener('pointerup', releasePointer, true);
        document.addEventListener('pointercancel', releasePointer, true);

        const scannerTbody = document.getElementById('scanner-tbody');
        if (scannerTbody) {
            scannerTbody.addEventListener('click', (e) => {
                const planBtn = e.target.closest('.btn-load-plan');
                if (planBtn && planBtn.dataset.symbol) {
                    Order.loadScannerPlan(planBtn.dataset.symbol, e);
                    return;
                }
                const tr = e.target.closest('tr[data-symbol]');
                if (tr && tr.dataset.symbol) Order.loadScannerPlan(tr.dataset.symbol, e);
            });
        }

        const openPosTbody = document.getElementById('open-position-tbody');
        if (openPosTbody) {
            openPosTbody.addEventListener('click', (e) => {
                const actionEl = e.target.closest('[data-action]');
                if (!actionEl) return;
                const action = actionEl.dataset.action;
                const posId = actionEl.dataset.posId || '';
                if (action === 'breakeven') Order.moveSlToBreakeven(posId, actionEl);
                else if (action === 'close-pos') Order.closePosition(posId, actionEl);
                else if (action === 'edit-tpsl' && global.TradeModals) global.TradeModals.openEditTpSlModal(posId);
                else if (action === 'select-symbol' && actionEl.dataset.symbol) selectSymbol(actionEl.dataset.symbol);
            });
        }

        ['side-markets-tbody', 'side-wallet-tbody', 'full-markets-tbody', 'full-portfolio-tbody'].forEach((id) => {
            const tbody = document.getElementById(id);
            if (!tbody) return;
            tbody.addEventListener('click', (e) => {
                const btn = e.target.closest('.btn-select-sym');
                if (btn && btn.dataset.symbol) {
                    e.stopPropagation();
                    selectSymbol(btn.dataset.symbol);
                    return;
                }
                const tr = e.target.closest('tr[data-symbol]');
                if (tr && tr.dataset.symbol) selectSymbol(tr.dataset.symbol);
            });
        });
    }

    // =========================================================================
    // Export Global Functions for Inline HTML Event Handlers
    // =========================================================================
    Object.assign(global, {
        switchTradingPlatform,
        switchAccountEnv,
        updateSettings,
        onMarketModeChange,
        onLeverageChange,
        toggleAuto,
        syncTestnetWalletNow,
        resetAccountBalance,
        selectSymbol,
        scanMarketNow,
        switchSideTab: (tabName) => Drawer && Drawer.switchTab(tabName, { focusInput: true }),
        resetLayout,
        toggleWalletBar,
        openAiAdvisorView,
        openBotTechDocsView,
        renderSideMarkets: Tables.renderSideMarkets,
        renderSideWallet: Tables.renderSideWallet,
        renderFullMarketsTable: Tables.renderFullMarketsTable,
        renderFullPortfolioTable: Tables.renderFullPortfolioTable,
        setMarketFilter: Tables.setMarketFilter,
        setWalletFilter: Tables.setWalletFilter,
        setScannerFilter: Tables.setScannerFilter,
        switchBottomTab: Tables.switchBottomTab,
        jumpToOpenPositions: Order.jumpToOpenPositions,
        flipOrderPlanDirection: Order.flipOrderPlanDirection,
        clearLoadedPlan: Order.clearLoadedPlan,
        selectTpTarget: Order.selectTpTarget,
        fillRecommendedParams: Order.fillRecommendedParams,
        onOrderInputChange: Order.onOrderInputChange,
        executeCustomTrade: Order.executeCustomTrade,
        closePosition: Order.closePosition,
        closeAllPositions: Order.closeAllPositions,
        moveSlToBreakeven: Order.moveSlToBreakeven,
        loadScannerPlan: Order.loadScannerPlan
    });

    // =========================================================================
    // Boot Sequence
    // =========================================================================
    Ws.init({
        fetchStatus,
        onRenderOpenPositions: Tables.renderOpenPositionRow,
        onRenderMarketTables: Tables.renderAllMarketTables,
        onPatchScannerPrices: Tables.patchScannerLivePrices,
        onUpdateEstimatedMargin: Order.updateEstimatedMargin
    });

    Order.init({ updateSettings, selectSymbol, fetchStatus });
    if (global.TradeModals && typeof global.TradeModals.init === 'function') {
        global.TradeModals.init({ fetchStatus });
    }
    if (global.OnboardingModal && typeof global.OnboardingModal.init === 'function') {
        global.OnboardingModal.init({ fetchStatus });
    }
    if (global.BotDocsView && typeof global.BotDocsView.init === 'function') {
        global.BotDocsView.init();
    }

    Drawer.init({
        onTabOpened: (tab) => {
            if (tab === 'wallet') Tables.renderSideWallet(false);
            else Tables.renderSideMarkets(false);
        }
    });

    bindDelegatedEvents();
    if (Layout && typeof Layout.init === 'function') Layout.init();
    if (Chart) Chart.init();
    if (Menu && typeof Menu.init === 'function') {
        Menu.init({
            openAiAdvisorView,
            openBotTechDocsView,
            toggleWalletBar,
            resetLayout,
            syncWallet: syncTestnetWalletNow,
            resetWallet: resetAccountBalance,
            toggleAuto,
            scanMarketNow
        });
    }

    Ws.connectAllMarketMiniTicker();
    fetchStatus(true);
    setInterval(() => fetchStatus(false), CONFIG.STATUS_POLL_MS);
    setInterval(() => updateSyncStalenessUI(state.consecutiveStatusErrors >= 3), CONFIG.STALE_CHECK_MS);
})(window);
