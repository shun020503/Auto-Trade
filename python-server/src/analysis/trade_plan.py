from typing import Any, Callable, Dict, List, Tuple

from src.analysis.ict_analyzer import AuditedICTAnalyzer, PriceFormatter
from src.analysis.signal_scorer import IndicatorSnapshot, ScoredSignal
from src.core.config import BotConfig

AmountFormatter = Callable[[str, float], float]

_USD_BASE_FX_SUFFIXES = (
    "/JPY", "/CAD", "/CHF", "/CNH", "/SGD", "/HKD", "/MXN", "/ZAR", "/NOK", "/SEK",
)


def _round_metric(val: float) -> float:
    abs_v = abs(val)
    if abs_v == 0.0:
        return 0.0
    if abs_v < 0.0001:
        return round(val, 12)
    if abs_v < 0.001:
        return round(val, 10)
    if abs_v < 1.0:
        return round(val, 6)
    return round(val, 5)


def _infer_min_tick(symbol: str, ref_price: float, fmt: PriceFormatter) -> float:
    base = fmt(symbol, ref_price)
    probe = max(abs(base) * 1e-7, 1e-10)
    for _ in range(28):
        cand = fmt(symbol, base + probe)
        if cand > base:
            return cand - base
        probe *= 2.0
    return max(abs(base) * 1e-4, 1e-8)


def _step_above(symbol: str, base_price: float, min_delta: float, fmt: PriceFormatter) -> float:
    step = max(min_delta, abs(base_price) * 1e-7, 1e-10)
    for _ in range(28):
        cand = fmt(symbol, base_price + step)
        if cand > base_price:
            return cand
        step *= 2.0
    return base_price + max(step, 1e-8)


def _step_below(symbol: str, base_price: float, min_delta: float, fmt: PriceFormatter) -> float:
    step = max(min_delta, abs(base_price) * 1e-7, 1e-10)
    for _ in range(28):
        raw = max(1e-12, base_price - step)
        cand = fmt(symbol, raw)
        if 0.0 < cand < base_price:
            return cand
        if raw <= 1e-12:
            break
        step *= 2.0
    return max(1e-12, base_price * 0.999)


class TradePlanBuilder:
    """
    Xây dựng Kế hoạch Giao dịch hoàn chỉnh từ tín hiệu định lượng đã chấm điểm:
    - Stop-Loss cấu trúc chuẩn xác (ICT Sweep Wick / Order Block + Swing High/Low + Supertrend + ATR)
    - Giá vào lệnh đơn điệu không chồng lấn (SL < Deep Pullback <= Pullback < Market < TP1 < TP2 < TP3)
    - Lộ trình chốt lời 3 mốc TP1 / TP2 / TP3 (40% / 40% / 20%) kết hợp mục tiêu hút thanh khoản ICT DOL
    - Định cỡ vị thế chuẩn quản trị rủi ro đa nền tảng (Crypto Coin & MT5 Lot / Contract Size)
    """

    def __init__(self, config: BotConfig):
        self.config = config

    def build_plan(
        self,
        symbol: str,
        timeframe: str,
        snap: IndicatorSnapshot,
        signal: ScoredSignal,
        usdt_balance: float,
        leverage: int,
        market_mode: str,
        format_price: PriceFormatter,
        format_amount: AmountFormatter,
        contract_size: float = 1.0,
        value_per_point: float = 0.0,
        margin_per_unit: float = 0.0,
    ) -> Dict[str, Any]:
        market_entry = format_price(symbol, snap.current_price)
        if market_entry <= 0:
            market_entry = snap.current_price

        stop_loss, sl_pct, sl_reason = self._build_stop_loss(
            symbol=symbol,
            s=snap,
            side=signal.recommended_side,
            market_mode=market_mode,
            market_entry=market_entry,
            fmt=format_price,
        )
        sl_distance = abs(market_entry - stop_loss)

        entry_plan = self._build_entry_plan(
            symbol=symbol,
            s=snap,
            sig=signal,
            market_mode=market_mode,
            market_entry=market_entry,
            stop_loss=stop_loss,
            sl_distance=sl_distance,
            fmt=format_price,
        )
        tp_plan = self._build_take_profits(
            symbol=symbol,
            s=snap,
            side=signal.recommended_side,
            sl_distance=sl_distance,
            market_entry=entry_plan["market_entry"],
            fmt=format_price,
        )
        sizing = self._build_position_sizing(
            symbol=symbol,
            current_price=snap.current_price,
            sl_distance=abs(snap.current_price - stop_loss) if abs(snap.current_price - stop_loss) > 0 else sl_distance,
            tp1_price=tp_plan["tp1_price"],
            tp2_price=tp_plan["tp2_price"],
            tp3_price=tp_plan["tp3_price"],
            usdt_balance=usdt_balance,
            leverage=leverage,
            market_mode=market_mode,
            format_amount=format_amount,
            contract_size=contract_size,
            value_per_point=value_per_point,
            margin_per_unit=margin_per_unit,
        )
        ict_dict = AuditedICTAnalyzer.format_for_plan(
            ict_raw=snap.ict_snap if isinstance(snap.ict_snap, dict) else {},
            symbol=symbol,
            side=signal.recommended_side,
            current_price=snap.current_price,
            atr_val=snap.atr_val,
            swing_high=snap.swing_high,
            swing_low=snap.swing_low,
            fmt=format_price,
        )

        return {
            "symbol": symbol,
            "timeframe": timeframe,
            "market_mode": market_mode,
            "current_price": snap.current_price,
            "trend_status": signal.trend_status,
            "market_regime": signal.market_regime,
            "recommended_side": signal.recommended_side,
            "action_verdict": entry_plan["action_verdict"],
            "signal_grade": signal.signal_grade,
            "confluence_score": signal.confluence_score,
            "win_probability": signal.win_probability,
            "is_spot_downtrend": signal.is_spot_downtrend,
            "is_overextended": signal.is_overextended,
            "entry_type": entry_plan["entry_type"],
            "recommended_entry": entry_plan["recommended_entry"],
            "market_entry": entry_plan["market_entry"],
            "pullback_entry": entry_plan["pullback_entry"],
            "deep_pullback_entry": entry_plan["deep_pullback_entry"],
            "entry_zone_text": entry_plan["entry_zone_text"],
            "entry_guide": entry_plan["entry_guide"],
            "stop_loss": stop_loss,
            "sl_pct": round(sl_pct, 2),
            "sl_reason": sl_reason,
            "tp1_price": tp_plan["tp1_price"],
            "tp2_price": tp_plan["tp2_price"],
            "tp3_price": tp_plan["tp3_price"],
            "tp1_pct": tp_plan["tp1_pct"],
            "tp2_pct": tp_plan["tp2_pct"],
            "tp3_pct": tp_plan["tp3_pct"],
            "rr_ratio": tp_plan["rr_ratio"],
            "tp_strategy_guide": tp_plan["tp_strategy_guide"],
            "suggested_amount": sizing["suggested_amount"],
            "contract_size": sizing["contract_size"],
            "value_per_point": sizing["value_per_point"],
            "margin_required": sizing["margin_required"],
            "max_loss_usdt": sizing["max_loss_usdt"],
            "expected_profit_tp1": sizing["expected_profit_tp1"],
            "expected_profit_tp2": sizing["expected_profit_tp2"],
            "expected_profit_tp3": sizing["expected_profit_tp3"],
            "ema_21": _round_metric(snap.ema21),
            "ema_50": _round_metric(snap.ema50),
            "ema_200": _round_metric(snap.ema200),
            "supertrend_line": format_price(symbol, snap.st_line),
            "supertrend_dir": "BULLISH" if snap.st_dir == 1 else "BEARISH",
            "adx": round(snap.adx_val, 1),
            "plus_di": round(snap.plus_di, 1),
            "minus_di": round(snap.minus_di, 1),
            "rsi": round(snap.rsi_curr, 1),
            "stoch_k": round(snap.stoch_k, 1),
            "stoch_d": round(snap.stoch_d, 1),
            "macd_hist": _round_metric(snap.macd_hist),
            "vwap": format_price(symbol, snap.vwap_val),
            "rvol": round(snap.rvol_val, 2),
            "bb_pct_b": round(snap.bb_pct_b, 2),
            "swing_high": format_price(symbol, snap.swing_high),
            "swing_low": format_price(symbol, snap.swing_low),
            "atr": _round_metric(snap.atr_val),
            "ict": ict_dict,
            "reasons": signal.reasons,
        }

    @staticmethod
    def _build_entry_plan(
        symbol: str,
        s: IndicatorSnapshot,
        sig: ScoredSignal,
        market_mode: str,
        market_entry: float,
        stop_loss: float,
        sl_distance: float,
        fmt: PriceFormatter,
    ) -> Dict[str, Any]:
        ict = s.ict_snap if isinstance(s.ict_snap, dict) else {}
        min_tick = _infer_min_tick(symbol, market_entry, fmt)
        eff_atr = max(s.atr_val, market_entry * 0.0012, min_tick * 4.0)

        if sig.recommended_side == "LONG":
            fib_382 = s.swing_high - 0.382 * s.fib_range
            anchor_pullback = s.ema21 * 0.45 + s.ema50 * 0.30 + fib_382 * 0.25

            pd_candidates: List[float] = []
            for key in ("bull_fvg_high", "bull_ob_high", "bull_ote_62"):
                lvl = float(ict.get(key, 0.0) or 0.0)
                if stop_loss < lvl < market_entry:
                    pd_candidates.append(lvl)
            if pd_candidates:
                best_pd = max(pd_candidates)
                anchor_pullback = anchor_pullback * 0.50 + best_pd * 0.50

            pb_floor = stop_loss + 0.45 * sl_distance
            pb_ceil = max(pb_floor, market_entry - max(0.15 * eff_atr, 0.12 * sl_distance, min_tick))
            raw_pullback = min(pb_ceil, max(pb_floor, s.swing_low + 0.20 * eff_atr if s.swing_low > stop_loss else pb_floor, anchor_pullback))
            raw_pullback = min(pb_ceil, max(pb_floor, raw_pullback))

            pullback_entry = fmt(symbol, raw_pullback)
            if pullback_entry >= market_entry:
                pullback_entry = _step_below(symbol, market_entry, max(0.12 * sl_distance, min_tick), fmt)
            if pullback_entry <= stop_loss:
                pullback_entry = _step_above(symbol, stop_loss, max(0.45 * sl_distance, min_tick), fmt)
                if pullback_entry >= market_entry:
                    pullback_entry = fmt(symbol, (stop_loss + market_entry) / 2.0)

            deep_floor = stop_loss + 0.22 * sl_distance
            raw_deep = min(raw_pullback, max(deep_floor, s.macro_low, min(s.ema50, s.swing_low)))
            ote_705_bull = float(ict.get("bull_ote_705", 0.0) or 0.0)
            ob_mt_bull = float(ict.get("bull_ob_mt", 0.0) or 0.0)
            for deep_pd in (ote_705_bull, ob_mt_bull):
                if deep_floor <= deep_pd < raw_pullback:
                    raw_deep = (raw_deep * 0.45) + (deep_pd * 0.55)
                    break
            raw_deep = min(raw_pullback, max(deep_floor, raw_deep))

            deep_pullback = fmt(symbol, raw_deep)
            if deep_pullback <= stop_loss:
                deep_pullback = _step_above(symbol, stop_loss, max(0.22 * sl_distance, min_tick), fmt)
            if deep_pullback > pullback_entry:
                deep_pullback = pullback_entry

            entry_zone_low = max(deep_pullback, fmt(symbol, min(raw_pullback, market_entry - 0.40 * eff_atr)))
            if entry_zone_low <= stop_loss:
                entry_zone_low = deep_pullback
            entry_zone_high = market_entry
        else:
            fib_382 = s.swing_low + 0.382 * s.fib_range
            anchor_pullback = s.ema21 * 0.45 + s.ema50 * 0.30 + fib_382 * 0.25

            pd_candidates_short: List[float] = []
            for key in ("bear_fvg_low", "bear_ob_low", "bear_ote_62"):
                lvl = float(ict.get(key, 0.0) or 0.0)
                if market_entry < lvl < stop_loss:
                    pd_candidates_short.append(lvl)
            if pd_candidates_short:
                best_pd_short = min(pd_candidates_short)
                anchor_pullback = anchor_pullback * 0.50 + best_pd_short * 0.50

            pb_ceil_short = stop_loss - 0.45 * sl_distance
            pb_floor_short = min(pb_ceil_short, market_entry + max(0.15 * eff_atr, 0.12 * sl_distance, min_tick))
            raw_pullback = max(
                pb_floor_short,
                min(pb_ceil_short, s.swing_high - 0.20 * eff_atr if s.swing_high < stop_loss else pb_ceil_short, anchor_pullback),
            )
            raw_pullback = max(pb_floor_short, min(pb_ceil_short, raw_pullback))

            pullback_entry = fmt(symbol, raw_pullback)
            if pullback_entry <= market_entry:
                pullback_entry = _step_above(symbol, market_entry, max(0.12 * sl_distance, min_tick), fmt)
            if pullback_entry >= stop_loss:
                pullback_entry = _step_below(symbol, stop_loss, max(0.45 * sl_distance, min_tick), fmt)
                if pullback_entry <= market_entry:
                    pullback_entry = fmt(symbol, (market_entry + stop_loss) / 2.0)

            deep_ceil_short = stop_loss - 0.22 * sl_distance
            raw_deep = max(raw_pullback, min(deep_ceil_short, s.macro_high, max(s.ema50, s.swing_high)))
            ote_705_bear = float(ict.get("bear_ote_705", 0.0) or 0.0)
            ob_mt_bear = float(ict.get("bear_ob_mt", 0.0) or 0.0)
            for deep_pd in (ote_705_bear, ob_mt_bear):
                if raw_pullback < deep_pd <= deep_ceil_short:
                    raw_deep = (raw_deep * 0.45) + (deep_pd * 0.55)
                    break
            raw_deep = max(raw_pullback, min(deep_ceil_short, raw_deep))

            deep_pullback = fmt(symbol, raw_deep)
            if deep_pullback >= stop_loss:
                deep_pullback = _step_below(symbol, stop_loss, max(0.22 * sl_distance, min_tick), fmt)
            if deep_pullback < pullback_entry:
                deep_pullback = pullback_entry

            entry_zone_low = market_entry
            entry_zone_high = min(deep_pullback, fmt(symbol, max(raw_pullback, market_entry + 0.40 * eff_atr)))
            if entry_zone_high >= stop_loss or entry_zone_high < pullback_entry:
                entry_zone_high = pullback_entry

        entry_zone_text = f"{entry_zone_low} ~ {entry_zone_high}"

        if market_mode == "SPOT":
            if sig.is_spot_downtrend:
                entry_type = "ĐỨNG NGOÀI GIỮ USDT / CHỜ ĐÁY DÀI HẠN"
                recommended_entry = deep_pullback
                action_verdict = (
                    f"XU HƯỚNG DÀI HẠN ĐANG GIẢM ({sig.signal_grade}): CHƯA NÊN MUA SPOT "
                    f"(Đứng ngoài hoặc chuyển sang Mode Tương Lai FUTURES để đánh SHORT)"
                )
                entry_guide = (
                    f"[CHẾ ĐỘ GIAO NGAY - SPOT] {symbol} đang nằm trong xu hướng giảm dài hạn (dưới EMA50/EMA200). "
                    f"Không nên mua đuổi lúc này; chỉ đặt Limit gom tích sản thăm dò nếu giá rũ sâu về vùng hỗ trợ cứng "
                    f"{pullback_entry} - {deep_pullback}."
                )
            elif sig.confluence_score >= 72 and not sig.is_overextended:
                entry_type = "GOM MUA NẮM GIỮ DÀI HẠN (SPOT BUY)"
                recommended_entry = market_entry
                action_verdict = f"UPTREND DÀI HẠN ({sig.signal_grade}): MUA NẮM GIỮ SPOT @ {market_entry}"
                entry_guide = (
                    f"[CHẾ ĐỘ GIAO NGAY - SPOT] Mua nắm giữ tài sản thật (1x, không phí Funding, không lo cháy tài khoản): "
                    f"Giải ngân 60% tại {market_entry} và đặt Limit DCA 40% tại vùng hỗ trợ EMA21/EMA50 ({pullback_entry})."
                )
            else:
                entry_type = "CHIA VỐN GOM DCA KHI ĐIỀU CHỈNH (SPOT LIMIT)"
                recommended_entry = pullback_entry
                action_verdict = f"KHUYẾN NGHỊ SPOT ({sig.signal_grade}): CANH GOM VÙNG {pullback_entry} ~ {market_entry}"
                entry_guide = (
                    f"[CHẾ ĐỘ GIAO NGAY - SPOT] Ưu tiên chia vốn gom dần (DCA) khi giá điều chỉnh về vùng hỗ trợ "
                    f"{pullback_entry} - {deep_pullback} để có vị thế nắm giữ dài hạn tốt nhất."
                )
        else:
            if sig.confluence_score >= 74 and not sig.is_overextended:
                entry_type = "VÀO LỆNH THEO SÓNG DÀI HẠN (MARKET + LIMIT)"
                recommended_entry = market_entry
                action_verdict = (
                    f"SÓNG DÀI HẠN MẠNH ({sig.signal_grade}): ĐÁNH {sig.recommended_side} FUTURES NGAY @ {market_entry}"
                )
                entry_guide = (
                    f"[CHẾ ĐỘ TƯƠNG LAI - FUTURES] Vào 60% khối lượng {sig.recommended_side} ngay tại giá thị trường "
                    f"({market_entry}) thuận xu hướng dài hạn, đặt Limit 40% còn lại đón nhịp retest EMA21/EMA50 tại {pullback_entry}."
                )
            elif sig.confluence_score >= 58 or sig.is_overextended:
                entry_type = "CHỜ NHỊP HỒI VỀ HỖ TRỢ/KHÁNG CỰ DÀI HẠN (LIMIT)"
                recommended_entry = pullback_entry if sig.is_overextended else market_entry
                if sig.is_overextended:
                    action_verdict = (
                        f"GIÁ ĐANG KÉO CĂNG ({sig.signal_grade}): CHỜ HỒI VỀ {pullback_entry} ĐỂ "
                        f"{sig.recommended_side} DÀI HẠN"
                    )
                    entry_guide = (
                        f"[CHẾ ĐỘ TƯƠNG LAI - FUTURES] Giá hiện tại ({market_entry}) đã chạy xa khỏi trục EMA21 "
                        f"({sig.dist_ema21_atr:.1f}x ATR). Kiên nhẫn chờ giá hồi về vùng {pullback_entry} - {deep_pullback} "
                        f"mới vào {sig.recommended_side} để tối ưu R:R dài hạn."
                    )
                else:
                    action_verdict = (
                        f"XU HƯỚNG DÀI HẠN ({sig.signal_grade}): CANH {sig.recommended_side} VÙNG {entry_zone_text}"
                    )
                    entry_guide = (
                        f"[CHẾ ĐỘ TƯƠNG LAI - FUTURES] Có thể vào thăm dò vị thế {sig.recommended_side} tại {market_entry} "
                        f"và gia tăng khi giá kiểm định vùng {pullback_entry}."
                    )
            else:
                entry_type = "QUAN SÁT / CHỜ XÁC NHẬN SÓNG LỚN"
                recommended_entry = pullback_entry
                action_verdict = f"ĐỘ HỘI TỤ THẤP ({sig.signal_grade}): ƯU TIÊN CHỜ TÍN HIỆU TẠI {pullback_entry}"
                entry_guide = (
                    f"Cấu trúc dài hạn đang tích lũy (Điểm hợp lưu {sig.confluence_score}/100). "
                    f"Chỉ cân nhắc vào vị thế nhỏ nếu giá về vùng biên an toàn {deep_pullback}."
                )

        return {
            "entry_type": entry_type,
            "recommended_entry": recommended_entry,
            "market_entry": market_entry,
            "pullback_entry": pullback_entry,
            "deep_pullback_entry": deep_pullback,
            "entry_zone_text": entry_zone_text,
            "action_verdict": action_verdict,
            "entry_guide": entry_guide,
        }

    def _build_stop_loss(
        self,
        symbol: str,
        s: IndicatorSnapshot,
        side: str,
        market_mode: str,
        market_entry: float,
        fmt: PriceFormatter,
    ) -> Tuple[float, float, str]:
        base_mult = max(1.8, float(self.config.atr_sl_multiplier))
        atr_mult = (base_mult + 0.25) if market_mode == "SPOT" else base_mult
        min_tick = _infer_min_tick(symbol, market_entry, fmt)
        eff_atr = max(s.atr_val, market_entry * 0.0015, min_tick * 6.0)
        min_sl_dist = max(1.35 * eff_atr, min_tick * 6.0)
        max_sl_dist = max(min_sl_dist + min_tick * 4.0, 3.30 * eff_atr)

        ict = s.ict_snap if isinstance(s.ict_snap, dict) else {}

        if side == "LONG":
            ict_candidates: List[Tuple[float, str]] = []
            if str(ict.get("liquidity_event", "")) == "SSL_SWEEP":
                swept_lvl = float(ict.get("swept_ssl_level", 0.0) or 0.0)
                wick_ref = min(s.swing_low, swept_lvl) if swept_lvl > 0 else s.swing_low
                ict_candidates.append(
                    (
                        wick_ref - 0.25 * eff_atr,
                        f"Đặt dưới râu quét thanh khoản SSL ({fmt(symbol, wick_ref)}) + đệm 0.25 ATR",
                    )
                )
            if bool(ict.get("has_bull_ob", False)) and float(ict.get("bull_ob_wick", 0.0) or 0.0) > 0:
                ob_w = float(ict["bull_ob_wick"])
                ict_candidates.append(
                    (
                        ob_w - 0.25 * eff_atr,
                        f"Đặt dưới điểm mất hiệu lực Bullish Order Block ({fmt(symbol, ob_w)}) + đệm 0.25 ATR",
                    )
                )
            elif bool(ict.get("has_bull_fvg", False)) and float(ict.get("bull_fvg_creating_low", 0.0) or 0.0) > 0:
                cr_l = float(ict["bull_fvg_creating_low"])
                ict_candidates.append(
                    (
                        cr_l - 0.25 * eff_atr,
                        f"Đặt dưới đáy nến tạo Bullish FVG ({fmt(symbol, cr_l)}) + đệm 0.25 ATR",
                    )
                )

            valid_ict = [
                (lvl, rsn)
                for lvl, rsn in ict_candidates
                if min_sl_dist <= (market_entry - lvl) <= max_sl_dist
            ]

            atr_sl = market_entry - (atr_mult * eff_atr)
            swing_sl = s.swing_low - (0.35 * eff_atr)
            st_sl = (s.st_line - 0.25 * eff_atr) if (s.st_dir == 1 and s.st_line < market_entry) else atr_sl
            structural_anchor = min(atr_sl, swing_sl)

            if valid_ict:
                raw_sl, sl_reason = max(valid_ict, key=lambda item: item[0])
            elif (market_entry - structural_anchor) <= max_sl_dist:
                raw_sl = structural_anchor
                sl_reason = f"Đặt dưới đáy cấu trúc dài hạn ({fmt(symbol, s.swing_low)}) + đệm 0.35 ATR chống quét râu"
            elif s.st_dir == 1 and min_sl_dist <= (market_entry - st_sl) <= max_sl_dist:
                raw_sl = st_sl
                sl_reason = f"Đặt dưới nền hỗ trợ xu hướng Supertrend ({fmt(symbol, s.st_line)})"
            else:
                raw_sl = market_entry - max(min_sl_dist, atr_mult * eff_atr)
                sl_reason = f"Đặt theo biên độ biến động dài hạn ({atr_mult:.1f}x ATR dưới giá vào)"

            raw_sl = min(market_entry - min_sl_dist, max(market_entry - max_sl_dist, raw_sl))
            raw_sl = max(market_entry * 0.05, raw_sl)
            stop_loss = fmt(symbol, raw_sl)
            if stop_loss >= market_entry:
                stop_loss = _step_below(symbol, market_entry, min_sl_dist, fmt)
        else:
            ict_candidates_short: List[Tuple[float, str]] = []
            if str(ict.get("liquidity_event", "")) == "BSL_SWEEP":
                swept_lvl = float(ict.get("swept_bsl_level", 0.0) or 0.0)
                wick_ref = max(s.swing_high, swept_lvl) if swept_lvl > 0 else s.swing_high
                ict_candidates_short.append(
                    (
                        wick_ref + 0.25 * eff_atr,
                        f"Đặt trên râu quét thanh khoản BSL ({fmt(symbol, wick_ref)}) + đệm 0.25 ATR",
                    )
                )
            if bool(ict.get("has_bear_ob", False)) and float(ict.get("bear_ob_wick", 0.0) or 0.0) > 0:
                ob_w = float(ict["bear_ob_wick"])
                ict_candidates_short.append(
                    (
                        ob_w + 0.25 * eff_atr,
                        f"Đặt trên điểm mất hiệu lực Bearish Order Block ({fmt(symbol, ob_w)}) + đệm 0.25 ATR",
                    )
                )
            elif bool(ict.get("has_bear_fvg", False)) and float(ict.get("bear_fvg_creating_high", 0.0) or 0.0) > 0:
                cr_h = float(ict["bear_fvg_creating_high"])
                ict_candidates_short.append(
                    (
                        cr_h + 0.25 * eff_atr,
                        f"Đặt trên đỉnh nến tạo Bearish FVG ({fmt(symbol, cr_h)}) + đệm 0.25 ATR",
                    )
                )

            valid_ict_short = [
                (lvl, rsn)
                for lvl, rsn in ict_candidates_short
                if min_sl_dist <= (lvl - market_entry) <= max_sl_dist
            ]

            atr_sl = market_entry + (atr_mult * eff_atr)
            swing_sl = s.swing_high + (0.35 * eff_atr)
            st_sl = (s.st_line + 0.25 * eff_atr) if (s.st_dir == -1 and s.st_line > market_entry) else atr_sl
            structural_anchor = max(atr_sl, swing_sl)

            if valid_ict_short:
                raw_sl, sl_reason = min(valid_ict_short, key=lambda item: item[0])
            elif (structural_anchor - market_entry) <= max_sl_dist:
                raw_sl = structural_anchor
                sl_reason = f"Đặt trên đỉnh cấu trúc dài hạn ({fmt(symbol, s.swing_high)}) + đệm 0.35 ATR chống quét râu"
            elif s.st_dir == -1 and min_sl_dist <= (st_sl - market_entry) <= max_sl_dist:
                raw_sl = st_sl
                sl_reason = f"Đặt trên kháng cự xu hướng Supertrend ({fmt(symbol, s.st_line)})"
            else:
                raw_sl = market_entry + max(min_sl_dist, atr_mult * eff_atr)
                sl_reason = f"Đặt theo biên độ biến động dài hạn ({atr_mult:.1f}x ATR trên giá vào)"

            raw_sl = max(market_entry + min_sl_dist, min(market_entry + max_sl_dist, raw_sl))
            stop_loss = fmt(symbol, raw_sl)
            if stop_loss <= market_entry:
                stop_loss = _step_above(symbol, market_entry, min_sl_dist, fmt)

        sl_pct = (abs(s.current_price - stop_loss) / s.current_price) * 100.0 if s.current_price > 0 else 0.0
        return stop_loss, sl_pct, sl_reason

    def _build_take_profits(
        self,
        symbol: str,
        s: IndicatorSnapshot,
        side: str,
        sl_distance: float,
        market_entry: float,
        fmt: PriceFormatter,
    ) -> Dict[str, Any]:
        rr_tp1 = float(self.config.rr_tp1)
        rr_tp2 = float(self.config.rr_tp2_strong if s.adx_val >= 23.0 else self.config.rr_tp2_normal)
        rr_tp3 = float(self.config.rr_tp3_strong if s.adx_val >= 23.0 else self.config.rr_tp3_normal)

        min_tick = _infer_min_tick(symbol, market_entry, fmt)
        min_step = max(s.atr_val * 0.45, s.current_price * 0.0012, min_tick)
        ict = s.ict_snap if isinstance(s.ict_snap, dict) else {}
        dol_price = float(ict.get("dol_price", ict.get("dol_target", 0.0)) or 0.0)

        if side == "LONG":
            raw_tp1 = market_entry + sl_distance * rr_tp1
            raw_tp2 = market_entry + sl_distance * rr_tp2
            raw_tp3 = market_entry + sl_distance * rr_tp3

            if dol_price > market_entry and (1.6 * sl_distance) <= (dol_price - market_entry) <= (3.4 * sl_distance):
                if abs(dol_price - raw_tp2) <= abs(dol_price - raw_tp3):
                    raw_tp2 = 0.40 * raw_tp2 + 0.60 * dol_price
                else:
                    raw_tp3 = 0.40 * raw_tp3 + 0.60 * dol_price

            tp1_floor = fmt(symbol, max(market_entry, s.current_price) + min_step)
            tp1_price = max(fmt(symbol, raw_tp1), tp1_floor)
            if tp1_price <= market_entry:
                tp1_price = _step_above(symbol, market_entry, min_step, fmt)

            tp2_floor = fmt(symbol, tp1_price + min_step)
            tp2_price = max(fmt(symbol, raw_tp2), tp2_floor)
            if tp2_price <= tp1_price:
                tp2_price = _step_above(symbol, tp1_price, min_step, fmt)

            tp3_floor = fmt(symbol, tp2_price + min_step)
            tp3_price = max(fmt(symbol, raw_tp3), tp3_floor)
            if tp3_price <= tp2_price:
                tp3_price = _step_above(symbol, tp2_price, min_step, fmt)
        else:
            raw_tp1 = max(market_entry * 0.05, market_entry - sl_distance * rr_tp1)
            raw_tp2 = max(market_entry * 0.05, market_entry - sl_distance * rr_tp2)
            raw_tp3 = max(market_entry * 0.05, market_entry - sl_distance * rr_tp3)

            if 0.0 < dol_price < market_entry and (1.6 * sl_distance) <= (market_entry - dol_price) <= (3.4 * sl_distance):
                if abs(dol_price - raw_tp2) <= abs(dol_price - raw_tp3):
                    raw_tp2 = 0.40 * raw_tp2 + 0.60 * dol_price
                else:
                    raw_tp3 = 0.40 * raw_tp3 + 0.60 * dol_price

            tp1_ceil = fmt(symbol, max(market_entry * 0.05, min(market_entry, s.current_price) - min_step))
            tp1_price = min(fmt(symbol, raw_tp1), tp1_ceil)
            if tp1_price >= market_entry:
                tp1_price = _step_below(symbol, market_entry, min_step, fmt)

            tp2_ceil = fmt(symbol, max(market_entry * 0.02, tp1_price - min_step))
            tp2_price = min(fmt(symbol, raw_tp2), tp2_ceil)
            if tp2_price >= tp1_price:
                tp2_price = _step_below(symbol, tp1_price, min_step, fmt)

            tp3_ceil = fmt(symbol, max(market_entry * 0.01, tp2_price - min_step))
            tp3_price = min(fmt(symbol, raw_tp3), tp3_ceil)
            if tp3_price >= tp2_price:
                tp3_price = _step_below(symbol, tp2_price, min_step, fmt)

        denom = s.current_price if s.current_price > 0 else 1.0
        tp1_pct = round((abs(tp1_price - s.current_price) / denom) * 100.0, 2) if s.current_price > 0 else 0.0
        tp2_pct = round((abs(tp2_price - s.current_price) / denom) * 100.0, 2) if s.current_price > 0 else 0.0
        tp3_pct = round((abs(tp3_price - s.current_price) / denom) * 100.0, 2) if s.current_price > 0 else 0.0

        tp_strategy_guide = (
            f"① Chốt 40% tại TP1 ({tp1_price}, +{tp1_pct}%) và dời SL về Entry ({market_entry}) để bảo toàn vốn • "
            f"② Chốt 40% tại TP2 ({tp2_price}, +{tp2_pct}%, R:R 1:{rr_tp2}) • "
            f"③ Gồng 20% cuối tới TP3 ({tp3_price}, +{tp3_pct}%) hoặc trượt theo đường Supertrend ({fmt(symbol, s.st_line)})."
        )

        return {
            "tp1_price": tp1_price,
            "tp2_price": tp2_price,
            "tp3_price": tp3_price,
            "tp1_pct": tp1_pct,
            "tp2_pct": tp2_pct,
            "tp3_pct": tp3_pct,
            "rr_ratio": rr_tp2,
            "tp_strategy_guide": tp_strategy_guide,
        }

    def _build_position_sizing(
        self,
        symbol: str,
        current_price: float,
        sl_distance: float,
        tp1_price: float,
        tp2_price: float,
        tp3_price: float,
        usdt_balance: float,
        leverage: int,
        market_mode: str,
        format_amount: AmountFormatter,
        contract_size: float = 1.0,
        value_per_point: float = 0.0,
        margin_per_unit: float = 0.0,
    ) -> Dict[str, float]:
        c_size = float(contract_size) if (contract_size and contract_size > 0) else 1.0
        norm_sym = str(symbol or "").strip().upper()

        eff_value_per_point = float(value_per_point) if (value_per_point and value_per_point > 0) else 0.0
        if eff_value_per_point <= 0.0:
            if norm_sym.startswith("USD/") and norm_sym.endswith(_USD_BASE_FX_SUFFIXES) and current_price > 0:
                eff_value_per_point = c_size / current_price
            else:
                eff_value_per_point = c_size

        eff_margin_per_unit = float(margin_per_unit) if (margin_per_unit and margin_per_unit > 0) else 0.0
        if eff_margin_per_unit <= 0.0:
            if norm_sym.startswith("USD/") and c_size >= 1000.0:
                eff_margin_per_unit = c_size
            else:
                eff_margin_per_unit = c_size * current_price

        eff_leverage = max(1, int(leverage)) if market_mode == "FUTURES" else 1
        loss_per_unit_at_sl = sl_distance * eff_value_per_point
        if loss_per_unit_at_sl > 0 and eff_margin_per_unit > 0 and usdt_balance > 0 and current_price > 0:
            risk_usdt = usdt_balance * float(self.config.risk_per_trade)
            raw_amt = risk_usdt / loss_per_unit_at_sl
            max_amt = (usdt_balance * float(self.config.max_position_exposure) * eff_leverage) / eff_margin_per_unit
            suggested_amount = format_amount(symbol, min(raw_amt, max_amt))
        else:
            suggested_amount = 0.0

        margin_required = (suggested_amount * eff_margin_per_unit) / eff_leverage
        max_loss_usdt = suggested_amount * sl_distance * eff_value_per_point
        return {
            "suggested_amount": suggested_amount,
            "contract_size": c_size,
            "value_per_point": round(eff_value_per_point, 6),
            "margin_required": round(margin_required, 2),
            "max_loss_usdt": round(max_loss_usdt, 2),
            "expected_profit_tp1": round(suggested_amount * abs(tp1_price - current_price) * eff_value_per_point, 2),
            "expected_profit_tp2": round(suggested_amount * abs(tp2_price - current_price) * eff_value_per_point, 2),
            "expected_profit_tp3": round(suggested_amount * abs(tp3_price - current_price) * eff_value_per_point, 2),
        }
