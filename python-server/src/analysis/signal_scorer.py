from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

import numpy as np
import pandas as pd

from src.analysis.ict_analyzer import AuditedICTAnalyzer, PriceFormatter

_DOWNTREND_TOKENS = ("GIẢM", "BEAR", "DOWNTREND")


def is_downtrend_recommendation(rec: Dict[str, Any]) -> bool:
    """SSOT kiểm tra một khuyến nghị phân tích có đang nằm trong xu hướng giảm (Downtrend) hay không."""
    if not isinstance(rec, dict):
        return False
    if bool(rec.get("is_spot_downtrend", False)):
        return True
    trend_status = str(rec.get("trend_status", "")).upper()
    return any(tok in trend_status for tok in _DOWNTREND_TOKENS)


@dataclass(frozen=True)
class IndicatorSnapshot:
    """Ảnh chụp toàn bộ chỉ báo kỹ thuật 7 lớp tại nến mới nhất."""
    current_price: float
    ema21: float
    ema50: float
    ema200: float
    ema200_rising: bool
    rsi_curr: float
    rsi_prev: float
    stoch_k: float
    stoch_d: float
    macd_line: float
    macd_sig: float
    macd_hist: float
    macd_hist_prev: float
    atr_val: float
    adx_val: float
    plus_di: float
    minus_di: float
    st_dir: int
    st_line: float
    vwap_val: float
    rvol_val: float
    bb_width: float
    bb_pct_b: float
    swing_high: float
    swing_low: float
    macro_high: float
    macro_low: float
    fib_range: float
    ema200_falling: Optional[bool] = None
    ict_snap: Dict[str, Any] = field(default_factory=dict)


@dataclass(frozen=True)
class ScoredSignal:
    """Kết quả chấm điểm hợp lưu 7 lớp và phân loại trạng thái xu hướng vĩ mô."""
    recommended_side: str
    confluence_score: int
    win_probability: int
    signal_grade: str
    trend_status: str
    market_regime: str
    is_overextended: bool
    is_spot_downtrend: bool
    dist_ema21_atr: float
    reasons: List[str]


class QuantitativeSignalScorer:
    """
    Bộ chấm điểm hợp lưu định lượng 5 Trụ Cột Trực Giao (Tổng điểm tối đa chuẩn 100.0 pts — Zero Double-Counting):
    1. Trụ cột 1 — Cấu trúc Xu hướng (EMA 21/50/200 + Supertrend): tối đa 26.0 điểm
    2. Trụ cột 2 — Cường độ & Áp lực Xu hướng (DI+/DI- & ADX 14): tối đa 14.0 điểm
    3. Trụ cột 3 — Động lượng & Đảo chiều (MACD + RSI 14/StochRSI đối xứng 100%): tối đa 20.0 điểm
    4. Trụ cột 4 — Khối lượng Tổ chức & Định giá VWAP/RVOL: tối đa 14.0 điểm
    5. Trụ cột 5 — Cấu trúc ICT Kiểm Toán Lớp 8 (OTE/Zone + ATR FVG/OB + Sweep/MSS + Killzone): tối đa 26.0 điểm
    """

    @staticmethod
    def extract_snapshot(df: pd.DataFrame, current_price: float) -> IndicatorSnapshot:
        curr = df.iloc[-1]
        prev = df.iloc[-2] if len(df) >= 2 else curr
        lookback_df = df.tail(22)

        def _val(row: pd.Series, col: str, default: float) -> float:
            if col not in row.index:
                return default
            v = row[col]
            if pd.isna(v):
                return default
            f = float(v)
            return f if np.isfinite(f) else default

        ema21 = _val(curr, "ema_21", current_price)
        ema50 = _val(curr, "ema_50", current_price)
        ema200 = _val(curr, "ema_200", current_price)

        atr_raw = _val(curr, "atr", 0.0)
        atr_val = atr_raw if atr_raw > 0 else max(1e-12, current_price * 0.012)

        recent_bars = lookback_df.iloc[:-1] if len(lookback_df) > 3 else lookback_df
        macro_bars = df.tail(56).iloc[:-1] if len(df) > 10 else recent_bars
        swing_high = float(recent_bars["high"].max())
        swing_low = float(recent_bars["low"].min())
        macro_high = float(macro_bars["high"].max())
        macro_low = float(macro_bars["low"].min())
        if not np.isfinite(swing_high):
            swing_high = current_price + atr_val
        if not np.isfinite(swing_low):
            swing_low = max(1e-12, current_price - atr_val)
        if not np.isfinite(macro_high):
            macro_high = swing_high
        if not np.isfinite(macro_low):
            macro_low = swing_low
        fib_range = max(atr_val * 0.5, swing_high - swing_low)

        ref_idx = -min(len(df), 10)
        ema200_prev10 = (
            float(df.iloc[ref_idx]["ema_200"])
            if (len(df) >= 2 and "ema_200" in df.columns and pd.notna(df.iloc[ref_idx]["ema_200"]))
            else ema200
        )
        rvol_val = _val(curr, "rvol", 1.0)
        ict_snap = AuditedICTAnalyzer.analyze(
            df=df,
            current_price=current_price,
            atr_val=atr_val,
            rvol_val=rvol_val,
        )

        st_dir_raw = curr["supertrend_dir"] if "supertrend_dir" in curr.index else 1
        st_dir = int(st_dir_raw) if pd.notna(st_dir_raw) and np.isfinite(float(st_dir_raw)) else 1

        return IndicatorSnapshot(
            current_price=current_price,
            ema21=ema21,
            ema50=ema50,
            ema200=ema200,
            ema200_rising=(ema200 > ema200_prev10),
            rsi_curr=_val(curr, "rsi", 50.0),
            rsi_prev=_val(prev, "rsi", 50.0),
            stoch_k=_val(curr, "stoch_k", 50.0),
            stoch_d=_val(curr, "stoch_d", 50.0),
            macd_line=_val(curr, "macd_line", 0.0),
            macd_sig=_val(curr, "macd_signal", 0.0),
            macd_hist=_val(curr, "macd_hist", 0.0),
            macd_hist_prev=_val(prev, "macd_hist", 0.0),
            atr_val=atr_val,
            adx_val=_val(curr, "adx", 15.0),
            plus_di=_val(curr, "plus_di", 0.0),
            minus_di=_val(curr, "minus_di", 0.0),
            st_dir=st_dir,
            st_line=_val(curr, "supertrend_line", current_price),
            vwap_val=_val(curr, "vwap", current_price),
            rvol_val=rvol_val,
            bb_width=_val(curr, "bb_width", 4.0),
            bb_pct_b=_val(curr, "bb_pct_b", 0.5),
            swing_high=swing_high,
            swing_low=swing_low,
            macro_high=macro_high,
            macro_low=macro_low,
            fib_range=fib_range,
            ema200_falling=(ema200 < ema200_prev10),
            ict_snap=ict_snap,
        )

    def evaluate(
        self,
        snap: IndicatorSnapshot,
        symbol: str,
        market_mode: str,
        leverage: int,
        format_price: PriceFormatter,
    ) -> ScoredSignal:
        bull_pts, bear_pts = self._compute_directional_points(snap)

        if market_mode == "SPOT":
            recommended_side = "LONG"
            raw_score = bull_pts
        elif bull_pts >= bear_pts:
            recommended_side = "LONG"
            raw_score = bull_pts
        else:
            recommended_side = "SHORT"
            raw_score = bear_pts

        # Tug-of-War / Signal Conflict Guard: phạt các biểu đồ giằng co mâu thuẫn giữa Long và Short
        if abs(bull_pts - bear_pts) < 6.0:
            raw_score -= 6.0

        dist_ema21_atr = abs(snap.current_price - snap.ema21) / snap.atr_val if snap.atr_val > 0 else 0.0

        market_regime, regime_adj = self._classify_market_regime(snap)
        raw_score += regime_adj

        is_overextended = False
        is_spot_downtrend = False
        if recommended_side == "LONG":
            if snap.rsi_curr > 73.0 or snap.bb_pct_b > 0.98 or dist_ema21_atr > 2.4:
                is_overextended = True
                raw_score -= 9.0
            if market_mode == "SPOT" and (
                bear_pts > bull_pts + 8.0 or (snap.current_price < snap.ema50 < snap.ema200)
            ):
                is_spot_downtrend = True
                raw_score = min(raw_score, max(18.0, bull_pts - 10.0))
        else:
            if snap.rsi_curr < 27.0 or snap.bb_pct_b < 0.02 or dist_ema21_atr > 2.4:
                is_overextended = True
                raw_score -= 9.0

        score = int(round(max(15.0, min(98.0, raw_score))))
        win_probability = int(round(max(45.0, min(89.0, 42.0 + score * 0.48))))
        signal_grade = self._score_to_grade(score)
        trend_status = self._classify_trend_status(snap, bull_pts, bear_pts)
        reasons = self._build_reasons(snap, symbol, recommended_side, market_mode, leverage, format_price)

        return ScoredSignal(
            recommended_side=recommended_side,
            confluence_score=score,
            win_probability=win_probability,
            signal_grade=signal_grade,
            trend_status=trend_status,
            market_regime=market_regime,
            is_overextended=is_overextended,
            is_spot_downtrend=is_spot_downtrend,
            dist_ema21_atr=dist_ema21_atr,
            reasons=reasons,
        )

    @staticmethod
    def _compute_directional_points(s: IndicatorSnapshot) -> tuple[float, float]:
        bull_pts = 0.0
        bear_pts = 0.0
        price_eps = max(1e-18, abs(s.current_price) * 1e-12)
        macd_eps = max(1e-20, abs(s.current_price) * 1e-13)
        ema200_is_falling = (not s.ema200_rising) if s.ema200_falling is None else bool(s.ema200_falling)

        # ------------------------------------------------------------------
        # Pillar 1 — Structural Trend Alignment (max 26.0 pts: EMA 17 + ST 9)
        # ------------------------------------------------------------------
        if s.current_price > s.ema200 + price_eps:
            bull_pts += 7.0
        elif s.current_price < s.ema200 - price_eps:
            bear_pts += 7.0

        if s.ema50 > s.ema200 + price_eps:
            bull_pts += 4.0 + (2.0 if s.ema200_rising else 0.0)
        elif s.ema50 < s.ema200 - price_eps:
            bear_pts += 4.0 + (2.0 if ema200_is_falling else 0.0)

        if s.current_price > s.ema21 + price_eps and s.ema21 >= s.ema50 - price_eps:
            bull_pts += 4.0
        elif s.current_price < s.ema21 - price_eps and s.ema21 <= s.ema50 + price_eps:
            bear_pts += 4.0
        elif s.current_price > s.ema21 + price_eps:
            bull_pts += 2.0
        elif s.current_price < s.ema21 - price_eps:
            bear_pts += 2.0

        if abs(s.st_line - s.current_price) > price_eps:
            if s.st_dir == 1:
                bull_pts += 9.0
            else:
                bear_pts += 9.0

        # ------------------------------------------------------------------
        # Pillar 2 — Trend Strength & Directional Pressure (max 14.0 pts)
        # ------------------------------------------------------------------
        adx_bonus = 6.0 if s.adx_val >= 27.0 else (3.5 if s.adx_val >= 21.0 else 0.0)
        if s.plus_di > s.minus_di + 1e-9:
            bull_pts += 8.0 + adx_bonus
        elif s.minus_di > s.plus_di + 1e-9:
            bear_pts += 8.0 + adx_bonus

        # ------------------------------------------------------------------
        # Pillar 3 — Momentum & Mean-Reversion Timing (max 20.0 pts)
        # ------------------------------------------------------------------
        # 3a. MACD (max 10.0 pts)
        if s.macd_line > s.macd_sig + macd_eps:
            bull_pts += 6.0
        elif s.macd_line < s.macd_sig - macd_eps:
            bear_pts += 6.0

        if s.macd_hist > s.macd_hist_prev + macd_eps:
            bull_pts += 4.0
        elif s.macd_hist < s.macd_hist_prev - macd_eps:
            bear_pts += 4.0

        # 3b. RSI(14) & StochRSI (max 10.0 pts per side, 100% symmetric)
        bull_rsi = 0.0
        bear_rsi = 0.0

        if s.rsi_curr <= 34.0 and s.rsi_curr > s.rsi_prev and s.stoch_k > s.stoch_d:
            bull_rsi += 7.0
        elif (50.0 < s.rsi_curr <= 68.0 and s.rsi_curr >= s.rsi_prev) or (
            s.rsi_curr == 50.0 and s.rsi_curr > s.rsi_prev
        ):
            bull_rsi += 6.5
        elif 68.0 < s.rsi_curr <= 74.0 and s.rsi_curr >= s.rsi_prev:
            bull_rsi += 4.0

        if s.rsi_curr >= 66.0 and s.rsi_curr < s.rsi_prev and s.stoch_k < s.stoch_d:
            bear_rsi += 7.0
        elif (32.0 <= s.rsi_curr < 50.0 and s.rsi_curr <= s.rsi_prev) or (
            s.rsi_curr == 50.0 and s.rsi_curr < s.rsi_prev
        ):
            bear_rsi += 6.5
        elif 26.0 <= s.rsi_curr < 32.0 and s.rsi_curr <= s.rsi_prev:
            bear_rsi += 4.0

        if s.stoch_k > s.stoch_d and s.stoch_k < 82.0:
            bull_rsi += 3.0
        elif s.stoch_k < s.stoch_d and s.stoch_k > 18.0:
            bear_rsi += 3.0

        bull_pts += min(10.0, bull_rsi)
        bear_pts += min(10.0, bear_rsi)

        # ------------------------------------------------------------------
        # Pillar 4 — Institutional Volume & VWAP Value (max 14.0 pts)
        # ------------------------------------------------------------------
        if s.rvol_val >= 1.35:
            rvol_adj = 7.0
        elif s.rvol_val >= 1.0:
            rvol_adj = 4.5
        elif s.rvol_val >= 0.75:
            rvol_adj = 1.5
        elif s.rvol_val < 0.60:
            rvol_adj = -2.5
        else:
            rvol_adj = 0.0

        if s.current_price > s.vwap_val + price_eps:
            bull_pts = max(0.0, bull_pts + 7.0 + rvol_adj)
        elif s.current_price < s.vwap_val - price_eps:
            bear_pts = max(0.0, bear_pts + 7.0 + rvol_adj)
        elif rvol_adj < 0.0:
            bull_pts = max(0.0, bull_pts + rvol_adj)
            bear_pts = max(0.0, bear_pts + rvol_adj)

        # ------------------------------------------------------------------
        # Pillar 5 — Audited ICT Smart Money Layer 8 (max 26.0 pts + Veto)
        # ------------------------------------------------------------------
        ict = s.ict_snap if isinstance(s.ict_snap, dict) else {}
        if ict:
            price_zone = str(ict.get("price_zone", ""))
            raw_dp = ict.get("dealing_range_pct")
            dealing_pct = float(raw_dp) if raw_dp is not None else 50.0
            in_bull_ote = bool(ict.get("in_bull_ote", False))
            in_bear_ote = bool(ict.get("in_bear_ote", False))

            # 5a. Dealing Range Discount/Premium & OTE (max 8.0 pts + Wrong-Zone Penalty)
            if in_bull_ote:
                bull_pts += 8.0
            elif price_zone == "DISCOUNT" or dealing_pct <= 45.0:
                bull_pts += 5.0
            elif dealing_pct >= 82.0 and s.rvol_val < 1.5:
                bull_pts = max(0.0, bull_pts - 6.0)

            if in_bear_ote:
                bear_pts += 8.0
            elif price_zone == "PREMIUM" or dealing_pct >= 55.0:
                bear_pts += 5.0
            elif dealing_pct <= 18.0 and s.rvol_val < 1.5:
                bear_pts = max(0.0, bear_pts - 6.0)

            # 5b. Independent ATR-Proximity FVG & Order Block Check (max 7.0 pts)
            atr = max(1e-12, s.atr_val)
            p = s.current_price

            has_bull_fvg = bool(ict.get("has_bull_fvg", False))
            bull_fvg_low = float(ict.get("bull_fvg_low", 0.0) or 0.0)
            bull_fvg_high = float(ict.get("bull_fvg_high", 0.0) or 0.0)
            fvg_act_bull = (
                has_bull_fvg
                and bull_fvg_high > 0.0
                and (bull_fvg_low - 0.35 * atr) <= p <= (bull_fvg_high + 2.5 * atr)
            )
            fvg_test_bull = fvg_act_bull and (p <= bull_fvg_high + 0.8 * atr)

            has_bull_ob = bool(ict.get("has_bull_ob", False))
            bull_ob_low = float(ict.get("bull_ob_low", 0.0) or 0.0)
            bull_ob_high = float(ict.get("bull_ob_high", 0.0) or 0.0)
            ob_act_bull = (
                has_bull_ob
                and bull_ob_high > 0.0
                and (bull_ob_low - 0.35 * atr) <= p <= (bull_ob_high + 2.5 * atr)
            )
            ob_test_bull = ob_act_bull and (p <= bull_ob_high + 0.8 * atr)

            bull_pd_pts = 0.0
            if fvg_test_bull or ob_test_bull:
                bull_pd_pts += 4.0
            elif fvg_act_bull or ob_act_bull:
                bull_pd_pts += 2.5
            if fvg_act_bull and ob_act_bull:
                bull_pd_pts += 3.0
            bull_pts += min(7.0, bull_pd_pts)

            has_bear_fvg = bool(ict.get("has_bear_fvg", False))
            bear_fvg_low = float(ict.get("bear_fvg_low", 0.0) or 0.0)
            bear_fvg_high = float(ict.get("bear_fvg_high", 0.0) or 0.0)
            fvg_act_bear = (
                has_bear_fvg
                and bear_fvg_high > 0.0
                and (bear_fvg_low - 2.5 * atr) <= p <= (bear_fvg_high + 0.35 * atr)
            )
            fvg_test_bear = fvg_act_bear and (p >= bear_fvg_low - 0.8 * atr)

            has_bear_ob = bool(ict.get("has_bear_ob", False))
            bear_ob_low = float(ict.get("bear_ob_low", 0.0) or 0.0)
            bear_ob_high = float(ict.get("bear_ob_high", 0.0) or 0.0)
            ob_act_bear = (
                has_bear_ob
                and bear_ob_high > 0.0
                and (bear_ob_low - 2.5 * atr) <= p <= (bear_ob_high + 0.35 * atr)
            )
            ob_test_bear = ob_act_bear and (p >= bear_ob_low - 0.8 * atr)

            bear_pd_pts = 0.0
            if fvg_test_bear or ob_test_bear:
                bear_pd_pts += 4.0
            elif fvg_act_bear or ob_act_bear:
                bear_pd_pts += 2.5
            if fvg_act_bear and ob_act_bear:
                bear_pd_pts += 3.0
            bear_pts += min(7.0, bear_pd_pts)

            # 5c. Liquidity Sweep + MSS / Displacement (max 8.0 pts, Trap Veto -7.0 pts)
            liq_event = str(ict.get("liquidity_event", "NONE"))
            mss_bull = bool(ict.get("mss_bullish", False))
            mss_bear = bool(ict.get("mss_bearish", False))
            if liq_event == "SSL_SWEEP" and (mss_bull or has_bull_fvg):
                bull_pts += 8.0
                bear_pts = max(0.0, bear_pts - 7.0)
            elif liq_event == "SSL_SWEEP" or mss_bull:
                bull_pts += 3.5

            if liq_event == "BSL_SWEEP" and (mss_bear or has_bear_fvg):
                bear_pts += 8.0
                bull_pts = max(0.0, bull_pts - 7.0)
            elif liq_event == "BSL_SWEEP" or mss_bear:
                bear_pts += 3.5

            # 5d. Killzone / Macro / NY Lunch Timing (max +3.0 / -3.0 pts)
            is_macro = bool(ict.get("is_macro_window", False))
            is_kz = bool(ict.get("is_killzone_active", False))
            is_lunch = bool(ict.get("is_ny_lunch", False))
            time_bonus = 3.0 if is_macro else (2.0 if is_kz else 0.0)
            if time_bonus > 0.0:
                if bull_pts > bear_pts:
                    bull_pts += time_bonus
                elif bear_pts > bull_pts:
                    bear_pts += time_bonus
            if is_lunch:
                bull_pts = max(0.0, bull_pts - 3.0)
                bear_pts = max(0.0, bear_pts - 3.0)

        return bull_pts, bear_pts

    @staticmethod
    def _classify_market_regime(s: IndicatorSnapshot) -> tuple[str, float]:
        if s.adx_val >= 27.0:
            return f"SÓNG DÀI HẠN RẤT MẠNH (ADX {s.adx_val:.1f})", 0.0
        if s.adx_val >= 21.0:
            return f"XU HƯỚNG DÀI HẠN RÕ RÀNG (ADX {s.adx_val:.1f})", 0.0
        if s.bb_width < 2.5:
            return f"TÍCH LŨY NÉN CHẶT CHỜ BÙNG NỔ SÓNG LỚN (BB {s.bb_width:.1f}%)", 0.0
        if s.adx_val < 18.0:
            return f"SIDEWAYS / NHIỄU BIÊN ĐỘ RỘNG (ADX {s.adx_val:.1f})", -5.0
        return f"CHUYỂN GIAO XU HƯỚNG (ADX {s.adx_val:.1f})", 0.0

    @staticmethod
    def _score_to_grade(score: int) -> str:
        if score >= 78:
            return "A+"
        if score >= 66:
            return "A"
        if score >= 55:
            return "B"
        return "C"

    @staticmethod
    def _classify_trend_status(s: IndicatorSnapshot, bull_pts: float, bear_pts: float) -> str:
        if abs(bull_pts - bear_pts) < 6.0:
            return "CHUYỂN GIAO / TÍCH LŨY DÀI HẠN (SIDEWAYS)"
        if bull_pts >= 62.0 and s.current_price > s.ema50 >= s.ema200:
            return "UPTREND DÀI HẠN MẠNH (MACRO BULL)"
        if bull_pts > bear_pts and s.current_price > s.ema200:
            return "XU HƯỚNG TĂNG DÀI HẠN (BULLISH)"
        if bear_pts >= 62.0 and s.current_price < s.ema50 <= s.ema200:
            return "DOWNTREND DÀI HẠN MẠNH (MACRO BEAR)"
        if bear_pts > bull_pts and s.current_price < s.ema200:
            return "XU HƯỚNG GIẢM DÀI HẠN (BEARISH)"
        return "CHUYỂN GIAO / TÍCH LŨY DÀI HẠN (SIDEWAYS)"

    @staticmethod
    def _build_reasons(
        s: IndicatorSnapshot,
        symbol: str,
        side: str,
        market_mode: str,
        leverage: int,
        fmt: PriceFormatter,
    ) -> List[str]:
        reasons: List[str] = []
        mode_tag = (
            "GIAO NGAY (SPOT - MUA NẮM GIỮ 1X)"
            if market_mode == "SPOT"
            else f"TƯƠNG LAI (FUTURES - ĐÒN BẨY {max(1, leverage)}X)"
        )

        if side == "LONG":
            if s.current_price > s.ema21 >= s.ema50 > s.ema200:
                reasons.append(
                    f"[{mode_tag}] Cấu trúc Dài Hạn Tăng Chuẩn: Giá > EMA21 ({fmt(symbol, s.ema21)}) > "
                    f"EMA50 ({fmt(symbol, s.ema50)}) > EMA200 ({fmt(symbol, s.ema200)})."
                )
            elif s.current_price > s.ema200:
                reasons.append(
                    f"[{mode_tag}] Xu hướng vĩ mô giữ vững trên trục EMA200 ({fmt(symbol, s.ema200)}), "
                    f"hỗ trợ gom hàng tại EMA50 ({fmt(symbol, s.ema50)})."
                )
            else:
                reasons.append(
                    f"[{mode_tag}] Giá đang nằm dưới trục dài hạn EMA200 ({fmt(symbol, s.ema200)}); "
                    f"kháng cự trung hạn tại EMA50 ({fmt(symbol, s.ema50)})."
                )

            st_text = "XANH (Thuận sóng Tăng)" if s.st_dir == 1 else "ĐỎ (Chưa xác nhận đảo chiều tăng)"
            reasons.append(
                f"Chỉ báo Sóng Dài Hạn: Supertrend {st_text} ({fmt(symbol, s.st_line)}) | "
                f"Độ mạnh ADX: {s.adx_val:.1f} (+DI {s.plus_di:.1f} vs -DI {s.minus_di:.1f})."
            )

            macd_desc = (
                "Xung lực mua mở rộng"
                if (s.macd_hist > 0 and s.macd_hist >= s.macd_hist_prev)
                else ("Đang tạo đáy phục hồi" if s.macd_hist > s.macd_hist_prev else "Tích lũy")
            )
            reasons.append(
                f"Động lượng: MACD ({macd_desc}) | RSI(14): {s.rsi_curr:.1f} | "
                f"StochRSI: K={s.stoch_k:.0f}/D={s.stoch_d:.0f}."
            )

            vwap_rel = (
                "trên VWAP (Dòng tiền lớn gom mua)"
                if s.current_price >= s.vwap_val
                else "dưới VWAP (Chờ vượt VWAP hoặc canh nhịp rũ)"
            )
            reasons.append(
                f"Cấu trúc Đỉnh/Đáy 55 phiên: Đáy vĩ mô {fmt(symbol, s.macro_low)} - "
                f"Đỉnh {fmt(symbol, s.macro_high)} | Giá {vwap_rel} ({fmt(symbol, s.vwap_val)})."
            )
        else:
            if s.current_price < s.ema21 <= s.ema50 < s.ema200:
                reasons.append(
                    f"[{mode_tag}] Cấu trúc Dài Hạn Giảm Mạnh (Death Cross): Giá < EMA21 ({fmt(symbol, s.ema21)}) < "
                    f"EMA50 ({fmt(symbol, s.ema50)}) < EMA200 ({fmt(symbol, s.ema200)})."
                )
            elif s.current_price < s.ema200:
                reasons.append(
                    f"[{mode_tag}] Xu hướng vĩ mô nằm dưới trục EMA200 ({fmt(symbol, s.ema200)}), "
                    f"kháng cự động đè giá tại EMA50 ({fmt(symbol, s.ema50)})."
                )
            else:
                reasons.append(
                    f"[{mode_tag}] Suy yếu cấu trúc từ đỉnh {fmt(symbol, s.swing_high)}, "
                    f"hướng về kiểm định lại EMA50 ({fmt(symbol, s.ema50)})."
                )

            st_text = "ĐỎ (Thuận sóng Giảm)" if s.st_dir == -1 else "XANH (Chưa gãy hẳn hỗ trợ)"
            reasons.append(
                f"Chỉ báo Sóng Dài Hạn: Supertrend {st_text} ({fmt(symbol, s.st_line)}) | "
                f"Độ mạnh ADX: {s.adx_val:.1f} (-DI {s.minus_di:.1f} vs +DI {s.plus_di:.1f})."
            )

            macd_desc = (
                "Áp lực Bán mở rộng"
                if (s.macd_hist < 0 and s.macd_hist <= s.macd_hist_prev)
                else ("Đà tăng suy kiệt" if s.macd_hist < s.macd_hist_prev else "Giằng co")
            )
            reasons.append(
                f"Động lượng: MACD ({macd_desc}) | RSI(14): {s.rsi_curr:.1f} | "
                f"StochRSI: K={s.stoch_k:.0f}/D={s.stoch_d:.0f}."
            )

            vwap_rel = (
                "dưới VWAP (Phe Bán kiểm soát xu hướng)"
                if s.current_price <= s.vwap_val
                else "trên VWAP (Canh nhịp hồi kỹ thuật để Short)"
            )
            reasons.append(
                f"Cấu trúc Đỉnh/Đáy 55 phiên: Đỉnh kháng cự {fmt(symbol, s.macro_high)} - "
                f"Đáy {fmt(symbol, s.macro_low)} | Giá {vwap_rel} ({fmt(symbol, s.vwap_val)})."
            )

        # Lớp 8: Thuyết minh cấu trúc ICT (Dealing Range, OTE, FVG, Order Block, Liquidity Sweep & DOL)
        ict_view = AuditedICTAnalyzer.format_for_plan(
            ict_raw=s.ict_snap if isinstance(s.ict_snap, dict) else {},
            symbol=symbol,
            side=side,
            current_price=s.current_price,
            atr_val=s.atr_val,
            swing_high=s.swing_high,
            swing_low=s.swing_low,
            fmt=fmt,
        )
        zone_lbl = ict_view["price_zone_label"]
        dr_pct = ict_view["dealing_range_pct"]
        eq_price = ict_view["equilibrium_50"]
        dol_type = ict_view["dol_type"]
        dol_target = ict_view["dol_target"]

        if side == "LONG":
            fvg_txt = (
                f"có Bullish FVG tại [{ict_view['fvg_bull_zone']}]"
                if ict_view["fvg_bull_zone"]
                else f"vùng OTE mua [{ict_view['ote_79']} ~ {ict_view['ote_62']}]"
            )
            ob_txt = (
                f" & Order Block đỡ tại {ict_view['active_ob_open']} (MT 50%: {ict_view['active_ob_mt']})"
                if ict_view["active_ob_open"] > 0
                else ""
            )
        else:
            fvg_txt = (
                f"có Bearish FVG tại [{ict_view['fvg_bear_zone']}]"
                if ict_view["fvg_bear_zone"]
                else f"vùng OTE bán [{ict_view['ote_62']} ~ {ict_view['ote_79']}]"
            )
            ob_txt = (
                f" & Order Block đè tại {ict_view['active_ob_open']} (MT 50%: {ict_view['active_ob_mt']})"
                if ict_view["active_ob_open"] > 0
                else ""
            )

        reasons.append(
            f"🏦 Cấu trúc ICT (Lớp 8): Giá đang ở vùng {zone_lbl} ({dr_pct:.0f}% Dealing Range, EQ {eq_price}), "
            f"{fvg_txt}{ob_txt} -> Mục tiêu hút thanh khoản (DOL): {dol_type} @ {dol_target}."
        )

        if ict_view["ict_2022_setup"] or ict_view["liquidity_event"] != "NONE" or ict_view["in_ote_zone"]:
            reasons.append(
                f"🎯 Dòng tiền Tổ chức ICT ({ict_view['setup_badge']}): {ict_view['liquidity_event_label']} | "
                f"MSS: {ict_view['mss_status']} | OTE 0.705: {ict_view['ote_705']} | Phiên: {ict_view['killzone_label']}."
            )

        return reasons
