/**
 * TradeModals - Dedicated SOLID UI controller for:
 *  1. Auto Bot Setup & Capital/Risk Configuration Modal (#auto-bot-modal)
 *  2. Live Open Position Take-Profit / Stop-Loss Editor Modal (#edit-tpsl-modal)
 *
 * Exposes global API: window.TradeModals
 */
(function (global) {
    'use strict';

    const UI = global.UIHelpers;
    const AppState = global.AppState;
    const { state, getOpenPositions, getAutoStatusSummary } = AppState;

    let callbacks = {
        fetchStatus: null
    };

    let autoModalOpen = false;
    let isSavingAutoConfig = false;
    let activeAutoPreset = 'standard';

    let tpslModalOpen = false;
    let isSavingTpSl = false;
    let editingPosId = '';
    let editingPosSnapshot = null;

    function syncBodyModalClass() {
        if (document && document.body && document.body.classList) {
            const onbOpen = Boolean(
                global.OnboardingModal &&
                typeof global.OnboardingModal.isOpen === 'function' &&
                global.OnboardingModal.isOpen()
            );
            document.body.classList.toggle('trade-modal-open', Boolean(autoModalOpen || tpslModalOpen || onbOpen));
        }
    }

    const AUTO_PRESETS = Object.freeze({
        safe: {
            maxPositions: 2,
            maxCoins: 40,
            capitalPct: 20,
            riskPct: 1.0,
            minScore: 66,
            minWin: 70
        },
        standard: {
            maxPositions: 2,
            maxCoins: 40,
            capitalPct: 30,
            riskPct: 1.5,
            minScore: 62,
            minWin: 68
        },
        aggressive: {
            maxPositions: 3,
            maxCoins: 45,
            capitalPct: 35,
            riskPct: 2.5,
            minScore: 58,
            minWin: 64
        }
    });

    function clampNum(val, min, max, fallback) {
        const n = UI.toNum(val, NaN);
        return Number.isFinite(n) ? UI.clamp(n, min, max) : fallback;
    }

    function getReferenceBalance() {
        const acct = state.currentAccount;
        if (!acct) return 10000;
        const avail = Number(acct.available_balance);
        const wallet = Number(acct.wallet_balance);
        if (Number.isFinite(avail) && avail > 0) return avail;
        if (Number.isFinite(wallet) && wallet > 0) return wallet;
        return state.isTestnetEnv ? 10000 : 0;
    }

    function getEffectiveLeverage() {
        if (state.activeMode === 'SPOT') return 1;
        return Math.max(1, parseInt(state.lastFuturesLeverage || 5, 10));
    }

    function resolvePositionMarkPrice(pos) {
        if (!pos) return 0;
        const entry = Number(pos.entry_price || 0);
        if (pos.symbol === state.activeSymbol && state.lastLivePrice > 0) {
            return state.lastLivePrice;
        }
        const pairInfo = state.exchangePairsMap[pos.symbol];
        if (pairInfo && Number(pairInfo.price) > 0) {
            return Number(pairInfo.price);
        }
        return entry;
    }

    // =========================================================================
    // 1. AUTO BOT SETUP & RISK VERIFICATION MODAL (#auto-bot-modal)
    // =========================================================================
    function syncMaxPosPills(maxPos) {
        [1, 2, 3, 5].forEach((n) => {
            const pill = document.getElementById(`auto-pos-pill-${n}`);
            if (pill) pill.classList.toggle('active', Number(maxPos) === n);
        });
    }

    function syncPresetButtons(presetName) {
        activeAutoPreset = presetName || '';
        ['safe', 'standard', 'aggressive'].forEach((key) => {
            const btn = document.getElementById(`auto-preset-${key}`);
            if (btn) btn.classList.toggle('active', key === activeAutoPreset);
        });
    }

    function getActiveQuoteUnit() {
        const isMt5 = state.activePlatform === 'MT5';
        return (state.platformInfo && state.platformInfo.quote_currency) || (isMt5 ? 'USD' : 'USDT');
    }

    function readAutoModalInputs() {
        const isMt5 = state.activePlatform === 'MT5';
        const maxPosEl = document.getElementById('auto-cfg-max-pos');
        const maxCoinsEl = document.getElementById('auto-cfg-max-coins');
        const symbolsEl = document.getElementById('auto-cfg-symbols');
        const capPctEl = document.getElementById('auto-cfg-capital-pct');
        const riskPctEl = document.getElementById('auto-cfg-risk-pct');
        const minScoreEl = document.getElementById('auto-cfg-min-score');
        const minWinEl = document.getElementById('auto-cfg-min-win');

        const maxPos = Math.round(clampNum(maxPosEl ? maxPosEl.value : 2, 1, 10, 2));
        const maxCoins = Math.round(clampNum(maxCoinsEl ? maxCoinsEl.value : 40, 5, 60, 40));
        const capitalPct = Number(clampNum(capPctEl ? capPctEl.value : 30, 2, 95, 30).toFixed(1));
        const riskPct = Number(clampNum(riskPctEl ? riskPctEl.value : 1.5, 0.2, 15, 1.5).toFixed(2));
        const minScore = Math.round(clampNum(minScoreEl ? minScoreEl.value : 62, 45, 95, 62));
        const minWin = Math.round(clampNum(minWinEl ? minWinEl.value : 68, 50, 90, 68));
        const rawSymbols = symbolsEl ? String(symbolsEl.value || '').trim().toUpperCase() : '';
        const cleanSymbols = rawSymbols
            .split(/[\s,;]+/)
            .map((s) => AppState.normalizeTradingSymbol(s, isMt5))
            .filter(Boolean)
            .join(',');

        return {
            maxPos,
            maxCoins,
            capitalPct,
            riskPct,
            minScore,
            minWin,
            cleanSymbols
        };
    }

    function updateAutoRiskPreview() {
        const isMt5 = state.activePlatform === 'MT5';
        const quoteUnit = getActiveQuoteUnit();
        const unitName = isMt5 ? 'Lot' : 'coin';
        const cfg = readAutoModalInputs();
        syncMaxPosPills(cfg.maxPos);

        const matchedPreset = Object.keys(AUTO_PRESETS).find((k) => {
            const p = AUTO_PRESETS[k];
            return p.maxPositions === cfg.maxPos &&
                Math.abs(p.capitalPct - cfg.capitalPct) < 0.05 &&
                Math.abs(p.riskPct - cfg.riskPct) < 0.05;
        });
        syncPresetButtons(matchedPreset || '');

        const balance = getReferenceBalance();
        const lev = getEffectiveLeverage();
        const envTag = isMt5
            ? (state.isTestnetEnv ? 'MT5 DEMO' : 'MT5 LIVE')
            : (state.isTestnetEnv ? 'TESTNET (Tiền Ảo)' : 'MAINNET (Tiền Thật)');

        const capOneVal = balance * (cfg.capitalPct / 100.0);
        const notionalOneVal = capOneVal * lev;
        const totalCapPct = Math.min(95.0, Number((cfg.maxPos * cfg.capitalPct).toFixed(1)));
        const totalCapVal = balance * (totalCapPct / 100.0);

        const riskOneVal = balance * (cfg.riskPct / 100.0);
        const totalRiskPct = Number((cfg.maxPos * cfg.riskPct).toFixed(2));
        const totalRiskVal = balance * (totalRiskPct / 100.0);
        const safeQuote = UI.escapeHtml(quoteUnit);

        const balEl = document.getElementById('auto-prev-balance');
        const capOneEl = document.getElementById('auto-prev-cap-one');
        const riskOneEl = document.getElementById('auto-prev-risk-one');
        const riskTotEl = document.getElementById('auto-prev-risk-total');

        if (balEl) {
            balEl.textContent = `${UI.formatUsdt(balance)} ${quoteUnit} (${envTag})`;
            balEl.style.color = state.isTestnetEnv ? '#38bdf8' : 'var(--green)';
        }
        if (capOneEl) {
            capOneEl.innerHTML =
                `Tối đa <strong style="color:var(--yellow);">${cfg.capitalPct}% vốn ≈ ${UI.formatUsdt(capOneVal)} ${safeQuote} / lệnh</strong> ` +
                `<span style="color:var(--muted);">(Quy mô vị thế x${lev} ≈ ${UI.formatUsdt(notionalOneVal)} ${safeQuote})</span>`;
        }
        if (riskOneEl) {
            riskOneEl.innerHTML =
                `Tối đa <strong style="color:var(--red);">${cfg.riskPct.toFixed(2)}% vốn ≈ -${UI.formatUsdt(riskOneVal)} ${safeQuote} / lệnh</strong> ` +
                `<span style="color:var(--muted);">(Khối lượng ${UI.escapeHtml(unitName)} tự động co giãn theo khoảng cách Stop-Loss để nếu chạm SL cũng chỉ mất tối đa con số này)</span>`;
        }
        if (riskTotEl) {
            riskTotEl.innerHTML =
                `<strong style="color:var(--red);">${cfg.maxPos} lệnh × ${cfg.riskPct.toFixed(2)}% = ${totalRiskPct.toFixed(2)}% tổng vốn ≈ -${UI.formatUsdt(totalRiskVal)} ${safeQuote}</strong> ` +
                `<span style="color:var(--muted);">| Tổng vốn ký quỹ tối đa: <strong style="color:var(--yellow);">≤${totalCapPct}% (≈ ${UI.formatUsdt(totalCapVal)} ${safeQuote})</strong></span>`;
        }
    }

    function setAutoMaxPositions(count) {
        const el = document.getElementById('auto-cfg-max-pos');
        if (el) el.value = String(clampNum(count, 1, 10, 2));
        updateAutoRiskPreview();
    }

    function applyAutoPreset(presetName) {
        const preset = AUTO_PRESETS[presetName];
        if (!preset) return;

        const setVal = (id, val) => {
            const el = document.getElementById(id);
            if (el) el.value = String(val);
        };
        setVal('auto-cfg-max-pos', preset.maxPositions);
        setVal('auto-cfg-max-coins', preset.maxCoins);
        setVal('auto-cfg-capital-pct', preset.capitalPct);
        setVal('auto-cfg-risk-pct', preset.riskPct);
        setVal('auto-cfg-min-score', preset.minScore);
        setVal('auto-cfg-min-win', preset.minWin);

        syncPresetButtons(presetName);
        updateAutoRiskPreview();
    }

    function openAutoBotModal() {
        if (global.MenuBar && typeof global.MenuBar.closeAll === 'function') {
            global.MenuBar.closeAll();
        }
        if (tpslModalOpen) closeEditTpSlModal();

        const modal = document.getElementById('auto-bot-modal');
        if (!modal) return;

        const isMt5 = state.activePlatform === 'MT5';
        const summary = getAutoStatusSummary();
        const setVal = (id, val) => {
            const el = document.getElementById(id);
            if (el) el.value = String(val);
        };

        setVal('auto-cfg-max-pos', summary.maxPositions || 2);
        setVal('auto-cfg-max-coins', summary.maxCoins || 40);
        setVal('auto-cfg-symbols', Array.isArray(summary.allowedSymbols) ? summary.allowedSymbols.join(', ') : '');
        setVal('auto-cfg-capital-pct', summary.capitalPerTradePct || 30);
        setVal('auto-cfg-risk-pct', summary.riskPerTradePct || 1.5);
        setVal('auto-cfg-min-score', summary.minConfluenceScore || 62);
        setVal('auto-cfg-min-win', summary.minWinProbability || 68);

        const symbolsEl = document.getElementById('auto-cfg-symbols');
        if (symbolsEl) {
            symbolsEl.placeholder = isMt5
                ? 'Để trống = Toàn danh mục MT5 (ưu tiên XAU/USD, EUR/USD, GBP/USD, US30) hoặc nhập VD: XAU/USD, EUR/USD, US30'
                : 'Để trống = Toàn sàn (ưu tiên BTC, ETH, BNB) hoặc nhập VD: BTC/USDT, ETH/USDT, SOL/USDT';
        }

        const envBadge = document.getElementById('auto-modal-env-badge');
        if (envBadge) {
            if (isMt5) {
                envBadge.textContent = state.isTestnetEnv
                    ? '🧪 MT5 DEMO ($10k Sim)'
                    : '🏦 MT5 LIVE (Sàn Thực)';
            } else {
                envBadge.textContent = state.isTestnetEnv
                    ? '🧪 TESTNET (Tiền Ảo)'
                    : '🏦 MAINNET (Tiền Thật)';
            }
            envBadge.className = 'badge ' + (state.isTestnetEnv ? 'badge-blue' : 'badge-green');
        }

        const saveEnableBtn = document.getElementById('btn-auto-save-enable');
        if (saveEnableBtn) {
            saveEnableBtn.textContent = summary.enabled
                ? '🚀 Lưu & Giữ Auto Bot Chạy'
                : '🚀 Lưu & Bật Auto Bot Ngay';
        }

        updateAutoRiskPreview();

        modal.style.display = 'flex';
        modal.setAttribute('aria-hidden', 'false');
        autoModalOpen = true;
        syncBodyModalClass();
    }

    function closeAutoBotModal() {
        const modal = document.getElementById('auto-bot-modal');
        if (modal) {
            modal.style.display = 'none';
            modal.setAttribute('aria-hidden', 'true');
        }
        autoModalOpen = false;
        syncBodyModalClass();
    }

    async function saveAutoBotConfig(enableNow = false) {
        if (isSavingAutoConfig) return;
        const cfg = readAutoModalInputs();

        isSavingAutoConfig = true;
        const btnSaveOnly = document.getElementById('btn-auto-save-only');
        const btnSaveEnable = document.getElementById('btn-auto-save-enable');
        if (btnSaveOnly) btnSaveOnly.disabled = true;
        if (btnSaveEnable) btnSaveEnable.disabled = true;

        try {
            let url =
                `/api/action?cmd=auto_config` +
                `&max_positions=${encodeURIComponent(cfg.maxPos)}` +
                `&max_coins=${encodeURIComponent(cfg.maxCoins)}` +
                `&capital_pct=${encodeURIComponent(cfg.capitalPct)}` +
                `&risk_pct=${encodeURIComponent(cfg.riskPct)}` +
                `&min_score=${encodeURIComponent(cfg.minScore)}` +
                `&min_win=${encodeURIComponent(cfg.minWin)}` +
                `&symbols=${encodeURIComponent(cfg.cleanSymbols)}`;
            if (enableNow) {
                url += '&enable=1';
            }

            const data = await UI.apiAction(url);
            if (!data.ok) {
                UI.showToast(data.message || 'Không thể lưu cấu hình Auto Bot!', 'error');
                return;
            }

            UI.showToast(
                data.message || (enableNow
                    ? `Đã bật Auto Bot (${cfg.maxPos} lệnh • Vốn ≤${cfg.capitalPct}%/lệnh • Rủi ro ${cfg.riskPct}%/lệnh)!`
                    : 'Đã lưu cấu hình tham số Auto Bot!'),
                'success'
            );
            closeAutoBotModal();
            if (typeof callbacks.fetchStatus === 'function') {
                await callbacks.fetchStatus(false);
            }
        } finally {
            isSavingAutoConfig = false;
            if (btnSaveOnly) btnSaveOnly.disabled = false;
            if (btnSaveEnable) btnSaveEnable.disabled = false;
        }
    }

    // =========================================================================
    // 2. OPEN POSITION TP / SL EDITOR MODAL (#edit-tpsl-modal)
    // =========================================================================
    function findOpenPositionById(posId) {
        const positions = getOpenPositions(state.currentState);
        if (positions.length === 0) return null;
        if (!posId) return positions[0];
        return positions.find((p, idx) => {
            const id = String(p.id || p.entry_order_id || `POS-${idx + 1}`);
            return id === String(posId);
        }) || null;
    }

    function updateTpSlLivePreview() {
        const pos = editingPosSnapshot;
        if (!pos) return;

        const isLong = pos.side === 'LONG';
        const entry = Number(pos.entry_price || 0);
        const mark = resolvePositionMarkPrice(pos) || entry;
        const amt = Number(pos.amount || 0);
        const lev = Math.max(1, parseInt(pos.leverage || 1, 10));
        const econ = AppState.getSymbolUnitEconomics(pos.symbol, mark || entry, pos);
        const quoteUnit = econ.quoteCurrency;
        const safeQuote = UI.escapeHtml(quoteUnit);
        const margin = Number(pos.margin_used) > 0 ? Number(pos.margin_used) : ((amt * econ.marginPerUnit) / lev);

        const tpInput = document.getElementById('edit-pos-tp');
        const slInput = document.getElementById('edit-pos-sl');
        const tpPrevEl = document.getElementById('edit-tp-pnl-preview');
        const slPrevEl = document.getElementById('edit-sl-pnl-preview');

        const newTp = tpInput ? parseFloat(tpInput.value) : NaN;
        const newSl = slInput ? parseFloat(slInput.value) : NaN;

        if (tpPrevEl) {
            if (!Number.isFinite(newTp) || newTp <= 0) {
                tpPrevEl.textContent = 'Nhập mức giá Chốt lời (Take-Profit) hợp lệ (> 0).';
                tpPrevEl.className = 'tpsl-live-preview is-warn';
            } else if ((isLong && newTp <= mark) || (!isLong && newTp >= mark)) {
                tpPrevEl.textContent = isLong
                    ? `⚠️ Giá TP mới (${UI.formatSmartPrice(newTp)}) phải CAO HƠN giá Mark hiện tại (${UI.formatSmartPrice(mark)}) cho vị thế LONG!`
                    : `⚠️ Giá TP mới (${UI.formatSmartPrice(newTp)}) phải THẤP HƠN giá Mark hiện tại (${UI.formatSmartPrice(mark)}) cho vị thế SHORT!`;
                tpPrevEl.className = 'tpsl-live-preview is-error';
            } else {
                const tpPnl = (isLong ? (newTp - entry) : (entry - newTp)) * amt * econ.valuePerPoint;
                const tpRoe = margin > 0 ? (tpPnl / margin) * 100 : 0;
                const distPct = mark > 0 ? (Math.abs(newTp - mark) / mark) * 100 : 0;
                const roeSign = tpRoe > 0 ? '+' : '';
                tpPrevEl.innerHTML =
                    `💰 Dự kiến khi chạm TP mới: <strong>${UI.formatUsdt(tpPnl, true)} ${safeQuote} (${roeSign}${tpRoe.toFixed(2)}% ROE)</strong> ` +
                    `<span style="color:var(--muted);">• Cách giá Mark ${distPct.toFixed(2)}%</span>`;
                tpPrevEl.className = 'tpsl-live-preview is-profit';
            }
        }

        if (slPrevEl) {
            if (!Number.isFinite(newSl) || newSl <= 0) {
                slPrevEl.textContent = 'Nhập mức giá Cắt lỗ (Stop-Loss) hợp lệ (> 0).';
                slPrevEl.className = 'tpsl-live-preview is-warn';
            } else if ((isLong && newSl >= mark) || (!isLong && newSl <= mark)) {
                slPrevEl.textContent = isLong
                    ? `⚠️ Giá SL mới (${UI.formatSmartPrice(newSl)}) phải THẤP HƠN giá Mark hiện tại (${UI.formatSmartPrice(mark)}) cho vị thế LONG!`
                    : `⚠️ Giá SL mới (${UI.formatSmartPrice(newSl)}) phải CAO HƠN giá Mark hiện tại (${UI.formatSmartPrice(mark)}) cho vị thế SHORT!`;
                slPrevEl.className = 'tpsl-live-preview is-error';
            } else {
                const slPnl = (isLong ? (newSl - entry) : (entry - newSl)) * amt * econ.valuePerPoint;
                const slRoe = margin > 0 ? (slPnl / margin) * 100 : 0;
                const distPct = mark > 0 ? (Math.abs(mark - newSl) / mark) * 100 : 0;
                const roeSign = slRoe > 0 ? '+' : '';
                if (slPnl >= -0.005) {
                    slPrevEl.innerHTML =
                        `🛡️ Khóa lãi / Hòa vốn an toàn tại SL mới: <strong>${UI.formatUsdt(slPnl, true)} ${safeQuote} (${roeSign}${slRoe.toFixed(2)}% ROE)</strong> ` +
                        `<span style="color:var(--muted);">• Cách giá Mark ${distPct.toFixed(2)}%</span>`;
                    slPrevEl.className = 'tpsl-live-preview is-profit';
                } else {
                    slPrevEl.innerHTML =
                        `📉 Nếu chạm SL mới: <strong>${UI.formatUsdt(slPnl, true)} ${safeQuote} (${roeSign}${slRoe.toFixed(2)}% ROE)</strong> ` +
                        `<span style="color:var(--muted);">• Cách giá Mark ${distPct.toFixed(2)}%</span>`;
                    slPrevEl.className = 'tpsl-live-preview is-loss';
                }
            }
        }
    }

    function openEditTpSlModal(posId) {
        if (global.MenuBar && typeof global.MenuBar.closeAll === 'function') {
            global.MenuBar.closeAll();
        }
        if (autoModalOpen) closeAutoBotModal();

        const pos = findOpenPositionById(posId);
        if (!pos) {
            UI.showToast('Không tìm thấy vị thế đang mở để chỉnh sửa TP/SL!', 'warning');
            return;
        }

        const modal = document.getElementById('edit-tpsl-modal');
        if (!modal) return;

        editingPosId = String(pos.id || pos.entry_order_id || posId || '');
        editingPosSnapshot = { ...pos };

        const isLong = pos.side === 'LONG';
        const entry = Number(pos.entry_price || 0);
        const mark = resolvePositionMarkPrice(pos) || entry;
        const amt = Number(pos.amount || 0);
        const lev = Math.max(1, parseInt(pos.leverage || 1, 10));
        const econ = AppState.getSymbolUnitEconomics(pos.symbol, mark || entry, pos);
        const quoteUnit = econ.quoteCurrency;
        const margin = Number(pos.margin_used) > 0 ? Number(pos.margin_used) : ((amt * econ.marginPerUnit) / lev);
        const curPnl = (isLong ? (mark - entry) : (entry - mark)) * amt * econ.valuePerPoint;
        const curRoe = margin > 0 ? (curPnl / margin) * 100 : 0;
        const unitLabel = econ.isLot ? 'Lot' : (String(pos.symbol || '').split('/')[0] || 'Coin');
        const modeLabel = pos.market_mode === 'SPOT' ? 'SPOT 1x' : `FUTURES x${lev}`;

        const tpLblEl = document.querySelector('label[for="edit-pos-tp"]');
        const slLblEl = document.querySelector('label[for="edit-pos-sl"]');
        if (tpLblEl) tpLblEl.textContent = `1. Giá Chốt Lời Mới — Take-Profit (${quoteUnit})`;
        if (slLblEl) slLblEl.textContent = `2. Giá Cắt Lỗ Mới — Stop-Loss (${quoteUnit})`;

        const titleEl = document.getElementById('tpsl-pos-title');
        if (titleEl) {
            titleEl.innerHTML =
                `<strong style="font-size:14px; color:var(--yellow);">${UI.escapeHtml(pos.symbol)}</strong> ` +
                `<span class="badge ${isLong ? 'badge-green' : 'badge-red'}">${UI.escapeHtml(pos.side)} • ${UI.escapeHtml(modeLabel)}</span> ` +
                `<span style="color:#cbd5e1; font-size:12px; font-weight:600;">Khối lượng: ${UI.escapeHtml(amt)} ${UI.escapeHtml(unitLabel)}</span>`;
        }

        const entryEl = document.getElementById('tpsl-entry-val');
        const markEl = document.getElementById('tpsl-mark-val');
        const pnlEl = document.getElementById('tpsl-cur-pnl');
        if (entryEl) entryEl.textContent = `${UI.formatSmartPrice(entry)} ${quoteUnit}`;
        if (markEl) {
            markEl.textContent = `${UI.formatSmartPrice(mark)} ${quoteUnit}`;
            markEl.style.color = curPnl >= 0 ? 'var(--green)' : 'var(--red)';
        }
        if (pnlEl) {
            const sign = curRoe > 0 ? '+' : '';
            pnlEl.textContent = `${UI.formatUsdt(curPnl, true)} ${quoteUnit} (${sign}${curRoe.toFixed(2)}%)`;
            pnlEl.style.color = curPnl >= 0 ? 'var(--green)' : 'var(--red)';
        }

        const tpSign = isLong ? '+' : '-';
        [2, 4, 6, 10].forEach((pct) => {
            const btn = document.getElementById(`btn-tpsl-tp-${pct}`);
            if (btn) btn.textContent = `${tpSign}${pct}%`;
        });

        const tp1Btn = document.getElementById('btn-tpsl-tp1-rec');
        const tp3Btn = document.getElementById('btn-tpsl-tp3-rec');
        if (tp1Btn) {
            const hasTp1 = Number(pos.tp1_price) > 0;
            tp1Btn.style.display = hasTp1 ? 'inline-flex' : 'none';
            if (hasTp1) tp1Btn.textContent = `TP1 Gợi ý (${UI.formatSmartPrice(pos.tp1_price)})`;
        }
        if (tp3Btn) {
            const hasTp3 = Number(pos.tp3_price) > 0;
            tp3Btn.style.display = hasTp3 ? 'inline-flex' : 'none';
            if (hasTp3) tp3Btn.textContent = `TP3 Gợi ý (${UI.formatSmartPrice(pos.tp3_price)})`;
        }

        const slSign = isLong ? '-' : '+';
        [
            { id: 'btn-tpsl-sl-15', pct: '1.5' },
            { id: 'btn-tpsl-sl-25', pct: '2.5' },
            { id: 'btn-tpsl-sl-40', pct: '4.0' }
        ].forEach((item) => {
            const btn = document.getElementById(item.id);
            if (btn) btn.textContent = `${slSign}${item.pct}%`;
        });

        const tpInput = document.getElementById('edit-pos-tp');
        const slInput = document.getElementById('edit-pos-sl');
        if (tpInput) tpInput.value = Number(pos.take_profit) > 0 ? UI.formatRawPrice(pos.take_profit) : '';
        if (slInput) slInput.value = Number(pos.stop_loss) > 0 ? UI.formatRawPrice(pos.stop_loss) : '';

        updateTpSlLivePreview();

        modal.style.display = 'flex';
        modal.setAttribute('aria-hidden', 'false');
        tpslModalOpen = true;
        syncBodyModalClass();
    }

    function closeEditTpSlModal() {
        const modal = document.getElementById('edit-tpsl-modal');
        if (modal) {
            modal.style.display = 'none';
            modal.setAttribute('aria-hidden', 'true');
        }
        tpslModalOpen = false;
        editingPosId = '';
        editingPosSnapshot = null;
        syncBodyModalClass();
    }

    function applyTpQuickPct(pctOrTier) {
        const pos = editingPosSnapshot;
        if (!pos) return;
        const tpInput = document.getElementById('edit-pos-tp');
        if (!tpInput) return;

        if (pctOrTier === 'tp1' && Number(pos.tp1_price) > 0) {
            tpInput.value = UI.formatRawPrice(pos.tp1_price);
            updateTpSlLivePreview();
            return;
        }
        if (pctOrTier === 'tp3' && Number(pos.tp3_price) > 0) {
            tpInput.value = UI.formatRawPrice(pos.tp3_price);
            updateTpSlLivePreview();
            return;
        }

        const pct = Math.abs(Number(pctOrTier) || 0);
        if (!(pct > 0)) return;

        const isLong = pos.side === 'LONG';
        const entry = Number(pos.entry_price || 0);
        const mark = resolvePositionMarkPrice(pos) || entry;
        const refPrice = isLong ? Math.max(entry, mark) : Math.min(entry, mark);
        const targetTp = isLong
            ? refPrice * (1 + pct / 100.0)
            : refPrice * Math.max(0.01, 1 - pct / 100.0);

        tpInput.value = UI.formatRawPrice(targetTp);
        updateTpSlLivePreview();
    }

    function applySlQuickPct(pct) {
        const pos = editingPosSnapshot;
        if (!pos) return;
        const slInput = document.getElementById('edit-pos-sl');
        if (!slInput) return;

        const isLong = pos.side === 'LONG';
        const entry = Number(pos.entry_price || 0);
        const mark = resolvePositionMarkPrice(pos) || entry;
        const absPct = Math.abs(Number(pct) || 0);

        if (absPct === 0) {
            if ((isLong && entry >= mark) || (!isLong && entry <= mark)) {
                UI.showToast(
                    `Chưa thể đặt SL Hòa vốn (${UI.formatSmartPrice(entry)}) vì vị thế đang tạm âm so với giá Mark (${UI.formatSmartPrice(mark)})!`,
                    'warning'
                );
            }
            slInput.value = UI.formatRawPrice(entry);
            updateTpSlLivePreview();
            return;
        }

        const refPrice = isLong ? Math.min(entry, mark) : Math.max(entry, mark);
        const targetSl = isLong
            ? refPrice * Math.max(0.01, 1 - absPct / 100.0)
            : refPrice * (1 + absPct / 100.0);

        slInput.value = UI.formatRawPrice(targetSl);
        updateTpSlLivePreview();
    }

    async function savePositionTpSl() {
        if (isSavingTpSl || !editingPosSnapshot || !editingPosId) return;

        const pos = editingPosSnapshot;
        const isLong = pos.side === 'LONG';
        const mark = resolvePositionMarkPrice(pos) || Number(pos.entry_price || 0);

        const tpInput = document.getElementById('edit-pos-tp');
        const slInput = document.getElementById('edit-pos-sl');
        const newTp = tpInput ? parseFloat(tpInput.value) : NaN;
        const newSl = slInput ? parseFloat(slInput.value) : NaN;

        if (!Number.isFinite(newTp) || newTp <= 0 || !Number.isFinite(newSl) || newSl <= 0) {
            UI.showToast('Vui lòng nhập đầy đủ giá Chốt lời (TP) và Cắt lỗ (SL) lớn hơn 0!', 'warning');
            return;
        }

        if (isLong) {
            if (newSl >= mark) {
                UI.showToast(`Với lệnh LONG, giá Cắt lỗ SL (${UI.formatSmartPrice(newSl)}) phải thấp hơn giá Mark hiện tại (${UI.formatSmartPrice(mark)})!`, 'error');
                return;
            }
            if (newTp <= mark) {
                UI.showToast(`Với lệnh LONG, giá Chốt lời TP (${UI.formatSmartPrice(newTp)}) phải cao hơn giá Mark hiện tại (${UI.formatSmartPrice(mark)})!`, 'error');
                return;
            }
        } else {
            if (newSl <= mark) {
                UI.showToast(`Với lệnh SHORT, giá Cắt lỗ SL (${UI.formatSmartPrice(newSl)}) phải cao hơn giá Mark hiện tại (${UI.formatSmartPrice(mark)})!`, 'error');
                return;
            }
            if (newTp >= mark) {
                UI.showToast(`Với lệnh SHORT, giá Chốt lời TP (${UI.formatSmartPrice(newTp)}) phải thấp hơn giá Mark hiện tại (${UI.formatSmartPrice(mark)})!`, 'error');
                return;
            }
        }

        isSavingTpSl = true;
        const saveBtn = document.getElementById('btn-save-tpsl');
        if (saveBtn) saveBtn.disabled = true;

        try {
            const url =
                `/api/action?cmd=update_tp_sl` +
                `&id=${encodeURIComponent(editingPosId)}` +
                `&sl=${encodeURIComponent(newSl)}` +
                `&tp=${encodeURIComponent(newTp)}`;
            const data = await UI.apiAction(url);
            if (!data.ok) {
                UI.showToast(data.message || 'Không thể cập nhật TP/SL cho vị thế!', 'error');
                return;
            }

            UI.showToast(
                data.message || `Đã cập nhật TP (${UI.formatSmartPrice(newTp)}) / SL (${UI.formatSmartPrice(newSl)}) cho ${pos.symbol}!`,
                'success'
            );
            closeEditTpSlModal();
            if (typeof callbacks.fetchStatus === 'function') {
                await callbacks.fetchStatus(false);
            }
        } finally {
            isSavingTpSl = false;
            if (saveBtn) saveBtn.disabled = false;
        }
    }

    function isAnyModalOpen() {
        return Boolean(autoModalOpen || tpslModalOpen);
    }

    function closeAnyOpenModal() {
        if (tpslModalOpen) {
            closeEditTpSlModal();
            return true;
        }
        if (autoModalOpen) {
            closeAutoBotModal();
            return true;
        }
        return false;
    }

    function init(cbs) {
        if (cbs && typeof cbs === 'object') {
            callbacks = Object.assign({}, callbacks, cbs);
        }

        const autoModal = document.getElementById('auto-bot-modal');
        if (autoModal && autoModal.dataset.bound !== '1') {
            autoModal.dataset.bound = '1';
            autoModal.addEventListener('click', (e) => {
                if (e.target === autoModal) closeAutoBotModal();
            });
        }

        const tpslModal = document.getElementById('edit-tpsl-modal');
        if (tpslModal && tpslModal.dataset.bound !== '1') {
            tpslModal.dataset.bound = '1';
            tpslModal.addEventListener('click', (e) => {
                if (e.target === tpslModal) closeEditTpSlModal();
            });
        }
    }

    global.TradeModals = {
        init,
        openAutoBotModal,
        closeAutoBotModal,
        saveAutoBotConfig,
        applyAutoPreset,
        setAutoMaxPositions,
        updateAutoRiskPreview,
        openEditTpSlModal,
        closeEditTpSlModal,
        applyTpQuickPct,
        applySlQuickPct,
        updateTpSlLivePreview,
        savePositionTpSl,
        isAnyModalOpen,
        closeAnyOpenModal
    };

    Object.assign(global, {
        openAutoBotModal,
        closeAutoBotModal,
        saveAutoBotConfig,
        applyAutoPreset,
        setAutoMaxPositions,
        updateAutoRiskPreview,
        openEditTpSlModal,
        closeEditTpSlModal,
        applyTpQuickPct,
        applySlQuickPct,
        updateTpSlLivePreview,
        savePositionTpSl
    });
})(window);
