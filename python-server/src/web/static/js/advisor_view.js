/**
 * AdvisorView - Full-width 7-layer AI Quant Advisor view (#bpane-advisor) and
 * compact right-panel Quick Signal Card (#order-quick-signal).
 * (Tab & MenuBar grade badges are owned by MenuBar.syncAdvisorBadge as SSOT.)
 *
 * Exposes global API: window.AdvisorView = { render, updateLiveEntry }
 */
(function (global) {
    'use strict';

    const { escapeHtml, toNum, clamp, formatSmartPrice, formatUsdt } = global.UIHelpers;
    const { state, getMatchingRec, getSymbolUnitEconomics } = global.AppState;

    // Diff caches to avoid flickering selectable prose / badges on 1s polls
    let lastReasonsKey = '';
    let lastWarningsKey = '';
    let lastTp12Key = '';
    let lastTp3Key = '';

    // =========================================================================
    // Pure Numeric & Formatting Helpers
    // =========================================================================
    function pctDelta(price, ref) {
        if (!Number.isFinite(price) || !Number.isFinite(ref) || ref <= 0 || price <= 0) return NaN;
        return ((price - ref) / ref) * 100.0;
    }

    function fmtSignedPct(val, decimals = 2) {
        if (!Number.isFinite(val)) return '--';
        const sign = val > 0 ? '+' : '';
        return `${sign}${val.toFixed(decimals)}%`;
    }

    function fmtMacd(val) {
        if (!Number.isFinite(val)) return '--';
        const abs = Math.abs(val);
        let digits = 5;
        if (abs >= 100) digits = 2;
        else if (abs >= 1) digits = 3;
        else if (abs >= 0.01) digits = 4;
        const sign = val > 0 ? '+' : '';
        return `${sign}${val.toFixed(digits)}`;
    }

    function setText(id, text, color) {
        const el = document.getElementById(id);
        if (!el) return null;
        if (el.textContent !== text) el.textContent = text;
        if (color !== undefined) el.style.color = color;
        return el;
    }

    function setToneClass(el, tone) {
        if (!el) return;
        el.classList.remove('tone-bull', 'tone-bear', 'tone-neutral');
        if (tone === 'bull') el.classList.add('tone-bull');
        else if (tone === 'bear') el.classList.add('tone-bear');
        else if (tone === 'neutral') el.classList.add('tone-neutral');
    }

    function setLayerBadge(id, text, styleClass) {
        const el = document.getElementById(id);
        if (!el) return;
        if (el.textContent !== text) el.textContent = text;
        el.className = 'adv-layer-badge' + (styleClass ? ` ${styleClass}` : '');
    }

    function formatEntryZone(entryZoneText, fallbackPullback, fallbackPrice) {
        const raw = String(entryZoneText || '').trim();
        if (raw) {
            const parts = raw.split(/\s*[~–-]\s*/).filter(Boolean);
            if (parts.length === 2 && Number.isFinite(Number(parts[0])) && Number.isFinite(Number(parts[1]))) {
                return `${formatSmartPrice(Number(parts[0]))} ~ ${formatSmartPrice(Number(parts[1]))}`;
            }
            return raw;
        }
        return `${formatSmartPrice(fallbackPullback)} ~ ${fallbackPrice}`;
    }

    function classifyReasonStyle(text) {
        const lower = String(text || '').toLowerCase();
        if (lower.includes('ema') || lower.includes('cấu trúc dài hạn') || lower.includes('death cross')) return 'reason-ema';
        if (lower.includes('supertrend') || lower.includes('adx') || lower.includes('sóng dài hạn')) return 'reason-wave';
        if (lower.includes('macd') || lower.includes('rsi') || lower.includes('động lượng')) return 'reason-momentum';
        if (lower.includes('vwap') || lower.includes('đỉnh/đáy') || lower.includes('đáy vĩ mô') || lower.includes('ict') || lower.includes('fvg') || lower.includes('ote') || lower.includes('thanh khoản')) return 'reason-structure';
        return '';
    }

    // =========================================================================
    // Loading / Waiting State
    // =========================================================================
    function renderLoadingState(sym) {
        const labelSym = sym || '...';
        const loadingMsg = `Đang tải phân tích định lượng 7 lớp cho ${labelSym}...`;

        setText('adv-symbol', sym || '--');
        setText('adv-tf', (state.activeTf || '--').toUpperCase());
        setText('adv-mode-badge', state.activeMode === 'SPOT' ? '💎 SPOT' : '⚡ FUTURES');
        setText('adv-trend', 'XU HƯỚNG: Đang đồng bộ...');
        setText('adv-regime', 'Trạng thái sóng: --');
        setText('adv-verdict', loadingMsg, 'var(--muted)');
        setText('adv-winprob', 'Xác suất thắng: --%');
        setText('adv-layers-summary', 'Đang tính toán 7 lớp chỉ báo...');

        const heroEl = document.getElementById('adv-hero');
        if (heroEl) heroEl.className = 'adv-hero';

        const scoreEl = document.getElementById('adv-score');
        if (scoreEl) {
            scoreEl.textContent = '--\n--/100';
            scoreEl.className = 'score-circle badge-blue';
        }

        const winBar = document.getElementById('adv-winprob-bar');
        if (winBar) {
            winBar.style.width = '0%';
            winBar.className = 'adv-prob-fill';
        }

        const applyBtn = document.getElementById('adv-apply-btn');
        if (applyBtn) applyBtn.disabled = true;

        const warnEl = document.getElementById('adv-warnings');
        if (warnEl && lastWarningsKey !== 'EMPTY') {
            lastWarningsKey = 'EMPTY';
            warnEl.innerHTML = '';
        }

        const tierEl = document.getElementById('adv-cap-tier');
        if (tierEl) tierEl.style.display = 'none';
        const rankEl = document.getElementById('adv-rank-score');
        if (rankEl) rankEl.style.display = 'none';
        const sideEl = document.getElementById('adv-side-pill');
        if (sideEl) {
            sideEl.textContent = 'ĐANG PHÂN TÍCH';
            sideEl.className = 'adv-side-pill';
        }

        const reasonsEl = document.getElementById('adv-reasons');
        const loadReasonKey = `LOADING|${labelSym}`;
        if (reasonsEl && lastReasonsKey !== loadReasonKey) {
            lastReasonsKey = loadReasonKey;
            reasonsEl.innerHTML = `<li class="adv-reason-empty">${escapeHtml(loadingMsg)}</li>`;
        }
        setText('adv-reasons-count', '--');

        // Compact right-panel Quick Signal Card loading state
        const qCard = document.getElementById('order-quick-signal');
        if (qCard) qCard.className = 'order-quick-signal';
        setText('qsig-sym-tf', `${sym || '--'} • ${(state.activeTf || '--').toUpperCase()}`);
        const qScore = document.getElementById('qsig-score');
        if (qScore) {
            qScore.textContent = '--/100';
            qScore.className = 'qsig-score-pill badge badge-blue';
        }
        const qSide = document.getElementById('qsig-side');
        if (qSide) {
            qSide.textContent = 'ĐANG QUÉT';
            qSide.className = 'qsig-side-badge';
        }
        setText('qsig-winprob', 'XS: --%');
        const qTier = document.getElementById('qsig-tier');
        if (qTier) qTier.style.display = 'none';
        setText('qsig-verdict', loadingMsg, 'var(--muted)');
        setText('qsig-entry', '--');
        setText('qsig-entry-sub', 'Live');
        setText('qsig-sl', '--');
        setText('qsig-sl-pct', '--');
        setText('qsig-tp2', '--');
        setText('qsig-tp2-pct', '--');

        if (global.AdvisorNarrative && typeof global.AdvisorNarrative.renderLoading === 'function') {
            global.AdvisorNarrative.renderLoading(sym);
        }
    }

    // =========================================================================
    // Compact Right-Panel Quick Signal Card (#order-quick-signal)
    // =========================================================================
    function renderQuickSignalCard(rec, livePrice) {
        const isLong = rec.recommended_side === 'LONG';
        const isSpotDown = Boolean(rec.is_spot_downtrend);
        const score = toNum(rec.confluence_score, 0);
        const grade = rec.signal_grade || '--';
        const winProb = toNum(rec.win_probability, 60);
        const tfLabel = String(rec.timeframe || state.activeTf || '').toUpperCase();

        const qCard = document.getElementById('order-quick-signal');
        if (qCard) {
            const cardTone = isSpotDown ? 'qsig--warn' : (isLong ? 'qsig--long' : 'qsig--short');
            qCard.className = `order-quick-signal ${cardTone}`;
        }

        setText('qsig-sym-tf', `${rec.symbol}${tfLabel ? ` • ${tfLabel}` : ''}`);

        const qScore = document.getElementById('qsig-score');
        if (qScore) {
            qScore.textContent = `${grade} • ${score}/100`;
            const badgeTone = score >= 72 ? 'badge-green' : (score >= 58 ? 'badge-yellow' : 'badge-red');
            qScore.className = `qsig-score-pill badge ${badgeTone}`;
        }

        const qSide = document.getElementById('qsig-side');
        if (qSide) {
            if (isSpotDown) {
                qSide.textContent = '⚠ CHỜ SPOT';
                qSide.className = 'qsig-side-badge is-warn';
            } else if (isLong) {
                qSide.textContent = '▲ LONG';
                qSide.className = 'qsig-side-badge is-long';
            } else {
                qSide.textContent = '▼ SHORT';
                qSide.className = 'qsig-side-badge is-short';
            }
        }

        setText('qsig-winprob', `XS ~${Math.round(winProb)}%`);

        const qTier = document.getElementById('qsig-tier');
        if (qTier) {
            if (rec.cap_tier_label) {
                qTier.textContent = rec.cap_tier_label;
                qTier.style.display = 'inline-flex';
            } else {
                qTier.style.display = 'none';
            }
        }

        const verdictColor = isSpotDown ? 'var(--yellow)' : (isLong ? 'var(--green)' : 'var(--red)');
        setText('qsig-verdict', rec.action_verdict || rec.trend_status || '--', verdictColor);

        const entryDisplay = formatSmartPrice(livePrice > 0 ? livePrice : rec.recommended_entry || rec.current_price);
        const rrVal = toNum(rec.rr_ratio, NaN);
        const slPctVal = toNum(rec.sl_pct, NaN);
        const tp2PctVal = toNum(rec.tp2_pct, NaN);

        setText('qsig-entry', entryDisplay);
        setText('qsig-entry-sub', Number.isFinite(rrVal) && rrVal > 0 ? `R:R 1:${rrVal}` : 'Live');
        setText('qsig-sl', formatSmartPrice(rec.stop_loss));
        setText('qsig-sl-pct', Number.isFinite(slPctVal) ? `-${slPctVal}%` : '--');
        setText('qsig-tp2', formatSmartPrice(rec.tp2_price));
        setText('qsig-tp2-pct', Number.isFinite(tp2PctVal) ? `+${tp2PctVal}%` : '--');
    }

    // =========================================================================
    // Hero Summary Bar (#adv-hero)
    // =========================================================================
    function renderHeroSection(rec) {
        const isLong = rec.recommended_side === 'LONG';
        const isSpotDown = Boolean(rec.is_spot_downtrend);
        const isOverext = Boolean(rec.is_overextended);
        const score = toNum(rec.confluence_score, 0);
        const winProb = clamp(toNum(rec.win_probability, 60), 0, 100);
        const grade = rec.signal_grade || '--';
        const tfLabel = String(rec.timeframe || state.activeTf || '--').toUpperCase();

        const heroEl = document.getElementById('adv-hero');
        if (heroEl) {
            const heroTone = isSpotDown ? 'adv-hero--warn' : (isLong ? 'adv-hero--long' : 'adv-hero--short');
            heroEl.className = `adv-hero ${heroTone}`;
        }

        setText('adv-symbol', rec.symbol || '--');
        setText('adv-tf', tfLabel);
        setText('adv-mode-badge', state.activeMode === 'SPOT' ? '💎 SPOT 1X' : '⚡ FUTURES');

        const tierEl = document.getElementById('adv-cap-tier');
        if (tierEl) {
            const tierNum = toNum(rec.cap_tier, 4);
            const tierLabel = rec.cap_tier_label || `Tier ${tierNum}`;
            tierEl.textContent = tierLabel;
            tierEl.className = `adv-pill adv-pill-tier tier-${clamp(tierNum, 1, 4)}`;
            tierEl.style.display = 'inline-flex';
        }

        const rankEl = document.getElementById('adv-rank-score');
        if (rankEl) {
            const rankVal = toNum(rec.auto_rank_score, NaN);
            if (Number.isFinite(rankVal) && rankVal > 0) {
                rankEl.textContent = `Rank ${rankVal.toFixed(1)}`;
                rankEl.style.display = 'inline-flex';
            } else {
                rankEl.style.display = 'none';
            }
        }

        const sideEl = document.getElementById('adv-side-pill');
        if (sideEl) {
            if (isSpotDown) {
                sideEl.textContent = '⚠ CHƯA NÊN MUA SPOT';
                sideEl.className = 'adv-side-pill is-warn';
            } else if (isLong) {
                sideEl.textContent = '▲ KHUYẾN NGHỊ LONG';
                sideEl.className = 'adv-side-pill is-long';
            } else {
                sideEl.textContent = '▼ KHUYẾN NGHỊ SHORT';
                sideEl.className = 'adv-side-pill is-short';
            }
        }

        setText('adv-trend', rec.trend_status || '--');
        setText('adv-regime', rec.market_regime || '--');

        const verdictColor = isSpotDown ? 'var(--yellow)' : (isLong ? 'var(--green)' : 'var(--red)');
        setText('adv-verdict', rec.action_verdict || '--', verdictColor);

        // Warning chips (Overextended / Spot Downtrend)
        const warnings = [];
        if (isOverext) {
            warnings.push({
                cls: 'warn-amber',
                text: '⚠️ Giá đang kéo căng (Overextended) — Ưu tiên chờ nhịp hồi Pullback'
            });
        }
        if (isSpotDown) {
            warnings.push({
                cls: 'warn-red',
                text: '🚫 Xu hướng SPOT đang giảm dài hạn — Không mua đuổi, cân nhắc đứng ngoài hoặc FUTURES SHORT'
            });
        }
        const warnKey = warnings.map((w) => w.cls).join('|');
        const warnEl = document.getElementById('adv-warnings');
        if (warnEl && warnKey !== lastWarningsKey) {
            lastWarningsKey = warnKey;
            warnEl.innerHTML = warnings
                .map((w) => `<span class="adv-warn-chip ${w.cls}">${escapeHtml(w.text)}</span>`)
                .join('');
        }

        // Confluence score & Win probability
        const scoreEl = document.getElementById('adv-score');
        if (scoreEl) {
            scoreEl.textContent = `${grade}\n${score}/100`;
            const scoreBadge = score >= 72 ? 'badge-green' : (score >= 58 ? 'badge-yellow' : 'badge-red');
            scoreEl.className = `score-circle ${scoreBadge}`;
        }

        setText('adv-winprob', `Xác suất thắng: ~${Math.round(winProb)}% (Hạng ${grade})`);

        const winBar = document.getElementById('adv-winprob-bar');
        if (winBar) {
            winBar.style.width = `${winProb}%`;
            const fillTone = winProb >= 72 ? 'prob-high' : (winProb >= 60 ? 'prob-mid' : 'prob-low');
            winBar.className = `adv-prob-fill ${fillTone}`;
        }

        const applyBtn = document.getElementById('adv-apply-btn');
        if (applyBtn) applyBtn.disabled = false;
    }

    // =========================================================================
    // Section A: 7-Layer Technical Analysis Grid
    // =========================================================================
    function renderSevenLayers(rec, livePrice) {
        const price = livePrice > 0 ? livePrice : toNum(rec.current_price, 0);
        const isLong = rec.recommended_side === 'LONG';
        let alignedCount = 0;
        const directionalTotal = 6; // Layers 1..6 give directional bias; Layer 7 is structural range & ATR

        const countVote = (dir) => {
            if ((isLong && dir === 'bull') || (!isLong && dir === 'bear')) alignedCount += 1;
        };

        // ---------------------------------------------------------------------
        // LỚP 1: EMA 21 / 50 / 200
        // ---------------------------------------------------------------------
        const ema21 = toNum(rec.ema_21, NaN);
        const ema50 = toNum(rec.ema_50, NaN);
        const ema200 = toNum(rec.ema_200, NaN);

        setText('adv-l1-price', formatSmartPrice(price));

        const renderEmaCell = (valId, diffId, emaVal) => {
            setText(valId, formatSmartPrice(emaVal));
            const diff = pctDelta(price, emaVal);
            const diffColor = Number.isFinite(diff) ? (diff >= 0 ? 'var(--green)' : 'var(--red)') : 'var(--muted)';
            setText(diffId, Number.isFinite(diff) ? `Giá ${fmtSignedPct(diff)}` : '--', diffColor);
        };
        renderEmaCell('adv-l1-ema21', 'adv-l1-ema21-diff', ema21);
        renderEmaCell('adv-l1-ema50', 'adv-l1-ema50-diff', ema50);
        renderEmaCell('adv-l1-ema200', 'adv-l1-ema200-diff', ema200);

        let l1Tone = 'neutral';
        let l1Badge = 'Giao Thoa';
        let l1BadgeCls = 'is-warn';
        let l1Note = 'Các đường EMA đang giao thoa — cần xác nhận thêm từ xu hướng lớn.';

        if (Number.isFinite(ema21) && Number.isFinite(ema50) && Number.isFinite(ema200) && price > 0) {
            if (price > ema21 && ema21 >= ema50 && ema50 > ema200) {
                l1Tone = 'bull';
                l1Badge = 'Đồng Thuận Tăng';
                l1BadgeCls = 'is-bull';
                l1Note = 'Giá > EMA21 > EMA50 > EMA200 — Cấu trúc tăng chuẩn bền vững (Golden Alignment).';
            } else if (price < ema21 && ema21 <= ema50 && ema50 < ema200) {
                l1Tone = 'bear';
                l1Badge = 'Đồng Thuận Giảm';
                l1BadgeCls = 'is-bear';
                l1Note = 'Giá < EMA21 < EMA50 < EMA200 — Cấu trúc giảm đồng thuận (Death Alignment).';
            } else if (price >= ema200) {
                l1Tone = 'bull';
                l1Badge = 'Trên EMA200';
                l1BadgeCls = 'is-bull';
                l1Note = 'Xu hướng vĩ mô giữ trên trục EMA200; giá đang tái cân bằng quanh EMA21/EMA50.';
            } else {
                l1Tone = 'bear';
                l1Badge = 'Dưới EMA200';
                l1BadgeCls = 'is-bear';
                l1Note = 'Giá nằm dưới trục dài hạn EMA200 — áp lực cung trung hạn vẫn hiện hữu.';
            }
        }
        countVote(l1Tone);
        setToneClass(document.getElementById('adv-layer-1'), l1Tone);
        setLayerBadge('adv-l1-badge', l1Badge, l1BadgeCls);
        setText('adv-l1-note', l1Note);

        // ---------------------------------------------------------------------
        // LỚP 2: Supertrend (10, 3.0)
        // ---------------------------------------------------------------------
        const stBull = rec.supertrend_dir === 'BULLISH';
        const stLine = toNum(rec.supertrend_line, NaN);
        const stDistPct = pctDelta(price, stLine);
        const l2Tone = stBull ? 'bull' : 'bear';
        countVote(l2Tone);

        setToneClass(document.getElementById('adv-layer-2'), l2Tone);
        setLayerBadge('adv-l2-badge', stBull ? '▲ TĂNG' : '▼ GIẢM', stBull ? 'is-bull' : 'is-bear');
        setText(
            'qm-supertrend',
            `${stBull ? 'TĂNG' : 'GIẢM'} @ ${formatSmartPrice(stLine)}`,
            stBull ? 'var(--green)' : 'var(--red)'
        );
        setText(
            'adv-l2-dist',
            Number.isFinite(stDistPct) ? `${fmtSignedPct(stDistPct)}` : '--',
            stBull ? 'var(--green)' : 'var(--red)'
        );

        const stBar = document.getElementById('adv-l2-bar-fill');
        if (stBar) {
            const absDist = Number.isFinite(stDistPct) ? clamp(Math.abs(stDistPct) * 12, 8, 100) : 0;
            stBar.style.width = `${absDist}%`;
            stBar.style.background = stBull ? 'var(--green)' : 'var(--red)';
        }
        setText(
            'adv-l2-note',
            stBull
                ? 'Đường Supertrend nằm dưới giá, đóng vai trò bệ đỡ hỗ trợ động cho sóng tăng.'
                : 'Đường Supertrend nằm trên giá, tạo trần kháng cự động đè xu hướng giảm.'
        );

        // ---------------------------------------------------------------------
        // LỚP 3: ADX(14) & +DI / -DI
        // ---------------------------------------------------------------------
        const adx = toNum(rec.adx, NaN);
        const plusDi = toNum(rec.plus_di, 0);
        const minusDi = toNum(rec.minus_di, 0);
        const buyDom = plusDi >= minusDi;
        const l3Tone = Number.isFinite(adx) && adx >= 20 ? (buyDom ? 'bull' : 'bear') : 'neutral';
        countVote(buyDom ? 'bull' : 'bear');

        setToneClass(document.getElementById('adv-layer-3'), l3Tone);
        let adxBadge = Number.isFinite(adx) ? 'Sideways' : '--';
        let adxBadgeCls = 'is-warn';
        if (Number.isFinite(adx) && adx >= 28) {
            adxBadge = 'Sóng Rất Mạnh';
            adxBadgeCls = buyDom ? 'is-bull' : 'is-bear';
        } else if (Number.isFinite(adx) && adx >= 21) {
            adxBadge = 'Xu Hướng Rõ';
            adxBadgeCls = 'is-blue';
        }
        setLayerBadge('adv-l3-badge', adxBadge, adxBadgeCls);
        setText(
            'qm-adx',
            `${Number.isFinite(adx) ? adx.toFixed(1) : '--'} (+${plusDi.toFixed(1)} / -${minusDi.toFixed(1)})`,
            adx >= 25 ? 'var(--yellow)' : 'var(--text)'
        );

        const adxFill = document.getElementById('adv-l3-adx-fill');
        if (adxFill) {
            adxFill.style.width = `${clamp((toNum(adx, 0) / 55) * 100, 4, 100)}%`;
            adxFill.style.background = adx >= 28 ? 'var(--yellow)' : (adx >= 21 ? 'var(--blue)' : '#64748b');
        }

        const diSum = Math.max(0.01, plusDi + minusDi);
        const plusPct = clamp((plusDi / diSum) * 100, 0, 100);
        const minusPct = 100 - plusPct;
        setText('adv-l3-plus-di', `+DI: ${plusDi.toFixed(1)}`, 'var(--green)');
        setText('adv-l3-minus-di', `-DI: ${minusDi.toFixed(1)}`, 'var(--red)');
        const diPlusEl = document.getElementById('adv-l3-di-plus');
        const diMinusEl = document.getElementById('adv-l3-di-minus');
        if (diPlusEl) diPlusEl.style.width = `${plusPct.toFixed(1)}%`;
        if (diMinusEl) diMinusEl.style.width = `${minusPct.toFixed(1)}%`;

        setText(
            'adv-l3-dom',
            buyDom
                ? `Phe Mua kiểm soát (+DI hơn -DI ${(plusDi - minusDi).toFixed(1)}đ)`
                : `Phe Bán kiểm soát (-DI hơn +DI ${(minusDi - plusDi).toFixed(1)}đ)`
        );

        // ---------------------------------------------------------------------
        // LỚP 4: RSI(14) & StochRSI
        // ---------------------------------------------------------------------
        const rsi = toNum(rec.rsi, NaN);
        const stochK = toNum(rec.stoch_k, NaN);
        const stochD = toNum(rec.stoch_d, NaN);
        const stochBull = Number.isFinite(stochK) && Number.isFinite(stochD) && stochK >= stochD;

        let l4Badge = Number.isFinite(rsi) ? 'Trung Tính' : '--';
        let l4BadgeCls = 'is-blue';
        let l4Tone = 'neutral';
        if (Number.isFinite(rsi)) {
            if (rsi > 70) {
                l4Badge = 'Quá Mua (>70)';
                l4BadgeCls = 'is-bear';
                l4Tone = 'bear';
            } else if (rsi < 30) {
                l4Badge = 'Quá Bán (<30)';
                l4BadgeCls = 'is-bull';
                l4Tone = 'bull';
            } else if (rsi >= 52) {
                l4Badge = 'Động Lượng Tăng';
                l4BadgeCls = 'is-bull';
                l4Tone = 'bull';
            } else if (rsi <= 48) {
                l4Badge = 'Động Lượng Giảm';
                l4BadgeCls = 'is-bear';
                l4Tone = 'bear';
            }
        }
        countVote(l4Tone === 'neutral' ? (stochBull ? 'bull' : 'bear') : l4Tone);

        setToneClass(document.getElementById('adv-layer-4'), l4Tone);
        setLayerBadge('adv-l4-badge', l4Badge, l4BadgeCls);
        setText(
            'qm-rsi',
            `RSI ${Number.isFinite(rsi) ? rsi.toFixed(1) : '--'} | K:${Number.isFinite(stochK) ? Math.round(stochK) : '--'}/D:${Number.isFinite(stochD) ? Math.round(stochD) : '--'}`
        );

        const rsiMarker = document.getElementById('adv-l4-rsi-marker');
        if (rsiMarker && Number.isFinite(rsi)) {
            rsiMarker.style.left = `${clamp(rsi, 2, 98)}%`;
            rsiMarker.style.borderColor = rsi > 70 ? 'var(--red)' : (rsi < 30 ? 'var(--green)' : 'var(--yellow)');
        }

        const crossText = Number.isFinite(stochK) && Number.isFinite(stochD)
            ? (stochK > stochD ? '▲ Cắt lên (Bullish)' : (stochK < stochD ? '▼ Cắt xuống (Bearish)' : '• Giao điểm'))
            : '--';
        setText(
            'adv-l4-stoch',
            `StochRSI: %K ${Number.isFinite(stochK) ? stochK.toFixed(1) : '--'} / %D ${Number.isFinite(stochD) ? stochD.toFixed(1) : '--'} • ${crossText}`,
            stochBull ? 'var(--green)' : 'var(--red)'
        );

        // ---------------------------------------------------------------------
        // LỚP 5: MACD (12, 26, 9)
        // ---------------------------------------------------------------------
        const macdHist = toNum(rec.macd_hist, NaN);
        const atrVal = toNum(rec.atr, 0);
        const macdPos = Number.isFinite(macdHist) && macdHist > 0;
        const macdNeg = Number.isFinite(macdHist) && macdHist < 0;
        const l5Tone = macdPos ? 'bull' : (macdNeg ? 'bear' : 'neutral');
        countVote(l5Tone);

        setToneClass(document.getElementById('adv-layer-5'), l5Tone);
        setLayerBadge(
            'adv-l5-badge',
            macdPos ? 'Xung Lực Dương (+)' : (macdNeg ? 'Áp Lực Âm (-)' : 'Cân Bằng'),
            macdPos ? 'is-bull' : (macdNeg ? 'is-bear' : 'is-warn')
        );
        setText(
            'adv-l5-hist',
            fmtMacd(macdHist),
            macdPos ? 'var(--green)' : (macdNeg ? 'var(--red)' : 'var(--text)')
        );

        const posBar = document.getElementById('adv-l5-bar-pos');
        const negBar = document.getElementById('adv-l5-bar-neg');
        if (posBar && negBar) {
            const refScale = atrVal > 0 ? atrVal * 0.45 : Math.max(Math.abs(macdHist || 0), 1);
            const magPct = Number.isFinite(macdHist) ? clamp((Math.abs(macdHist) / refScale) * 50, 4, 50) : 0;
            posBar.style.width = macdPos ? `${magPct.toFixed(1)}%` : '0%';
            negBar.style.width = macdNeg ? `${magPct.toFixed(1)}%` : '0%';
        }
        setText(
            'adv-l5-note',
            macdPos
                ? 'MACD Histogram nằm trên 0 — lực đẩy xung lực đang ủng hộ chiều tăng.'
                : (macdNeg
                    ? 'MACD Histogram nằm dưới 0 — áp lực phân phối đang chiếm ưu thế.'
                    : 'MACD đang sát trục 0 — thị trường tích lũy chờ xác nhận hướng.')
        );

        // ---------------------------------------------------------------------
        // LỚP 6: Dòng Tiền Tổ Chức (VWAP, RVOL & BB %B)
        // ---------------------------------------------------------------------
        const vwap = toNum(rec.vwap, NaN);
        const rvol = toNum(rec.rvol, 1.0);
        const bbPctB = toNum(rec.bb_pct_b, NaN);
        const hasVwap = Number.isFinite(vwap) && vwap > 0 && price > 0;
        const aboveVwap = hasVwap && price >= vwap;
        const vwapDiff = pctDelta(price, vwap);
        const rvolStrong = rvol >= 1.2;
        const l6Tone = hasVwap ? (aboveVwap ? 'bull' : 'bear') : 'neutral';
        countVote(l6Tone);

        setToneClass(document.getElementById('adv-layer-6'), l6Tone);
        setLayerBadge(
            'adv-l6-badge',
            hasVwap ? `${aboveVwap ? 'Trên VWAP' : 'Dưới VWAP'}${rvolStrong ? ' • Vol Mạnh' : ''}` : '--',
            hasVwap ? (aboveVwap ? 'is-bull' : 'is-bear') : 'is-blue'
        );
        setText(
            'qm-vwap',
            `${rvol.toFixed(2)}x | ${formatSmartPrice(vwap)}`,
            rvolStrong ? 'var(--green)' : 'var(--text)'
        );
        setText(
            'adv-l6-vwap-rel',
            hasVwap ? `${aboveVwap ? 'Trên' : 'Dưới'} VWAP (${fmtSignedPct(vwapDiff)})` : '--',
            hasVwap ? (aboveVwap ? 'var(--green)' : 'var(--red)') : 'var(--muted)'
        );
        setText(
            'adv-l6-rvol',
            `${rvol.toFixed(2)}x ${rvolStrong ? '🔥 Dòng tiền lớn' : (rvol >= 0.85 ? '• Bình thường' : '• Thấp')}`,
            rvolStrong ? 'var(--yellow)' : 'var(--text)'
        );

        const bbPctDisplay = Number.isFinite(bbPctB) ? `${(bbPctB * 100).toFixed(0)}% (B=${bbPctB.toFixed(2)})` : '--';
        setText('adv-l6-bb', bbPctDisplay);
        const bbMarker = document.getElementById('adv-l6-bb-marker');
        if (bbMarker && Number.isFinite(bbPctB)) {
            bbMarker.style.left = `${clamp(bbPctB * 100, 2, 98)}%`;
        }

        // ---------------------------------------------------------------------
        // LỚP 7: Cấu Trúc Đỉnh/Đáy Swing & Biến Động ATR
        // ---------------------------------------------------------------------
        const swingHigh = toNum(rec.swing_high, NaN);
        const swingLow = toNum(rec.swing_low, NaN);
        const atrPct = price > 0 && atrVal > 0 ? (atrVal / price) * 100.0 : NaN;

        setText('adv-l7-swing-low', formatSmartPrice(swingLow));
        setText('adv-l7-swing-high', formatSmartPrice(swingHigh));
        setText(
            'adv-l7-atr',
            atrVal > 0
                ? `${formatSmartPrice(atrVal)}${Number.isFinite(atrPct) ? ` (${atrPct.toFixed(2)}% giá)` : ''}`
                : '--'
        );

        updateSwingPositionUI(price, swingLow, swingHigh, atrPct);

        // Update Section A consensus chip
        const summaryEl = document.getElementById('adv-layers-summary');
        if (summaryEl) {
            const sideTxt = rec.recommended_side || '--';
            summaryEl.textContent = `Đồng thuận: ${alignedCount}/${directionalTotal} lớp định hướng ủng hộ ${sideTxt}`;
            summaryEl.style.color = alignedCount >= 4
                ? (isLong ? 'var(--green)' : 'var(--red)')
                : 'var(--yellow)';
        }
    }

    function updateSwingPositionUI(price, swingLow, swingHigh, atrPct) {
        const range = swingHigh - swingLow;
        let posPct = 50;
        let hasRange = false;
        if (Number.isFinite(range) && range > 0 && Number.isFinite(price) && price > 0) {
            posPct = clamp(((price - swingLow) / range) * 100, 0, 100);
            hasRange = true;
        }

        const fillEl = document.getElementById('adv-l7-range-fill');
        const markerEl = document.getElementById('adv-l7-price-marker');
        if (fillEl) fillEl.style.width = `${posPct.toFixed(1)}%`;
        if (markerEl) markerEl.style.left = `${clamp(posPct, 2, 98).toFixed(1)}%`;

        let posZone = 'Vùng giữa biên';
        let badgeCls = 'is-blue';
        let cardTone = 'neutral';
        if (hasRange) {
            if (posPct >= 80) {
                posZone = 'Sát kháng cự Đỉnh';
                badgeCls = 'is-warn';
            } else if (posPct <= 20) {
                posZone = 'Sát hỗ trợ Đáy';
                badgeCls = 'is-bull';
                cardTone = 'bull';
            }
        }
        const atrTag = Number.isFinite(atrPct) ? `ATR ${atrPct.toFixed(2)}%` : posZone;
        setLayerBadge('adv-l7-badge', atrTag, badgeCls);
        setToneClass(document.getElementById('adv-layer-7'), cardTone);
        setText(
            'adv-l7-pos-pct',
            hasRange
                ? `Vị trí trong biên Swing: ${Math.round(posPct)}% (${posZone})`
                : 'Đang tính toán vị trí trong biên độ Swing...'
        );
    }

    // =========================================================================
    // Layer 8: Audited Institutional ICT Structure Card (#adv-layer-8)
    // =========================================================================
    function renderIctLayer(rec, livePrice) {
        const cardEl = document.getElementById('adv-layer-8');
        if (!cardEl) return;

        const price = livePrice > 0 ? livePrice : toNum(rec && rec.current_price, 0);
        const isLong = rec && rec.recommended_side === 'LONG';
        const ict = (rec && rec.ict && typeof rec.ict === 'object') ? rec.ict : {};

        const drLow = toNum(ict.dealing_range_low, toNum(rec && rec.swing_low, price * 0.98));
        const drHigh = toNum(ict.dealing_range_high, toNum(rec && rec.swing_high, price * 1.02));
        const span = Math.max(0.000001, drHigh - drLow);
        const eq50 = toNum(ict.equilibrium_50, drLow + span * 0.5);
        const drPct = clamp(
            toNum(ict.dealing_range_pct, price > 0 ? ((price - drLow) / span) * 100 : 50),
            0,
            100
        );

        const rawZone = String(ict.price_zone || (drPct < 45 ? 'DISCOUNT' : (drPct > 55 ? 'PREMIUM' : 'EQUILIBRIUM'))).toUpperCase();
        const zoneLabel = ict.price_zone_label || (
            rawZone === 'DISCOUNT'
                ? 'Chiết Khấu (Discount <50%)'
                : (rawZone === 'PREMIUM' ? 'Vùng Đắt (Premium >50%)' : 'Cân Bằng (EQ ~50%)')
        );
        const zoneColor = rawZone === 'DISCOUNT'
            ? 'var(--green)'
            : (rawZone === 'PREMIUM' ? 'var(--red)' : 'var(--yellow)');

        setText('adv-l8-zone', `${zoneLabel} (${Math.round(drPct)}%)`, zoneColor);
        setText('adv-l8-eq', `${formatSmartPrice(eq50)} (${formatSmartPrice(drLow)} – ${formatSmartPrice(drHigh)})`);

        const ote62 = toNum(ict.ote_62, isLong ? (drHigh - span * 0.618) : (drLow + span * 0.618));
        const ote705 = toNum(ict.ote_705, isLong ? (drHigh - span * 0.705) : (drLow + span * 0.705));
        const ote79 = toNum(ict.ote_79, isLong ? (drHigh - span * 0.79) : (drLow + span * 0.79));
        const inOte = Boolean(ict.in_ote_zone);
        const oteLow = Math.min(ote62, ote79);
        const oteHigh = Math.max(ote62, ote79);
        setText(
            'adv-l8-ote',
            `${formatSmartPrice(oteLow)} ~ ${formatSmartPrice(oteHigh)} (0.705: ${formatSmartPrice(ote705)})${inOte ? ' 🎯 ĐANG TRONG OTE' : ''}`,
            inOte ? 'var(--green)' : 'var(--yellow)'
        );

        // Sub-cell 2: FVG & Order Block
        const fvgType = String(ict.active_fvg_type || 'NONE').toUpperCase();
        let fvgText = 'Không có FVG mở gần giá';
        let fvgColor = 'var(--muted)';
        if (fvgType === 'BULLISH' || ict.fvg_bull_zone) {
            fvgText = `Bullish FVG: ${ict.fvg_bull_zone || formatSmartPrice(ict.active_fvg_edge || rec.pullback_entry)}`;
            fvgColor = 'var(--green)';
        } else if (fvgType === 'BEARISH' || ict.fvg_bear_zone) {
            fvgText = `Bearish FVG: ${ict.fvg_bear_zone || formatSmartPrice(ict.active_fvg_edge || rec.pullback_entry)}`;
            fvgColor = 'var(--red)';
        }
        setText('adv-l8-fvg', fvgText, fvgColor);

        let obText = 'Chưa xác nhận OB gần nhất';
        let obColor = 'var(--text)';
        if (isLong && (ict.ob_bull_zone || ict.active_ob_open)) {
            const mtPart = ict.active_ob_mt ? ` (MT 50%: ${formatSmartPrice(ict.active_ob_mt)})` : '';
            obText = `+OB Cầu: ${ict.ob_bull_zone || formatSmartPrice(ict.active_ob_open)}${mtPart}`;
            obColor = 'var(--green)';
        } else if (!isLong && (ict.ob_bear_zone || ict.active_ob_open)) {
            const mtPart = ict.active_ob_mt ? ` (MT 50%: ${formatSmartPrice(ict.active_ob_mt)})` : '';
            obText = `-OB Cung: ${ict.ob_bear_zone || formatSmartPrice(ict.active_ob_open)}${mtPart}`;
            obColor = 'var(--red)';
        } else if (ict.ob_bull_zone || ict.ob_bear_zone) {
            obText = ict.ob_bull_zone ? `+OB: ${ict.ob_bull_zone}` : `-OB: ${ict.ob_bear_zone}`;
        } else if (rec && rec.deep_pullback_entry) {
            obText = `Vùng OB cấu trúc: ~${formatSmartPrice(rec.deep_pullback_entry)}`;
        }
        setText('adv-l8-ob', obText, obColor);

        // Sub-cell 3: Liquidity Sweep & MSS
        const liqEvent = String(ict.liquidity_event || 'NONE').toUpperCase();
        const liqLabel = ict.liquidity_event_label || (
            liqEvent === 'SSL_SWEEP'
                ? 'Đã quét SSL (Sell-Side Liquidity)'
                : (liqEvent === 'BSL_SWEEP' ? 'Đã quét BSL (Buy-Side Liquidity)' : 'Chưa có râu quét thanh khoản mới')
        );
        const liqColor = liqEvent === 'SSL_SWEEP'
            ? 'var(--green)'
            : (liqEvent === 'BSL_SWEEP' ? 'var(--red)' : 'var(--text)');
        setText('adv-l8-sweep', liqLabel, liqColor);

        const mssStatus = String(ict.mss_status || 'NONE').toUpperCase();
        const is2022 = Boolean(ict.ict_2022_setup);
        let mssText = 'Cấu trúc tiếp diễn (Chờ MSS)';
        let mssColor = 'var(--muted)';
        if (mssStatus === 'MSS_BULLISH') {
            mssText = `▲ MSS Tăng xác nhận${is2022 ? ' • 🔥 ICT 2022 Model' : ''}`;
            mssColor = 'var(--green)';
        } else if (mssStatus === 'MSS_BEARISH') {
            mssText = `▼ MSS Giảm xác nhận${is2022 ? ' • 🔥 ICT 2022 Model' : ''}`;
            mssColor = 'var(--red)';
        }
        setText('adv-l8-mss', mssText, mssColor);

        // Sub-cell 4: Draw on Liquidity (DOL) & Killzone
        const dolTarget = toNum(ict.dol_target, toNum(rec && rec.tp2_price, isLong ? drHigh : drLow));
        const dolType = ict.dol_type || (isLong ? 'BSL (Đỉnh Thanh Khoản)' : 'SSL (Đáy Thanh Khoản)');
        setText(
            'adv-l8-dol',
            `${formatSmartPrice(dolTarget)} • ${dolType}`,
            isLong ? 'var(--green)' : 'var(--red)'
        );

        const kzLabel = ict.killzone_label || 'Ngoài giờ Killzone chính';
        const kzActive = Boolean(ict.is_killzone_active);
        const macroActive = Boolean(ict.is_macro_window);
        const nyLunch = Boolean(ict.is_ny_lunch);
        const kzSuffix = macroActive ? ' • ⚡ Macro 20p' : (nyLunch ? ' • ⚠️ NY Lunch' : '');
        setText(
            'adv-l8-killzone',
            `${kzLabel}${kzSuffix}`,
            nyLunch ? 'var(--yellow)' : (kzActive ? 'var(--green)' : 'var(--text)')
        );

        // Card header badge & tone
        const badgeText = ict.setup_badge || (
            is2022
                ? '🔥 ICT 2022 MODEL'
                : (inOte ? '🎯 VÙNG OTE 0.62–0.79' : `${rawZone} • ${Math.round(drPct)}%`)
        );
        const l8Tone = is2022 || (isLong && rawZone === 'DISCOUNT')
            ? 'bull'
            : ((!isLong && rawZone === 'PREMIUM') ? 'bear' : 'neutral');
        const badgeCls = l8Tone === 'bull' ? 'is-bull' : (l8Tone === 'bear' ? 'is-bear' : 'is-blue');

        setToneClass(cardEl, l8Tone);
        setLayerBadge('adv-l8-badge', badgeText, badgeCls);
        setText(
            'adv-l8-note',
            ict.summary_vi ||
                `ICT Dealing Range: ${formatSmartPrice(drLow)} → ${formatSmartPrice(drHigh)} (EQ 50%: ${formatSmartPrice(eq50)}) • Vùng OTE: ${formatSmartPrice(oteLow)} ~ ${formatSmartPrice(oteHigh)} • Bể thanh khoản mục tiêu (DOL): ${formatSmartPrice(dolTarget)}.`
        );
    }

    // =========================================================================
    // Section B: 4-Step Horizontal Trading Roadmap
    // =========================================================================
    function renderRoadmap(rec, livePrice) {
        const isLong = rec.recommended_side === 'LONG';
        const displayPrice = formatSmartPrice(livePrice > 0 ? livePrice : rec.current_price);
        const econ = getSymbolUnitEconomics(rec.symbol, livePrice > 0 ? livePrice : rec.current_price, rec);
        const quote = econ.quoteCurrency;
        const safeQuote = escapeHtml(quote);
        const unitLabel = econ.isLot ? 'Lot' : (rec.symbol && rec.symbol.includes('/') ? rec.symbol.split('/')[0] : 'Coin');

        // Bước 1: Entry Plan
        const advEntryEl = document.getElementById('adv-entry');
        if (advEntryEl) {
            advEntryEl.innerHTML = `<span style="color:${isLong ? 'var(--green)' : 'var(--red)'}">Đánh ${escapeHtml(rec.recommended_side || '--')}</span> @ ${escapeHtml(displayPrice)}`;
        }
        setText('adv-entry-zone', formatEntryZone(rec.entry_zone_text, rec.pullback_entry, displayPrice));
        setText('adv-pullback', `Đón hồi EMA21/VWAP: ${formatSmartPrice(rec.pullback_entry)}`);
        setText('adv-deep-pullback', `Hỗ trợ sâu EMA50: ${formatSmartPrice(rec.deep_pullback_entry || rec.ema_50)}`);
        setText('adv-entry-guide', `🎯 Cách vào giá tốt: ${rec.entry_guide || '--'}`);

        // Bước 2: Stop-Loss
        setText('adv-sl', `${formatSmartPrice(rec.stop_loss)} (-${rec.sl_pct !== undefined ? rec.sl_pct : '--'}%)`, 'var(--red)');
        setText('adv-max-loss', `Rủi ro 1.5% vốn: -${formatUsdt(rec.max_loss_usdt || 0)} ${quote}`);
        setText('adv-sl-reason', rec.sl_reason || 'Đặt theo cấu trúc đáy/đỉnh + đệm ATR chống quét râu.');

        // Bước 3: 3-Tier Take Profit Breakdown (40% / 40% / 20%)
        const tp1Str = formatSmartPrice(rec.tp1_price);
        const tp2Str = formatSmartPrice(rec.tp2_price);
        const tp3Str = formatSmartPrice(rec.tp3_price);
        const tp1Pct = rec.tp1_pct !== undefined ? `+${rec.tp1_pct}%` : '--';
        const tp2Pct = rec.tp2_pct !== undefined ? `+${rec.tp2_pct}%` : '--';
        const tp3Pct = rec.tp3_pct !== undefined ? `+${rec.tp3_pct}%` : '--';
        const p1Usdt = formatUsdt(rec.expected_profit_tp1 || 0);
        const p2Usdt = formatUsdt(rec.expected_profit_tp2 || 0);
        const p3Usdt = formatUsdt(rec.expected_profit_tp3 || 0);

        const tp12Key = `${quote}|${tp1Str}|${tp1Pct}|${p1Usdt}|${tp2Str}|${tp2Pct}|${p2Usdt}`;
        const tp12El = document.getElementById('adv-tp12');
        if (tp12El && tp12Key !== lastTp12Key) {
            lastTp12Key = tp12Key;
            tp12El.innerHTML = `
                <div class="adv-tp-tier-row">
                    <span class="adv-tp-tier-tag">TP1 • 40%</span>
                    <span class="adv-tp-tier-price">${escapeHtml(tp1Str)}</span>
                    <span class="adv-tp-tier-meta">${escapeHtml(tp1Pct)} • +${escapeHtml(p1Usdt)} ${safeQuote}</span>
                </div>
                <div class="adv-tp-tier-row">
                    <span class="adv-tp-tier-tag">TP2 • 40%</span>
                    <span class="adv-tp-tier-price">${escapeHtml(tp2Str)}</span>
                    <span class="adv-tp-tier-meta">${escapeHtml(tp2Pct)} • +${escapeHtml(p2Usdt)} ${safeQuote}</span>
                </div>
            `;
        }

        const tp3Key = `${quote}|${tp3Str}|${tp3Pct}|${p3Usdt}`;
        const tp3El = document.getElementById('adv-tp3');
        if (tp3El && tp3Key !== lastTp3Key) {
            lastTp3Key = tp3Key;
            tp3El.innerHTML = `
                <div class="adv-tp-tier-row is-tp3">
                    <span class="adv-tp-tier-tag">TP3 • 20%</span>
                    <span class="adv-tp-tier-price">${escapeHtml(tp3Str)}</span>
                    <span class="adv-tp-tier-meta">${escapeHtml(tp3Pct)} • +${escapeHtml(p3Usdt)} ${safeQuote}</span>
                </div>
            `;
        }

        const blendedProfit =
            toNum(rec.expected_profit_tp1, 0) * 0.4 +
            toNum(rec.expected_profit_tp2, 0) * 0.4 +
            toNum(rec.expected_profit_tp3, 0) * 0.2;
        setText(
            'adv-profit',
            `💰 Lãi kỳ vọng (40/40/20): ~+${formatUsdt(blendedProfit)} ${quote} • TP2: +${p2Usdt} ${quote}`
        );
        setText('adv-tp-guide', `💰 Lộ trình chốt lời: ${rec.tp_strategy_guide || '--'}`);

        // Bước 4: Position Sizing & Risk/Reward
        const marginReq = toNum(rec.margin_required, 0);
        setText(
            'adv-amt',
            `Khối lượng: ${rec.suggested_amount !== undefined ? rec.suggested_amount : '--'} ${unitLabel} (Ký quỹ: ~${formatUsdt(marginReq)} ${quote})`
        );

        const availUsdt = state.currentAccount ? toNum(state.currentAccount.available_balance, 0) : 0;
        const marginShare = availUsdt > 0 && marginReq > 0 ? ` (${((marginReq / availUsdt) * 100).toFixed(1)}% số dư khả dụng)` : '';
        setText('adv-margin-detail', `Vốn ký quỹ ước tính: ${formatUsdt(marginReq)} ${quote}${marginShare}`);
        setText('adv-rr-info', `Tỷ lệ R:R chuẩn: 1:${rec.rr_ratio || 2.5}`);
        setText('adv-entry-type-chip', rec.entry_type || '--');
    }

    // =========================================================================
    // Section C: Detailed Technical Reasons Cards (#adv-reasons)
    // =========================================================================
    function renderReasons(rec) {
        const list = Array.isArray(rec.reasons) ? rec.reasons : [];
        setText('adv-reasons-count', `${list.length} luận điểm`);

        const reasonsEl = document.getElementById('adv-reasons');
        if (!reasonsEl) return;

        const key = `${rec.symbol}|${list.join('||')}`;
        if (key === lastReasonsKey) return;
        lastReasonsKey = key;

        if (list.length === 0) {
            reasonsEl.innerHTML = '<li class="adv-reason-empty">Chưa có luận điểm chi tiết cho phiên phân tích này.</li>';
            return;
        }

        reasonsEl.innerHTML = list.map((reason, idx) => {
            const num = String(idx + 1).padStart(2, '0');
            const cls = classifyReasonStyle(reason);
            return (
                `<li class="adv-reason-card ${cls}">` +
                    `<span class="adv-reason-num">${num}</span>` +
                    `<span class="adv-reason-text">${escapeHtml(reason)}</span>` +
                `</li>`
            );
        }).join('');
    }

    // =========================================================================
    // Public API: render, updateLiveEntry, applyPlanToOrder
    // =========================================================================
    function render(rec, sym) {
        if (!rec || !rec.symbol || (sym && rec.symbol !== sym)) {
            renderLoadingState(sym);
            return;
        }

        const livePrice = state.lastLivePrice > 0 ? state.lastLivePrice : toNum(rec.current_price, 0);

        renderHeroSection(rec);
        if (global.AdvisorNarrative && typeof global.AdvisorNarrative.render === 'function') {
            global.AdvisorNarrative.render(rec, livePrice);
        }
        renderSevenLayers(rec, livePrice);
        renderIctLayer(rec, livePrice);
        renderRoadmap(rec, livePrice);
        renderReasons(rec);
        renderQuickSignalCard(rec, livePrice);
    }

    function updateLiveEntry(livePrice, recOpt) {
        const numPrice = toNum(livePrice, 0);
        if (!(numPrice > 0)) return;
        const rec = recOpt || getMatchingRec();
        if (!rec || !rec.symbol) return;

        const formatted = formatSmartPrice(numPrice);
        const isLong = rec.recommended_side === 'LONG';

        const advEntryEl = document.getElementById('adv-entry');
        if (advEntryEl) {
            advEntryEl.innerHTML = `<span style="color:${isLong ? 'var(--green)' : 'var(--red)'}">Đánh ${escapeHtml(rec.recommended_side || '--')}</span> @ ${escapeHtml(formatted)}`;
        }
        setText('qsig-entry', formatted);
        setText('adv-l1-price', formatted);

        if (global.AdvisorNarrative && typeof global.AdvisorNarrative.updateLivePrice === 'function') {
            global.AdvisorNarrative.updateLivePrice(numPrice, rec);
        }

        const swingLow = toNum(rec.swing_low, NaN);
        const swingHigh = toNum(rec.swing_high, NaN);
        const atrVal = toNum(rec.atr, 0);
        if (Number.isFinite(swingLow) && Number.isFinite(swingHigh) && swingHigh > swingLow) {
            const atrPct = atrVal > 0 ? (atrVal / numPrice) * 100.0 : NaN;
            updateSwingPositionUI(numPrice, swingLow, swingHigh, atrPct);
        }
    }

    global.AdvisorView = {
        render,
        updateLiveEntry
    };
})(window);
