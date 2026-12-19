/**
 * AdvisorNarrative - Plain-language Vietnamese narrative analysis & actionable guide
 * for AI Quant Advisor (#adv-narrative-section inside #bpane-advisor).
 *
 * Translates quantitative levels into everyday, jargon-free Vietnamese explaining:
 * 1. Current trend & which price barriers have been broken or are being tested
 * 2. Which pullback wave to wait for and how to split capital to enter safely
 * 3. Detailed guide on whether to choose TP1, TP2, or TP3 and how to wait/hold
 * 4. Post-entry trade management across 3 real-world price scenarios
 *
 * Exposes global API: window.AdvisorNarrative = { render, renderLoading, updateLivePrice }
 */
(function (global) {
    'use strict';

    const { escapeHtml, toNum, clamp, formatSmartPrice, formatUsdt } = global.UIHelpers;
    const { state, getSymbolUnitEconomics } = global.AppState;

    let lastNarrativeKey = '';

    function absPctDiff(a, b) {
        if (!Number.isFinite(a) || !Number.isFinite(b) || b <= 0 || a <= 0) return 0;
        return Math.abs(((a - b) / b) * 100.0);
    }

    function formatCoinAmount(amount) {
        const n = toNum(amount, 0);
        if (!(n > 0)) return '0';
        if (n >= 100) return n.toFixed(1);
        if (n >= 1) return n.toFixed(3);
        if (n >= 0.01) return n.toFixed(4);
        return n.toFixed(5);
    }

    function setText(id, text, color) {
        const el = document.getElementById(id);
        if (!el) return null;
        if (el.textContent !== text) el.textContent = text;
        if (color !== undefined) el.style.color = color;
        return el;
    }

    /**
     * Determine which TP tier (1, 2, or 3) is best suited for the current market state
     * and explain why in everyday language.
     */
    function evaluateBestTpChoice(rec, quoteUnit) {
        const safeQuote = escapeHtml(quoteUnit || 'USDT');
        const score = toNum(rec.confluence_score, 0);
        const adx = toNum(rec.adx, 20);
        const rvol = toNum(rec.rvol, 1.0);
        const isOverext = Boolean(rec.is_overextended);
        const isSpotDown = Boolean(rec.is_spot_downtrend);
        const tp1Str = formatSmartPrice(rec.tp1_price);
        const tp2Str = formatSmartPrice(rec.tp2_price);
        const tp3Str = formatSmartPrice(rec.tp3_price);
        const p1Usdt = formatUsdt(rec.expected_profit_tp1 || 0);
        const p2Usdt = formatUsdt(rec.expected_profit_tp2 || 0);
        const p3Usdt = formatUsdt(rec.expected_profit_tp3 || 0);

        if (isSpotDown) {
            return {
                tier: 1,
                badgeText: '💡 Khuyên chọn lúc này: Đứng ngoài / Nếu bắt đáy chỉ chọn TP1 ngắn',
                badgeClass: 'is-warn',
                btnLabel: `⚡ Nạp Kịch Bản Thăm Dò An Toàn TP1 (${tp1Str})`,
                summaryHtml:
                    `💡 <strong>Lời khuyên chọn mốc chốt lời cho kèo này: Ưu tiên đứng ngoài hoặc chỉ đặt mục tiêu ngắn tại TP1 (${escapeHtml(tp1Str)} • +${escapeHtml(p1Usdt)} ${safeQuote})</strong> — ` +
                    `Vì xu hướng chung đang đi xuống trong khi chế độ Giao Ngay (Spot) chỉ có chiều Mua lên, các nhịp tăng lúc này chủ yếu là nhịp hồi ngắn. Nếu bạn gom thăm dò ở vùng giá thấp thì nên chọn <strong>TP1</strong> để thu tiền về nhanh ngay khi giá vừa nảy lên, không nên kỳ vọng gồng xa.`
            };
        }

        if (isOverext || adx < 20 || score < 60) {
            const reasonPhrase = isOverext
                ? 'giá vừa chạy một mạch khá căng nên dễ có nhịp rung lắc giật ngược'
                : (adx < 20
                    ? 'lực sóng hiện tại còn yếu và thiên về đi ngang giằng co'
                    : 'độ đồng thuận của xu hướng mới ở mức trung bình');
            return {
                tier: 1,
                badgeText: '💡 Khuyên chọn lúc này: TP1 (Ăn chắc mặc bền)',
                badgeClass: 'is-tp1',
                btnLabel: `⚡ Nạp Ngay Mốc An Toàn Khuyên Dùng: TP1 (${tp1Str})`,
                summaryHtml:
                    `💡 <strong>Lời khuyên chọn mốc chốt lời cho kèo này: Nên ưu tiên chọn mốc TP1 (${escapeHtml(tp1Str)} • lãi dự kiến +${escapeHtml(p1Usdt)} ${safeQuote})</strong> — ` +
                    `Do hiện tại ${escapeHtml(reasonPhrase)}, giá sẽ khó chạy thẳng một mạch quá xa ngay lập tức. Chọn <strong>TP1</strong> giúp bạn có xác suất chạm đích cao nhất, lấy tiền lãi bỏ túi an toàn trước khi thị trường quay lại giằng co.`
            };
        }

        if (score >= 78 && adx >= 28 && rvol >= 1.15 && !isOverext) {
            return {
                tier: 3,
                badgeText: '💡 Khuyên chọn lúc này: TP2 hoặc gồng sóng lớn tới TP3',
                badgeClass: 'is-tp3',
                btnLabel: `⚡ Nạp Ngay Mốc Sóng Lớn Khuyên Dùng: TP3 (${tp3Str})`,
                summaryHtml:
                    `💡 <strong>Lời khuyên chọn mốc chốt lời cho kèo này: Có thể tự tin hướng tới TP2 (${escapeHtml(tp2Str)} • +${escapeHtml(p2Usdt)} ${safeQuote}) và nuôi phần lệnh cuối lên tận TP3 (${escapeHtml(tp3Str)} • +${escapeHtml(p3Usdt)} ${safeQuote})</strong> — ` +
                    `Hiện tại con sóng đang hội tụ lực đẩy rất mạnh, dòng tiền giao dịch đổ vào sôi động và giá chưa bị quá nóng. Đây là thời điểm lý tưởng để bạn kiên nhẫn giữ lệnh ăn trọn con sóng dài thay vì chốt non quá sớm ở TP1.`
            };
        }

        return {
            tier: 2,
            badgeText: '💡 Khuyên chọn lúc này: TP2 (Cân bằng tối ưu nhất)',
            badgeClass: 'is-tp2',
            btnLabel: `⚡ Nạp Ngay Mốc Khuyên Dùng: TP2 (${tp2Str})`,
            summaryHtml:
                `💡 <strong>Lời khuyên chọn mốc chốt lời cho kèo này: Nên chọn mốc tiêu chuẩn TP2 (${escapeHtml(tp2Str)} • lãi dự kiến +${escapeHtml(p2Usdt)} ${safeQuote})</strong> — ` +
                `Xu hướng hiện tại đã hình thành rõ hướng đi với lực đẩy ổn định. Nếu bạn chốt hết ngay ở TP1 (+${escapeHtml(p1Usdt)} ${safeQuote}) thì sẽ khá tiếc vì bỏ lỡ phần thân sóng chính, còn TP3 thì cần đợi lâu hơn. <strong>TP2</strong> chính là "điểm ngọt" cân bằng hoàn hảo nhất giữa số tiền lãi thu về và khả năng giá chạm tới đích.`
        };
    }

    function renderLoading(sym) {
        const label = sym || 'cặp giao dịch đang chọn';
        lastNarrativeKey = `LOADING|${label}`;
        setText('adv-nar-tp-badge', 'Đang phân tích kịch bản bằng lời...');
        const leadEl = document.getElementById('adv-nar-lead');
        if (leadEl) {
            leadEl.innerHTML = `Đang tổng hợp bài phân tích chi tiết bằng lời thường cho <strong>${escapeHtml(label)}</strong>...`;
        }
        const trendEl = document.getElementById('adv-nar-trend-body');
        if (trendEl) trendEl.innerHTML = '<p class="adv-nar-p">Đang đọc dữ liệu giá và các mốc cản...</p>';
        const entryEl = document.getElementById('adv-nar-entry-body');
        if (entryEl) entryEl.innerHTML = '<p class="adv-nar-p">Đang tính toán vùng đợi nhịp hồi và cách chia vốn...</p>';
        const tpAdviceEl = document.getElementById('adv-nar-tp-advice');
        if (tpAdviceEl) tpAdviceEl.innerHTML = 'Đang đánh giá mốc chốt lời tối ưu (TP1 / TP2 / TP3)...';
        const tp1BodyEl = document.getElementById('adv-nar-tp1-body');
        if (tp1BodyEl) tp1BodyEl.innerHTML = '<p class="adv-nar-p">Đang tải hướng dẫn mốc TP1...</p>';
        const tp2BodyEl = document.getElementById('adv-nar-tp2-body');
        if (tp2BodyEl) tp2BodyEl.innerHTML = '<p class="adv-nar-p">Đang tải hướng dẫn mốc TP2...</p>';
        const tp3BodyEl = document.getElementById('adv-nar-tp3-body');
        if (tp3BodyEl) tp3BodyEl.innerHTML = '<p class="adv-nar-p">Đang tải hướng dẫn mốc TP3...</p>';
        const manageEl = document.getElementById('adv-nar-manage-body');
        if (manageEl) manageEl.innerHTML = '<p class="adv-nar-p">Đang tạo hướng dẫn giữ lệnh thực chiến...</p>';
    }

    function render(rec, livePriceOpt) {
        const sectionEl = document.getElementById('adv-narrative-section');
        if (!sectionEl) return;

        if (!rec || !rec.symbol) {
            renderLoading(state.activeSymbol);
            return;
        }

        const price = livePriceOpt > 0 ? livePriceOpt : toNum(rec.current_price, 0);
        const sym = rec.symbol || '--';
        const econ = getSymbolUnitEconomics(sym, price, rec);
        const quoteUnit = econ.quoteCurrency;
        const safeQuote = escapeHtml(quoteUnit);
        const baseCoin = econ.isLot ? 'Lot' : (sym.includes('/') ? sym.split('/')[0] : sym);
        const tfLabel = String(rec.timeframe || state.activeTf || '1H').toUpperCase();
        const isSpot = state.activeMode === 'SPOT';
        const isLong = rec.recommended_side === 'LONG';
        const isSpotDown = Boolean(rec.is_spot_downtrend);
        const isOverext = Boolean(rec.is_overextended);

        const priceStr = formatSmartPrice(price);
        const ema21 = toNum(rec.ema_21, price);
        const ema50 = toNum(rec.ema_50, price);
        const ema200 = toNum(rec.ema_200, price);
        const stLine = toNum(rec.supertrend_line, price);
        const vwap = toNum(rec.vwap, price);
        const swingHigh = toNum(rec.swing_high, price * 1.02);
        const swingLow = toNum(rec.swing_low, price * 0.98);
        const atr = toNum(rec.atr, price * 0.01);

        const pullback = toNum(rec.pullback_entry, price);
        const deepPullback = toNum(rec.deep_pullback_entry, ema50);
        const sl = toNum(rec.stop_loss, price * 0.97);
        const slPct = toNum(rec.sl_pct, 2.0);
        const tp1 = toNum(rec.tp1_price, price);
        const tp2 = toNum(rec.tp2_price, price);
        const tp3 = toNum(rec.tp3_price, price);
        const tp1Pct = toNum(rec.tp1_pct, 2.0);
        const tp2Pct = toNum(rec.tp2_pct, 4.0);
        const tp3Pct = toNum(rec.tp3_pct, 6.5);
        const rrRatio = toNum(rec.rr_ratio, 2.5);

        const ema21Str = formatSmartPrice(ema21);
        const ema50Str = formatSmartPrice(ema50);
        const ema200Str = formatSmartPrice(ema200);
        const stLineStr = formatSmartPrice(stLine);
        const vwapStr = formatSmartPrice(vwap);
        const swingHighStr = formatSmartPrice(swingHigh);
        const swingLowStr = formatSmartPrice(swingLow);
        const pullbackStr = formatSmartPrice(pullback);
        const deepPullbackStr = formatSmartPrice(deepPullback);
        const slStr = formatSmartPrice(sl);
        const tp1Str = formatSmartPrice(tp1);
        const tp2Str = formatSmartPrice(tp2);
        const tp3Str = formatSmartPrice(tp3);

        const p1Usdt = formatUsdt(rec.expected_profit_tp1 || 0);
        const p2Usdt = formatUsdt(rec.expected_profit_tp2 || 0);
        const p3Usdt = formatUsdt(rec.expected_profit_tp3 || 0);
        const maxLossUsdt = formatUsdt(rec.max_loss_usdt || 0);

        const totalAmt = toNum(rec.suggested_amount, 0);
        const totalMargin = toNum(rec.margin_required, 0);
        const firstHalfAmt = formatCoinAmount(totalAmt * 0.55);
        const secondHalfAmt = formatCoinAmount(totalAmt * 0.45);
        const firstHalfMargin = formatUsdt(totalMargin * 0.55);
        const secondHalfMargin = formatUsdt(totalMargin * 0.45);
        const totalAmtStr = formatCoinAmount(totalAmt);
        const totalMarginStr = formatUsdt(totalMargin);

        const adx = toNum(rec.adx, 20);
        const plusDi = toNum(rec.plus_di, 20);
        const minusDi = toNum(rec.minus_di, 20);
        const rsi = toNum(rec.rsi, 50);
        const rvol = toNum(rec.rvol, 1.0);
        const score = toNum(rec.confluence_score, 50);
        const winProb = Math.round(toNum(rec.win_probability, 60));

        const tpChoice = evaluateBestTpChoice(rec, quoteUnit);

        // Avoid re-rendering innerHTML every second if only minor live-price sub-cents moved
        const cacheKey = [
            sym,
            quoteUnit,
            tfLabel,
            state.activeMode,
            rec.recommended_side,
            score,
            isSpotDown,
            isOverext,
            pullbackStr,
            deepPullbackStr,
            slStr,
            tp1Str,
            tp2Str,
            tp3Str,
            totalAmtStr,
            tpChoice.tier
        ].join('|');

        if (cacheKey === lastNarrativeKey) {
            updateLivePrice(price);
            return;
        }
        lastNarrativeKey = cacheKey;

        // Header TP recommendation badge
        const badgeEl = document.getElementById('adv-nar-tp-badge');
        if (badgeEl) {
            badgeEl.textContent = tpChoice.badgeText;
            badgeEl.className = `adv-summary-chip adv-nar-tp-chip ${tpChoice.badgeClass}`;
        }

        // =====================================================================
        // 0. 30-SECOND STORY LEAD ("Đã phá cản ABC, cần đợi về nhịp XYZ để làm JKL")
        // =====================================================================
        const actionVerb = isSpot
            ? 'gom MUA tích sản (Spot)'
            : (isLong ? 'vào lệnh MUA (LONG)' : 'vào lệnh BÁN KHỐNG (SHORT)');

        const brokenBarrierDesc = isLong
            ? (price >= stLine && price >= ema21
                ? `đã phá và vượt lên trên mốc cản xu hướng ngắn hạn <strong>${escapeHtml(stLineStr)}</strong> cùng vùng giá trung bình <strong>${escapeHtml(ema21Str)}</strong>`
                : (price >= ema200
                    ? `đang giữ vững trên nền hỗ trợ dài hạn <strong>${escapeHtml(ema200Str)}</strong> nhưng đang kiểm định lại ngưỡng cản ngắn hạn <strong>${escapeHtml(ema21Str)}</strong>`
                    : `đang trong nhịp hồi phục từ vùng đáy gần nhất <strong>${escapeHtml(swingLowStr)}</strong> hướng lên thử thách mốc cản <strong>${escapeHtml(ema21Str)}</strong>`))
            : (price <= stLine && price <= ema21
                ? `đã phá thủng xuống dưới mốc hỗ trợ xu hướng <strong>${escapeHtml(stLineStr)}</strong> và bị vùng cản ngắn hạn <strong>${escapeHtml(ema21Str)}</strong> đè xuống`
                : `đang chịu áp lực bán ép xuống từ vùng đỉnh cản gần nhất <strong>${escapeHtml(swingHighStr)}</strong> và nền giá dài hạn <strong>${escapeHtml(ema200Str)}</strong>`);

        const waitWaveDesc = isSpotDown
            ? `<strong>kiên nhẫn đứng ngoài giữ tiền mặt (${safeQuote})</strong>, hoặc nếu muốn bắt đáy thăm dò thì phải <strong>đợi giá rũ sâu về hẳn vùng hỗ trợ cứng ${escapeHtml(pullbackStr)} ~ ${escapeHtml(deepPullbackStr)}</strong>`
            : (isOverext
                ? `<strong>không vào lệnh đuổi ngay ở giá hiện tại</strong> vì giá vừa chạy quá căng, mà <strong>cần đợi giá điều chỉnh hồi về nhịp ${escapeHtml(pullbackStr)} (hoặc sâu hơn tại ${escapeHtml(deepPullbackStr)})</strong>`
                : `<strong>canh nhịp giá lùi nhẹ về vùng đón tối ưu ${escapeHtml(pullbackStr)}</strong> (hoặc chia vốn vào trước ~55% quanh giá hiện tại <strong>${escapeHtml(priceStr)}</strong> và treo 45% còn lại ở <strong>${escapeHtml(pullbackStr)}</strong>)`);

        const targetTpLabel = tpChoice.tier === 1
            ? `mốc chốt lời an toàn <strong>TP1 (${escapeHtml(tp1Str)} • +${escapeHtml(p1Usdt)} ${safeQuote})</strong>`
            : (tpChoice.tier === 3
                ? `mốc chốt lời chuẩn <strong>TP2 (${escapeHtml(tp2Str)})</strong> và nuôi sóng lớn tới <strong>TP3 (${escapeHtml(tp3Str)} • +${escapeHtml(p3Usdt)} ${safeQuote})</strong>`
                : `mốc chốt lời chuẩn <strong>TP2 (${escapeHtml(tp2Str)} • +${escapeHtml(p2Usdt)} ${safeQuote})</strong>`);

        const leadEl = document.getElementById('adv-nar-lead');
        if (leadEl) {
            leadEl.innerHTML =
                `<span class="adv-nar-lead-icon">📌</span>` +
                `<div class="adv-nar-lead-text">` +
                    `<strong>Tóm tắt bằng lời trong 30 giây (${escapeHtml(sym)} • Khung ${escapeHtml(tfLabel)}):</strong> ` +
                    `Hiện tại giá đang ở <strong id="adv-nar-live-price">${escapeHtml(priceStr)} ${safeQuote}</strong>, ${brokenBarrierDesc}. ` +
                    `Theo kịch bản an toàn nhất, bạn ${waitWaveDesc} để <strong>${escapeHtml(actionVerb)}</strong>, ` +
                    `đặt mốc bảo hiểm cắt lỗ tại <strong>${escapeHtml(slStr)} (-${escapeHtml(String(slPct))}%)</strong> và hướng tới ${targetTpLabel}.` +
                `</div>`;
        }

        // =====================================================================
        // 1. CHAPTER 1: BỨC TRANH XU HƯỚNG & CÁC MỐC CẢN HIỆN TẠI
        // =====================================================================
        const rangeSpan = Math.max(0.000001, swingHigh - swingLow);
        const rangePosPct = clamp(Math.round(((price - swingLow) / rangeSpan) * 100), 0, 100);
        const distToHighPct = absPctDiff(swingHigh, price).toFixed(2);
        const distToLowPct = absPctDiff(price, swingLow).toFixed(2);

        const diTotal = Math.max(0.01, plusDi + minusDi);
        const buyForcePct = Math.round((plusDi / diTotal) * 100);
        const sellForcePct = 100 - buyForcePct;

        let barrierStoryParagraph = '';
        if (isLong) {
            if (price > ema21 && ema21 >= ema50 && ema50 >= ema200) {
                barrierStoryParagraph =
                    `Giá hiện tại (<strong>${escapeHtml(priceStr)}</strong>) đã vượt lên trên toàn bộ 3 tầng cản quan trọng: nền giá ngắn hạn (<strong>${escapeHtml(ema21Str)}</strong>), nền trung hạn (<strong>${escapeHtml(ema50Str)}</strong>) và cả cột mốc xu hướng lớn dài hạn (<strong>${escapeHtml(ema200Str)}</strong>). ` +
                    `Nói một cách dễ hiểu, các "trần cản" phía trên trước đây đã bị phe Mua phá vỡ hoàn toàn và giờ đây chuyển vai trò thành các "tầng sàn đỡ" bên dưới giúp nâng giá đi lên. ` +
                    `Rào cản đỉnh gần nhất phía trước mà giá cần chinh phục tiếp theo nằm tại <strong>${escapeHtml(swingHighStr)}</strong> (cách giá hiện tại khoảng <strong>${escapeHtml(distToHighPct)}%</strong>).`;
            } else if (price >= ema200) {
                barrierStoryParagraph =
                    `Về bức tranh lớn, giá (<strong>${escapeHtml(priceStr)}</strong>) vẫn đang đứng vững phía trên mốc nền dài hạn <strong>${escapeHtml(ema200Str)}</strong> nên xu hướng gốc vẫn nghiêng về chiều Tăng. ` +
                    `Tuy nhiên trong ngắn hạn, giá đang có nhịp chững lại để thử thách vùng cân bằng quanh <strong>${escapeHtml(ema21Str)} ~ ${escapeHtml(ema50Str)}</strong>. ` +
                    `Biên độ dao động gần nhất đang kẹp giữa đáy hỗ trợ <strong>${escapeHtml(swingLowStr)}</strong> (cách dưới <strong>${escapeHtml(distToLowPct)}%</strong>) và đỉnh cản <strong>${escapeHtml(swingHighStr)}</strong> (cách trên <strong>${escapeHtml(distToHighPct)}%</strong> — giá đang ở vị trí khoảng <strong>${rangePosPct}%</strong> của biên độ này).`;
            } else {
                barrierStoryParagraph =
                    `Hiện tại giá (<strong>${escapeHtml(priceStr)}</strong>) vẫn đang nằm thấp hơn mốc trung bình dài hạn <strong>${escapeHtml(ema200Str)}</strong>, nghĩa là vùng <strong>${escapeHtml(ema50Str)} ~ ${escapeHtml(ema200Str)}</strong> phía trên vẫn đang là một bức tường cản khá dày. ` +
                    `Nhịp tăng hiện tại mang tính chất hồi phục từ vùng đáy hỗ trợ gần nhất <strong>${escapeHtml(swingLowStr)}</strong> (giá đang ở mức <strong>${rangePosPct}%</strong> trong biên độ từ đáy <strong>${escapeHtml(swingLowStr)}</strong> lên đỉnh <strong>${escapeHtml(swingHighStr)}</strong>).`;
            }
        } else {
            if (price < ema21 && ema21 <= ema50 && ema50 <= ema200) {
                barrierStoryParagraph =
                    `Giá hiện tại (<strong>${escapeHtml(priceStr)}</strong>) đã đánh mất hoàn toàn cả 3 tầng đỡ: thủng dưới mốc dài hạn (<strong>${escapeHtml(ema200Str)}</strong>), thủng mốc trung hạn (<strong>${escapeHtml(ema50Str)}</strong>) và nằm dưới luôn đường cản ngắn hạn (<strong>${escapeHtml(ema21Str)}</strong>). ` +
                    `Hiểu đơn giản là cứ mỗi khi giá cố gắng nảy lên chạm vùng <strong>${escapeHtml(ema21Str)} ~ ${escapeHtml(stLineStr)}</strong> là lập tức gặp lực bán dội xuống. ` +
                    `Mốc đáy gần nhất phía dưới đang nằm tại <strong>${escapeHtml(swingLowStr)}</strong> (cách giá hiện tại khoảng <strong>${escapeHtml(distToLowPct)}%</strong>) và rất dễ bị thử thách lại.`;
            } else {
                barrierStoryParagraph =
                    `Giá hiện tại (<strong>${escapeHtml(priceStr)}</strong>) đang chịu sức ép đi xuống sau khi không vượt qua được vùng đỉnh cản gần nhất tại <strong>${escapeHtml(swingHighStr)}</strong> (cách phía trên <strong>${escapeHtml(distToHighPct)}%</strong>). ` +
                    `Ngưỡng cản động đang chặn phía trên tại <strong>${escapeHtml(stLineStr)}</strong> cùng vùng trung bình <strong>${escapeHtml(ema21Str)} ~ ${escapeHtml(ema50Str)}</strong> đang đóng vai trò là vùng "trần" ép giá lùi về kiểm tra lại đáy hỗ trợ <strong>${escapeHtml(swingLowStr)}</strong>.`;
            }
        }

        const waveStrengthText = adx >= 28
            ? `đang chạy rất khỏe và dứt khoát (cường độ sóng đạt ${adx.toFixed(1)} điểm)`
            : (adx >= 21
                ? `đã hình thành hướng đi khá rõ ràng và ổn định (cường độ sóng đạt ${adx.toFixed(1)} điểm)`
                : `đang khá yếu, thị trường thiên về đi ngang tích lũy giằng co (cường độ sóng chỉ ${adx.toFixed(1)} điểm)`);

        const volumePlainText = rvol >= 1.25
            ? `dòng tiền giao dịch thực tế đang đổ vào rất mạnh (cao gấp <strong>${rvol.toFixed(2)} lần</strong> mức trung bình bình thường)`
            : (rvol >= 0.85
                ? `lượng tiền giao dịch đang ở mức ổn định bình thường (<strong>${rvol.toFixed(2)} lần</strong> trung bình)`
                : `khối lượng giao dịch đang khá mỏng và trầm lắng (chỉ bằng <strong>${rvol.toFixed(2)} lần</strong> trung bình)`);

        const heatPlainText = isOverext
            ? `⚠️ <strong>Cảnh báo độ nóng:</strong> Giá vừa có nhịp kéo/xả quá nhanh trong thời gian ngắn (độ nóng RSI ở mức ${rsi.toFixed(1)}), giống như sợi dây thun đang bị kéo căng nên rất dễ có nhịp co giật hồi ngược lại trước khi đi tiếp.`
            : (rsi > 65
                ? `Sức mua đang khá hưng phấn (độ nóng ${rsi.toFixed(1)}/100), giá vẫn còn đà nhưng nên ưu tiên đón nhịp lùi nhẹ thay vì mua đuổi giá cao.`
                : (rsi < 35
                    ? `Lực bán vừa ép giá xuống vùng khá thấp (độ nóng ${rsi.toFixed(1)}/100), dễ xuất hiện các nhịp nảy hồi kỹ thuật ngắn hạn.`
                    : `Độ nóng của giá đang ở vùng rất cân bằng (${rsi.toFixed(1)}/100), tức là dư địa để giá chạy tiếp theo xu hướng vẫn còn rộng và chưa bị quá tải.`));

        setText(
            'adv-nar-trend-tag',
            isSpotDown ? 'Xu hướng giảm (Cẩn trọng Spot)' : (isLong ? `Phe Mua thắng thế (${buyForcePct}%)` : `Phe Bán thắng thế (${sellForcePct}%)`)
        );

        const trendBodyEl = document.getElementById('adv-nar-trend-body');
        const ict = (rec && rec.ict && typeof rec.ict === 'object') ? rec.ict : {};
        const ictSpan = Math.max(0.000001, swingHigh - swingLow);
        const ictEq50 = toNum(ict.equilibrium_50, swingLow + ictSpan * 0.5);
        const ictDrPct = clamp(toNum(ict.dealing_range_pct, rangePosPct), 0, 100);
        const ictZone = String(ict.price_zone || (ictDrPct < 45 ? 'DISCOUNT' : (ictDrPct > 55 ? 'PREMIUM' : 'EQUILIBRIUM'))).toUpperCase();
        const ictZonePlain = ictZone === 'DISCOUNT'
            ? `<strong>vùng giá rẻ chiết khấu (Discount — mức ${Math.round(ictDrPct)}% &lt; 50% biên độ sóng, dưới trục cân bằng EQ ${escapeHtml(formatSmartPrice(ictEq50))})</strong>, rất thuận lợi để dòng tiền lớn gom lệnh Mua`
            : (ictZone === 'PREMIUM'
                ? `<strong>vùng giá đắt (Premium — mức ${Math.round(ictDrPct)}% &gt; 50% biên độ sóng, trên trục cân bằng EQ ${escapeHtml(formatSmartPrice(ictEq50))})</strong>, nơi các tổ chức thường ưu tiên chốt lời hoặc canh Bán xuống`
                : `<strong>vùng cân bằng giữa sóng (Equilibrium ~50% quanh mốc ${escapeHtml(formatSmartPrice(ictEq50))})</strong>`);
        const ictSweepPlain = ict.liquidity_event === 'SSL_SWEEP'
            ? `Vừa xuất hiện <strong>cú quét râu săn cắt lỗ đáy (SSL Liquidity Sweep)</strong> lấy thanh khoản phe Bán muộn`
            : (ict.liquidity_event === 'BSL_SWEEP'
                ? `Vừa xuất hiện <strong>cú quét râu săn cắt lỗ đỉnh (BSL Liquidity Sweep)</strong> lấy thanh khoản phe Mua đuổi`
                : `Chưa có cú quét râu săn cắt lỗ đột biến mới ở hai đầu biên độ`);
        const ictDolTarget = toNum(ict.dol_target, isLong ? swingHigh : swingLow);
        const ictDolType = ict.dol_type || (isLong ? 'bể thanh khoản đỉnh cũ (BSL)' : 'bể thanh khoản đáy cũ (SSL)');
        const ictOte62 = toNum(ict.ote_62, isLong ? (swingHigh - ictSpan * 0.618) : (swingLow + ictSpan * 0.618));
        const ictOte79 = toNum(ict.ote_79, isLong ? (swingHigh - ictSpan * 0.79) : (swingLow + ictSpan * 0.79));
        const ictOteLowStr = formatSmartPrice(Math.min(ictOte62, ictOte79));
        const ictOteHighStr = formatSmartPrice(Math.max(ictOte62, ictOte79));
        const ictFvgText = (ict.fvg_bull_zone || ict.fvg_bear_zone)
            ? `vùng trống mất cân bằng cung-cầu <strong>FVG (${escapeHtml(ict.fvg_bull_zone || ict.fvg_bear_zone)})</strong>`
            : `vùng đón hồi cân bằng <strong>${escapeHtml(pullbackStr)}</strong>`;

        if (trendBodyEl) {
            trendBodyEl.innerHTML =
                `<p class="adv-nar-p"><strong>• Vị trí giá &amp; các mốc cản vừa phá / đang gặp:</strong> ${barrierStoryParagraph}</p>` +
                `<p class="adv-nar-p"><strong>• Tương quan lực Mua/Bán &amp; dòng tiền thực tế:</strong> Trong cuộc kéo co hiện tại, phe Mua đang chiếm khoảng <strong>${buyForcePct}%</strong> sức mạnh so với <strong>${sellForcePct}%</strong> của phe Bán, còn con sóng chung ${waveStrengthText}. Bên cạnh đó, ${volumePlainText} quanh mức giá trung bình dòng tiền lớn là <strong>${escapeHtml(vwapStr)} ${safeQuote}</strong>.</p>` +
                `<p class="adv-nar-p"><strong>• Góc nhìn Dòng Tiền Tổ Chức (ICT — FVG, Order Block &amp; Thanh Khoản):</strong> Xét theo cấu trúc Dealing Range từ đáy <strong>${escapeHtml(swingLowStr)}</strong> lên đỉnh <strong>${escapeHtml(swingHighStr)}</strong>, giá hiện tại đang nằm ở ${ictZonePlain}. ${ictSweepPlain}, và lực hút thanh khoản (<strong>Draw on Liquidity</strong>) đang kéo giá hướng về <strong>${escapeHtml(ictDolType)} tại ${escapeHtml(formatSmartPrice(ictDolTarget))}</strong>.</p>` +
                `<p class="adv-nar-p"><strong>• Dư địa chạy tiếp của giá:</strong> ${heatPlainText} Tổng hợp cả 7 lớp kiểm tra cho điểm số <strong>${score}/100 (Hạng ${escapeHtml(rec.signal_grade || '--')})</strong>, tương ứng xác suất đi đúng kịch bản khoảng <strong>~${winProb}%</strong>.</p>`;
        }

        // =====================================================================
        // 2. CHAPTER 2: CẦN ĐỢI VỀ NHỊP NÀO & CÁCH CHIA VỐN VÀO LỆNH
        // =====================================================================
        const pullbackDiffPct = absPctDiff(price, pullback).toFixed(2);
        const deepDiffPct = absPctDiff(price, deepPullback).toFixed(2);
        const dirWaitWord = isLong ? 'lùi nhẹ xuống' : 'nảy hồi nhẹ lên';
        const dirBounceWord = isLong ? 'chững đà giảm và có lực mua đỡ lại' : 'chững đà tăng và bị bán dội xuống trở lại';

        setText(
            'adv-nar-entry-tag',
            isSpotDown
                ? 'Đứng ngoài / Đợi đáy sâu'
                : (isOverext ? `Bắt buộc đợi hồi về ${pullbackStr}` : `Chia 2 nhịp: ${priceStr} & ${pullbackStr}`)
        );

        const entryBodyEl = document.getElementById('adv-nar-entry-body');
        if (entryBodyEl) {
            if (isSpotDown) {
                entryBodyEl.innerHTML =
                    `<p class="adv-nar-p"><strong>• Vì sao chưa nên mua ngay lúc này?</strong> Bạn đang bật chế độ <strong>Giao Ngay (Spot)</strong> — tức là chỉ có lợi nhuận khi giá tăng lên. Nhưng hiện tại <strong>${escapeHtml(sym)}</strong> đang nằm dưới cả mốc cản trung hạn <strong>${escapeHtml(ema50Str)}</strong> lẫn dài hạn <strong>${escapeHtml(ema200Str)}</strong> (đang trong sóng giảm). Nếu vội mua ngay tại <strong>${escapeHtml(priceStr)}</strong> sẽ rất dễ bị kẹp hàng khi giá còn trượt tiếp.</p>` +
                    `<p class="adv-nar-p"><strong>• Cần đợi đến khi nào mới hành động?</strong> Bạn có 2 lựa chọn an toàn nhất:` +
                        `<br>1️⃣ <strong>Đợi giá rũ hẳn về vùng đáy hỗ trợ cứng ${escapeHtml(pullbackStr)} ~ ${escapeHtml(deepPullbackStr)}:</strong> Khi giá giảm thêm khoảng <strong>${escapeHtml(pullbackDiffPct)}% – ${escapeHtml(deepDiffPct)}%</strong> về vùng này và đi ngang tạo đáy không thủng nữa, bạn mới giải ngân từng phần (ví dụ gom trước <strong>${escapeHtml(secondHalfAmt)} ${escapeHtml(baseCoin)} ~ ${escapeHtml(secondHalfMargin)} ${safeQuote}</strong>).` +
                        `<br>2️⃣ <strong>Đợi phá cản xác nhận đảo chiều:</strong> Kiên nhẫn đợi tới khi giá bứt phá vượt hẳn lên trên mốc cản <strong>${escapeHtml(stLineStr)}</strong> và <strong>${escapeHtml(ema50Str)}</strong> rồi mới vào lệnh theo sóng tăng mới (hoặc chuyển sang chế độ <strong>FUTURES</strong> nếu bạn muốn đánh chiều giảm SHORT).</p>` +
                    `<p class="adv-nar-p"><strong>• Mốc hủy kịch bản (Cắt lỗ bảo hiểm):</strong> Nếu đã mua thăm dò mà giá đục thủng luôn mốc <strong>${escapeHtml(slStr)} (-${escapeHtml(String(slPct))}%)</strong> thì phải thoát ra giữ tiền mặt ngay.</p>`;
            } else {
                const method1Html =
                    `<p class="adv-nar-p"><strong>1️⃣ Cách 1 — Kiên nhẫn đợi nhịp hồi để có giá đẹp nhất (An toàn tối đa):</strong> ` +
                    `Thay vì vội vàng vào hết vốn ngay tại giá đang nhảy (<strong>${escapeHtml(priceStr)}</strong>), bạn hãy đợi giá ${dirWaitWord} về <strong>nhịp hồi chuẩn tại ${escapeHtml(pullbackStr)}</strong> (cách giá hiện tại khoảng <strong>${escapeHtml(pullbackDiffPct)}%</strong>) — hoặc nếu thị trường rung lắc mạnh hơn thì đón ở <strong>tầng cản sâu thứ 2 tại ${escapeHtml(deepPullbackStr)}</strong> (cách khoảng <strong>${escapeHtml(deepDiffPct)}%</strong>). ` +
                    `<em>Dấu hiệu để bấm nút vào lệnh:</em> Khi thấy giá chạm về vùng <strong>${escapeHtml(pullbackStr)} ~ ${escapeHtml(deepPullbackStr)}</strong> rồi ${dirBounceWord} (không bị đâm xuyên qua một mạch), lúc đó bạn vào lệnh <strong>${escapeHtml(actionVerb)}</strong> sẽ có điểm xuất phát cực kỳ lợi thế.</p>`;

                const method2Html = isOverext
                    ? `<p class="adv-nar-p"><strong>2️⃣ Cách 2 — Chia vốn rải lệnh thực chiến (Lưu ý giá đang căng):</strong> Vì giá hiện tại vừa chạy quá nhanh và đang bị căng, <strong>không khuyến khích vào khối lượng lớn ngay tại ${escapeHtml(priceStr)}</strong>. Hãy chia tổng khối lượng gợi ý (<strong>${escapeHtml(totalAmtStr)} ${escapeHtml(baseCoin)} ~ ký quỹ ${escapeHtml(totalMarginStr)} ${safeQuote}</strong>) thành 2 phần tại các mốc hồi: đặt đón phần đầu (khoảng <strong>${escapeHtml(firstHalfAmt)} ${escapeHtml(baseCoin)} ~ ${escapeHtml(firstHalfMargin)} ${safeQuote}</strong>) tại mốc hồi 1 (<strong>${escapeHtml(pullbackStr)}</strong>), và phần còn lại (<strong>${escapeHtml(secondHalfAmt)} ${escapeHtml(baseCoin)} ~ ${escapeHtml(secondHalfMargin)} ${safeQuote}</strong>) tại mốc hồi sâu (<strong>${escapeHtml(deepPullbackStr)}</strong>).</p>`
                    : `<p class="adv-nar-p"><strong>2️⃣ Cách 2 — Chia vốn làm 2 nhịp (Vừa không sợ lỡ tàu, vừa có giá trung bình đẹp):</strong> Với tổng khối lượng an toàn hệ thống đã tính cho ví của bạn là <strong>${escapeHtml(totalAmtStr)} ${escapeHtml(baseCoin)}</strong> (tương đương vốn ký quỹ <strong>~${escapeHtml(totalMarginStr)} ${safeQuote}</strong>):` +
                        `<br>• <strong>Nhịp 1 (Vào lấy vị thế trước ~55% vốn):</strong> Mở lệnh trước khoảng <strong>${escapeHtml(firstHalfAmt)} ${escapeHtml(baseCoin)} (~${escapeHtml(firstHalfMargin)} ${safeQuote})</strong> ngay quanh vùng giá hiện tại (<strong>${escapeHtml(priceStr)}</strong>) để nếu sóng chạy thẳng luôn thì bạn đã có sẵn hàng trên tàu.` +
                        `<br>• <strong>Nhịp 2 (Đợi nhịp hồi gom nốt ~45% vốn):</strong> Giữ lại <strong>${escapeHtml(secondHalfAmt)} ${escapeHtml(baseCoin)} (~${escapeHtml(secondHalfMargin)} ${safeQuote})</strong>, kiên nhẫn đợi giá ${dirWaitWord} về nhịp <strong>${escapeHtml(pullbackStr)}</strong> mới vào nốt phần còn lại.</p>`;

                const invalidationHtml =
                    `<p class="adv-nar-p"><strong>3️⃣ Khi nào TUYỆT ĐỐI KHÔNG vào lệnh (Điểm gãy kịch bản):</strong> Trong lúc đang đợi giá hồi về vùng <strong>${escapeHtml(pullbackStr)} ~ ${escapeHtml(deepPullbackStr)}</strong>, nếu thấy giá không hề dừng lại mà phóng thẳng xuyên thủng luôn qua mốc bảo hiểm <strong>${escapeHtml(slStr)}</strong> với lực rất mạnh, điều đó báo hiệu xu hướng ${isLong ? 'Tăng' : 'Giảm'} dự kiến đã bị bẻ gãy. Lúc đó bạn đứng ngoài hoàn toàn, không cố bắt dao rơi.</p>`;

                const ictEntryHtml =
                    `<p class="adv-nar-p"><strong>• Góc nhìn Dòng Tiền Tổ Chức (ICT — FVG, Order Block &amp; Thanh Khoản):</strong> ` +
                    `Theo phương pháp ICT, vùng đón lệnh tối ưu (<strong>OTE 0.62–0.79</strong>) của con sóng này nằm tại <strong>${escapeHtml(ictOteLowStr)} ~ ${escapeHtml(ictOteHighStr)}</strong>, hội tụ cùng ${ictFvgText}. ` +
                    `Khi giá lùi về lấp vùng mất cân bằng này ở khu vực ${ictZone === 'DISCOUNT' ? 'Chiết khấu (Discount < 50%)' : 'Cân bằng (EQ 50%)'} rồi rút chân hướng về bể thanh khoản <strong>${escapeHtml(formatSmartPrice(ictDolTarget))}</strong>, đó là điểm vào có tỷ lệ Lợi nhuận / Rủi ro tốt nhất theo chân dòng tiền tổ chức.</p>`;

                entryBodyEl.innerHTML = method1Html + method2Html + ictEntryHtml + invalidationHtml;
            }
        }

        // =====================================================================
        // 3. CHAPTER 3: GIẢI THÍCH CHI TIẾT NÊN CHỌN TP1, TP2 HAY TP3 & CÁCH ĐỢI
        // =====================================================================
        setText('adv-nar-tp-tag', `Khuyên chọn: TP${tpChoice.tier} • Tỷ lệ R:R 1:${rrRatio}`);

        const tpAdviceEl = document.getElementById('adv-nar-tp-advice');
        if (tpAdviceEl) {
            tpAdviceEl.innerHTML =
                `<div class="adv-nar-tp-advice-text">${tpChoice.summaryHtml}</div>` +
                `<button type="button" class="adv-nar-best-btn" id="adv-nar-apply-best-btn" onclick="applyAdvisorPlanToOrder(${tpChoice.tier})">` +
                    `${escapeHtml(tpChoice.btnLabel)}` +
                `</button>`;
        }

        const setTpCardActive = (cardId, isBest) => {
            const card = document.getElementById(cardId);
            if (!card) return;
            card.classList.toggle('is-recommended-tp', Boolean(isBest));
        };
        setTpCardActive('adv-nar-tp1-box', tpChoice.tier === 1);
        setTpCardActive('adv-nar-tp2-box', tpChoice.tier === 2);
        setTpCardActive('adv-nar-tp3-box', tpChoice.tier === 3);

        // TP1 box details
        const tp1BodyEl = document.getElementById('adv-nar-tp1-body');
        if (tp1BodyEl) {
            tp1BodyEl.innerHTML =
                `<div class="adv-nar-tp-target">Mục tiêu: <strong>${escapeHtml(tp1Str)}</strong> <span class="adv-nar-tp-gain">(+${escapeHtml(String(tp1Pct))}% • +${escapeHtml(p1Usdt)} ${safeQuote})</span></div>` +
                `<p class="adv-nar-p"><strong>• Khi nào nên chọn TP1?</strong> Chọn mốc này khi bạn ưu tiên sự chắc chắn, muốn thu tiền về ví nhanh gọn, hoặc khi thấy thị trường đang đi ngang giằng co (sóng yếu dưới 21 điểm). Vì chỉ cách điểm vào <strong>${escapeHtml(String(tp1Pct))}%</strong> nên đây là mốc cản gần nhất và dễ chạm tới nhất.</p>` +
                `<p class="adv-nar-p"><strong>• Cách đợi &amp; hành động khi chạm TP1:</strong> Sau khi vào lệnh, bạn đợi giá đi tới <strong>${escapeHtml(tp1Str)}</strong>. Nếu bạn chọn nạp TP1 thì lệnh sẽ tự động chốt lời thu toàn bộ <strong>+${escapeHtml(p1Usdt)} ${safeQuote}</strong>. Còn nếu bạn đang nuôi lệnh lên TP2/TP3, thì <strong>ngay khoảnh khắc giá chạm ${escapeHtml(tp1Str)}</strong>, hãy bấm nút <strong>🛡️ SL Hòa Vốn</strong> ở bảng Vị Thế Đang Mở để kéo điểm cắt lỗ về đúng giá vào lệnh — từ giây phút đó lệnh của bạn hoàn toàn không còn rủi ro mất vốn!</p>`;
        }

        // TP2 box details
        const tp2BodyEl = document.getElementById('adv-nar-tp2-body');
        if (tp2BodyEl) {
            tp2BodyEl.innerHTML =
                `<div class="adv-nar-tp-target">Mục tiêu: <strong>${escapeHtml(tp2Str)}</strong> <span class="adv-nar-tp-gain">(+${escapeHtml(String(tp2Pct))}% • +${escapeHtml(p2Usdt)} ${safeQuote})</span></div>` +
                `<p class="adv-nar-p"><strong>• Khi nào nên chọn TP2?</strong> Đây là <strong>lựa chọn chuẩn và tối ưu nhất</strong> cho đa số các lệnh khi xu hướng đã rõ ràng. Khoản lãi thu về (<strong>+${escapeHtml(p2Usdt)} ${safeQuote}</strong>) cao gần gấp đôi so với TP1, đạt tỷ lệ Lợi nhuận / Rủi ro chuẩn <strong>1:${escapeHtml(String(rrRatio))}</strong> mà quãng đường giá cần chạy (<strong>+${escapeHtml(String(tp2Pct))}%</strong>) vẫn hoàn toàn nằm trong tầm với của con sóng.</p>` +
                `<p class="adv-nar-p"><strong>• Cách đợi từ lúc vào lệnh tới TP2 (Tránh chốt non):</strong> Giá rất hiếm khi chạy thẳng một mạch lên thẳng <strong>${escapeHtml(tp2Str)}</strong>, mà sau khi vượt qua vùng <strong>TP1 (${escapeHtml(tp1Str)})</strong> thường sẽ có 1–2 nhịp nghỉ hoặc lùi nhẹ lại lấy đà. <em>Bí quyết giữ lệnh:</em> Khi giá đã qua TP1 và bạn đã bấm <strong>🛡️ SL Hòa Vốn</strong> rồi, đừng sốt ruột nhìn bảng điện liên tục mà chốt non; hãy cứ để thị trường tự co giật trong vùng an toàn cho tới khi cán đích <strong>${escapeHtml(tp2Str)}</strong>.</p>`;
        }

        // TP3 box details
        const tp3BodyEl = document.getElementById('adv-nar-tp3-body');
        if (tp3BodyEl) {
            tp3BodyEl.innerHTML =
                `<div class="adv-nar-tp-target">Mục tiêu: <strong>${escapeHtml(tp3Str)}</strong> <span class="adv-nar-tp-gain">(+${escapeHtml(String(tp3Pct))}% • +${escapeHtml(p3Usdt)} ${safeQuote})</span></div>` +
                `<p class="adv-nar-p"><strong>• Khi nào nên chọn TP3?</strong> Chỉ nên đặt mục tiêu thẳng lên <strong>TP3</strong> khi thị trường đang vào sóng lớn bứt phá cực mạnh (lực sóng trên 28 điểm, dòng tiền đổ vào ồ ạt), hoặc dùng mốc này cho <strong>20% phần lệnh cuối cùng</strong> sau khi bạn đã chốt lời phần lớn ở TP1 và TP2.</p>` +
                `<p class="adv-nar-p"><strong>• Cách đợi &amp; khóa lãi trên đường lên TP3:</strong> Vì mốc <strong>${escapeHtml(tp3Str)} (+${escapeHtml(String(tp3Pct))}%)</strong> nằm khá xa nên thời gian chờ sẽ lâu hơn và dễ gặp các nhịp chỉnh giữa đường. Khi giá đã vượt qua được mốc <strong>TP2 (${escapeHtml(tp2Str)})</strong>, bạn hãy nâng điểm chặn lãi lên vùng giá của <strong>TP1 (${escapeHtml(tp1Str)})</strong>. Nhờ vậy, kể cả khi giá chưa tới kịp TP3 mà bất ngờ đảo chiều, bạn vẫn bỏ túi chắc chắn khoản lãi lớn!</p>`;
        }

        // =====================================================================
        // 4. CHAPTER 4: KỶ LUẬT GIỮ LỆNH & XỬ LÝ 3 TÌNH HUỐNG THỰC TẾ
        // =====================================================================
        const atrNoiseStr = formatSmartPrice(atr);
        const atrNoisePct = price > 0 ? ((atr / price) * 100).toFixed(2) : '1.00';
        setText('adv-nar-manage-tag', `Rủi ro khóa chặt: -${maxLossUsdt} ${quoteUnit} (${slPct}%)`);

        const manageBodyEl = document.getElementById('adv-nar-manage-body');
        if (manageBodyEl) {
            manageBodyEl.innerHTML =
                `<div class="adv-nar-scenarios">` +
                    `<div class="adv-nar-scenario-item is-good">` +
                        `<div class="adv-nar-sc-title">✅ Tình huống 1: Giá đi đúng hướng dự kiến (Lệnh bắt đầu có lãi)</div>` +
                        `<p class="adv-nar-p">Bạn cứ giữ nguyên lệnh và theo dõi cột mốc đầu tiên tại <strong>TP1 (${escapeHtml(tp1Str)})</strong>. Khi giá chạm mốc này, bấm ngay nút <strong>🛡️ SL Hòa Vốn</strong> trên dòng lệnh đang mở (và có thể chốt thu trước 40% nếu đánh chia phần). Tiếp tục đợi giá tiến lên <strong>TP2 (${escapeHtml(tp2Str)})</strong> để chốt phần chính, chỉ giữ lại 20% cuối cùng nếu muốn gồng tới <strong>TP3 (${escapeHtml(tp3Str)})</strong>.</p>` +
                    `</div>` +
                    `<div class="adv-nar-scenario-item is-wait">` +
                        `<div class="adv-nar-sc-title">⏳ Tình huống 2: Giá cứ dập dình đi ngang hoặc âm nhẹ quanh vùng vào lệnh</div>` +
                        `<p class="adv-nar-p">Trên khung <strong>${escapeHtml(tfLabel)}</strong>, mức rung lắc tự nhiên của <strong>${escapeHtml(sym)}</strong> mỗi cây nến là khoảng <strong>±${escapeHtml(atrNoiseStr)} ${safeQuote} (~${escapeHtml(atrNoisePct)}%)</strong>. Vì vậy việc giá nhấp nhô quanh vùng <strong>${escapeHtml(pullbackStr)} ~ ${escapeHtml(priceStr)}</strong> trong vài cây nến trước khi chạy thật là hoàn toàn bình thường. Miễn là giá chưa chạm tới mốc bảo hiểm <strong>${escapeHtml(slStr)}</strong>, bạn không cần hoang mang đóng lệnh sớm.</p>` +
                    `</div>` +
                    `<div class="adv-nar-scenario-item is-risk">` +
                        `<div class="adv-nar-sc-title">🛡️ Tình huống 3: Thị trường bất ngờ quay xe đi ngược về mốc Cắt Lỗ (${escapeHtml(slStr)})</div>` +
                        `<p class="adv-nar-p">Mốc cắt lỗ <strong>${escapeHtml(slStr)} (-${escapeHtml(String(slPct))}%)</strong> đã được tính toán đặt sau ngưỡng cản cấu trúc kèm đệm an toàn để tránh bị quét oan bởi các râu nến thông thường. Nếu giá phá qua cả mốc này nghĩa là xu hướng đã thực sự đổi chiều: hãy để hệ thống tự động cắt lỗ đúng kế hoạch (mức lỗ tối đa chỉ gói gọn khoảng <strong>-${escapeHtml(maxLossUsdt)} ${safeQuote}</strong>, hoàn toàn an toàn cho tài khoản). <strong>Tuyệt đối không kéo dãn điểm cắt lỗ ra xa hơn hay nhồi thêm tiền để gồng lỗ!</strong></p>` +
                    `</div>` +
                `</div>`;
        }
    }

    function updateLivePrice(livePrice, recOpt) {
        const numPrice = toNum(livePrice, 0);
        if (!(numPrice > 0)) return;
        const quote = getSymbolUnitEconomics(state.activeSymbol, numPrice, recOpt).quoteCurrency;
        const formatted = `${formatSmartPrice(numPrice)} ${quote}`;
        setText('adv-nar-live-price', formatted);
    }

    global.AdvisorNarrative = {
        render,
        renderLoading,
        updateLivePrice
    };
})(window);
