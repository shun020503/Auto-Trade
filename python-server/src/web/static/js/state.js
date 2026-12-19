/**
 * AppState - Single Source of Truth (SSOT) for Binance Quant Terminal frontend state,
 * shared configuration constants, and pure domain selectors.
 *
 * Exposes global API: window.AppState
 */
(function (global) {
    'use strict';

    const CONFIG = Object.freeze({
        SPOT_WS_ENDPOINTS: Object.freeze([
            'wss://data-stream.binance.vision/stream',
            'wss://stream.binance.com:443/stream',
            'wss://stream.binance.com:9443/stream'
        ]),
        ALL_MARKET_WS_ENDPOINTS: Object.freeze([
            'wss://data-stream.binance.vision/ws/!miniTicker@arr',
            'wss://stream.binance.com:443/ws/!miniTicker@arr',
            'wss://stream.binance.com:9443/ws/!miniTicker@arr'
        ]),
        STATUS_POLL_MS: 1000,
        STALE_CHECK_MS: 5000,
        STALE_THRESHOLD_MS: 25000,
        WS_FRESH_MS: 3500,
        SIDE_RENDER_THROTTLE_MS: 750,
        UI_TICK_THROTTLE_MS: 250,
        SLTP_TICK_COOLDOWN_MS: 750,
        DEFAULT_MAX_AUTO_POSITIONS: 2,
        BOTTOM_TABS: Object.freeze(['positions', 'advisor', 'techdocs', 'portfolio', 'markets', 'scanner', 'history', 'logs']),
        MARKET_FILTERS: Object.freeze(['popular', 'all', 'gainers', 'losers', 'held']),
        WALLET_FILTERS: Object.freeze(['tradeable', 'priority', 'all']),
        SCANNER_FILTERS: Object.freeze(['all', 'top', 'long', 'short'])
    });

    const state = {
        // Domain snapshots from /api/status
        latestRec: null,
        currentState: null,
        currentAccount: null,
        currentPortfolio: null,
        autoTradingStatus: null,
        exchangePairsList: [],
        exchangePairsMap: {},
        cachedScannerList: [],
        walletScannerList: [],

        // Active trading context
        activePlatform: 'BINANCE',
        platformInfo: {
            platform: 'BINANCE',
            label: 'Binance',
            unit_label: 'Coin',
            quote_currency: 'USDT',
            mt5_terminal_connected: false
        },
        activeSymbol: '',
        activeTf: '',
        activeMode: 'FUTURES',
        isTestnetEnv: true,
        lastFuturesLeverage: 5,
        autoTradingEnabled: false,

        // Chart, candle & order panel state
        chartInitialized: false,
        currentCandleState: null,
        userEditedInputs: false,
        selectedTpTier: 2,
        loadedScannerPlan: null,

        // Table filter & view state
        marketFilterMode: 'popular',
        walletFilterMode: 'tradeable',
        scannerFilterMode: 'all',
        scannerViewMode: 'dynamic', // 'dynamic' | 'wallet'

        // Live WebSocket state (shared across modules)
        wsActiveConnected: false,
        lastWsMessageTs: 0,
        lastLivePrice: 0,

        // Concurrency & request sequencing guards
        statusReqSeq: 0,
        latestAppliedReqId: 0,
        activeStatusRequests: 0,
        settingsUpdateInFlight: false,
        envSwitchInFlight: false,
        isSubmittingOrder: false,
        isClosingPosition: false,
        isMovingBreakeven: false,
        isScanningMarket: false,
        isSyncingWallet: false,
        isResettingWallet: false,
        isTogglingAuto: false,
        isPointerDownInTable: false,

        // Backend sync staleness tracking
        consecutiveStatusErrors: 0,
        lastBackendUpdatedAt: '',
        lastBackendSyncChangeTs: Date.now(),
        lastServerSyncOkTs: 0
    };

    // =========================================================================
    // SSOT SELECTORS
    // =========================================================================
    function getOpenPositions(st) {
        const target = st !== undefined ? st : state.currentState;
        if (!target) return [];
        if (Array.isArray(target.positions)) {
            return target.positions.filter((p) => p && p.symbol && Number(p.amount) > 0);
        }
        if (target.in_position && target.symbol) {
            return [{ ...target, id: target.id || target.entry_order_id || 'POS-LEGACY' }];
        }
        return [];
    }

    function getOpenPositionsForSymbol(sym, st) {
        const targetSym = sym || state.activeSymbol;
        if (!targetSym) return [];
        return getOpenPositions(st).filter((p) => p.symbol === targetSym);
    }

    function getMatchingRec() {
        if (state.latestRec && state.latestRec.symbol && state.latestRec.symbol === state.activeSymbol) {
            return state.latestRec;
        }
        if (state.loadedScannerPlan && state.loadedScannerPlan.symbol === state.activeSymbol) {
            return state.loadedScannerPlan;
        }
        return null;
    }

    function getEffectiveActivePrice() {
        if (
            state.loadedScannerPlan &&
            state.loadedScannerPlan.locked &&
            Number(state.loadedScannerPlan.current_price) > 0
        ) {
            return Number(state.loadedScannerPlan.current_price);
        }
        if (state.lastLivePrice > 0) return state.lastLivePrice;
        const pairInfo = state.exchangePairsMap[state.activeSymbol];
        if (pairInfo && pairInfo.price > 0) return pairInfo.price;
        const rec = getMatchingRec();
        if (rec && rec.current_price > 0) return Number(rec.current_price);
        return 0;
    }

    function inferInputPlanSide() {
        const refP = getEffectiveActivePrice();
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');
        const sl = slEl ? parseFloat(slEl.value) : NaN;
        const tp = tpEl ? parseFloat(tpEl.value) : NaN;
        if (refP > 0 && Number.isFinite(sl) && sl > 0 && Number.isFinite(tp) && tp > 0) {
            if (sl < refP && tp > refP) return 'LONG';
            if (sl > refP && tp < refP) return 'SHORT';
        }
        if (
            state.loadedScannerPlan &&
            state.loadedScannerPlan.symbol === state.activeSymbol &&
            state.loadedScannerPlan.side
        ) {
            return state.loadedScannerPlan.side;
        }
        const rec = getMatchingRec();
        return rec ? (rec.recommended_side || null) : null;
    }

    function getActiveScannerSource() {
        return state.scannerViewMode === 'wallet' && state.walletScannerList.length > 0
            ? state.walletScannerList
            : state.cachedScannerList;
    }

    function isWsActiveFresh() {
        return state.wsActiveConnected && (Date.now() - state.lastWsMessageTs < CONFIG.WS_FRESH_MS);
    }

    function getAutoStatusSummary() {
        const raw = state.autoTradingStatus && typeof state.autoTradingStatus === 'object'
            ? state.autoTradingStatus
            : null;
        const enabled = raw && raw.enabled !== undefined
            ? Boolean(raw.enabled)
            : Boolean(state.autoTradingEnabled);
        const maxPositions = raw && Number(raw.max_positions) > 0
            ? Number(raw.max_positions)
            : CONFIG.DEFAULT_MAX_AUTO_POSITIONS;
        const maxCoins = raw && Number(raw.max_coins) > 0
            ? Number(raw.max_coins)
            : 40;
        const allowedSymbols = raw && Array.isArray(raw.allowed_symbols)
            ? raw.allowed_symbols
            : [];
        const capitalPerTradePct = raw && Number(raw.capital_per_trade_pct) > 0
            ? Number(raw.capital_per_trade_pct)
            : 30.0;
        const riskPerTradePct = raw && Number(raw.risk_per_trade_pct) > 0
            ? Number(raw.risk_per_trade_pct)
            : 1.5;
        const maxTotalCapitalPct = raw && Number(raw.max_total_capital_pct) > 0
            ? Number(raw.max_total_capital_pct)
            : 60.0;
        const maxTotalRiskPct = raw && Number(raw.max_total_risk_pct) > 0
            ? Number(raw.max_total_risk_pct)
            : 3.0;
        const estCapitalPerTradeUsdt = raw ? (Number(raw.est_capital_per_trade_usdt) || 0) : 0;
        const estMaxLossPerTradeUsdt = raw ? (Number(raw.est_max_loss_per_trade_usdt) || 0) : 0;
        const estMaxTotalLossUsdt = raw ? (Number(raw.est_max_total_loss_usdt) || 0) : 0;
        const minConfluenceScore = raw && Number(raw.min_confluence_score) > 0
            ? Number(raw.min_confluence_score)
            : 62;
        const minWinProbability = raw && Number(raw.min_win_probability) > 0
            ? Number(raw.min_win_probability)
            : 68;
        const openPositionsCount = raw && raw.open_positions_count !== undefined && raw.open_positions_count !== null
            ? Number(raw.open_positions_count)
            : getOpenPositions(state.currentState).length;
        const lastRunAt = raw && raw.last_run_at ? String(raw.last_run_at) : '';
        const lastDecision = raw && raw.last_decision ? String(raw.last_decision) : '';
        const topCandidates = raw && Array.isArray(raw.top_candidates) ? raw.top_candidates : [];

        return {
            enabled,
            maxPositions,
            maxCoins,
            allowedSymbols,
            capitalPerTradePct,
            riskPerTradePct,
            maxTotalCapitalPct,
            maxTotalRiskPct,
            estCapitalPerTradeUsdt,
            estMaxLossPerTradeUsdt,
            estMaxTotalLossUsdt,
            minConfluenceScore,
            minWinProbability,
            openPositionsCount,
            lastRunAt,
            lastDecision,
            topCandidates,
            hasBackendDetails: Boolean(raw)
        };
    }

    const MT5_UNIT_SPECS = Object.freeze({
        'XAU/USD': { contractSize: 100, mode: 'quote_usd' },
        'XAG/USD': { contractSize: 5000, mode: 'quote_usd' },
        'WTI/USD': { contractSize: 1000, mode: 'quote_usd' },
        'UKOIL': { contractSize: 1000, mode: 'quote_usd' },
        'EUR/USD': { contractSize: 100000, mode: 'quote_usd' },
        'GBP/USD': { contractSize: 100000, mode: 'quote_usd' },
        'AUD/USD': { contractSize: 100000, mode: 'quote_usd' },
        'NZD/USD': { contractSize: 100000, mode: 'quote_usd' },
        'USD/JPY': { contractSize: 100000, mode: 'base_usd' },
        'USD/CAD': { contractSize: 100000, mode: 'base_usd' },
        'USD/CHF': { contractSize: 100000, mode: 'base_usd' },
        'EUR/JPY': { contractSize: 100000, mode: 'cross_jpy' },
        'GBP/JPY': { contractSize: 100000, mode: 'cross_jpy' },
        'EUR/GBP': { contractSize: 100000, mode: 'quote_gbp' },
        'US30': { contractSize: 1, mode: 'quote_usd' },
        'NAS100': { contractSize: 1, mode: 'quote_usd' },
        'SPX500': { contractSize: 1, mode: 'quote_usd' },
        'BTC/USD': { contractSize: 1, mode: 'quote_usd' },
        'ETH/USD': { contractSize: 1, mode: 'quote_usd' },
        'BNB/USD': { contractSize: 1, mode: 'quote_usd' },
        'SOL/USD': { contractSize: 1, mode: 'quote_usd' }
    });

    const MT5_SYMBOL_ALIAS_MAP = Object.freeze({
        XAU: 'XAU/USD',
        GOLD: 'XAU/USD',
        XAUUSD: 'XAU/USD',
        XAG: 'XAG/USD',
        SILVER: 'XAG/USD',
        XAGUSD: 'XAG/USD',
        WTI: 'WTI/USD',
        WTIUSD: 'WTI/USD',
        USOIL: 'WTI/USD',
        XTIUSD: 'WTI/USD',
        UKOIL: 'UKOIL',
        EURUSD: 'EUR/USD',
        GBPUSD: 'GBP/USD',
        USDJPY: 'USD/JPY',
        AUDUSD: 'AUD/USD',
        USDCAD: 'USD/CAD',
        USDCHF: 'USD/CHF',
        NZDUSD: 'NZD/USD',
        EURGBP: 'EUR/GBP',
        EURJPY: 'EUR/JPY',
        GBPJPY: 'GBP/JPY',
        US30: 'US30',
        DJ30: 'US30',
        WS30: 'US30',
        NAS100: 'NAS100',
        USTEC: 'NAS100',
        US100: 'NAS100',
        SPX500: 'SPX500',
        US500: 'SPX500',
        BTCUSD: 'BTC/USD',
        ETHUSD: 'ETH/USD',
        BNBUSD: 'BNB/USD',
        SOLUSD: 'SOL/USD'
    });

    function normalizeTradingSymbol(rawSym, isMt5Opt) {
        const clean = String(rawSym || '').trim().toUpperCase();
        if (!clean) return '';
        const isMt5 = isMt5Opt !== undefined ? Boolean(isMt5Opt) : (state.activePlatform === 'MT5');

        if (clean.includes('/')) {
            if (isMt5) {
                const parts = clean.split('/');
                const b = parts[0];
                const q = parts[1];
                if (b === 'US30' || b === 'NAS100' || b === 'SPX500') return b;
                if (q === 'USDT' && MT5_UNIT_SPECS[`${b}/USD`]) return `${b}/USD`;
            }
            return clean;
        }

        if (isMt5) {
            if (MT5_SYMBOL_ALIAS_MAP[clean]) return MT5_SYMBOL_ALIAS_MAP[clean];
            if (/^[A-Z]{6}$/.test(clean)) return `${clean.slice(0, 3)}/${clean.slice(3)}`;
            if (/^[A-Z]{2,5}\d+$/.test(clean)) return clean;
            return `${clean}/USD`;
        }

        if (/^(XAUUSD|XAGUSD|WTIUSD|USOIL|UKOIL|EURUSD|GBPUSD|USDJPY|AUDUSD|USDCAD|USDCHF|NZDUSD|EURJPY|GBPJPY|US30|NAS100|SPX500|BTCUSD|ETHUSD)$/.test(clean)) {
            return MT5_SYMBOL_ALIAS_MAP[clean] || clean;
        }

        return `${clean}/USDT`;
    }

    function resolveCanonicalMt5Key(rawSym) {
        const clean = String(rawSym || '').trim().toUpperCase();
        if (!clean) return '';
        if (MT5_UNIT_SPECS[clean]) return clean;
        if (MT5_SYMBOL_ALIAS_MAP[clean]) return MT5_SYMBOL_ALIAS_MAP[clean];
        const noSlash = clean.replace('/', '');
        if (MT5_SYMBOL_ALIAS_MAP[noSlash]) return MT5_SYMBOL_ALIAS_MAP[noSlash];
        if (!clean.includes('/') && /^[A-Z]{6}$/.test(clean)) {
            const slash = `${clean.slice(0, 3)}/${clean.slice(3)}`;
            if (MT5_UNIT_SPECS[slash]) return slash;
        }
        return clean;
    }

    /**
     * SSOT unit economics for both Crypto (/USDT) and MT5 Lot instruments (Metals, Oil, Forex, Indices, CFDs).
     * Matches backend contract_size & value_per_point USD math 100%.
     */
    function getSymbolUnitEconomics(symbol, refPrice, posOrRec) {
        const rawSym = String(symbol || (posOrRec && posOrRec.symbol) || state.activeSymbol || '').trim().toUpperCase();
        const fallbackP = posOrRec ? Number(posOrRec.current_price || posOrRec.entry_price || 0) : 0;
        const price = Number(refPrice) > 0 ? Number(refPrice) : (Number.isFinite(fallbackP) && fallbackP > 0 ? fallbackP : 0);

        const canonSym = resolveCanonicalMt5Key(rawSym);
        const spec = MT5_UNIT_SPECS[canonSym] || null;
        const isUsdtPair = rawSym.endsWith('/USDT');

        const isMt5 = !isUsdtPair && (
            state.activePlatform === 'MT5' ||
            Boolean(spec) ||
            Boolean(posOrRec && (
                posOrRec.platform === 'MT5' ||
                posOrRec.unit_label === 'Lot' ||
                Number(posOrRec.contract_size) > 1
            ))
        );

        const backendVpp = posOrRec ? Number(posOrRec.value_per_point) : NaN;
        const hasBackendVpp = Number.isFinite(backendVpp) && backendVpp > 0;

        if (!isMt5) {
            return {
                contractSize: 1,
                valuePerPoint: hasBackendVpp ? backendVpp : 1,
                marginPerUnit: price > 0 ? price : 0,
                quoteCurrency: 'USDT',
                isLot: false
            };
        }

        const backendCs = posOrRec ? Number(posOrRec.contract_size) : NaN;
        const defaultCs = spec
            ? spec.contractSize
            : ((canonSym.startsWith('USD/') || /^[A-Z]{3}\/[A-Z]{3}$/.test(canonSym)) ? 100000 : 1);
        const contractSize = (Number.isFinite(backendCs) && backendCs > 0) ? backendCs : defaultCs;

        const mode = spec
            ? spec.mode
            : (canonSym.startsWith('USD/') ? 'base_usd' : (canonSym.endsWith('/JPY') ? 'cross_jpy' : 'quote_usd'));

        let fallbackVpp = contractSize;
        let marginPerUnit = price > 0 ? (contractSize * price) : 0;

        if (mode === 'base_usd') {
            marginPerUnit = contractSize;
            fallbackVpp = price > 0 ? (contractSize / price) : 0;
        } else if (mode === 'cross_jpy') {
            const jpyPair = state.exchangePairsMap['USD/JPY'];
            const usdjpy = (jpyPair && Number(jpyPair.price) > 0) ? Number(jpyPair.price) : 150.0;
            fallbackVpp = contractSize / usdjpy;
            marginPerUnit = price > 0 ? ((contractSize * price) / usdjpy) : contractSize;
        } else if (mode === 'quote_gbp') {
            const gbpPair = state.exchangePairsMap['GBP/USD'];
            const gbpusd = (gbpPair && Number(gbpPair.price) > 0) ? Number(gbpPair.price) : 1.29;
            fallbackVpp = contractSize * gbpusd;
            marginPerUnit = price > 0 ? (contractSize * price * gbpusd) : contractSize;
        }

        const backendMpu = posOrRec ? Number(posOrRec.margin_per_unit || posOrRec.notional_per_lot) : NaN;
        if (Number.isFinite(backendMpu) && backendMpu > 0) {
            marginPerUnit = backendMpu;
        }

        const effectiveVpp = (mode === 'base_usd' && fallbackVpp > 0)
            ? fallbackVpp
            : (hasBackendVpp ? backendVpp : fallbackVpp);

        return {
            contractSize,
            valuePerPoint: effectiveVpp,
            marginPerUnit,
            quoteCurrency: 'USD',
            isLot: true
        };
    }

    function isPlanValidForPrice(planSide, sl, tp, liveP) {
        if (!(liveP > 0) || !(sl > 0) || !(tp > 0)) return false;
        if (planSide === 'LONG') return sl < liveP && tp > liveP;
        if (planSide === 'SHORT') return sl > liveP && tp < liveP;
        return false;
    }

    global.AppState = {
        CONFIG,
        state,
        getOpenPositions,
        getOpenPositionsForSymbol,
        getMatchingRec,
        getEffectiveActivePrice,
        inferInputPlanSide,
        getActiveScannerSource,
        isWsActiveFresh,
        getAutoStatusSummary,
        normalizeTradingSymbol,
        getSymbolUnitEconomics,
        isPlanValidForPrice
    };
})(window);
