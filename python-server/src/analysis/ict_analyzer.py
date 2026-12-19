from datetime import datetime, timedelta, timezone
from typing import Any, Callable, Dict, List, Optional, Tuple

import numpy as np
import pandas as pd


PriceFormatter = Callable[[str, float], float]


def _clamp(val: float, low: float, high: float) -> float:
    return max(low, min(high, val))


def _safe_float(val: Any, default: float = 0.0) -> float:
    try:
        if val is None or pd.isna(val):
            return default
        f = float(val)
        return f if np.isfinite(f) else default
    except (TypeError, ValueError):
        return default


def _round_level(val: float) -> float:
    f = _safe_float(val, 0.0)
    abs_f = abs(f)
    if abs_f == 0.0:
        return 0.0
    if abs_f < 0.0001:
        return round(f, 12)
    if abs_f < 0.01:
        return round(f, 10)
    return round(f, 6)


def _utc_to_ny_datetime(now_utc: Optional[datetime] = None) -> datetime:
    """
    Chuyển đổi giờ UTC sang giờ New York (America/New_York - EST/EDT) chuẩn xác
    mà không phụ thuộc vào gói tzdata ngoài trên Windows.
    Quy tắc DST Hoa Kỳ:
    - Bắt đầu EDT (UTC-4): Chủ nhật thứ 2 của tháng 3 lúc 02:00 giờ địa phương (07:00 UTC)
    - Kết thúc EDT về EST (UTC-5): Chủ nhật đầu tiên của tháng 11 lúc 02:00 giờ địa phương (06:00 UTC)
    """
    if now_utc is None:
        utc_dt = datetime.now(timezone.utc)
    elif now_utc.tzinfo is None:
        utc_dt = now_utc.replace(tzinfo=timezone.utc)
    else:
        utc_dt = now_utc.astimezone(timezone.utc)

    year = utc_dt.year
    # Chủ nhật thứ 2 của tháng 3
    march_1 = datetime(year, 3, 1, tzinfo=timezone.utc)
    days_to_first_sun_mar = (6 - march_1.weekday()) % 7
    second_sun_mar = march_1 + timedelta(days=days_to_first_sun_mar + 7)
    dst_start_utc = second_sun_mar.replace(hour=7, minute=0, second=0, microsecond=0)

    # Chủ nhật đầu tiên của tháng 11
    nov_1 = datetime(year, 11, 1, tzinfo=timezone.utc)
    days_to_first_sun_nov = (6 - nov_1.weekday()) % 7
    first_sun_nov = nov_1 + timedelta(days=days_to_first_sun_nov)
    dst_end_utc = first_sun_nov.replace(hour=6, minute=0, second=0, microsecond=0)

    is_edt = dst_start_utc <= utc_dt < dst_end_utc
    offset_hours = -4 if is_edt else -5
    ny_tz = timezone(timedelta(hours=offset_hours), name="EDT" if is_edt else "EST")
    return utc_dt.astimezone(ny_tz)


class ICTSnapshot(dict):
    """
    Ảnh chụp cấu trúc ICT (Inner Circle Trader) đã kiểm toán:
    Hỗ trợ đồng thời truy cập kiểu dict (`snap["price_zone"]`, `snap.get(...)`)
    và truy cập thuộc tính (`snap.price_zone`), tương thích 100% với JSON serialization.
    """

    def __getattr__(self, name: str) -> Any:
        try:
            return self[name]
        except KeyError as exc:
            raise AttributeError(f"'ICTSnapshot' object has no attribute '{name}'") from exc

    def __setattr__(self, name: str, value: Any) -> None:
        self[name] = value


class AuditedICTAnalyzer:
    """
    Bộ phân tích Định lượng ICT (Inner Circle Trader) Kiểm Toán (Lớp 8):
    1. Body-Anchored Dealing Range, Equilibrium (50% EQ) & OTE (0.62 - 0.705 - 0.79)
       cùng mục tiêu đối xứng Standard Deviation (SD -0.5 / -1.0).
    2. 3-Candle Fair Value Gap (Bullish BISI / Bearish SIBI) chưa lấp (Unmitigated)
       & mốc Invalidation của Creating Candle.
    3. Order Block đạt chuẩn Imbalance (2022 Rule: "Without the imbalance, there is no OB")
       với Open và 50% Mean Threshold (MT).
    4. Quét thanh khoản (BSL / SSL Liquidity Sweep), Market Structure Shift (MSS),
       Equal Highs/Lows (EQH/EQL) & Draw on Liquidity (DOL).
    5. New York Local Time Killzones, 5 Macro Windows (20 phút) & Cảnh báo NY Lunch Dead Zone.
    """

    @classmethod
    def analyze_time_windows(cls, now_utc: Optional[datetime] = None) -> Dict[str, Any]:
        ny_dt = _utc_to_ny_datetime(now_utc)
        mins = ny_dt.hour * 60 + ny_dt.minute
        tz_name = ny_dt.tzname() or "NY"
        time_str = f"{ny_dt.strftime('%H:%M')} {tz_name}"

        is_ny_lunch = (12 * 60) <= mins < (13 * 60 + 30)
        is_killzone_active = False

        if (2 * 60) <= mins < (5 * 60):
            killzone_label = f"London Open Killzone (02:00–05:00 NY | {time_str})"
            is_killzone_active = True
        elif (7 * 60) <= mins < (11 * 60):
            killzone_label = f"New York AM Killzone (07:00–11:00 NY | {time_str})"
            is_killzone_active = True
        elif is_ny_lunch:
            killzone_label = f"NY Lunch Dead Zone (12:00–13:30 NY — Hạn chế mở lệnh mới | {time_str})"
            is_killzone_active = False
        elif (13 * 60 + 30) <= mins < (16 * 60):
            killzone_label = f"New York PM Session (13:30–16:00 NY | {time_str})"
            is_killzone_active = True
        elif mins >= (20 * 60):
            killzone_label = f"Asia Range Session (20:00–00:00 NY | {time_str})"
            is_killzone_active = True
        else:
            killzone_label = f"Ngoài Giờ Killzone Chính ({time_str})"
            is_killzone_active = False

        # 5 khung giờ Macro chuẩn 20 phút của thuật toán ICT (New York Time)
        macro_windows: List[Tuple[int, int, str]] = [
            (0 * 60 + 50, 1 * 60 + 10, "London Pre-Open Macro (00:50–01:10 NY)"),
            (2 * 60 + 50, 3 * 60 + 10, "London Open Macro (02:50–03:10 NY)"),
            (9 * 60 + 50, 10 * 60 + 10, "NY AM Silver Bullet Macro (09:50–10:10 NY)"),
            (13 * 60 + 50, 14 * 60 + 10, "NY PM Afternoon Macro (13:50–14:10 NY)"),
            (14 * 60 + 50, 15 * 60 + 10, "NY PM Closing Macro (14:50–15:10 NY)"),
        ]
        is_macro_window = False
        macro_label = ""
        for start_m, end_m, label in macro_windows:
            if start_m <= mins <= end_m:
                is_macro_window = True
                macro_label = label
                break

        if is_macro_window and macro_label:
            killzone_label = f"{killzone_label} • [MACRO: {macro_label}]"

        return {
            "ny_time_str": time_str,
            "killzone_label": killzone_label,
            "is_killzone_active": bool(is_killzone_active),
            "is_macro_window": bool(is_macro_window),
            "macro_window_label": macro_label,
            "is_ny_lunch": bool(is_ny_lunch),
        }

    @classmethod
    def analyze(
        cls,
        df: pd.DataFrame,
        current_price: float = 0.0,
        atr_val: float = 0.0,
        rvol_val: float = 1.0,
        now_utc: Optional[datetime] = None,
    ) -> ICTSnapshot:
        time_info = cls.analyze_time_windows(now_utc)

        if df is None or df.empty:
            p = _safe_float(current_price, 0.0)
            return cls._empty_snapshot(p, _safe_float(atr_val, max(1e-12, p * 0.012)), time_info)

        closes_s = (
            df["close"].astype(float).replace([np.inf, -np.inf], np.nan).ffill().bfill().fillna(1.0)
        )
        opens_s = df["open"].astype(float).replace([np.inf, -np.inf], np.nan).fillna(closes_s)
        highs_s = (
            df["high"]
            .astype(float)
            .replace([np.inf, -np.inf], np.nan)
            .fillna(np.maximum(opens_s, closes_s))
        )
        lows_s = (
            df["low"]
            .astype(float)
            .replace([np.inf, -np.inf], np.nan)
            .fillna(np.minimum(opens_s, closes_s))
        )

        opens = opens_s.to_numpy().copy()
        highs = np.maximum.reduce([highs_s.to_numpy(), opens, closes_s.to_numpy()]).copy()
        lows = np.minimum.reduce([lows_s.to_numpy(), opens, closes_s.to_numpy()]).copy()
        closes = closes_s.to_numpy().copy()
        n = len(df)

        p = _safe_float(current_price, 0.0)
        if p <= 0:
            p = _safe_float(closes[-1], 1.0)
        if p > 0 and n > 0:
            closes[-1] = p
            if p > highs[-1]:
                highs[-1] = p
            if p < lows[-1]:
                lows[-1] = p

        atr = _safe_float(atr_val, 0.0)
        if atr <= 0:
            if "atr" in df.columns:
                atr = _safe_float(df["atr"].iloc[-1], 0.0)
            if atr <= 0:
                tail_ranges = highs[-min(n, 14):] - lows[-min(n, 14):]
                mean_r = float(np.nanmean(tail_ranges)) if len(tail_ranges) > 0 else 0.0
                atr = mean_r if (np.isfinite(mean_r) and mean_r > 0) else max(1e-12, p * 0.012)

        rvol = _safe_float(rvol_val, 1.0)
        if rvol == 1.0 and "rvol" in df.columns:
            rvol = _safe_float(df["rvol"].iloc[-1], 1.0)

        # ------------------------------------------------------------------
        # 1. Body-Anchored Dealing Range, Equilibrium (50% EQ) & OTE
        # ------------------------------------------------------------------
        dr_lookback = min(n, 32)
        recent_opens = opens[-dr_lookback:]
        recent_closes = closes[-dr_lookback:]
        recent_highs = highs[-dr_lookback:]
        recent_lows = lows[-dr_lookback:]

        recent_body_high = np.maximum(recent_opens, recent_closes)
        recent_body_low = np.minimum(recent_opens, recent_closes)

        swing_high = float(np.nanmax(recent_highs))
        swing_low = float(np.nanmin(recent_lows))

        dealing_high_body = float(np.nanmax(recent_body_high))
        dealing_low_body = float(np.nanmin(recent_body_low))
        if (dealing_high_body - dealing_low_body) <= 1e-12:
            dealing_high_body = swing_high
            dealing_low_body = swing_low
        if (dealing_high_body - dealing_low_body) <= 1e-12:
            dealing_high_body = p + atr
            dealing_low_body = max(1e-12, p - atr)

        leg_span = max(1e-12, dealing_high_body - dealing_low_body)
        equilibrium_50 = (dealing_high_body + dealing_low_body) / 2.0
        dealing_range_pct = round(
            _clamp(((p - dealing_low_body) / leg_span) * 100.0, 0.0, 100.0),
            1,
        )

        if dealing_range_pct <= 45.0:
            price_zone = "DISCOUNT"
            price_zone_label = "Chiết Khấu (Discount)"
        elif dealing_range_pct >= 55.0:
            price_zone = "PREMIUM"
            price_zone_label = "Vùng Đắt (Premium)"
        else:
            price_zone = "EQUILIBRIUM"
            price_zone_label = "Cân Bằng (EQ 50%)"

        # Bullish retracement OTE (Discount zone: 0.62 - 0.705 - 0.79 retracement from high to low)
        bull_ote_62 = dealing_high_body - 0.62 * leg_span
        bull_ote_705 = dealing_high_body - 0.705 * leg_span
        bull_ote_79 = dealing_high_body - 0.79 * leg_span
        ote_tol = 0.15 * atr
        in_bull_ote = bool((bull_ote_79 - ote_tol) <= p <= (bull_ote_62 + ote_tol))

        # Bearish retracement OTE (Premium zone: 0.62 - 0.705 - 0.79 retracement from low to high)
        bear_ote_62 = dealing_low_body + 0.62 * leg_span
        bear_ote_705 = dealing_low_body + 0.705 * leg_span
        bear_ote_79 = dealing_low_body + 0.79 * leg_span
        in_bear_ote = bool((bear_ote_62 - ote_tol) <= p <= (bear_ote_79 + ote_tol))

        # Standard Deviation / Symmetrical Projection targets
        bull_sd_target_1 = dealing_high_body + 0.50 * leg_span
        bull_sd_target_2 = dealing_high_body + 1.00 * leg_span
        bear_sd_target_1 = max(p * 0.05, dealing_low_body - 0.50 * leg_span)
        bear_sd_target_2 = max(p * 0.05, dealing_low_body - 1.00 * leg_span)

        # ------------------------------------------------------------------
        # 2 & 3. Audited 3-Candle FVG (Confirmed Closed Candles) & Order Block
        # ------------------------------------------------------------------
        bull_fvgs: List[Dict[str, float]] = []
        bear_fvgs: List[Dict[str, float]] = []

        start_idx = max(1, n - 35)
        fvg_end = (n - 2) if n >= 4 else (n - 1)
        for i in range(start_idx, fvg_end):
            # Bullish FVG: low[i+1] > high[i-1] (candle i+1 is confirmed closed when n >= 4)
            if lows[i + 1] > highs[i - 1]:
                gap_low = float(highs[i - 1])
                gap_high = float(lows[i + 1])
                subsequent_lows = lows[i + 2:] if (i + 2) < n else np.array([], dtype=float)
                unfilled = True if len(subsequent_lows) == 0 else bool(float(np.min(subsequent_lows)) > gap_low)
                if unfilled:
                    creating_low = float(min(lows[i - 1], lows[i]))
                    ob_info = cls._find_bullish_ob(opens, highs, lows, closes, i, atr)
                    bull_fvgs.append({
                        "index": float(i),
                        "gap_low": gap_low,
                        "gap_high": gap_high,
                        "creating_low": creating_low,
                        "ob_low": ob_info["ob_low"],
                        "ob_high": ob_info["ob_high"],
                        "ob_mt": ob_info["ob_mt"],
                        "ob_wick": ob_info["ob_wick"],
                    })

            # Bearish FVG: high[i+1] < low[i-1] (candle i+1 is confirmed closed when n >= 4)
            if highs[i + 1] < lows[i - 1]:
                gap_low = float(highs[i + 1])
                gap_high = float(lows[i - 1])
                subsequent_highs = highs[i + 2:] if (i + 2) < n else np.array([], dtype=float)
                unfilled = True if len(subsequent_highs) == 0 else bool(float(np.max(subsequent_highs)) < gap_high)
                if unfilled:
                    creating_high = float(max(highs[i - 1], highs[i]))
                    ob_info = cls._find_bearish_ob(opens, highs, lows, closes, i, atr)
                    bear_fvgs.append({
                        "index": float(i),
                        "gap_low": gap_low,
                        "gap_high": gap_high,
                        "creating_high": creating_high,
                        "ob_low": ob_info["ob_low"],
                        "ob_high": ob_info["ob_high"],
                        "ob_mt": ob_info["ob_mt"],
                        "ob_wick": ob_info["ob_wick"],
                    })

        active_bull_fvg = cls._select_nearest_fvg(bull_fvgs, p, atr, is_bull=True)
        active_bear_fvg = cls._select_nearest_fvg(bear_fvgs, p, atr, is_bull=False)

        has_bull_fvg = active_bull_fvg is not None
        bull_fvg_low = float(active_bull_fvg["gap_low"]) if active_bull_fvg else 0.0
        bull_fvg_high = float(active_bull_fvg["gap_high"]) if active_bull_fvg else 0.0
        bull_fvg_creating_low = float(active_bull_fvg["creating_low"]) if active_bull_fvg else 0.0

        has_bull_ob = active_bull_fvg is not None and active_bull_fvg["ob_high"] > 0
        bull_ob_low = float(active_bull_fvg["ob_low"]) if active_bull_fvg else 0.0
        bull_ob_high = float(active_bull_fvg["ob_high"]) if active_bull_fvg else 0.0
        bull_ob_mt = float(active_bull_fvg["ob_mt"]) if active_bull_fvg else 0.0
        bull_ob_wick = float(active_bull_fvg["ob_wick"]) if active_bull_fvg else 0.0

        has_bear_fvg = active_bear_fvg is not None
        bear_fvg_low = float(active_bear_fvg["gap_low"]) if active_bear_fvg else 0.0
        bear_fvg_high = float(active_bear_fvg["gap_high"]) if active_bear_fvg else 0.0
        bear_fvg_creating_high = float(active_bear_fvg["creating_high"]) if active_bear_fvg else 0.0

        has_bear_ob = active_bear_fvg is not None and active_bear_fvg["ob_high"] > 0
        bear_ob_low = float(active_bear_fvg["ob_low"]) if active_bear_fvg else 0.0
        bear_ob_high = float(active_bear_fvg["ob_high"]) if active_bear_fvg else 0.0
        bear_ob_mt = float(active_bear_fvg["ob_mt"]) if active_bear_fvg else 0.0
        bear_ob_wick = float(active_bear_fvg["ob_wick"]) if active_bear_fvg else 0.0

        # ------------------------------------------------------------------
        # 4. Audited Liquidity Sweep (BSL / SSL), MSS & Draw on Liquidity
        # ------------------------------------------------------------------
        ssl_sweep, swept_ssl_level = cls._detect_ssl_sweep(lows, p)
        bsl_sweep, swept_bsl_level = cls._detect_bsl_sweep(highs, p)

        mss_bullish, mss_bearish = cls._detect_mss(opens, highs, lows, closes, atr, rvol, df)

        if ssl_sweep and not bsl_sweep:
            liquidity_event = "SSL_SWEEP"
            liquidity_event_label = "Quét Thanh Khoản Đáy (SSL Sweep / Turtle Soup Long)"
        elif bsl_sweep and not ssl_sweep:
            liquidity_event = "BSL_SWEEP"
            liquidity_event_label = "Quét Thanh Khoản Đỉnh (BSL Sweep / Turtle Soup Short)"
        elif ssl_sweep and bsl_sweep:
            if mss_bullish and not mss_bearish:
                liquidity_event = "SSL_SWEEP"
                liquidity_event_label = "Quét Thanh Khoản Đáy (SSL Sweep / Turtle Soup Long)"
            elif mss_bearish and not mss_bullish:
                liquidity_event = "BSL_SWEEP"
                liquidity_event_label = "Quét Thanh Khoản Đỉnh (BSL Sweep / Turtle Soup Short)"
            elif p < equilibrium_50 or (p == equilibrium_50 and closes[-1] >= opens[-1]):
                liquidity_event = "SSL_SWEEP"
                liquidity_event_label = "Quét Thanh Khoản Đáy (SSL Sweep / Turtle Soup Long)"
            else:
                liquidity_event = "BSL_SWEEP"
                liquidity_event_label = "Quét Thanh Khoản Đỉnh (BSL Sweep / Turtle Soup Short)"
        else:
            liquidity_event = "NONE"
            liquidity_event_label = "Chưa Quét Thanh Khoản Biên (No Sweep)"

        if liquidity_event == "SSL_SWEEP" and mss_bullish:
            mss_status = "MSS_BULLISH"
        elif liquidity_event == "BSL_SWEEP" and mss_bearish:
            mss_status = "MSS_BEARISH"
        elif mss_bullish and not mss_bearish:
            mss_status = "MSS_BULLISH"
        elif mss_bearish and not mss_bullish:
            mss_status = "MSS_BEARISH"
        elif mss_bullish and mss_bearish:
            mss_status = "MSS_BULLISH" if closes[-1] >= opens[-1] else "MSS_BEARISH"
        else:
            mss_status = "NONE"

        bull_2022_setup = bool(liquidity_event == "SSL_SWEEP" and (mss_bullish or has_bull_fvg))
        bear_2022_setup = bool(liquidity_event == "BSL_SWEEP" and (mss_bearish or has_bear_fvg))
        ict_2022_setup = bool(bull_2022_setup or bear_2022_setup)

        # Equal Highs (EQH) / Equal Lows (EQL) within 0.35 * ATR
        eq_tol = 0.35 * atr
        non_flat_range = (swing_high - swing_low) > 1e-12
        has_equal_highs = (
            cls._has_clustered_extrema(recent_highs, swing_high, eq_tol, is_high=True)
            if non_flat_range
            else False
        )
        has_equal_lows = (
            cls._has_clustered_extrema(recent_lows, swing_low, eq_tol, is_high=False)
            if non_flat_range
            else False
        )
        equal_highs_pool = swing_high if swing_high > p + 0.05 * atr else max(swing_high, bull_sd_target_1)
        equal_lows_pool = swing_low if (0 < swing_low < p - 0.05 * atr) else min(swing_low, bear_sd_target_1)
        if equal_lows_pool <= 0:
            equal_lows_pool = bear_sd_target_1

        # Default directional view based on structure/zone
        prefer_bull = bool(
            bull_2022_setup
            or (not bear_2022_setup and (price_zone == "DISCOUNT" or (p <= equilibrium_50 and has_bull_fvg)))
        )

        if prefer_bull:
            ote_62, ote_705, ote_79 = bull_ote_62, bull_ote_705, bull_ote_79
            in_ote_zone = in_bull_ote
            dol_target = equal_highs_pool
            dol_side = "BSL"
            dol_type = "BSL (Equal Highs Pool)" if has_equal_highs else "BSL (Đỉnh Thanh Khoản)"
            sd_target_1, sd_target_2 = bull_sd_target_1, bull_sd_target_2
            active_fvg_type = "BULLISH" if has_bull_fvg else ("BEARISH" if has_bear_fvg else "NONE")
            active_fvg_edge = bull_fvg_high if has_bull_fvg else (bear_fvg_low if has_bear_fvg else 0.0)
            active_ob_open = bull_ob_high if has_bull_ob else (bear_ob_low if has_bear_ob else 0.0)
            active_ob_mt = bull_ob_mt if has_bull_ob else (bear_ob_mt if has_bear_ob else 0.0)
        else:
            ote_62, ote_705, ote_79 = bear_ote_62, bear_ote_705, bear_ote_79
            in_ote_zone = in_bear_ote
            dol_target = equal_lows_pool
            dol_side = "SSL"
            dol_type = "SSL (Equal Lows Pool)" if has_equal_lows else "SSL (Đáy Thanh Khoản)"
            sd_target_1, sd_target_2 = bear_sd_target_1, bear_sd_target_2
            active_fvg_type = "BEARISH" if has_bear_fvg else ("BULLISH" if has_bull_fvg else "NONE")
            active_fvg_edge = bear_fvg_low if has_bear_fvg else (bull_fvg_high if has_bull_fvg else 0.0)
            active_ob_open = bear_ob_low if has_bear_ob else (bull_ob_high if has_bull_ob else 0.0)
            active_ob_mt = bear_ob_mt if has_bear_ob else (bull_ob_mt if has_bull_ob else 0.0)

        fvg_bull_zone = f"{bull_fvg_low:.5g} ~ {bull_fvg_high:.5g}" if has_bull_fvg else ""
        fvg_bear_zone = f"{bear_fvg_low:.5g} ~ {bear_fvg_high:.5g}" if has_bear_fvg else ""
        ob_bull_zone = f"{bull_ob_low:.5g} ~ {bull_ob_high:.5g}" if has_bull_ob else ""
        ob_bear_zone = f"{bear_ob_low:.5g} ~ {bear_ob_high:.5g}" if has_bear_ob else ""

        setup_badge = cls._build_setup_badge(
            ict_2022_setup=ict_2022_setup,
            bull_2022=bull_2022_setup,
            in_ote_zone=in_ote_zone,
            price_zone=price_zone,
            has_bull_fvg=has_bull_fvg,
            has_bear_fvg=has_bear_fvg,
            liquidity_event=liquidity_event,
            dealing_range_pct=dealing_range_pct,
        )

        summary_vi = cls._build_summary_vi(
            price_zone_label=price_zone_label,
            dealing_range_pct=dealing_range_pct,
            eq_str=f"{equilibrium_50:.5g}",
            fvg_bull_zone=fvg_bull_zone,
            fvg_bear_zone=fvg_bear_zone,
            ob_bull_zone=ob_bull_zone,
            ob_bear_zone=ob_bear_zone,
            liquidity_event=liquidity_event,
            liquidity_event_label=liquidity_event_label,
            mss_status=mss_status,
            ict_2022_setup=ict_2022_setup,
            dol_type=dol_type,
            dol_str=f"{dol_target:.5g}",
            killzone_label=time_info["killzone_label"],
        )

        return ICTSnapshot({
            "price_zone": price_zone,
            "price_zone_label": price_zone_label,
            "dealing_range_low": _round_level(dealing_low_body),
            "dealing_range_high": _round_level(dealing_high_body),
            "equilibrium_50": _round_level(equilibrium_50),
            "dealing_range_pct": dealing_range_pct,
            "ote_62": _round_level(ote_62),
            "ote_705": _round_level(ote_705),
            "ote_79": _round_level(ote_79),
            "in_ote_zone": bool(in_ote_zone),
            "bull_ote_62": _round_level(bull_ote_62),
            "bull_ote_705": _round_level(bull_ote_705),
            "bull_ote_79": _round_level(bull_ote_79),
            "in_bull_ote": bool(in_bull_ote),
            "bear_ote_62": _round_level(bear_ote_62),
            "bear_ote_705": _round_level(bear_ote_705),
            "bear_ote_79": _round_level(bear_ote_79),
            "in_bear_ote": bool(in_bear_ote),
            "fvg_bull_zone": fvg_bull_zone,
            "fvg_bear_zone": fvg_bear_zone,
            "active_fvg_type": active_fvg_type,
            "active_fvg_edge": _round_level(active_fvg_edge),
            "has_bull_fvg": bool(has_bull_fvg),
            "bull_fvg_low": _round_level(bull_fvg_low),
            "bull_fvg_high": _round_level(bull_fvg_high),
            "bull_fvg_creating_low": _round_level(bull_fvg_creating_low),
            "has_bear_fvg": bool(has_bear_fvg),
            "bear_fvg_low": _round_level(bear_fvg_low),
            "bear_fvg_high": _round_level(bear_fvg_high),
            "bear_fvg_creating_high": _round_level(bear_fvg_creating_high),
            "ob_bull_zone": ob_bull_zone,
            "ob_bear_zone": ob_bear_zone,
            "active_ob_open": _round_level(active_ob_open),
            "active_ob_mt": _round_level(active_ob_mt),
            "has_bull_ob": bool(has_bull_ob),
            "bull_ob_low": _round_level(bull_ob_low),
            "bull_ob_high": _round_level(bull_ob_high),
            "bull_ob_mt": _round_level(bull_ob_mt),
            "bull_ob_wick": _round_level(bull_ob_wick),
            "has_bear_ob": bool(has_bear_ob),
            "bear_ob_low": _round_level(bear_ob_low),
            "bear_ob_high": _round_level(bear_ob_high),
            "bear_ob_mt": _round_level(bear_ob_mt),
            "bear_ob_wick": _round_level(bear_ob_wick),
            "liquidity_event": liquidity_event,
            "liquidity_event_label": liquidity_event_label,
            "swept_ssl_level": _round_level(swept_ssl_level),
            "swept_bsl_level": _round_level(swept_bsl_level),
            "mss_status": mss_status,
            "mss_bullish": bool(mss_bullish),
            "mss_bearish": bool(mss_bearish),
            "ict_2022_setup": bool(ict_2022_setup),
            "bull_2022_setup": bool(bull_2022_setup),
            "bear_2022_setup": bool(bear_2022_setup),
            "dol_price": _round_level(dol_target),
            "dol_side": dol_side,
            "dol_target": _round_level(dol_target),
            "dol_type": dol_type,
            "equal_highs_pool": _round_level(equal_highs_pool),
            "equal_lows_pool": _round_level(equal_lows_pool),
            "has_equal_highs": bool(has_equal_highs),
            "has_equal_lows": bool(has_equal_lows),
            "sd_target_1": _round_level(sd_target_1),
            "sd_target_2": _round_level(sd_target_2),
            "bull_sd_target_1": _round_level(bull_sd_target_1),
            "bull_sd_target_2": _round_level(bull_sd_target_2),
            "bear_sd_target_1": _round_level(bear_sd_target_1),
            "bear_sd_target_2": _round_level(bear_sd_target_2),
            "killzone_label": time_info["killzone_label"],
            "is_killzone_active": bool(time_info["is_killzone_active"]),
            "is_macro_window": bool(time_info["is_macro_window"]),
            "is_ny_lunch": bool(time_info["is_ny_lunch"]),
            "setup_badge": setup_badge,
            "summary_vi": summary_vi,
        })

    @classmethod
    def format_for_plan(
        cls,
        ict_raw: Optional[Dict[str, Any]],
        symbol: str,
        side: str,
        current_price: float,
        atr_val: float,
        swing_high: float,
        swing_low: float,
        fmt: PriceFormatter,
    ) -> Dict[str, Any]:
        """
        Chuẩn hóa và định dạng toàn bộ 28+ trường ICT theo chiều giao dịch (`LONG` / `SHORT`)
        và `format_price` của cặp tài sản để nhúng vào `TradePlanBuilder.build_plan(...)`.
        """
        if not ict_raw or not isinstance(ict_raw, dict) or "price_zone" not in ict_raw:
            time_info = cls.analyze_time_windows()
            low_b = min(swing_low, current_price) if swing_low > 0 else max(1e-12, current_price - atr_val)
            high_b = max(swing_high, current_price) if swing_high > 0 else (current_price + atr_val)
            if (high_b - low_b) <= 1e-12:
                low_b = max(1e-12, current_price - atr_val)
                high_b = current_price + atr_val
            span = max(1e-12, high_b - low_b)
            eq_50 = (high_b + low_b) / 2.0
            pct = round(_clamp(((current_price - low_b) / span) * 100.0, 0.0, 100.0), 1)
            if pct <= 45.0:
                p_zone, p_label = "DISCOUNT", "Chiết Khấu (Discount)"
            elif pct >= 55.0:
                p_zone, p_label = "PREMIUM", "Vùng Đắt (Premium)"
            else:
                p_zone, p_label = "EQUILIBRIUM", "Cân Bằng (EQ 50%)"

            ict_raw = {
                "price_zone": p_zone,
                "price_zone_label": p_label,
                "dealing_range_low": low_b,
                "dealing_range_high": high_b,
                "equilibrium_50": eq_50,
                "dealing_range_pct": pct,
                "bull_ote_62": high_b - 0.62 * span,
                "bull_ote_705": high_b - 0.705 * span,
                "bull_ote_79": high_b - 0.79 * span,
                "in_bull_ote": bool((high_b - 0.79 * span) <= current_price <= (high_b - 0.62 * span)),
                "bear_ote_62": low_b + 0.62 * span,
                "bear_ote_705": low_b + 0.705 * span,
                "bear_ote_79": low_b + 0.79 * span,
                "in_bear_ote": bool((low_b + 0.62 * span) <= current_price <= (low_b + 0.79 * span)),
                "has_bull_fvg": False,
                "bull_fvg_low": 0.0,
                "bull_fvg_high": 0.0,
                "has_bear_fvg": False,
                "bear_fvg_low": 0.0,
                "bear_fvg_high": 0.0,
                "has_bull_ob": False,
                "bull_ob_low": 0.0,
                "bull_ob_high": 0.0,
                "bull_ob_mt": 0.0,
                "has_bear_ob": False,
                "bear_ob_low": 0.0,
                "bear_ob_high": 0.0,
                "bear_ob_mt": 0.0,
                "liquidity_event": "NONE",
                "liquidity_event_label": "Chưa Quét Thanh Khoản Biên (No Sweep)",
                "mss_status": "NONE",
                "ict_2022_setup": False,
                "bull_2022_setup": False,
                "bear_2022_setup": False,
                "equal_highs_pool": high_b,
                "equal_lows_pool": low_b,
                "has_equal_highs": False,
                "has_equal_lows": False,
                "bull_sd_target_1": high_b + 0.50 * span,
                "bull_sd_target_2": high_b + 1.00 * span,
                "bear_sd_target_1": max(current_price * 0.05, low_b - 0.50 * span),
                "bear_sd_target_2": max(current_price * 0.05, low_b - 1.00 * span),
                "killzone_label": time_info["killzone_label"],
                "is_killzone_active": time_info["is_killzone_active"],
                "is_macro_window": time_info["is_macro_window"],
                "is_ny_lunch": time_info["is_ny_lunch"],
            }

        is_long = str(side).upper() == "LONG"
        dr_low = fmt(symbol, _safe_float(ict_raw.get("dealing_range_low"), swing_low))
        dr_high = fmt(symbol, _safe_float(ict_raw.get("dealing_range_high"), swing_high))
        eq_50 = fmt(symbol, _safe_float(ict_raw.get("equilibrium_50"), current_price))
        dr_pct = round(_safe_float(ict_raw.get("dealing_range_pct"), 50.0), 1)
        price_zone = str(ict_raw.get("price_zone") or "EQUILIBRIUM")
        price_zone_label = str(ict_raw.get("price_zone_label") or "Cân Bằng (EQ 50%)")

        if is_long:
            ote_62 = fmt(symbol, _safe_float(ict_raw.get("bull_ote_62", ict_raw.get("ote_62")), current_price))
            ote_705 = fmt(symbol, _safe_float(ict_raw.get("bull_ote_705", ict_raw.get("ote_705")), current_price))
            ote_79 = fmt(symbol, _safe_float(ict_raw.get("bull_ote_79", ict_raw.get("ote_79")), current_price))
            in_ote = bool(ict_raw.get("in_bull_ote", ict_raw.get("in_ote_zone", False)))
            dol_target = fmt(
                symbol,
                _safe_float(ict_raw.get("equal_highs_pool", ict_raw.get("dol_target")), swing_high),
            )
            dol_type = (
                "BSL (Equal Highs Pool)"
                if bool(ict_raw.get("has_equal_highs", False))
                else "BSL (Đỉnh Thanh Khoản)"
            )
            sd_1 = fmt(symbol, _safe_float(ict_raw.get("bull_sd_target_1", ict_raw.get("sd_target_1")), swing_high))
            sd_2 = fmt(symbol, _safe_float(ict_raw.get("bull_sd_target_2", ict_raw.get("sd_target_2")), swing_high))
        else:
            ote_62 = fmt(symbol, _safe_float(ict_raw.get("bear_ote_62", ict_raw.get("ote_62")), current_price))
            ote_705 = fmt(symbol, _safe_float(ict_raw.get("bear_ote_705", ict_raw.get("ote_705")), current_price))
            ote_79 = fmt(symbol, _safe_float(ict_raw.get("bear_ote_79", ict_raw.get("ote_79")), current_price))
            in_ote = bool(ict_raw.get("in_bear_ote", ict_raw.get("in_ote_zone", False)))
            dol_target = fmt(
                symbol,
                _safe_float(ict_raw.get("equal_lows_pool", ict_raw.get("dol_target")), swing_low),
            )
            dol_type = (
                "SSL (Equal Lows Pool)"
                if bool(ict_raw.get("has_equal_lows", False))
                else "SSL (Đáy Thanh Khoản)"
            )
            sd_1 = fmt(symbol, _safe_float(ict_raw.get("bear_sd_target_1", ict_raw.get("sd_target_1")), swing_low))
            sd_2 = fmt(symbol, _safe_float(ict_raw.get("bear_sd_target_2", ict_raw.get("sd_target_2")), swing_low))

        has_bull_fvg = bool(ict_raw.get("has_bull_fvg", False))
        has_bear_fvg = bool(ict_raw.get("has_bear_fvg", False))
        bull_fvg_low = fmt(symbol, _safe_float(ict_raw.get("bull_fvg_low"), 0.0)) if has_bull_fvg else 0.0
        bull_fvg_high = fmt(symbol, _safe_float(ict_raw.get("bull_fvg_high"), 0.0)) if has_bull_fvg else 0.0
        bear_fvg_low = fmt(symbol, _safe_float(ict_raw.get("bear_fvg_low"), 0.0)) if has_bear_fvg else 0.0
        bear_fvg_high = fmt(symbol, _safe_float(ict_raw.get("bear_fvg_high"), 0.0)) if has_bear_fvg else 0.0

        fvg_bull_zone = f"{bull_fvg_low} ~ {bull_fvg_high}" if has_bull_fvg else ""
        fvg_bear_zone = f"{bear_fvg_low} ~ {bear_fvg_high}" if has_bear_fvg else ""

        has_bull_ob = bool(ict_raw.get("has_bull_ob", False))
        has_bear_ob = bool(ict_raw.get("has_bear_ob", False))
        bull_ob_low = fmt(symbol, _safe_float(ict_raw.get("bull_ob_low"), 0.0)) if has_bull_ob else 0.0
        bull_ob_high = fmt(symbol, _safe_float(ict_raw.get("bull_ob_high"), 0.0)) if has_bull_ob else 0.0
        bull_ob_mt = fmt(symbol, _safe_float(ict_raw.get("bull_ob_mt"), 0.0)) if has_bull_ob else 0.0
        bear_ob_low = fmt(symbol, _safe_float(ict_raw.get("bear_ob_low"), 0.0)) if has_bear_ob else 0.0
        bear_ob_high = fmt(symbol, _safe_float(ict_raw.get("bear_ob_high"), 0.0)) if has_bear_ob else 0.0
        bear_ob_mt = fmt(symbol, _safe_float(ict_raw.get("bear_ob_mt"), 0.0)) if has_bear_ob else 0.0

        ob_bull_zone = f"{bull_ob_low} ~ {bull_ob_high}" if has_bull_ob else ""
        ob_bear_zone = f"{bear_ob_low} ~ {bear_ob_high}" if has_bear_ob else ""

        if is_long:
            if has_bull_fvg:
                active_fvg_type = "BULLISH"
                active_fvg_edge = bull_fvg_high
            elif has_bear_fvg:
                active_fvg_type = "BEARISH"
                active_fvg_edge = bear_fvg_low
            else:
                active_fvg_type = "NONE"
                active_fvg_edge = 0.0

            if has_bull_ob:
                active_ob_open = bull_ob_high
                active_ob_mt = bull_ob_mt
            elif has_bear_ob:
                active_ob_open = bear_ob_low
                active_ob_mt = bear_ob_mt
            else:
                active_ob_open = 0.0
                active_ob_mt = 0.0
        else:
            if has_bear_fvg:
                active_fvg_type = "BEARISH"
                active_fvg_edge = bear_fvg_low
            elif has_bull_fvg:
                active_fvg_type = "BULLISH"
                active_fvg_edge = bull_fvg_high
            else:
                active_fvg_type = "NONE"
                active_fvg_edge = 0.0

            if has_bear_ob:
                active_ob_open = bear_ob_low
                active_ob_mt = bear_ob_mt
            elif has_bull_ob:
                active_ob_open = bull_ob_high
                active_ob_mt = bull_ob_mt
            else:
                active_ob_open = 0.0
                active_ob_mt = 0.0

        liquidity_event = str(ict_raw.get("liquidity_event") or "NONE")
        liquidity_event_label = str(
            ict_raw.get("liquidity_event_label") or "Chưa Quét Thanh Khoản Biên (No Sweep)"
        )
        mss_status = str(ict_raw.get("mss_status") or "NONE")
        ict_2022_setup = bool(ict_raw.get("ict_2022_setup", False))
        killzone_label = str(ict_raw.get("killzone_label") or "Ngoài Giờ Killzone Chính")
        is_killzone_active = bool(ict_raw.get("is_killzone_active", False))
        is_macro_window = bool(ict_raw.get("is_macro_window", False))
        is_ny_lunch = bool(ict_raw.get("is_ny_lunch", False))

        setup_badge = cls._build_setup_badge(
            ict_2022_setup=ict_2022_setup,
            bull_2022=bool(ict_raw.get("bull_2022_setup", is_long)),
            in_ote_zone=in_ote,
            price_zone=price_zone,
            has_bull_fvg=has_bull_fvg,
            has_bear_fvg=has_bear_fvg,
            liquidity_event=liquidity_event,
            dealing_range_pct=dr_pct,
        )

        summary_vi = cls._build_summary_vi(
            price_zone_label=price_zone_label,
            dealing_range_pct=dr_pct,
            eq_str=str(eq_50),
            fvg_bull_zone=fvg_bull_zone,
            fvg_bear_zone=fvg_bear_zone,
            ob_bull_zone=ob_bull_zone,
            ob_bear_zone=ob_bear_zone,
            liquidity_event=liquidity_event,
            liquidity_event_label=liquidity_event_label,
            mss_status=mss_status,
            ict_2022_setup=ict_2022_setup,
            dol_type=dol_type,
            dol_str=str(dol_target),
            killzone_label=killzone_label,
        )

        return {
            "price_zone": price_zone,
            "price_zone_label": price_zone_label,
            "dealing_range_low": dr_low,
            "dealing_range_high": dr_high,
            "equilibrium_50": eq_50,
            "dealing_range_pct": dr_pct,
            "ote_62": ote_62,
            "ote_705": ote_705,
            "ote_79": ote_79,
            "in_ote_zone": in_ote,
            "fvg_bull_zone": fvg_bull_zone,
            "fvg_bear_zone": fvg_bear_zone,
            "active_fvg_type": active_fvg_type,
            "active_fvg_edge": active_fvg_edge,
            "ob_bull_zone": ob_bull_zone,
            "ob_bear_zone": ob_bear_zone,
            "active_ob_open": active_ob_open,
            "active_ob_mt": active_ob_mt,
            "liquidity_event": liquidity_event,
            "liquidity_event_label": liquidity_event_label,
            "mss_status": mss_status,
            "ict_2022_setup": ict_2022_setup,
            "dol_price": dol_target,
            "dol_side": "BSL" if is_long else "SSL",
            "dol_target": dol_target,
            "dol_type": dol_type,
            "sd_target_1": sd_1,
            "sd_target_2": sd_2,
            "killzone_label": killzone_label,
            "is_killzone_active": is_killzone_active,
            "is_macro_window": is_macro_window,
            "is_ny_lunch": is_ny_lunch,
            "setup_badge": setup_badge,
            "summary_vi": summary_vi,
        }

    # ------------------------------------------------------------------
    # Internal Helper Methods
    # ------------------------------------------------------------------
    @staticmethod
    def _find_bullish_ob(
        opens: np.ndarray,
        highs: np.ndarray,
        lows: np.ndarray,
        closes: np.ndarray,
        fvg_mid_idx: int,
        atr: float = 0.0,
    ) -> Dict[str, float]:
        """
        Quy tắc ICT 2022: Order Block bắt buộc phải gắn liền với Imbalance (FVG).
        Tìm cây nến giảm (close < open) thấp nhất trong 1-3 nến trước nhịp tạo Bullish FVG.
        """
        candidates: List[int] = []
        for k in (fvg_mid_idx, fvg_mid_idx - 1, fvg_mid_idx - 2, fvg_mid_idx - 3):
            if 0 <= k < len(closes) and closes[k] < opens[k]:
                candidates.append(k)

        if candidates:
            best_k = min(candidates, key=lambda idx: float(lows[idx]))
            ob_low = float(closes[best_k])
            ob_high = float(opens[best_k])
            ob_mt = (ob_low + ob_high) / 2.0
            ob_wick = float(lows[best_k])
        else:
            fallback_k = max(0, fvg_mid_idx - 1)
            ob_low = float(min(opens[fallback_k], closes[fallback_k]))
            ob_high = float(max(opens[fallback_k], closes[fallback_k]))
            if (ob_high - ob_low) <= 1e-12:
                ob_low = float(lows[fallback_k])
                ob_high = float((lows[fallback_k] + highs[fallback_k]) / 2.0)
                if (ob_high - ob_low) <= 1e-12 and atr > 0:
                    ob_low = max(1e-12, ob_high - 0.15 * atr)
            ob_mt = (ob_low + ob_high) / 2.0
            ob_wick = float(lows[fallback_k])

        return {
            "ob_low": ob_low,
            "ob_high": ob_high,
            "ob_mt": ob_mt,
            "ob_wick": ob_wick,
        }

    @staticmethod
    def _find_bearish_ob(
        opens: np.ndarray,
        highs: np.ndarray,
        lows: np.ndarray,
        closes: np.ndarray,
        fvg_mid_idx: int,
        atr: float = 0.0,
    ) -> Dict[str, float]:
        """
        Tìm cây nến tăng (close > open) cao nhất trong 1-3 nến trước nhịp tạo Bearish FVG.
        """
        candidates: List[int] = []
        for k in (fvg_mid_idx, fvg_mid_idx - 1, fvg_mid_idx - 2, fvg_mid_idx - 3):
            if 0 <= k < len(closes) and closes[k] > opens[k]:
                candidates.append(k)

        if candidates:
            best_k = max(candidates, key=lambda idx: float(highs[idx]))
            ob_low = float(opens[best_k])
            ob_high = float(closes[best_k])
            ob_mt = (ob_low + ob_high) / 2.0
            ob_wick = float(highs[best_k])
        else:
            fallback_k = max(0, fvg_mid_idx - 1)
            ob_low = float(min(opens[fallback_k], closes[fallback_k]))
            ob_high = float(max(opens[fallback_k], closes[fallback_k]))
            if (ob_high - ob_low) <= 1e-12:
                ob_high = float(highs[fallback_k])
                ob_low = float((lows[fallback_k] + highs[fallback_k]) / 2.0)
                if (ob_high - ob_low) <= 1e-12 and atr > 0:
                    ob_high = ob_low + 0.15 * atr
            ob_mt = (ob_low + ob_high) / 2.0
            ob_wick = float(highs[fallback_k])

        return {
            "ob_low": ob_low,
            "ob_high": ob_high,
            "ob_mt": ob_mt,
            "ob_wick": ob_wick,
        }

    @staticmethod
    def _select_nearest_fvg(
        fvgs: List[Dict[str, float]],
        current_price: float,
        atr: float,
        is_bull: bool,
    ) -> Optional[Dict[str, float]]:
        if not fvgs:
            return None
        tol = 0.35 * atr if atr > 0 else current_price * 0.01
        if is_bull:
            aligned = [g for g in fvgs if g["gap_low"] <= current_price + tol]
            pool = aligned if aligned else fvgs
            return min(pool, key=lambda g: (abs(current_price - g["gap_high"]), -g["index"]))
        else:
            aligned = [g for g in fvgs if g["gap_high"] >= current_price - tol]
            pool = aligned if aligned else fvgs
            return min(pool, key=lambda g: (abs(g["gap_low"] - current_price), -g["index"]))

    @staticmethod
    def _detect_ssl_sweep(lows: np.ndarray, current_price: float) -> Tuple[bool, float]:
        """
        Phát hiện Sell-Side Liquidity Sweep (SSL_SWEEP):
        Trong 6-8 nến gần nhất, có nến chọc râu xuống dưới đáy Swing Low 15 nến trước đó
        và giá hiện tại đã rút chân đảo chiều lên lại trên đáy Swing Low đó.
        """
        n = len(lows)
        if n < 4:
            return False, 0.0

        scan_start = max(2, n - 8)
        for j in range(n - 1, scan_start - 1, -1):
            prior_start = max(0, j - 15)
            prior_slice = lows[prior_start:j]
            if len(prior_slice) == 0:
                continue
            prior_low = float(np.nanmin(prior_slice))
            if np.isfinite(prior_low) and float(lows[j]) < prior_low and current_price > prior_low:
                return True, prior_low
        return False, 0.0

    @staticmethod
    def _detect_bsl_sweep(highs: np.ndarray, current_price: float) -> Tuple[bool, float]:
        """
        Phát hiện Buy-Side Liquidity Sweep (BSL_SWEEP):
        Trong 6-8 nến gần nhất, có nến chọc râu vượt lên trên đỉnh Swing High 15 nến trước đó
        và giá hiện tại đã rút râu đảo chiều xuống lại dưới đỉnh Swing High đó.
        """
        n = len(highs)
        if n < 4:
            return False, 0.0

        scan_start = max(2, n - 8)
        for j in range(n - 1, scan_start - 1, -1):
            prior_start = max(0, j - 15)
            prior_slice = highs[prior_start:j]
            if len(prior_slice) == 0:
                continue
            prior_high = float(np.nanmax(prior_slice))
            if np.isfinite(prior_high) and float(highs[j]) > prior_high and current_price < prior_high:
                return True, prior_high
        return False, 0.0

    @staticmethod
    def _detect_mss(
        opens: np.ndarray,
        highs: np.ndarray,
        lows: np.ndarray,
        closes: np.ndarray,
        atr: float,
        rvol: float,
        df: pd.DataFrame,
    ) -> Tuple[bool, bool]:
        """
        Phát hiện Market Structure Shift (MSS) kèm xung lực Displacement chuẩn ICT:
        Bắt buộc thân nến ĐÓNG CỬA (close) phá vỡ vượt hẳn qua cấu trúc đỉnh/đáy 5 nến trước đó
        (không tính các pha chỉ chọc râu quay đầu vốn là Liquidity Sweep).
        """
        n = len(closes)
        if n < 4 or atr <= 0:
            return False, False

        rvol_arr = (
            df["rvol"].astype(float).to_numpy()
            if "rvol" in df.columns
            else np.full(n, rvol, dtype=float)
        )

        last_bull_idx = -1
        last_bear_idx = -1
        scan_start = max(2, n - 8)
        for j in range(scan_start, n):
            body = abs(float(closes[j] - opens[j]))
            bar_rvol = _safe_float(rvol_arr[j], rvol)
            energetic = (body >= 0.65 * atr) or (bar_rvol >= 1.15 and body >= 0.35 * atr)
            if not energetic:
                continue

            prior_highs = highs[max(0, j - 5):j]
            prior_lows = lows[max(0, j - 5):j]
            if len(prior_highs) == 0 or len(prior_lows) == 0:
                continue

            ref_high = float(np.nanmax(prior_highs))
            ref_low = float(np.nanmin(prior_lows))

            if closes[j] > opens[j] and closes[j] > ref_high:
                last_bull_idx = j
            if closes[j] < opens[j] and closes[j] < ref_low:
                last_bear_idx = j

        if last_bull_idx >= 0 and last_bear_idx >= 0:
            if last_bull_idx > last_bear_idx:
                return True, False
            if last_bear_idx > last_bull_idx:
                return False, True
        return (last_bull_idx >= 0), (last_bear_idx >= 0)

    @staticmethod
    def _has_clustered_extrema(
        arr: np.ndarray,
        target_level: float,
        tol: float,
        is_high: bool = True,
    ) -> bool:
        """Kiểm tra có từ 2 đỉnh/đáy không liền kề nhau hội tụ quanh target_level (EQH / EQL)."""
        if len(arr) < 3 or tol <= 0 or not np.isfinite(target_level):
            return False
        hits = [idx for idx, val in enumerate(arr) if np.isfinite(val) and abs(float(val) - target_level) <= tol]
        if len(hits) < 2 or (hits[-1] - hits[0]) < 2:
            return False
        between = arr[hits[0] : hits[-1] + 1]
        if is_high:
            return bool(float(np.nanmin(between)) < target_level - 0.20 * tol)
        return bool(float(np.nanmax(between)) > target_level + 0.20 * tol)

    @staticmethod
    def _build_setup_badge(
        ict_2022_setup: bool,
        bull_2022: bool,
        in_ote_zone: bool,
        price_zone: str,
        has_bull_fvg: bool,
        has_bear_fvg: bool,
        liquidity_event: str,
        dealing_range_pct: float,
    ) -> str:
        if ict_2022_setup:
            return "ICT 2022 Sweep+FVG (Bullish)" if bull_2022 else "ICT 2022 Sweep+FVG (Bearish)"
        if in_ote_zone and (has_bull_fvg or has_bear_fvg):
            return f"OTE {price_zone.title()} + FVG"
        if in_ote_zone:
            return f"OTE Optimal Zone (0.62–0.79 | {dealing_range_pct:.0f}%)"
        if price_zone == "DISCOUNT" and has_bull_fvg:
            return "Discount + Bullish FVG/OB"
        if price_zone == "PREMIUM" and has_bear_fvg:
            return "Premium + Bearish FVG/OB"
        if liquidity_event == "SSL_SWEEP":
            return "Turtle Soup SSL Sweep"
        if liquidity_event == "BSL_SWEEP":
            return "Turtle Soup BSL Sweep"
        return f"Dealing Range {price_zone.title()} ({dealing_range_pct:.0f}%)"

    @staticmethod
    def _build_summary_vi(
        price_zone_label: str,
        dealing_range_pct: float,
        eq_str: str,
        fvg_bull_zone: str,
        fvg_bear_zone: str,
        ob_bull_zone: str,
        ob_bear_zone: str,
        liquidity_event: str,
        liquidity_event_label: str,
        mss_status: str,
        ict_2022_setup: bool,
        dol_type: str,
        dol_str: str,
        killzone_label: str,
    ) -> str:
        parts: List[str] = [
            f"Giá đang ở vùng {price_zone_label} ({dealing_range_pct:.0f}% Dealing Range, EQ 50%: {eq_str})."
        ]
        pd_notes: List[str] = []
        if ict_2022_setup:
            pd_notes.append(f"Kích hoạt mô hình ICT 2022 ({liquidity_event_label} + {mss_status})")
        elif liquidity_event != "NONE":
            pd_notes.append(f"Phát hiện {liquidity_event_label}")

        if fvg_bull_zone:
            ob_txt = f" & Bullish OB [{ob_bull_zone}]" if ob_bull_zone else ""
            pd_notes.append(f"Bullish FVG [{fvg_bull_zone}]{ob_txt}")
        if fvg_bear_zone:
            ob_txt = f" & Bearish OB [{ob_bear_zone}]" if ob_bear_zone else ""
            pd_notes.append(f"Bearish FVG [{fvg_bear_zone}]{ob_txt}")

        if pd_notes:
            parts.append(" | ".join(pd_notes) + ".")

        parts.append(f"Mục tiêu hút thanh khoản (DOL): {dol_type} @ {dol_str} ({killzone_label}).")
        return " ".join(parts)

    @classmethod
    def _empty_snapshot(cls, current_price: float, atr_val: float, time_info: Dict[str, Any]) -> ICTSnapshot:
        low_b = max(1e-12, current_price - atr_val)
        high_b = current_price + atr_val
        eq_50 = (high_b + low_b) / 2.0
        span = max(1e-12, high_b - low_b)
        return ICTSnapshot({
            "price_zone": "EQUILIBRIUM",
            "price_zone_label": "Cân Bằng (EQ 50%)",
            "dealing_range_low": _round_level(low_b),
            "dealing_range_high": _round_level(high_b),
            "equilibrium_50": _round_level(eq_50),
            "dealing_range_pct": 50.0,
            "ote_62": _round_level(high_b - 0.62 * span),
            "ote_705": _round_level(high_b - 0.705 * span),
            "ote_79": _round_level(high_b - 0.79 * span),
            "in_ote_zone": False,
            "bull_ote_62": _round_level(high_b - 0.62 * span),
            "bull_ote_705": _round_level(high_b - 0.705 * span),
            "bull_ote_79": _round_level(high_b - 0.79 * span),
            "in_bull_ote": False,
            "bear_ote_62": _round_level(low_b + 0.62 * span),
            "bear_ote_705": _round_level(low_b + 0.705 * span),
            "bear_ote_79": _round_level(low_b + 0.79 * span),
            "in_bear_ote": False,
            "fvg_bull_zone": "",
            "fvg_bear_zone": "",
            "active_fvg_type": "NONE",
            "active_fvg_edge": 0.0,
            "has_bull_fvg": False,
            "bull_fvg_low": 0.0,
            "bull_fvg_high": 0.0,
            "bull_fvg_creating_low": 0.0,
            "has_bear_fvg": False,
            "bear_fvg_low": 0.0,
            "bear_fvg_high": 0.0,
            "bear_fvg_creating_high": 0.0,
            "ob_bull_zone": "",
            "ob_bear_zone": "",
            "active_ob_open": 0.0,
            "active_ob_mt": 0.0,
            "has_bull_ob": False,
            "bull_ob_low": 0.0,
            "bull_ob_high": 0.0,
            "bull_ob_mt": 0.0,
            "bull_ob_wick": 0.0,
            "has_bear_ob": False,
            "bear_ob_low": 0.0,
            "bear_ob_high": 0.0,
            "bear_ob_mt": 0.0,
            "bear_ob_wick": 0.0,
            "liquidity_event": "NONE",
            "liquidity_event_label": "Chưa Quét Thanh Khoản Biên (No Sweep)",
            "swept_ssl_level": 0.0,
            "swept_bsl_level": 0.0,
            "mss_status": "NONE",
            "mss_bullish": False,
            "mss_bearish": False,
            "ict_2022_setup": False,
            "bull_2022_setup": False,
            "bear_2022_setup": False,
            "dol_price": _round_level(high_b),
            "dol_side": "BSL",
            "dol_target": _round_level(high_b),
            "dol_type": "BSL (Đỉnh Thanh Khoản)",
            "equal_highs_pool": _round_level(high_b),
            "equal_lows_pool": _round_level(low_b),
            "has_equal_highs": False,
            "has_equal_lows": False,
            "sd_target_1": _round_level(high_b + 0.5 * span),
            "sd_target_2": _round_level(high_b + 1.0 * span),
            "bull_sd_target_1": _round_level(high_b + 0.5 * span),
            "bull_sd_target_2": _round_level(high_b + 1.0 * span),
            "bear_sd_target_1": _round_level(max(current_price * 0.05, low_b - 0.5 * span)),
            "bear_sd_target_2": _round_level(max(current_price * 0.05, low_b - 1.0 * span)),
            "killzone_label": time_info["killzone_label"],
            "is_killzone_active": bool(time_info["is_killzone_active"]),
            "is_macro_window": bool(time_info["is_macro_window"]),
            "is_ny_lunch": bool(time_info["is_ny_lunch"]),
            "setup_badge": "Dealing Range Equilibrium (50%)",
            "summary_vi": "Chưa đủ dữ liệu nến để phân tích cấu trúc ICT.",
        })
