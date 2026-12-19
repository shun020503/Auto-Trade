/**
 * OrderPanel - AI Quant Advisor rendering, Scanner Plan Loader (lock, flip, TP1/2/3),
 * live margin & R:R estimation, pre-flight order validation, and trade execution actions
 * (open, close, close-all, move SL to breakeven).
 *
 * Exposes global API: window.OrderPanel
 */
(function (global) {
    'use strict';

    const {
        escapeHtml,
        formatSmartPrice,
        formatUsdt,
        showToast,
        confirmAction,
        apiAction
    } = global.UIHelpers;
    const {
        state,
        getOpenPositions,
        getMatchingRec,
        getEffectiveActivePrice,
        inferInputPlanSide,
        getActiveScannerSource,
        getSymbolUnitEconomics,
        isPlanValidForPrice
    } = global.AppState;

    let callbacks = {
        updateSettings: null,
        selectSymbol: null,
        fetchStatus: null
    };

    function init(cbs) {
        callbacks = Object.assign({}, callbacks, cbs || {});
    }

    // =========================================================================
    // Order Box UI Helpers (TP tier, validation, buttons, banners, flash)
    // =========================================================================
    function setActiveTpButton(tier) {
        state.selectedTpTier = tier;
        [1, 2, 3].forEach((n) => {
            const btn = document.getElementById(`btn-tp-${n}`);
            if (btn) btn.classList.toggle('active', n === tier);
        });
    }

    function setOrderValidationMessage(msg, showFlipBtn = false) {
        const box = document.getElementById('order-validation-msg');
        if (!box) return;
        if (!msg) {
            box.style.display = 'none';
            box.innerHTML = '';
            return;
        }
        box.style.display = 'flex';
        box.innerHTML = `
            <span>${escapeHtml(msg)}</span>
            ${showFlipBtn ? `<button type="button" class="btn-outline btn-mini" onclick="flipOrderPlanDirection()">⇄ Đảo SL/TP</button>` : ''}
        `;
    }

    function updateExecutionButtonsUI() {
        const btnLong = document.getElementById('btn-exec-long');
        const btnShort = document.getElementById('btn-exec-short');
        if (!btnLong || !btnShort) return;

        const isSpot = state.activeMode === 'SPOT';
        const planSide = inferInputPlanSide();

        if (!state.isSubmittingOrder) {
            if (isSpot) {
                btnLong.textContent = planSide === 'LONG' ? '★ 💎 MUA SPOT (KHỚP KẾ HOẠCH)' : '💎 MUA GIAO NGAY (SPOT BUY)';
                btnShort.textContent = '🚫 SPOT KHÔNG SHORT';
                btnLong.disabled = false;
                btnShort.disabled = true;
            } else {
                btnLong.textContent = planSide === 'LONG' ? '★ ▲ VÀO LONG (KHỚP KẾ HOẠCH)' : '▲ VÀO LỆNH LONG (MUA)';
                btnShort.textContent = planSide === 'SHORT' ? '★ ▼ VÀO SHORT (KHỚP KẾ HOẠCH)' : '▼ VÀO LỆNH SHORT (BÁN)';
                btnLong.disabled = false;
                btnShort.disabled = false;
            }
        }

        btnLong.classList.toggle('btn-exec-recommended', !state.isSubmittingOrder && planSide === 'LONG');
        btnShort.classList.toggle('btn-exec-recommended', !state.isSubmittingOrder && !isSpot && planSide === 'SHORT');
    }

    function renderOrderPositionWarning(st) {
        const box = document.getElementById('order-pos-warning');
        const txt = document.getElementById('order-pos-warning-text');
        if (!box || !txt) return;

        const positions = getOpenPositions(st);
        if (positions.length > 0) {
            const symSet = Array.from(new Set(positions.map((p) => p.symbol)));
            const symPreview = symSet.length <= 3 ? symSet.join(', ') : `${symSet.slice(0, 3).join(', ')} +${symSet.length - 3}`;
            const sameSymCount = positions.filter((p) => p.symbol === state.activeSymbol).length;
            const extraNote = sameSymCount > 0 ? ` (${sameSymCount} lệnh trên ${state.activeSymbol})` : '';
            txt.textContent = `📌 Đang mở ${positions.length} vị thế: ${symPreview}${extraNote} — Có thể mở thêm lệnh mới!`;
            box.style.display = 'flex';
        } else {
            box.style.display = 'none';
            txt.textContent = '';
        }
    }

    function renderLoadedPlanBanner() {
        const box = document.getElementById('order-plan-banner');
        const txt = document.getElementById('order-plan-banner-text');
        const flipBtn = document.getElementById('btn-flip-plan');
        if (!box || !txt) return;

        const plan = state.loadedScannerPlan;
        if (!plan || (state.activeSymbol && plan.symbol !== state.activeSymbol && !plan.locked)) {
            box.style.display = 'none';
            return;
        }

        const side = inferInputPlanSide() || plan.side || 'LONG';
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');
        const slVal = slEl ? slEl.value : '';
        const tpVal = tpEl ? tpEl.value : '';
        const gradeTag = plan.signal_grade ? ` (${plan.signal_grade} • ${plan.confluence_score || '--'}/100)` : '';
        const syncingTag = plan.locked ? ' [Đang đồng bộ cặp...]' : '';

        txt.textContent = `📋 Đã nạp kế hoạch ${plan.symbol} • ${side}${gradeTag} | SL: ${formatSmartPrice(slVal)} • TP: ${formatSmartPrice(tpVal)}${syncingTag}`;
        box.className = 'order-banner order-banner-plan ' + (side === 'LONG' ? 'plan-long' : 'plan-short');
        box.style.display = 'flex';
        if (flipBtn) {
            flipBtn.style.display = state.activeMode === 'SPOT' ? 'none' : 'inline-block';
        }
    }

    function clearLoadedPlan() {
        state.loadedScannerPlan = null;
        renderLoadedPlanBanner();
        if (global.TableRenderers) {
            global.TableRenderers.renderScannerTable(getActiveScannerSource(), true);
        }
    }

    function jumpToOpenPositions() {
        if (global.TableRenderers) {
            global.TableRenderers.switchBottomTab('positions');
        }
        const bottomEl = document.getElementById('bottom-section');
        if (bottomEl) bottomEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
    }

    function flashOrderBox() {
        const box = document.getElementById('custom-order-box');
        if (!box) return;
        box.classList.remove('plan-flash');
        void box.offsetWidth;
        box.classList.add('plan-flash');
        setTimeout(() => box.classList.remove('plan-flash'), 1600);
    }

    // =========================================================================
    // Margin, R:R Estimator & Order Inputs
    // =========================================================================
    function syncOrderInputLabels(econ) {
        const amtLbl = document.querySelector('label[for="custom-amount"]');
        const slLbl = document.querySelector('label[for="custom-sl"]');
        const tpLbl = document.querySelector('label[for="custom-tp"]');
        const unitTxt = econ.isLot ? 'Lot' : 'Coin';
        const quoteTxt = econ.quoteCurrency;
        if (amtLbl) amtLbl.textContent = `Khối lượng (${unitTxt})`;
        if (slLbl) slLbl.textContent = `Stop-Loss (${quoteTxt})`;
        if (tpLbl) tpLbl.textContent = `Take-Profit (${quoteTxt})`;
    }

    function updateEstimatedMargin() {
        const amtEl = document.getElementById('custom-amount');
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');
        const mktEl = document.getElementById('market-select');
        const levEl = document.getElementById('lev-select');

        const amt = amtEl ? parseFloat(amtEl.value) : NaN;
        const sl = slEl ? parseFloat(slEl.value) : NaN;
        const tp = tpEl ? parseFloat(tpEl.value) : NaN;
        const price = getEffectiveActivePrice();
        const econ = getSymbolUnitEconomics(state.activeSymbol, price, getMatchingRec());
        const quote = econ.quoteCurrency;
        const mode = mktEl ? mktEl.value : state.activeMode;
        const lev = mode === 'FUTURES' ? Math.max(1, parseInt((levEl && levEl.value) || '1', 10)) : 1;

        syncOrderInputLabels(econ);

        const sizeEl = document.getElementById('est-order-size');
        const marginEl = document.getElementById('est-order-margin');
        const rrEl = document.getElementById('est-order-rr');

        if (!(amt > 0) || !(price > 0)) {
            if (sizeEl) sizeEl.textContent = `Quy mô: -- ${quote}`;
            if (marginEl) {
                marginEl.textContent = `Ký quỹ (${lev}x): -- ${quote}`;
                marginEl.classList.remove('margin-exceeded');
            }
            if (rrEl) rrEl.textContent = 'Rủi ro SL: -- | Mục tiêu TP: --';
            return;
        }

        const notional = amt * econ.marginPerUnit;
        const margin = notional / lev;
        const availBal = state.currentAccount ? Number(state.currentAccount.available_balance || 0) : 0;
        const exceedsAvail = state.currentAccount && availBal >= 0 && margin > availBal;

        if (sizeEl) sizeEl.textContent = `Quy mô: ${formatUsdt(notional)} ${quote}`;
        if (marginEl) {
            marginEl.textContent = `Ký quỹ (${lev}x): ${formatUsdt(margin)} ${quote}${exceedsAvail ? ' (Vượt số dư!)' : ''}`;
            marginEl.classList.toggle('margin-exceeded', Boolean(exceedsAvail));
        }

        if (rrEl) {
            const riskVal = (Number.isFinite(sl) && sl > 0) ? amt * Math.abs(price - sl) * econ.valuePerPoint : 0;
            const rewardVal = (Number.isFinite(tp) && tp > 0) ? amt * Math.abs(tp - price) * econ.valuePerPoint : 0;
            const rr = riskVal > 0 && rewardVal > 0 ? (rewardVal / riskVal) : 0;
            const riskTxt = riskVal > 0 ? `-${formatUsdt(riskVal)} ${quote}` : '--';
            const rewardTxt = rewardVal > 0 ? `+${formatUsdt(rewardVal)} ${quote}` : '--';
            const rrTxt = rr > 0 ? ` | R:R 1:${rr.toFixed(2)}` : '';
            rrEl.textContent = `Rủi ro SL: ${riskTxt} | Lãi TP: ${rewardTxt}${rrTxt}`;
        }
    }

    function onOrderInputChange() {
        state.userEditedInputs = true;
        setOrderValidationMessage('');
        updateEstimatedMargin();
        updateExecutionButtonsUI();
        renderLoadedPlanBanner();
    }

    function selectTpTarget(tier) {
        const rec = getMatchingRec();
        if (!rec) {
            showToast('Chưa có dữ liệu phân tích cho cặp hiện tại.', 'warning');
            return;
        }

        const amtEl = document.getElementById('custom-amount');
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');

        if (amtEl && !(parseFloat(amtEl.value) > 0) && rec.suggested_amount > 0) {
            amtEl.value = rec.suggested_amount;
        }
        if (slEl && !(parseFloat(slEl.value) > 0) && rec.stop_loss > 0) {
            slEl.value = rec.stop_loss;
        }

        let targetTp = rec.tp2_price;
        let tierLabel = 'TP2 (Chuẩn)';
        if (tier === 1) {
            targetTp = rec.tp1_price;
            tierLabel = 'TP1 (An toàn)';
        } else if (tier === 3) {
            targetTp = rec.tp3_price;
            tierLabel = 'TP3 (Gồng sóng lớn)';
        }

        if (tpEl && targetTp > 0) {
            tpEl.value = targetTp;
        }

        const econ = getSymbolUnitEconomics(state.activeSymbol, getEffectiveActivePrice(), rec);
        setActiveTpButton(tier);
        state.userEditedInputs = true;
        setOrderValidationMessage('');
        updateEstimatedMargin();
        updateExecutionButtonsUI();
        renderLoadedPlanBanner();
        showToast(`Đã chọn mục tiêu ${tierLabel}: ${formatSmartPrice(targetTp)} ${econ.quoteCurrency}`, 'info', 3000);
    }

    function flipOrderPlanDirection() {
        if (state.activeMode === 'SPOT') {
            showToast('Chế độ SPOT chỉ hỗ trợ MUA (LONG). Hãy chuyển sang FUTURES để đánh SHORT.', 'warning');
            return;
        }
        const refP = getEffectiveActivePrice();
        if (!(refP > 0)) {
            showToast('Chưa có giá trực tiếp để đảo mốc SL/TP.', 'warning');
            return;
        }
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');
        if (!slEl || !tpEl) return;

        const curSl = parseFloat(slEl.value);
        const curTp = parseFloat(tpEl.value);

        const slDist = (Number.isFinite(curSl) && curSl > 0 && curSl !== refP) ? Math.abs(refP - curSl) : (refP * 0.02);
        const tpDist = (Number.isFinite(curTp) && curTp > 0 && curTp !== refP) ? Math.abs(curTp - refP) : (slDist * 2.4);
        const currentlyLong = Number.isFinite(curSl) && curSl < refP;

        const decimals = refP >= 100 ? 2 : (refP >= 1 ? 4 : (refP >= 0.01 ? 5 : 7));
        if (currentlyLong) {
            slEl.value = (refP + slDist).toFixed(decimals);
            tpEl.value = Math.max(refP * 0.05, refP - tpDist).toFixed(decimals);
            showToast(`Đã đảo SL/TP sang chiều SHORT cho ${state.activeSymbol}`, 'info', 3200);
        } else {
            slEl.value = Math.max(refP * 0.05, refP - slDist).toFixed(decimals);
            tpEl.value = (refP + tpDist).toFixed(decimals);
            showToast(`Đã đảo SL/TP sang chiều LONG cho ${state.activeSymbol}`, 'info', 3200);
        }

        state.userEditedInputs = true;
        setOrderValidationMessage('');
        updateEstimatedMargin();
        updateExecutionButtonsUI();
        renderLoadedPlanBanner();
    }

    function fillRecommendedParams(force = false) {
        const rec = getMatchingRec();
        if (!rec) return;

        if (!force) {
            if (state.loadedScannerPlan && state.loadedScannerPlan.locked) return;
            const activeEl = document.activeElement;
            const inputIds = ['custom-amount', 'custom-sl', 'custom-tp'];
            if (activeEl && inputIds.includes(activeEl.id)) return;
        }

        const amtEl = document.getElementById('custom-amount');
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');

        if (amtEl && rec.suggested_amount !== undefined && rec.suggested_amount !== null) {
            amtEl.value = rec.suggested_amount;
        }
        if (slEl && rec.stop_loss !== undefined && rec.stop_loss !== null) {
            slEl.value = rec.stop_loss;
        }
        if (tpEl && rec.tp2_price !== undefined && rec.tp2_price !== null) {
            tpEl.value = rec.tp2_price;
        }

        setActiveTpButton(2);
        state.userEditedInputs = false;
        setOrderValidationMessage('');
        updateEstimatedMargin();
        updateExecutionButtonsUI();
        renderLoadedPlanBanner();
    }

    // =========================================================================
    // AI Quant Advisor Panel Rendering & One-Click Plan Loader
    // =========================================================================
    function renderAdvisorRecommendation(rec, sym) {
        if (!global.AdvisorView || typeof global.AdvisorView.render !== 'function') {
            return;
        }
        global.AdvisorView.render(rec, sym);
    }

    function applyAdvisorPlanToOrder(tpTier = 2) {
        const tier = (tpTier === 1 || tpTier === 2 || tpTier === 3) ? tpTier : 2;
        const rec = (state.latestRec && state.latestRec.symbol === state.activeSymbol)
            ? state.latestRec
            : getMatchingRec();

        if (!rec || !rec.symbol) {
            showToast('Chưa có kế hoạch phân tích AI cho cặp hiện tại. Vui lòng chờ đồng bộ!', 'warning');
            return false;
        }

        if (state.activeMode === 'SPOT' && rec.recommended_side === 'SHORT') {
            showToast(
                `Kế hoạch ${rec.symbol} là SHORT nhưng bạn đang ở chế độ SPOT (chỉ Mua). Hãy chuyển sang FUTURES để đánh SHORT!`,
                'warning',
                5500
            );
            return false;
        }

        const amtEl = document.getElementById('custom-amount');
        const slEl = document.getElementById('custom-sl');
        const tpEl = document.getElementById('custom-tp');

        let targetTp = rec.tp2_price;
        if (tier === 1 && rec.tp1_price > 0) targetTp = rec.tp1_price;
        else if (tier === 3 && rec.tp3_price > 0) targetTp = rec.tp3_price;
        else if (!(targetTp > 0)) targetTp = rec.tp1_price || rec.tp3_price || '';

        if (amtEl && rec.suggested_amount !== undefined && rec.suggested_amount !== null) {
            amtEl.value = rec.suggested_amount > 0 ? rec.suggested_amount : '';
        }
        if (slEl && rec.stop_loss !== undefined && rec.stop_loss !== null) {
            slEl.value = rec.stop_loss || '';
        }
        if (tpEl && targetTp) {
            tpEl.value = targetTp;
        }

        const refPrice = getEffectiveActivePrice() || Number(rec.current_price || 0);
        state.loadedScannerPlan = {
            ...rec,
            symbol: rec.symbol,
            side: rec.recommended_side || 'LONG',
            current_price: refPrice,
            locked: false
        };

        setActiveTpButton(tier);
        state.userEditedInputs = true;
        setOrderValidationMessage('');
        updateEstimatedMargin();
        updateExecutionButtonsUI();
        renderLoadedPlanBanner();

        const orderBox = document.getElementById('custom-order-box');
        if (orderBox) {
            const rect = orderBox.getBoundingClientRect();
            const isVisible = rect.width > 0 && rect.height > 0;
            if (isVisible && (rect.top < 56 || rect.bottom > (global.innerHeight - 16))) {
                orderBox.scrollIntoView({ behavior: 'smooth', block: 'center' });
            }
            flashOrderBox();
        }

        const readySide = inferInputPlanSide() || rec.recommended_side || 'LONG';
        const gradeMeta = rec.signal_grade ? ` (${rec.signal_grade} • ${rec.confluence_score || '--'}/100)` : '';
        if (state.activeMode === 'SPOT' && rec.is_spot_downtrend) {
            showToast(
                `Đã nạp kế hoạch ${rec.symbol} vào Hộp Lệnh (⚠️ Lưu ý: Xu hướng SPOT đang giảm — cân nhắc kỹ trước khi mua!).`,
                'warning',
                5500
            );
        } else {
            showToast(
                `⚡ Đã nạp kế hoạch AI ${readySide} ${rec.symbol}${gradeMeta} | SL: ${formatSmartPrice(rec.stop_loss)} • TP${tier}: ${formatSmartPrice(targetTp)}`,
                'success',
                5000
            );
        }
        return true;
    }

    // =========================================================================
    // Scanner Plan Loader ("Nạp Kế Hoạch")
    // =========================================================================
    async function loadScannerPlan(sym, event) {
        if (event) {
            event.stopPropagation();
            event.preventDefault();
        }
        if (!sym) return;

        const item = getActiveScannerSource().find((x) => x.symbol === sym)
            || state.cachedScannerList.find((x) => x.symbol === sym)
            || state.walletScannerList.find((x) => x.symbol === sym);

        if (!item) {
            if (typeof callbacks.selectSymbol === 'function') {
                await callbacks.selectSymbol(sym);
            }
            return;
        }

        const spotConflict = state.activeMode === 'SPOT' && item.recommended_side === 'SHORT';
        const liveInfo = state.exchangePairsMap[sym];
        const refPrice = (liveInfo && liveInfo.price > 0) ? liveInfo.price : Number(item.current_price || 0);

        state.loadedScannerPlan = {
            ...item,
            symbol: sym,
            side: spotConflict ? 'LONG' : item.recommended_side,
            current_price: refPrice,
            locked: true
        };

        if (!spotConflict) {
            document.getElementById('custom-amount').value = item.suggested_amount > 0 ? item.suggested_amount : '';
            document.getElementById('custom-sl').value = item.stop_loss || '';
            document.getElementById('custom-tp').value = item.tp2_price || '';
            setActiveTpButton(2);
            state.userEditedInputs = true;
            setOrderValidationMessage('');
            updateEstimatedMargin();
            updateExecutionButtonsUI();
        } else {
            showToast(
                `Kèo ${sym} là SHORT nhưng bạn đang ở chế độ SPOT (chỉ Mua). Đang tải phân tích SPOT cho ${sym}...`,
                'warning',
                6000
            );
        }

        renderLoadedPlanBanner();
        if (global.TableRenderers) {
            global.TableRenderers.renderScannerTable(getActiveScannerSource(), true);
        }

        const orderBox = document.getElementById('custom-order-box');
        const advisorCard = document.getElementById('advisor-card');
        if (orderBox) {
            orderBox.scrollIntoView({ behavior: 'smooth', block: 'center' });
            flashOrderBox();
        } else if (advisorCard) {
            advisorCard.scrollIntoView({ behavior: 'smooth', block: 'start' });
        }

        if (sym !== state.activeSymbol) {
            const symInput = document.getElementById('symbol-input');
            if (symInput) symInput.value = sym;
            const ok = typeof callbacks.updateSettings === 'function'
                ? await callbacks.updateSettings({ keepLoadedPlan: !spotConflict })
                : false;
            if (!ok) {
                state.loadedScannerPlan = null;
                renderLoadedPlanBanner();
                if (global.TableRenderers) {
                    global.TableRenderers.renderScannerTable(getActiveScannerSource(), true);
                }
                return;
            }
        }

        if (state.loadedScannerPlan && state.loadedScannerPlan.symbol === sym) {
            const freshRec = state.latestRec && state.latestRec.symbol === sym ? state.latestRec : null;
            const liveP = getEffectiveActivePrice();

            if (spotConflict && freshRec) {
                fillRecommendedParams(true);
                state.loadedScannerPlan = { ...freshRec, side: freshRec.recommended_side, locked: false };
            } else {
                const curAmt = parseFloat(document.getElementById('custom-amount').value);
                const curSl = parseFloat(document.getElementById('custom-sl').value);
                const curTp = parseFloat(document.getElementById('custom-tp').value);

                if (!(curAmt > 0) && freshRec && freshRec.suggested_amount > 0) {
                    document.getElementById('custom-amount').value = freshRec.suggested_amount;
                }

                if (liveP > 0 && !isPlanValidForPrice(state.loadedScannerPlan.side, curSl, curTp, liveP) && freshRec) {
                    document.getElementById('custom-amount').value = freshRec.suggested_amount;
                    document.getElementById('custom-sl').value = freshRec.stop_loss;
                    document.getElementById('custom-tp').value = freshRec.tp2_price;
                    state.loadedScannerPlan = { ...freshRec, side: freshRec.recommended_side, locked: false };
                    setActiveTpButton(2);
                    showToast(`Giá ${sym} vừa biến động — đã tự cập nhật SL/TP mới nhất theo giá Live!`, 'info', 5000);
                } else {
                    state.loadedScannerPlan.locked = false;
                    if (freshRec && freshRec.symbol === sym) {
                        state.loadedScannerPlan.tp1_price = freshRec.tp1_price || state.loadedScannerPlan.tp1_price;
                        state.loadedScannerPlan.tp2_price = freshRec.tp2_price || state.loadedScannerPlan.tp2_price;
                        state.loadedScannerPlan.tp3_price = freshRec.tp3_price || state.loadedScannerPlan.tp3_price;
                    }
                }
                state.userEditedInputs = true;
            }

            updateEstimatedMargin();
            updateExecutionButtonsUI();
            renderLoadedPlanBanner();
            if (global.TableRenderers) {
                global.TableRenderers.renderScannerTable(getActiveScannerSource(), true);
            }

            const readySide = inferInputPlanSide() || state.loadedScannerPlan.side;
            const openCount = getOpenPositions(state.currentState).length;
            const extraPosText = openCount > 0 ? ` (Đang mở ${openCount} vị thế khác — vẫn mở thêm được!)` : '';
            showToast(
                `Đã nạp kế hoạch ${readySide} cho ${sym} (SL: ${document.getElementById('custom-sl').value} | TP: ${document.getElementById('custom-tp').value})${extraPosText}`,
                'success',
                5500
            );
        }
    }

    // =========================================================================
    // Trade Execution Actions (Open / Close / Close All / Breakeven)
    // =========================================================================
    async function executeCustomTrade(side) {
        if (state.isSubmittingOrder) return;
        if (state.settingsUpdateInFlight || state.envSwitchInFlight) {
            showToast('Đang đồng bộ cặp giao dịch, vui lòng chờ giây lát rồi thử lại!', 'warning');
            return;
        }

        const normSide = String(side || '').toUpperCase();
        setOrderValidationMessage('');

        if (state.activeMode === 'SPOT' && normSide === 'SHORT') {
            const msg = 'Chế độ SPOT chỉ hỗ trợ MUA (LONG). Hãy chuyển sang FUTURES để đánh SHORT!';
            setOrderValidationMessage(msg);
            showToast(msg, 'error');
            return;
        }

        const amt = parseFloat(document.getElementById('custom-amount').value);
        const sl = parseFloat(document.getElementById('custom-sl').value);
        const tp = parseFloat(document.getElementById('custom-tp').value);
        const refPrice = getEffectiveActivePrice();
        const econ = getSymbolUnitEconomics(state.activeSymbol, refPrice, getMatchingRec());
        const quote = econ.quoteCurrency;
        const unitLabel = econ.isLot ? 'Lot' : ((state.activeSymbol || '').split('/')[0] || 'Coin');

        if (!(amt > 0) || !Number.isFinite(amt)) {
            const msg = `Khối lượng (${econ.isLot ? 'Lot' : 'Coin'}) phải lớn hơn 0!`;
            setOrderValidationMessage(msg);
            showToast(msg, 'error');
            document.getElementById('custom-amount').focus();
            return;
        }
        if (!(refPrice > 0)) {
            const msg = `Chưa có giá trực tiếp cho ${state.activeSymbol}. Vui lòng chờ 1–2 giây!`;
            setOrderValidationMessage(msg);
            showToast(msg, 'warning');
            return;
        }
        if (!(sl > 0) || !Number.isFinite(sl) || !(tp > 0) || !Number.isFinite(tp)) {
            const msg = 'Vui lòng nhập đầy đủ giá Stop-Loss và Take-Profit hợp lệ (> 0)!';
            setOrderValidationMessage(msg);
            showToast(msg, 'error');
            return;
        }

        if (normSide === 'LONG' && (sl >= refPrice || tp <= refPrice)) {
            const msg = `Lệnh LONG cần SL < giá hiện tại (${formatSmartPrice(refPrice)}) và TP > giá hiện tại. Kế hoạch đang ở chiều ngược lại!`;
            setOrderValidationMessage(msg, state.activeMode === 'FUTURES');
            showToast(msg, 'error');
            return;
        }
        if (normSide === 'SHORT' && (sl <= refPrice || tp >= refPrice)) {
            const msg = `Lệnh SHORT cần SL > giá hiện tại (${formatSmartPrice(refPrice)}) và TP < giá hiện tại. Kế hoạch đang ở chiều ngược lại!`;
            setOrderValidationMessage(msg, true);
            showToast(msg, 'error');
            return;
        }

        const lev = state.activeMode === 'FUTURES' ? Math.max(1, parseInt(document.getElementById('lev-select').value || '1', 10)) : 1;
        const notional = amt * econ.marginPerUnit;
        const margin = notional / lev;
        const avail = state.currentAccount ? Number(state.currentAccount.available_balance || 0) : 0;
        if (state.currentAccount && avail > 0 && margin > avail) {
            const msg = `Vốn ký quỹ (${formatUsdt(margin)} ${quote}) vượt quá số dư khả dụng (${formatUsdt(avail)} ${quote})!`;
            setOrderValidationMessage(msg);
            showToast(msg, 'error');
            return;
        }

        if (!state.isTestnetEnv) {
            const platTag = state.activePlatform === 'MT5' ? 'MT5 LIVE' : `${state.activePlatform || 'Binance'} MAINNET`;
            const estSlRisk = amt * Math.abs(refPrice - sl) * econ.valuePerPoint;
            const confirmed = await confirmAction({
                title: `⚠️ Xác Nhận Đặt Lệnh TIỀN THẬT (${normSide})`,
                message: `Bạn sắp gửi lệnh ${normSide} bằng TIỀN THẬT trên ${platTag}!`,
                details: [
                    `Cặp: ${state.activeSymbol} (${state.activeMode}${state.activeMode === 'FUTURES' ? ` ${lev}x` : ''})`,
                    `Khối lượng: ${amt} ${unitLabel} (≈ ${formatUsdt(notional)} ${quote})`,
                    `Ký quỹ: ${formatUsdt(margin)} ${quote} | Rủi ro SL: -${formatUsdt(estSlRisk)} ${quote}`,
                    `Giá ước tính: ${formatSmartPrice(refPrice)} | SL: ${formatSmartPrice(sl)} | TP: ${formatSmartPrice(tp)}`
                ].join('\n'),
                confirmText: `Xác nhận ${normSide} ${state.activePlatform === 'MT5' ? 'LIVE' : 'MAINNET'}`,
                cancelText: 'Hủy lệnh',
                danger: true
            });
            if (!confirmed) return;
        }

        state.isSubmittingOrder = true;
        const btnLong = document.getElementById('btn-exec-long');
        const btnShort = document.getElementById('btn-exec-short');
        const clickedBtn = normSide === 'LONG' ? btnLong : btnShort;
        if (btnLong) btnLong.disabled = true;
        if (btnShort) btnShort.disabled = true;
        if (clickedBtn) clickedBtn.textContent = '⏳ Đang gửi lệnh...';

        try {
            const url =
                `/api/action?cmd=open` +
                `&symbol=${encodeURIComponent(state.activeSymbol)}` +
                `&side=${encodeURIComponent(normSide)}` +
                `&amount=${encodeURIComponent(amt)}` +
                `&sl=${encodeURIComponent(sl)}` +
                `&tp=${encodeURIComponent(tp)}` +
                `&price=${encodeURIComponent(refPrice)}`;

            const data = await apiAction(url);
            if (data.ok) {
                showToast(data.message || `Đã mở lệnh ${normSide} ${state.activeSymbol}!`, 'success', 6000);
                setOrderValidationMessage('');
                state.loadedScannerPlan = null;
                state.userEditedInputs = false;
                renderLoadedPlanBanner();
                if (global.TableRenderers) global.TableRenderers.switchBottomTab('positions');
                if (typeof callbacks.fetchStatus === 'function') await callbacks.fetchStatus(false);
            } else {
                const errMsg = data.message || 'Không thể mở lệnh!';
                setOrderValidationMessage(errMsg);
                showToast(errMsg, 'error');
            }
        } finally {
            state.isSubmittingOrder = false;
            updateExecutionButtonsUI();
        }
    }

    async function moveSlToBreakeven(posId = '', triggerBtn = null) {
        if (state.isMovingBreakeven) return;
        state.isMovingBreakeven = true;
        if (triggerBtn) triggerBtn.disabled = true;

        try {
            const idParam = posId ? `&id=${encodeURIComponent(posId)}` : '';
            const data = await apiAction(`/api/action?cmd=breakeven${idParam}`);
            showToast(data.message || (data.ok ? 'Đã dời SL về hòa vốn.' : 'Không thể dời SL.'), data.ok ? 'success' : 'error');
            if (typeof callbacks.fetchStatus === 'function') await callbacks.fetchStatus(false);
        } finally {
            state.isMovingBreakeven = false;
            if (triggerBtn) triggerBtn.disabled = false;
        }
    }

    async function closePosition(posId = '', triggerBtn = null) {
        if (state.isClosingPosition) return;
        const positions = getOpenPositions(state.currentState);
        if (positions.length === 0) {
            showToast('Hiện không có vị thế nào đang mở.', 'info');
            return;
        }

        const targetPos = (posId ? positions.find((p) => String(p.id || '') === String(posId)) : null) || positions[0];
        if (!targetPos) {
            showToast('Không tìm thấy vị thế cần đóng!', 'error');
            return;
        }

        const posSym = targetPos.symbol || state.activeSymbol;
        let closeP = state.lastLivePrice;
        if (posSym !== state.activeSymbol && state.exchangePairsMap[posSym] && state.exchangePairsMap[posSym].price > 0) {
            closeP = state.exchangePairsMap[posSym].price;
        } else if (posSym !== state.activeSymbol) {
            closeP = 0;
        }

        if (!state.isTestnetEnv) {
            const econ = getSymbolUnitEconomics(posSym, closeP || Number(targetPos.entry_price || 0), targetPos);
            const platTag = state.activePlatform === 'MT5' ? 'MT5 LIVE' : `${state.activePlatform || 'Binance'} MAINNET`;
            const unitTxt = econ.isLot ? 'Lot' : posSym.split('/')[0];
            const confirmed = await confirmAction({
                title: `⚠️ Xác Nhận Đóng Vị Thế TIỀN THẬT (${posSym})`,
                message: `Bạn sắp đóng vị thế ${targetPos.side} ${posSym} bằng lệnh Market trên ${platTag}.`,
                details: `Khối lượng: ${targetPos.amount} ${unitTxt}\nGiá đóng ước tính: ${closeP > 0 ? formatSmartPrice(closeP) : 'Giá thị trường'}`,
                confirmText: 'Xác nhận Đóng Lệnh',
                cancelText: 'Giữ Vị Thế',
                danger: true
            });
            if (!confirmed) return;
        }

        state.isClosingPosition = true;
        if (triggerBtn) {
            triggerBtn.disabled = true;
            triggerBtn.textContent = '⏳ Đang đóng...';
        }

        try {
            const priceParam = closeP > 0 ? `&price=${encodeURIComponent(closeP)}` : '';
            const idParam = targetPos.id ? `&id=${encodeURIComponent(targetPos.id)}` : '';
            const url = `/api/action?cmd=close&symbol=${encodeURIComponent(posSym)}${idParam}${priceParam}`;
            const data = await apiAction(url);
            showToast(data.message || (data.ok ? 'Đã đóng vị thế.' : 'Lỗi khi đóng vị thế!'), data.ok ? 'success' : 'error');
            if (typeof callbacks.fetchStatus === 'function') await callbacks.fetchStatus(false);
        } finally {
            state.isClosingPosition = false;
            if (triggerBtn && document.body.contains(triggerBtn)) {
                triggerBtn.disabled = false;
                triggerBtn.textContent = '✖ Đóng Lệnh';
            }
        }
    }

    async function closeAllPositions() {
        if (state.isClosingPosition) return;
        const positions = getOpenPositions(state.currentState);
        if (positions.length === 0) {
            showToast('Hiện không có vị thế nào đang mở.', 'info');
            return;
        }

        const symList = positions.map((p) => `${p.symbol} (${p.side})`).join(', ');
        const confirmed = await confirmAction({
            title: state.isTestnetEnv ? `✖ Đóng Tất Cả ${positions.length} Vị Thế?` : `⚠️ Đóng Tất Cả ${positions.length} Vị Thế TIỀN THẬT?`,
            message: `Bạn có chắc muốn đóng toàn bộ ${positions.length} vị thế đang mở cùng lúc theo giá thị trường?`,
            details: `Danh sách: ${symList}`,
            confirmText: `Đóng Tất Cả (${positions.length})`,
            cancelText: 'Giữ Lại',
            danger: true
        });
        if (!confirmed) return;

        state.isClosingPosition = true;
        const closeAllBtn = document.getElementById('btn-close-all-pos');
        if (closeAllBtn) {
            closeAllBtn.disabled = true;
            closeAllBtn.textContent = '⏳ Đang đóng tất cả...';
        }

        try {
            const data = await apiAction('/api/action?cmd=close_all');
            showToast(data.message || (data.ok ? 'Đã đóng toàn bộ vị thế.' : 'Lỗi khi đóng tất cả vị thế!'), data.ok ? 'success' : 'error', 6500);
            if (typeof callbacks.fetchStatus === 'function') await callbacks.fetchStatus(false);
        } finally {
            state.isClosingPosition = false;
            if (closeAllBtn) {
                closeAllBtn.disabled = false;
            }
        }
    }

    global.OrderPanel = {
        init,
        setActiveTpButton,
        setOrderValidationMessage,
        updateExecutionButtonsUI,
        renderOrderPositionWarning,
        renderLoadedPlanBanner,
        clearLoadedPlan,
        jumpToOpenPositions,
        flashOrderBox,
        updateEstimatedMargin,
        onOrderInputChange,
        selectTpTarget,
        flipOrderPlanDirection,
        fillRecommendedParams,
        renderAdvisorRecommendation,
        applyAdvisorPlanToOrder,
        loadScannerPlan,
        executeCustomTrade,
        moveSlToBreakeven,
        closePosition,
        closeAllPositions
    };

    // Bind cleanly to window for inline onclick="applyAdvisorPlanToOrder()" handlers
    global.applyAdvisorPlanToOrder = applyAdvisorPlanToOrder;
})(window);
