/**
 * TableRenderers - In-place DOM patching renderers for Open Positions,
 * Drawer Markets & Wallet, Full Markets, Full Portfolio, Scanner Radar,
 * Trade History, System Logs, Wallet Summary Bar, and Auto Bot Status Hint.
 *
 * Exposes global API: window.TableRenderers
 */
(function (global) {
    'use strict';

    const {
        escapeHtml,
        formatSmartPrice,
        formatCompactUsdt,
        formatUsdt,
        formatTradeTimeRange
    } = global.UIHelpers;
    const {
        CONFIG,
        state,
        getOpenPositions,
        getActiveScannerSource,
        getAutoStatusSummary,
        getSymbolUnitEconomics
    } = global.AppState;

    // DOM diff / anti-click-drop caches (private to TableRenderers)
    let lastOpenPosKey = '';
    let lastScannerKey = '';
    let lastHistoryKey = '';
    let lastLogsKey = '';
    let lastSideMarketsKey = '';
    let lastSideWalletKey = '';
    let lastFullMarketsKey = '';
    let lastFullPortfolioKey = '';
    let logsInitializedOnce = false;

    function cssEscapeSafe(val) {
        const str = String(val || '');
        if (global.CSS && typeof global.CSS.escape === 'function') {
            return global.CSS.escape(str);
        }
        return str.replace(/(["\\])/g, '\\$1');
    }

    // =========================================================================
    // Auto Bot Whole-Market Status (Header Badge + Scanner Subtle Hint)
    // =========================================================================
    function renderAutoBotStatusHint() {
        const summary = getAutoStatusSummary();
        const autoBadge = document.getElementById('auto-badge');
        if (autoBadge) {
            if (summary.enabled) {
                autoBadge.textContent = `AUTO BOT: BẬT (${summary.openPositionsCount}/${summary.maxPositions})`;
                autoBadge.className = 'badge badge-green';
                const tooltipParts = [
                    `Tối đa ${summary.maxPositions} lệnh | Vốn tối đa ${summary.capitalPerTradePct}%/lệnh | Rủi ro mất tối đa ${summary.riskPerTradePct}%/lệnh (Tổng ${summary.maxTotalRiskPct}%)`
                ];
                if (summary.lastDecision) tooltipParts.push(summary.lastDecision);
                if (summary.lastRunAt) tooltipParts.push(`Cập nhật: ${summary.lastRunAt}`);
                autoBadge.title = tooltipParts.join(' • ');
            } else {
                autoBadge.textContent = 'CHẾ ĐỘ: ĐÁNH TAY';
                autoBadge.className = 'badge badge-yellow';
                autoBadge.title = `Chế độ giao dịch thủ công (Cấu hình Auto chờ sẵn: ${summary.maxPositions} lệnh • Vốn ≤${summary.capitalPerTradePct}%/lệnh • Rủi ro ${summary.riskPerTradePct}%/lệnh)`;
            }
        }

        const btnAuto = document.getElementById('btn-toggle-auto');
        if (btnAuto && !state.isTogglingAuto) {
            btnAuto.textContent = summary.enabled ? 'Tắt Auto (Đánh Tay)' : 'Bật Auto Bot';
        }

        const hintEl = document.getElementById('scanner-auto-hint');
        if (!hintEl) return;

        if (!summary.enabled) {
            hintEl.style.display = 'none';
            hintEl.innerHTML = '';
            return;
        }

        const topChips = summary.topCandidates.slice(0, 3).map((cand) => {
            if (!cand || !cand.symbol) return '';
            const side = String(cand.recommended_side || '').toUpperCase();
            const sideColor = side === 'LONG' ? 'var(--green)' : (side === 'SHORT' ? 'var(--red)' : 'var(--yellow)');
            const wp = cand.win_probability !== undefined && cand.win_probability !== null
                ? `${Math.round(Number(cand.win_probability))}%`
                : '';
            const score = cand.confluence_score !== undefined && cand.confluence_score !== null
                ? `${cand.confluence_score}đ`
                : '';
            const tier = cand.cap_tier_label ? ` • ${cand.cap_tier_label}` : '';
            const meta = [wp, score].filter(Boolean).join(' / ');
            return (
                `<span class="auto-cand-chip" title="Điểm xếp hạng: ${escapeHtml(cand.auto_rank_score ?? '--')}">` +
                `<strong>${escapeHtml(cand.symbol)}</strong> ` +
                `<span style="color:${sideColor}; font-weight:700;">${escapeHtml(side)}</span>` +
                `${meta ? ` <span style="color:var(--muted);">(${escapeHtml(meta)}${escapeHtml(tier)})</span>` : ''}` +
                `</span>`
            );
        }).filter(Boolean).join('');

        const riskPillHtml =
            `<span class="auto-cand-chip" style="border-color:rgba(240,185,11,0.45); color:#fde68a;">` +
            `Vốn/lệnh: <strong>≤${escapeHtml(summary.capitalPerTradePct)}%</strong> • ` +
            `Rủi ro SL/lệnh: <strong style="color:#fca5a5;">${escapeHtml(summary.riskPerTradePct)}%</strong> ` +
            `(Tổng ≤${escapeHtml(summary.maxTotalRiskPct)}%) • Quét <strong>${escapeHtml(summary.maxCoins)}</strong> coin` +
            `</span>`;

        const decisionHtml = summary.lastDecision
            ? `<span class="auto-hint-decision">${escapeHtml(summary.lastDecision)}</span>`
            : `<span class="auto-hint-decision">Ưu tiên vốn hóa lớn (BTC, ETH, BNB) có xác suất thắng cao nhất</span>`;

        const timeHtml = summary.lastRunAt
            ? `<span class="auto-hint-time">${escapeHtml(summary.lastRunAt)}</span>`
            : '';

        hintEl.style.display = 'flex';
        hintEl.innerHTML = `
            <div class="auto-hint-left">
                <span class="badge badge-green" style="font-size:10px; padding:2px 6px;">🤖 AUTO TOÀN SÀN (${summary.openPositionsCount}/${summary.maxPositions})</span>
                ${riskPillHtml}
                ${decisionHtml}
            </div>
            <div class="auto-hint-right">
                ${topChips ? `<div class="auto-cand-list">${topChips}</div>` : ''}
                ${timeHtml}
                <button type="button" class="btn-outline btn-nowrap" onclick="openAutoBotModal()" style="padding:2px 7px; font-size:10.5px; color:var(--yellow); border-color:rgba(240,185,11,0.5);">⚙️ Sửa Cấu Hình</button>
            </div>
        `;
    }

    // =========================================================================
    // Wallet Summary Bar
    // =========================================================================
    function updateWalletSummaryBar(acct, st, liveUpnl = null, liveMargin = null, liveNotional = null) {
        if (!acct) return;
        const isMt5 = state.activePlatform === 'MT5';
        const quote = (state.platformInfo && state.platformInfo.quote_currency) || (isMt5 ? 'USD' : 'USDT');
        const isTestnet = Boolean(acct.is_testnet);
        const walletBal = Number(acct.wallet_balance || 0);
        const futWallet = Number(acct.futures_wallet_balance !== undefined ? acct.futures_wallet_balance : walletBal);
        const spotFree = Number(acct.spot_usdt_free || 0);
        const spotEarn = Number(acct.spot_earn_usdt || 0);
        const acctMargin = Number(acct.margin_used || 0);
        const acctUpnl = Number(acct.unrealized_pnl || 0);
        const margin = liveMargin !== null ? Number(liveMargin) : acctMargin;
        const upnl = liveUpnl !== null ? Number(liveUpnl) : acctUpnl;
        const notional = liveNotional !== null ? Number(liveNotional) : Number(acct.position_notional || 0);

        const availBal = acct.available_balance !== undefined && acct.available_balance !== null
            ? Math.max(0, Number(acct.available_balance))
            : Math.max(0, walletBal - margin);
        const equity = walletBal + upnl;

        const envBadge = document.getElementById('w-env-badge');
        if (envBadge) {
            if (envBadge.previousElementSibling) {
                envBadge.previousElementSibling.textContent = `Số Dư ${quote} Khả Dụng`;
            }
            envBadge.textContent = isMt5
                ? (isTestnet ? 'MT5 DEMO' : 'MT5 LIVE')
                : (isTestnet ? 'TESTNET' : 'SÀN CHÍNH (MAINNET)');
            envBadge.className = 'badge ' + (isTestnet ? 'badge-blue' : 'badge-green');
        }

        const wAvail = document.getElementById('w-available');
        if (wAvail) wAvail.textContent = `${formatUsdt(availBal)} ${quote}`;

        const wCoin = document.getElementById('w-coin-bal');
        const wRaw = document.getElementById('w-wallet-raw');
        if (isMt5) {
            const mt5ModeTxt = (state.platformInfo && state.platformInfo.mt5_terminal_connected) ? 'MT5 Terminal IPC' : 'MT5 Demo Engine';
            if (wCoin) {
                wCoin.textContent = `Đơn vị khớp lệnh chuẩn: Lot (0.01+) • ${mt5ModeTxt}`;
            }
            if (wRaw) {
                wRaw.textContent = `Số dư gốc (${isTestnet ? 'Demo' : 'Live'}): ${formatUsdt(walletBal)} ${quote}`;
            }
        } else if (isTestnet) {
            if (wCoin) {
                wCoin.textContent =
                    `Số dư ${acct.base_coin || 'BTC'} khả dụng: ${acct.base_coin_free !== undefined ? acct.base_coin_free : 0} ${acct.base_coin || ''}`;
            }
            if (wRaw) {
                wRaw.textContent = `Ví Testnet gốc: ${formatUsdt(walletBal)} ${quote} | BTC: ${acct.btc_free || 0}`;
            }
        } else {
            if (wCoin) {
                wCoin.textContent =
                    `Spot/Earn: ${formatUsdt(spotEarn)} ${quote} | ${acct.base_coin || 'BTC'}: ${acct.base_coin_free !== undefined ? acct.base_coin_free : 0}`;
            }
            if (wRaw) {
                wRaw.textContent = `Futures: ${formatUsdt(futWallet)} ${quote} | Spot Free: ${formatUsdt(spotFree)} ${quote}`;
            }
        }

        const wEquity = document.getElementById('w-equity');
        const wMargin = document.getElementById('w-margin');
        const wNotional = document.getElementById('w-notional');
        if (wEquity) wEquity.textContent = `${formatUsdt(equity)} ${quote}`;
        if (wMargin) wMargin.textContent = `${formatUsdt(margin)} ${quote}`;
        if (wNotional) wNotional.textContent = `Quy mô vị thế: ${formatUsdt(notional)} ${quote}`;

        const upnlEl = document.getElementById('w-upnl');
        const uroeEl = document.getElementById('w-uroe');
        const roePct = margin > 0 ? (upnl / margin) * 100 : 0;
        const roeSign = roePct > 0 ? '+' : '';
        if (upnlEl) {
            upnlEl.textContent = `${formatUsdt(upnl, true)} ${quote}`;
            upnlEl.style.color = upnl > 0 ? 'var(--green)' : (upnl < 0 ? 'var(--red)' : 'var(--text)');
        }
        if (uroeEl) uroeEl.textContent = `ROE tạm tính: ${roeSign}${roePct.toFixed(2)}%`;

        const basePort = Number(acct.total_portfolio_usdt || (equity + spotEarn));
        const livePort = basePort + (upnl - acctUpnl);
        const rpnl = Number(acct.realized_pnl_total || 0);
        const rpnlEl = document.getElementById('w-rpnl');
        const portSumEl = document.getElementById('w-portfolio-summary');
        if (rpnlEl) {
            rpnlEl.textContent = `${formatUsdt(livePort)} ${quote}`;
            rpnlEl.style.color = 'var(--yellow)';
        }
        if (portSumEl) {
            const envShort = isMt5 ? (isTestnet ? 'MT5 Demo' : 'MT5 Live') : (isTestnet ? 'Testnet' : 'Sàn Gốc');
            const assetUnit = isMt5 ? 'tài sản' : 'coin';
            portSumEl.textContent =
                `Tài sản (${envShort}): ${acct.total_assets_count || 0} ${assetUnit} | Lãi đã chốt: ${formatUsdt(rpnl, true)} ${quote}`;
        }
    }

    // =========================================================================
    // Open Positions Table (Multi-Position + Close All + In-Place Patching)
    // =========================================================================
    function renderOpenPositionRow(st, markPrice) {
        const tbody = document.getElementById('open-position-tbody');
        const countEl = document.getElementById('open-pos-count');
        const toolbarEl = document.getElementById('positions-toolbar');
        const summaryEl = document.getElementById('positions-summary-note');
        const closeAllBtn = document.getElementById('btn-close-all-pos');
        if (!tbody) return;

        if (global.OrderPanel && typeof global.OrderPanel.renderOrderPositionWarning === 'function') {
            global.OrderPanel.renderOrderPositionWarning(st);
        }

        const positions = getOpenPositions(st);

        if (positions.length === 0) {
            if (countEl) countEl.textContent = '0';
            if (toolbarEl) toolbarEl.style.display = 'none';
            if (lastOpenPosKey !== 'EMPTY') {
                lastOpenPosKey = 'EMPTY';
                tbody.innerHTML = `
                    <tr>
                        <td colspan="10" style="text-align:center; padding:22px; color:var(--muted);">
                            Hiện chưa có vị thế nào đang mở. Chọn coin từ <strong>Radar Quét Sóng → Nạp Kế Hoạch</strong> hoặc đặt lệnh ở bảng bên trên (hỗ trợ mở nhiều lệnh cùng lúc).
                        </td>
                    </tr>
                `;
            }
            updateWalletSummaryBar(state.currentAccount, st, 0, 0, 0);
            return;
        }

        if (countEl) countEl.textContent = String(positions.length);

        let totalMargin = 0;
        let totalNotional = 0;
        let totalUpnl = 0;

        const computed = positions.map((pos, idx) => {
            const posId = String(pos.id || pos.entry_order_id || `POS-${idx + 1}`);
            const isLong = pos.side === 'LONG';
            const entry = Number(pos.entry_price || 0);
            let curP = entry;
            if (pos.symbol === state.activeSymbol && markPrice > 0) {
                curP = markPrice;
            } else if (state.exchangePairsMap[pos.symbol] && state.exchangePairsMap[pos.symbol].price > 0) {
                curP = state.exchangePairsMap[pos.symbol].price;
            } else if (pos.symbol === state.activeSymbol && state.lastLivePrice > 0) {
                curP = state.lastLivePrice;
            }

            const amt = Number(pos.amount || 0);
            const lev = Math.max(1, parseInt(pos.leverage || 1, 10));
            const econ = getSymbolUnitEconomics(pos.symbol, curP || entry, pos);
            const quoteUnit = econ.quoteCurrency;
            const unitLabel = econ.isLot ? 'Lot' : ((pos.symbol || '').split('/')[0] || 'Coin');
            const margin = Number(pos.margin_used) > 0 ? Number(pos.margin_used) : ((amt * econ.marginPerUnit) / lev);
            const notional = amt * econ.marginPerUnit;
            const sl = Number(pos.stop_loss || 0);
            const tp = Number(pos.take_profit || 0);
            const tp1 = Number(pos.tp1_price || 0);
            const liq = Number(pos.liq_price || 0);
            const beDone = Boolean(pos.breakeven_activated);

            const pnlUsdt = (isLong ? (curP - entry) : (entry - curP)) * amt * econ.valuePerPoint;
            const roePct = margin > 0 ? (pnlUsdt / margin) * 100 : 0;
            const pnlColor = pnlUsdt >= 0 ? 'var(--green)' : 'var(--red)';
            const roeSign = roePct > 0 ? '+' : '';

            totalMargin += margin;
            totalNotional += notional;
            totalUpnl += pnlUsdt;

            return {
                pos, posId, isLong, entry, curP, amt, lev, margin, notional,
                sl, tp, tp1, liq, beDone, pnlUsdt, roePct, pnlColor, roeSign,
                quoteUnit, unitLabel
            };
        });

        updateWalletSummaryBar(state.currentAccount, st, totalUpnl, totalMargin, totalNotional);

        if (toolbarEl) {
            toolbarEl.style.display = 'flex';
            if (summaryEl) {
                const summaryQuote = computed[0] ? computed[0].quoteUnit : (state.activePlatform === 'MT5' ? 'USD' : 'USDT');
                const safeSumQuote = escapeHtml(summaryQuote);
                const totColor = totalUpnl >= 0 ? 'var(--green)' : 'var(--red)';
                summaryEl.innerHTML =
                    `Đang mở <strong style="color:var(--yellow);">${positions.length} vị thế</strong> • ` +
                    `Tổng ký quỹ: <strong>${formatUsdt(totalMargin)} ${safeSumQuote}</strong> • ` +
                    `Tổng quy mô: <strong>${formatUsdt(totalNotional)} ${safeSumQuote}</strong> • ` +
                    `Tổng Lãi/Lỗ: <strong style="color:${totColor};">${formatUsdt(totalUpnl, true)} ${safeSumQuote}</strong>`;
            }
            if (closeAllBtn) {
                closeAllBtn.style.display = positions.length >= 2 ? 'inline-flex' : 'none';
                if (!state.isClosingPosition) {
                    closeAllBtn.disabled = false;
                    closeAllBtn.textContent = `✖ Đóng Tất Cả (${positions.length})`;
                }
            }
        }

        const posKey = computed.map((c) => [
            c.posId, c.pos.symbol, c.pos.side, c.pos.market_mode, c.lev, c.amt,
            c.entry, c.sl, c.tp, c.tp1, c.liq, c.beDone, c.pos.entry_time || '',
            c.quoteUnit, c.unitLabel
        ].join('|')).join('||');

        if (posKey === lastOpenPosKey && tbody.querySelectorAll('tr[data-pos-id]').length === computed.length) {
            computed.forEach((c) => {
                const tr = tbody.querySelector(`tr[data-pos-id="${cssEscapeSafe(c.posId)}"]`);
                if (!tr) return;
                const notionalEl = tr.querySelector('[data-pos-col="notional"]');
                const markEl = tr.querySelector('[data-pos-col="mark"]');
                const pnlEl = tr.querySelector('[data-pos-col="pnl"]');
                const roeEl = tr.querySelector('[data-pos-col="roe"]');
                if (notionalEl) notionalEl.textContent = `≈ ${formatUsdt(c.notional)} ${c.quoteUnit}`;
                if (markEl) {
                    markEl.textContent = formatSmartPrice(c.curP);
                    markEl.style.color = c.pnlColor;
                }
                if (pnlEl) {
                    pnlEl.textContent = `${formatUsdt(c.pnlUsdt, true)} ${c.quoteUnit}`;
                    pnlEl.style.color = c.pnlColor;
                }
                if (roeEl) {
                    roeEl.textContent = `(${c.roeSign}${c.roePct.toFixed(2)}%)`;
                    roeEl.style.color = c.pnlColor;
                }
            });
            return;
        }

        if (state.isPointerDownInTable && tbody.querySelectorAll('tr[data-pos-id]').length > 0) {
            return;
        }
        lastOpenPosKey = posKey;
        tbody.innerHTML = computed.map((c) => {
            const safeId = escapeHtml(c.posId);
            const safeSym = escapeHtml(c.pos.symbol);
            const safeUnit = escapeHtml(c.unitLabel);
            const safeQuote = escapeHtml(c.quoteUnit);
            const safeSide = escapeHtml(c.pos.side);
            const safeTime = escapeHtml(c.pos.entry_time || '--');
            const modeLabel = c.pos.market_mode === 'FUTURES' ? `Cross ${c.lev}x` : 'Spot 1x';

            return `
                <tr data-pos-id="${safeId}" data-pos-symbol="${safeSym}">
                    <td>
                        <strong class="pos-sym-link" data-action="select-symbol" data-symbol="${safeSym}" style="font-size:13.5px; color:var(--yellow); cursor:pointer;">${safeSym}</strong><br>
                        <span class="badge ${c.isLong ? 'badge-green' : 'badge-red'}" style="margin-top:4px;">
                            ${safeSide} ${escapeHtml(modeLabel)}
                        </span>
                    </td>
                    <td style="color:var(--muted); font-size:11.5px; white-space:nowrap;">${safeTime}</td>
                    <td>
                        <strong>${escapeHtml(c.amt)} ${safeUnit}</strong><br>
                        <span data-pos-col="notional" style="color:var(--muted); font-size:11px;">≈ ${formatUsdt(c.notional)} ${safeQuote}</span>
                    </td>
                    <td>
                        <strong style="color:var(--yellow);">${formatUsdt(c.margin)} ${safeQuote}</strong><br>
                        <span style="color:var(--muted); font-size:11px;">Đòn bẩy ${c.lev}x</span>
                    </td>
                    <td style="font-weight:700;">${formatSmartPrice(c.entry)}</td>
                    <td data-pos-col="mark" style="font-weight:700; color:${c.pnlColor};">${formatSmartPrice(c.curP)}</td>
                    <td style="color:var(--yellow); font-weight:600;">${c.liq > 0 ? formatSmartPrice(c.liq) : 'Không thanh lý (1x)'}</td>
                    <td data-action="edit-tpsl" data-pos-id="${safeId}" style="cursor:pointer;" title="Nhấp để chỉnh sửa TP / SL">
                        <span style="color:var(--green); font-weight:700;">TP: ${formatSmartPrice(c.tp)}</span>
                        ${c.tp1 > 0 ? `<span style="color:var(--muted); font-size:10.5px;"> (TP1: ${formatSmartPrice(c.tp1)})</span>` : ''}
                        <span style="font-size:10px; opacity:0.75;" aria-hidden="true">✏️</span><br>
                        <span style="color:${c.beDone ? 'var(--yellow)' : 'var(--red)'}; font-weight:700;">
                            SL: ${formatSmartPrice(c.sl)} ${c.beDone ? '🛡️ (Hòa vốn)' : ''}
                        </span>
                    </td>
                    <td>
                        <strong data-pos-col="pnl" style="font-size:13.5px; color:${c.pnlColor};">${formatUsdt(c.pnlUsdt, true)} ${safeQuote}</strong><br>
                        <strong data-pos-col="roe" style="font-size:11.5px; color:${c.pnlColor};">(${c.roeSign}${c.roePct.toFixed(2)}%)</strong>
                    </td>
                    <td>
                        <div style="display:flex; gap:5px; flex-wrap:nowrap;">
                            <button type="button" class="btn-outline btn-nowrap" data-action="edit-tpsl" data-pos-id="${safeId}" style="padding:5px 8px; font-size:11px; color:#38bdf8; border-color:#38bdf8;" title="Chỉnh sửa giá Chốt lời (TP) và Cắt lỗ (SL) của lệnh này">✏️ Sửa TP/SL</button>
                            ${!c.beDone ? `<button type="button" class="btn-outline btn-nowrap" data-action="breakeven" data-pos-id="${safeId}" style="padding:5px 8px; font-size:11px; color:var(--yellow); border-color:var(--yellow);" title="Khóa rủi ro = 0 bằng cách dời SL về giá Entry">🛡️ SL Hòa Vốn</button>` : ''}
                            <button type="button" class="btn-close btn-nowrap" data-action="close-pos" data-pos-id="${safeId}" style="padding:5px 10px;">✖ Đóng Lệnh</button>
                        </div>
                    </td>
                </tr>
            `;
        }).join('');
    }

    // =========================================================================
    // Drawer Markets & Full Markets Tables
    // =========================================================================
    function renderSideMarkets(forceRebuild = false) {
        if (state.isPointerDownInTable && !forceRebuild) return;
        const tbody = document.getElementById('side-markets-tbody');
        if (!tbody) return;

        const searchEl = document.getElementById('market-search-input');
        const query = (searchEl ? searchEl.value : '').trim().toUpperCase();
        let list = [...state.exchangePairsList];
        const totalCount = list.length;

        if (query) {
            list = list.filter((p) => p.symbol.includes(query));
        } else if (state.marketFilterMode === 'popular') {
            list = list.slice(0, 50);
        } else if (state.marketFilterMode === 'gainers') {
            list.sort((a, b) => (state.exchangePairsMap[b.symbol]?.change_24h ?? b.change_24h) - (state.exchangePairsMap[a.symbol]?.change_24h ?? a.change_24h));
            list = list.slice(0, 60);
        } else if (state.marketFilterMode === 'losers') {
            list.sort((a, b) => (state.exchangePairsMap[a.symbol]?.change_24h ?? a.change_24h) - (state.exchangePairsMap[b.symbol]?.change_24h ?? b.change_24h));
            list = list.slice(0, 60);
        } else if (state.marketFilterMode === 'held') {
            list = list.filter((p) => p.wallet_free > 0);
        } else {
            list = list.slice(0, 200);
        }

        if (list.length === 0) {
            const emptyKey = `EMPTY|${query}|${state.marketFilterMode}`;
            if (emptyKey !== lastSideMarketsKey || forceRebuild) {
                lastSideMarketsKey = emptyKey;
                tbody.innerHTML = `<tr class="non-clickable list-footer-note"><td colspan="4">${query ? `Không tìm thấy cặp nào khớp "${escapeHtml(query)}".` : 'Chưa có dữ liệu cặp giao dịch.'}</td></tr>`;
            }
            return;
        }

        const structKey = `${query}|${state.marketFilterMode}|${state.activeSymbol}|${list.map((p) => `${p.symbol}:${p.wallet_free}`).join(',')}`;
        if (structKey === lastSideMarketsKey && !forceRebuild) {
            const rows = tbody.querySelectorAll('tr[data-symbol]');
            rows.forEach((tr) => {
                const sym = tr.dataset.symbol;
                const info = state.exchangePairsMap[sym];
                if (!info) return;
                const pct = Number(info.change_24h || 0);
                const pCell = tr.querySelector('[data-col="price"]');
                const pctCell = tr.querySelector('[data-col="pct"]');
                if (pCell) {
                    pCell.textContent = formatSmartPrice(info.price);
                    pCell.style.color = info.prev_price
                        ? (info.price > info.prev_price ? 'var(--green)' : (info.price < info.prev_price ? 'var(--red)' : 'var(--text)'))
                        : 'var(--text)';
                }
                if (pctCell) {
                    pctCell.textContent = `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
                    pctCell.style.color = pct >= 0 ? 'var(--green)' : 'var(--red)';
                }
            });
            return;
        }

        lastSideMarketsKey = structKey;
        const rowsHtml = list.map((p) => {
            const info = state.exchangePairsMap[p.symbol] || p;
            const pct = Number(info.change_24h || 0);
            const pctColor = pct >= 0 ? 'var(--green)' : 'var(--red)';
            const priceColor = info.prev_price
                ? (info.price > info.prev_price ? 'var(--green)' : (info.price < info.prev_price ? 'var(--red)' : 'var(--text)'))
                : 'var(--text)';
            const isCurrent = p.symbol === state.activeSymbol;
            const safeSym = escapeHtml(p.symbol);
            const symParts = String(p.symbol || '').split('/');
            const quotePart = symParts.length > 1 ? `/${symParts[1]}` : '';

            return `
                <tr class="clickable-row ${isCurrent ? 'active-pair' : ''}" data-symbol="${safeSym}">
                    <td>
                        <strong style="color:${isCurrent ? 'var(--yellow)' : 'var(--text)'};">${escapeHtml(symParts[0] || p.base_coin)}</strong>${quotePart ? `<span style="color:var(--muted); font-size:10px;">${escapeHtml(quotePart)}</span>` : ''}
                    </td>
                    <td data-col="price" style="text-align:right; font-weight:700; color:${priceColor};">${formatSmartPrice(info.price)}</td>
                    <td data-col="pct" style="text-align:right; font-weight:700; color:${pctColor};">${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%</td>
                    <td style="text-align:right; color:${p.wallet_free > 0 ? 'var(--yellow)' : 'var(--muted)'};">
                        ${p.wallet_free > 0 ? escapeHtml(p.wallet_free) : '-'}
                    </td>
                </tr>
            `;
        }).join('');

        const footerHtml = (!query && state.marketFilterMode === 'all' && totalCount > list.length)
            ? `<tr class="non-clickable list-footer-note"><td colspan="4">Đang hiển thị ${list.length}/${totalCount} cặp — nhập từ khóa ở ô trên để tìm thêm.</td></tr>`
            : '';

        tbody.innerHTML = rowsHtml + footerHtml;
    }

    function renderFullMarketsTable(forceRebuild = false) {
        if (state.isPointerDownInTable && !forceRebuild) return;
        const tbody = document.getElementById('full-markets-tbody');
        if (!tbody) return;

        const searchEl = document.getElementById('full-markets-search-input');
        const query = (searchEl ? searchEl.value : '').trim().toUpperCase();
        const noteEl = document.getElementById('full-markets-count-note');

        let matched = state.exchangePairsList;
        if (query) {
            matched = state.exchangePairsList.filter((p) => p.symbol.includes(query));
        }
        const list = matched.slice(0, 250);

        if (noteEl) {
            noteEl.textContent = matched.length > list.length
                ? `Hiển thị ${list.length} / ${matched.length} cặp (nhập từ khóa để lọc thêm)`
                : `Hiển thị ${list.length} / ${state.exchangePairsList.length} cặp đang hoạt động`;
        }

        if (list.length === 0) {
            const emptyKey = `EMPTY|${query}`;
            if (emptyKey !== lastFullMarketsKey || forceRebuild) {
                lastFullMarketsKey = emptyKey;
                tbody.innerHTML = `<tr><td colspan="8" style="text-align:center; padding:18px; color:var(--muted);">${query ? `Không tìm thấy cặp nào khớp "${escapeHtml(query)}".` : 'Đang tải danh sách cặp trên sàn...'}</td></tr>`;
            }
            return;
        }

        const structKey = `${query}|${list.map((p) => `${p.symbol}:${p.wallet_free}`).join(',')}`;
        if (structKey === lastFullMarketsKey && !forceRebuild) {
            const rows = tbody.querySelectorAll('tr[data-symbol]');
            rows.forEach((tr) => {
                const sym = tr.dataset.symbol;
                const info = state.exchangePairsMap[sym];
                if (!info) return;
                const pct = Number(info.change_24h || 0);
                const pCell = tr.querySelector('[data-col="price"]');
                const pctCell = tr.querySelector('[data-col="pct"]');
                if (pCell) {
                    const rowQuote = getSymbolUnitEconomics(sym, info.price, info).quoteCurrency;
                    pCell.textContent = `${formatSmartPrice(info.price)} ${rowQuote}`;
                    pCell.style.color = info.prev_price
                        ? (info.price > info.prev_price ? 'var(--green)' : (info.price < info.prev_price ? 'var(--red)' : 'var(--text)'))
                        : 'var(--text)';
                }
                if (pctCell) {
                    pctCell.textContent = `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
                    pctCell.style.color = pct >= 0 ? 'var(--green)' : 'var(--red)';
                }
            });
            return;
        }

        lastFullMarketsKey = structKey;
        tbody.innerHTML = list.map((p) => {
            const info = state.exchangePairsMap[p.symbol] || p;
            const pct = Number(info.change_24h || 0);
            const pctColor = pct >= 0 ? 'var(--green)' : 'var(--red)';
            const priceColor = info.prev_price
                ? (info.price > info.prev_price ? 'var(--green)' : (info.price < info.prev_price ? 'var(--red)' : 'var(--text)'))
                : 'var(--text)';
            const safeSym = escapeHtml(p.symbol);
            const rowQuote = escapeHtml(getSymbolUnitEconomics(p.symbol, info.price, info).quoteCurrency);
            return `
                <tr class="clickable-row" data-symbol="${safeSym}">
                    <td><strong style="color:var(--yellow);">${safeSym}</strong> <span class="badge badge-blue" style="font-size:10px; padding:1px 5px;">${escapeHtml(p.market_type)}</span></td>
                    <td data-col="price" style="font-weight:700; color:${priceColor};">${formatSmartPrice(info.price)} ${rowQuote}</td>
                    <td data-col="pct" style="font-weight:700; color:${pctColor};">${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%</td>
                    <td>${formatSmartPrice(info.high_24h)}</td>
                    <td>${formatSmartPrice(info.low_24h)}</td>
                    <td>${formatCompactUsdt(info.volume_usdt)} ${rowQuote}</td>
                    <td style="color:${p.wallet_free > 0 ? 'var(--green)' : 'var(--muted)'}; font-weight:600;">
                        ${p.wallet_free > 0 ? `${escapeHtml(p.wallet_free)} ${escapeHtml(p.base_coin)}` : '0'}
                    </td>
                    <td><button type="button" class="btn-primary btn-nowrap btn-select-sym" data-symbol="${safeSym}" style="padding:4px 9px; font-size:11px;">Giao Dịch</button></td>
                </tr>
            `;
        }).join('');
    }

    // =========================================================================
    // Drawer Wallet & Full Portfolio Tables
    // =========================================================================
    function renderSideWallet(forceRebuild = false) {
        if (state.isPointerDownInTable && !forceRebuild) return;
        if (!state.currentPortfolio || !state.currentPortfolio.assets) return;
        const tbody = document.getElementById('side-wallet-tbody');
        if (!tbody) return;

        const searchEl = document.getElementById('wallet-search-input');
        const query = (searchEl ? searchEl.value : '').trim().toUpperCase();
        let assets = [...state.currentPortfolio.assets];

        if (query) {
            assets = assets.filter((a) => String(a.coin || '').toUpperCase().includes(query));
        } else if (state.walletFilterMode === 'tradeable') {
            assets = assets.filter((a) => a.is_tradeable);
        } else if (state.walletFilterMode === 'priority') {
            assets = assets.filter((a) => a.is_priority && a.is_tradeable);
        }

        const totalMatched = assets.length;
        const shown = assets.slice(0, 150);

        if (shown.length === 0) {
            const emptyKey = `EMPTY|${query}|${state.walletFilterMode}`;
            if (emptyKey !== lastSideWalletKey || forceRebuild) {
                lastSideWalletKey = emptyKey;
                tbody.innerHTML = `<tr class="non-clickable list-footer-note"><td colspan="4">${query ? `Không tìm thấy coin "${escapeHtml(query)}" trong ví.` : 'Không có tài sản phù hợp.'}</td></tr>`;
            }
            return;
        }

        const structKey = `${query}|${state.walletFilterMode}|${shown.map((a) => `${a.coin}:${a.total}`).join(',')}`;
        if (structKey === lastSideWalletKey && !forceRebuild) {
            const rows = tbody.querySelectorAll('tr[data-coin]');
            rows.forEach((tr) => {
                const coin = tr.dataset.coin;
                const total = Number(tr.dataset.total || 0);
                const livePair = state.exchangePairsMap[`${coin}/USDT`];
                if (!livePair || coin === 'USDT') return;
                const pCell = tr.querySelector('[data-col="price"]');
                const vCell = tr.querySelector('[data-col="val"]');
                if (pCell) pCell.textContent = formatSmartPrice(livePair.price);
                if (vCell) vCell.textContent = formatCompactUsdt(total * livePair.price);
            });
            return;
        }

        lastSideWalletKey = structKey;
        const rowsHtml = shown.map((a) => {
            const livePair = state.exchangePairsMap[`${a.coin}/USDT`];
            const livePrice = a.coin === 'USDT' ? 1.0 : (livePair ? livePair.price : a.price_usdt);
            const usdtVal = Number(a.total || 0) * Number(livePrice || 0);
            const srcBadge = a.wallet_source ? `<span style="font-size:9px; color:#93c5fd; margin-left:3px;">[${escapeHtml(a.wallet_source)}]</span>` : '';
            const clickable = Boolean(a.is_tradeable && a.trade_symbol);
            const titleAttr = a.coin === 'USDT' ? 'title="Nhấn để mở cặp mặc định BTC/USDT"' : '';
            return `
                <tr class="${clickable ? 'clickable-row' : 'non-clickable'}" ${clickable ? `data-symbol="${escapeHtml(a.trade_symbol)}"` : ''} data-coin="${escapeHtml(a.coin)}" data-total="${escapeHtml(a.total)}" ${titleAttr}>
                    <td><strong style="color:var(--yellow);">${escapeHtml(a.coin)}</strong>${srcBadge}</td>
                    <td style="text-align:right; font-weight:600;">${escapeHtml(a.total)}</td>
                    <td data-col="price" style="text-align:right;">${livePrice > 0 ? formatSmartPrice(livePrice) : '--'}</td>
                    <td data-col="val" style="text-align:right; color:var(--green); font-weight:700;">${usdtVal > 0 ? formatCompactUsdt(usdtVal) : '--'}</td>
                </tr>
            `;
        }).join('');

        const footerHtml = totalMatched > shown.length
            ? `<tr class="non-clickable list-footer-note"><td colspan="4">Đang hiển thị ${shown.length}/${totalMatched} tài sản — nhập tên coin để tìm thêm.</td></tr>`
            : '';

        tbody.innerHTML = rowsHtml + footerHtml;
    }

    function renderFullPortfolioTable(forceRebuild = false) {
        if (state.isPointerDownInTable && !forceRebuild) return;
        if (!state.currentPortfolio || !state.currentPortfolio.assets) return;
        const tbody = document.getElementById('full-portfolio-tbody');
        if (!tbody) return;

        const searchEl = document.getElementById('portfolio-search-input');
        const query = (searchEl ? searchEl.value : '').trim().toUpperCase();
        const noteEl = document.getElementById('portfolio-count-note');

        let matched = state.currentPortfolio.assets.filter((a) => a.is_tradeable || a.total > 0);
        if (query) {
            matched = matched.filter((a) => String(a.coin || '').toUpperCase().includes(query));
        }
        const assets = matched.slice(0, 200);

        if (noteEl) {
            noteEl.textContent = matched.length > assets.length
                ? `Hiển thị ${assets.length} / ${matched.length} tài sản (nhập từ khóa để tìm thêm) — định giá Live Mainnet.`
                : `Hiển thị ${assets.length} / ${state.currentPortfolio.assets.length} tài sản có số dư — định giá Live Mainnet.`;
        }

        if (assets.length === 0) {
            const emptyKey = `EMPTY|${query}`;
            if (emptyKey !== lastFullPortfolioKey || forceRebuild) {
                lastFullPortfolioKey = emptyKey;
                tbody.innerHTML = `<tr><td colspan="8" style="text-align:center; padding:18px; color:var(--muted);">${query ? `Không tìm thấy tài sản "${escapeHtml(query)}".` : 'Chưa có tài sản nào trong ví.'}</td></tr>`;
            }
            return;
        }

        const structKey = `${query}|${assets.map((a) => `${a.coin}:${a.free}:${a.locked}`).join(',')}`;
        if (structKey === lastFullPortfolioKey && !forceRebuild) {
            const rows = tbody.querySelectorAll('tr[data-coin]');
            rows.forEach((tr) => {
                const coin = tr.dataset.coin;
                const total = Number(tr.dataset.total || 0);
                const livePair = state.exchangePairsMap[`${coin}/USDT`];
                if (!livePair || coin === 'USDT') return;
                const pct = Number(livePair.change_24h || 0);
                const pCell = tr.querySelector('[data-col="price"]');
                const pctCell = tr.querySelector('[data-col="pct"]');
                const valCell = tr.querySelector('[data-col="val"]');
                if (pCell) pCell.textContent = `${formatSmartPrice(livePair.price)} USDT`;
                if (pctCell) {
                    pctCell.textContent = `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
                    pctCell.style.color = pct >= 0 ? 'var(--green)' : 'var(--red)';
                }
                if (valCell) valCell.textContent = `${formatUsdt(total * livePair.price)} USDT`;
            });
            return;
        }

        lastFullPortfolioKey = structKey;
        tbody.innerHTML = assets.map((a) => {
            const livePair = state.exchangePairsMap[`${a.coin}/USDT`];
            const livePrice = a.coin === 'USDT' ? 1.0 : (livePair ? livePair.price : a.price_usdt);
            const pct = Number(livePair ? livePair.change_24h : (a.change_24h || 0));
            const pctColor = pct >= 0 ? 'var(--green)' : 'var(--red)';
            const usdtVal = Number(a.total || 0) * Number(livePrice || 0);
            const srcBadge = a.wallet_source
                ? `<span class="badge badge-blue" style="font-size:9.5px; padding:1px 5px; margin-left:4px;">${escapeHtml(a.wallet_source)}</span>`
                : '';
            const clickable = Boolean(a.is_tradeable && a.trade_symbol);
            const safeTradeSym = escapeHtml(a.trade_symbol || '');

            return `
                <tr class="${clickable ? 'clickable-row' : ''}" ${clickable ? `data-symbol="${safeTradeSym}"` : ''} data-coin="${escapeHtml(a.coin)}" data-total="${escapeHtml(a.total)}">
                    <td><strong style="color:var(--yellow); font-size:13px;">${escapeHtml(a.coin)}</strong>${srcBadge}</td>
                    <td style="font-weight:700; color:var(--green);">${escapeHtml(a.free)}</td>
                    <td style="color:var(--muted);">${escapeHtml(a.locked)}</td>
                    <td style="font-weight:700;">${escapeHtml(a.total)}</td>
                    <td data-col="price" style="font-weight:700;">${livePrice > 0 ? formatSmartPrice(livePrice) + ' USDT' : 'Token nội bộ'}</td>
                    <td data-col="pct" style="font-weight:700; color:${pctColor};">${livePrice > 0 ? (pct >= 0 ? '+' : '') + pct.toFixed(2) + '%' : '--'}</td>
                    <td data-col="val" style="font-weight:800; color:var(--yellow);">${usdtVal > 0 ? formatUsdt(usdtVal) + ' USDT' : '--'}</td>
                    <td>
                        ${clickable
                            ? `<button type="button" class="btn-primary btn-nowrap btn-select-sym" data-symbol="${safeTradeSym}" style="padding:4px 8px; font-size:11px;">${a.coin === 'USDT' ? 'Mở BTC/USDT' : `Mở ${safeTradeSym}`}</button>`
                            : `<span style="color:var(--muted); font-size:11px;">Số dư Ví</span>`}
                    </td>
                </tr>
            `;
        }).join('');
    }

    // =========================================================================
    // Scanner Radar Table
    // =========================================================================
    function patchScannerLivePrices() {
        const tbody = document.getElementById('scanner-tbody');
        if (!tbody) return;
        const rows = tbody.querySelectorAll('tr[data-symbol]');
        rows.forEach((tr) => {
            const sym = tr.dataset.symbol;
            const info = state.exchangePairsMap[sym];
            if (!info || !(info.price > 0)) return;
            const pct = Number(info.change_24h || 0);
            const priceSpan = tr.querySelector('[data-scan-price]');
            const entryLiveSpan = tr.querySelector('[data-scan-live]');
            const pctSpan = tr.querySelector('[data-scan-pct]');
            const fmt = formatSmartPrice(info.price);
            if (priceSpan) priceSpan.textContent = fmt;
            if (entryLiveSpan) entryLiveSpan.textContent = `Live: ${fmt}`;
            if (pctSpan) {
                pctSpan.textContent = `${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%`;
                pctSpan.style.color = pct >= 0 ? 'var(--green)' : 'var(--red)';
            }
        });
    }

    function renderScannerTable(list, forceRebuild = false) {
        if (state.isPointerDownInTable && !forceRebuild) return;
        const tbody = document.getElementById('scanner-tbody');
        if (!tbody) return;

        const source = Array.isArray(list) ? list : [];
        const tabCountEl = document.getElementById('scanner-tab-count');
        if (tabCountEl) tabCountEl.textContent = String(source.length);

        if (source.length === 0) {
            const emptyKey = `LOADING|${state.isScanningMarket}`;
            if (emptyKey !== lastScannerKey || forceRebuild) {
                lastScannerKey = emptyKey;
                tbody.innerHTML = `<tr><td colspan="10" style="text-align:center; padding:20px; color:var(--muted);">${state.isScanningMarket ? '⏳ Đang phân tích 7 lớp chỉ báo các cặp trên sàn...' : 'Chưa có dữ liệu quét Radar. Nhấn <strong>🔍 Quét Tín Hiệu Ngay</strong> để quét.'}</td></tr>`;
            }
            return;
        }

        let filtered = [...source];
        if (state.scannerViewMode === 'dynamic') {
            if (state.scannerFilterMode === 'top') {
                filtered = filtered.filter((x) => x.confluence_score >= 70);
            } else if (state.scannerFilterMode === 'long') {
                filtered = filtered.filter((x) => x.recommended_side === 'LONG');
            } else if (state.scannerFilterMode === 'short') {
                filtered = filtered.filter((x) => x.recommended_side === 'SHORT');
            }
        }

        if (filtered.length === 0) {
            const noMatchKey = `NOMATCH|${state.scannerViewMode}|${state.scannerFilterMode}|${source.length}`;
            if (noMatchKey !== lastScannerKey || forceRebuild) {
                lastScannerKey = noMatchKey;
                tbody.innerHTML = `<tr><td colspan="10" style="text-align:center; padding:18px; color:var(--muted);">Không có cặp coin nào khớp bộ lọc hiện tại. Hãy chọn <strong>Tất Cả Đã Quét</strong>.</td></tr>`;
            }
            return;
        }

        const loadedSym = state.loadedScannerPlan ? state.loadedScannerPlan.symbol : '';
        const structKey = `${state.scannerViewMode}|${state.scannerFilterMode}|${loadedSym}|${filtered.map((x) => `${x.symbol}:${x.confluence_score}:${x.recommended_side}:${x.stop_loss}:${x.tp2_price}`).join(',')}`;
        if (structKey === lastScannerKey && !forceRebuild) {
            patchScannerLivePrices();
            return;
        }

        lastScannerKey = structKey;
        tbody.innerHTML = filtered.map((item) => {
            const isLong = item.recommended_side === 'LONG';
            const scoreBadge = item.confluence_score >= 72 ? 'badge-green' : (item.confluence_score >= 58 ? 'badge-yellow' : 'badge-red');
            const liveInfo = state.exchangePairsMap[item.symbol];
            const liveP = liveInfo && liveInfo.price > 0 ? liveInfo.price : item.current_price;
            const pct = Number(liveInfo ? liveInfo.change_24h : (item.change_24h || 0));
            const pctColor = pct >= 0 ? 'var(--green)' : 'var(--red)';
            const stBull = item.supertrend_dir === 'BULLISH';
            const safeSym = escapeHtml(item.symbol);
            const isLoaded = loadedSym === item.symbol;

            return `
                <tr class="clickable-row ${isLoaded ? 'loaded-plan-row' : ''}" data-symbol="${safeSym}">
                    <td>
                        <strong style="color:var(--yellow); font-size:12.5px;">${safeSym}</strong><br>
                        <span style="font-size:10px; color:var(--muted);">KL: ${formatCompactUsdt(item.volume_usdt || 0)}</span>
                    </td>
                    <td>
                        <strong data-scan-price style="font-size:12px;">${formatSmartPrice(liveP)}</strong><br>
                        <span data-scan-pct style="color:${pctColor}; font-weight:700; font-size:11px;">${pct >= 0 ? '+' : ''}${pct.toFixed(2)}%</span>
                    </td>
                    <td>
                        <strong style="font-size:11px;">${escapeHtml(item.trend_status)}</strong><br>
                        <span style="font-size:10px; color:${stBull ? 'var(--green)' : 'var(--red)'};">
                            ST: ${stBull ? 'TĂNG' : 'GIẢM'} (${formatSmartPrice(item.supertrend_line)})
                        </span>
                    </td>
                    <td>
                        <span class="badge ${isLong ? 'badge-green' : 'badge-red'}">${escapeHtml(item.recommended_side)} (${escapeHtml(item.signal_grade || 'B')})</span><br>
                        <span style="font-size:10px; color:var(--muted);">${escapeHtml(item.entry_type || '')}</span>
                    </td>
                    <td>
                        <span class="badge ${scoreBadge}">${escapeHtml(item.confluence_score)}/100</span><br>
                        <span style="font-size:10px; color:var(--yellow); font-weight:700;">XS: ~${escapeHtml(item.win_probability || 65)}%</span>
                    </td>
                    <td style="white-space:nowrap;">
                        <span data-scan-live style="font-weight:700;">Live: ${formatSmartPrice(liveP)}</span><br>
                        <span style="font-size:10px; color:#00e5ff;">Hồi: ${formatSmartPrice(item.pullback_entry)}</span>
                    </td>
                    <td style="white-space:nowrap;">
                        <strong style="color:var(--red);">${formatSmartPrice(item.stop_loss)} (-${escapeHtml(item.sl_pct)}%)</strong><br>
                        <span style="font-size:10px; color:var(--muted);">Rủi ro: -${escapeHtml(item.max_loss_usdt)} ${escapeHtml(getSymbolUnitEconomics(item.symbol, liveP, item).quoteCurrency)}</span>
                    </td>
                    <td style="font-size:10.5px; white-space:nowrap;">
                        <span style="color:var(--green); font-weight:700;">TP1: ${formatSmartPrice(item.tp1_price)}</span><br>
                        <span style="color:var(--green); font-weight:700;">TP2: ${formatSmartPrice(item.tp2_price)} (1:${escapeHtml(item.rr_ratio || 2.5)})</span><br>
                        <span style="color:#86efac;">TP3: ${formatSmartPrice(item.tp3_price)}</span>
                    </td>
                    <td style="font-size:10.5px; white-space:nowrap;">
                        <span>ADX: <strong>${escapeHtml(item.adx || '--')}</strong></span><br>
                        <span>RSI: <strong>${escapeHtml(item.rsi)}</strong> | V: <strong>${escapeHtml(item.rvol || 1.0)}x</strong></span>
                    </td>
                    <td>
                        <button type="button" class="btn-primary btn-nowrap btn-load-plan" data-symbol="${safeSym}" style="padding:5px 9px; font-size:11px;">
                            ${isLoaded ? '✓ Đã Nạp' : 'Nạp Kế Hoạch'}
                        </button>
                    </td>
                </tr>
            `;
        }).join('');
    }

    // =========================================================================
    // Trade History & System Logs
    // =========================================================================
    function renderTradeHistory(historyList) {
        const tbody = document.getElementById('history-tbody');
        if (!tbody) return;
        const list = Array.isArray(historyList) ? historyList : [];
        const histCountEl = document.getElementById('history-tab-count');
        if (histCountEl) histCountEl.textContent = String(list.length);

        const histKey = list.length === 0
            ? 'EMPTY'
            : `${state.activePlatform}|${list.length}|${list[0].close_time || ''}|${list[0].pnl_usdt || 0}|${list[list.length - 1].close_time || ''}`;
        if (histKey === lastHistoryKey) return;
        lastHistoryKey = histKey;

        if (list.length === 0) {
            tbody.innerHTML = `<tr><td colspan="9" style="text-align:center; padding:20px; color:var(--muted);">Chưa có lịch sử giao dịch nào.</td></tr>`;
            return;
        }

        tbody.innerHTML = list.map((h) => {
            const timeStr = formatTradeTimeRange(h.entry_time, h.close_time || h.time);
            const pnl = Number(h.pnl_usdt || 0);
            const roe = Number(h.roe_pct || 0);
            const roeSign = roe > 0 ? '+' : '';
            const rowQuote = escapeHtml(getSymbolUnitEconomics(h.symbol, h.exit_price || h.entry_price, h).quoteCurrency);
            const marginText = (h.margin_used !== undefined && h.margin_used !== null)
                ? `${formatUsdt(h.margin_used)} ${rowQuote}`
                : '--';
            const walletAfterText = (h.wallet_after !== undefined && h.wallet_after !== null)
                ? `${formatUsdt(h.wallet_after)} ${rowQuote}`
                : '--';
            return `
                <tr>
                    <td style="white-space:nowrap; font-size:11.5px; color:var(--muted);">${escapeHtml(timeStr)}</td>
                    <td style="color:${h.side === 'LONG' ? 'var(--green)' : 'var(--red)'}; font-weight:700; white-space:nowrap;">${escapeHtml(h.symbol)} (${escapeHtml(h.side)} x${escapeHtml(h.leverage)})</td>
                    <td>${escapeHtml(h.amount)}</td>
                    <td style="white-space:nowrap;">${marginText}</td>
                    <td>${formatSmartPrice(h.entry_price)}</td>
                    <td>${formatSmartPrice(h.exit_price)}</td>
                    <td style="color:${pnl >= 0 ? 'var(--green)' : 'var(--red)'}; font-weight:700; white-space:nowrap;">
                        ${formatUsdt(pnl, true)} ${rowQuote} (${roeSign}${roe.toFixed(2)}%)
                    </td>
                    <td style="color:var(--yellow); font-weight:700; white-space:nowrap;">${walletAfterText}</td>
                    <td>${escapeHtml(h.reason || '--')}</td>
                </tr>
            `;
        }).join('');
    }

    function renderSystemLogs(logsList) {
        const logBox = document.getElementById('log-container');
        if (!logBox) return;
        const list = Array.isArray(logsList) ? logsList : [];
        const logsKey = `${list.length}|${list[list.length - 1] || ''}|${list[0] || ''}`;
        if (logsKey === lastLogsKey) return;
        lastLogsKey = logsKey;

        const wasAtBottom = !logsInitializedOnce || ((logBox.scrollHeight - logBox.scrollTop - logBox.clientHeight) < 32);
        logBox.innerHTML = list.map((line) => `<div style="color:#cbd5e1;">${escapeHtml(line)}</div>`).join('');
        logsInitializedOnce = true;

        if (wasAtBottom) {
            logBox.scrollTop = logBox.scrollHeight;
        }
    }

    // =========================================================================
    // Bottom Tabs & Filter Controls
    // =========================================================================
    function switchBottomTab(tabName) {
        CONFIG.BOTTOM_TABS.forEach((t) => {
            const btn = document.getElementById(`btab-btn-${t}`);
            const pane = document.getElementById(`bpane-${t}`);
            if (btn) btn.classList.toggle('active', t === tabName);
            if (pane) pane.classList.toggle('active', t === tabName);
        });
        if (global.MenuBar && typeof global.MenuBar.syncActiveTab === 'function') {
            global.MenuBar.syncActiveTab(tabName);
        }
        if (tabName === 'scanner') {
            renderScannerTable(getActiveScannerSource(), false);
            renderAutoBotStatusHint();
        } else if (tabName === 'techdocs' && global.BotDocsView) {
            if (typeof global.BotDocsView.render === 'function') {
                global.BotDocsView.render();
            }
            if (typeof global.BotDocsView.syncLiveTelemetry === 'function') {
                global.BotDocsView.syncLiveTelemetry();
            }
        }
    }

    function setMarketFilter(mode) {
        state.marketFilterMode = mode;
        CONFIG.MARKET_FILTERS.forEach((m) => {
            const btn = document.getElementById(`mpill-${m}`);
            if (btn) btn.classList.toggle('active', m === mode);
        });
        renderSideMarkets(true);
    }

    function setWalletFilter(mode) {
        state.walletFilterMode = mode;
        CONFIG.WALLET_FILTERS.forEach((m) => {
            const btn = document.getElementById(`wpill-${m}`);
            if (btn) btn.classList.toggle('active', m === mode);
        });
        renderSideWallet(true);
    }

    function updateScannerPillStates() {
        CONFIG.SCANNER_FILTERS.forEach((m) => {
            const btn = document.getElementById(`scanpill-${m}`);
            if (btn) btn.classList.toggle('active', state.scannerViewMode === 'dynamic' && state.scannerFilterMode === m);
        });
        const walletBtn = document.getElementById('scanpill-wallet');
        if (walletBtn) {
            walletBtn.classList.toggle('active', state.scannerViewMode === 'wallet');
        }
    }

    function setScannerFilter(mode) {
        state.scannerViewMode = 'dynamic';
        state.scannerFilterMode = mode;
        updateScannerPillStates();
        renderScannerTable(getActiveScannerSource(), true);
    }

    function renderAllMarketTables() {
        renderSideMarkets(false);
        renderSideWallet(false);
        renderFullMarketsTable(false);
        renderFullPortfolioTable(false);
    }

    global.TableRenderers = {
        renderAutoBotStatusHint,
        updateWalletSummaryBar,
        renderOpenPositionRow,
        renderSideMarkets,
        renderSideWallet,
        renderFullMarketsTable,
        renderFullPortfolioTable,
        renderAllMarketTables,
        patchScannerLivePrices,
        renderScannerTable,
        renderTradeHistory,
        renderSystemLogs,
        switchBottomTab,
        setMarketFilter,
        setWalletFilter,
        setScannerFilter,
        updateScannerPillStates
    };
})(window);
