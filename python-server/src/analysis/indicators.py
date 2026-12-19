from typing import Dict

import numpy as np
import pandas as pd


class IndicatorCalculator:
    """
    Bộ tính toán Chỉ báo Kỹ thuật Định lượng Đa tầng (Institutional-Grade Technical Indicators):
    - Xu hướng (Trend): EMA 21 / 50 / 200, Supertrend (10, 3.0), ADX(14) + DI+/DI-, VWAP(24)
    - Động lượng (Momentum): RSI(14), Stochastic RSI(14, 3, 3), MACD(12, 26, 9) Histogram & Slope
    - Biến động & Cấu trúc (Volatility & Structure): ATR(14), Bollinger Bands(20, 2.0), RVOL(20)
    """

    @staticmethod
    def _clean_series(series: pd.Series, default: float = 0.0) -> pd.Series:
        return (
            series.astype(float)
            .replace([np.inf, -np.inf], np.nan)
            .ffill()
            .bfill()
            .fillna(default)
        )

    @staticmethod
    def ema(series: pd.Series, length: int) -> pd.Series:
        clean = IndicatorCalculator._clean_series(series)
        return clean.ewm(span=max(1, int(length)), adjust=False).mean()

    @staticmethod
    def rsi(series: pd.Series, length: int = 14) -> pd.Series:
        clean = IndicatorCalculator._clean_series(series)
        delta = clean.diff()
        gain = delta.clip(lower=0.0)
        loss = -delta.clip(upper=0.0)

        avg_gain = gain.ewm(alpha=1.0 / length, min_periods=length, adjust=False).mean()
        avg_loss = loss.ewm(alpha=1.0 / length, min_periods=length, adjust=False).mean()

        denom = avg_gain + avg_loss
        rsi_arr = np.where(
            avg_gain.isna() | avg_loss.isna() | (denom <= 1e-24),
            50.0,
            100.0 * (avg_gain / denom.where(denom > 1e-24, np.nan)),
        )
        return (
            pd.Series(rsi_arr, index=series.index, dtype=float)
            .replace([np.inf, -np.inf], np.nan)
            .fillna(50.0)
            .clip(0.0, 100.0)
        )

    @staticmethod
    def stoch_rsi(series: pd.Series, length: int = 14, smooth_k: int = 3, smooth_d: int = 3) -> Dict[str, pd.Series]:
        rsi_val = IndicatorCalculator.rsi(series, length)
        min_rsi = rsi_val.rolling(window=length, min_periods=1).min()
        max_rsi = rsi_val.rolling(window=length, min_periods=1).max()
        span = max_rsi - min_rsi
        raw_k = pd.Series(
            np.where(span <= 1e-12, 50.0, ((rsi_val - min_rsi) / span.where(span > 1e-12, np.nan)) * 100.0),
            index=series.index,
            dtype=float,
        ).replace([np.inf, -np.inf], np.nan).fillna(50.0).clip(0.0, 100.0)
        k = raw_k.rolling(window=smooth_k, min_periods=1).mean().fillna(50.0)
        d = k.rolling(window=smooth_d, min_periods=1).mean().fillna(50.0)
        return {"stoch_k": k, "stoch_d": d}

    @staticmethod
    def macd(series: pd.Series, fast: int = 12, slow: int = 26, signal: int = 9) -> Dict[str, pd.Series]:
        ema_fast = IndicatorCalculator.ema(series, fast)
        ema_slow = IndicatorCalculator.ema(series, slow)
        macd_line = ema_fast - ema_slow
        signal_line = IndicatorCalculator.ema(macd_line, signal)
        hist = macd_line - signal_line
        return {
            "macd_line": macd_line,
            "macd_signal": signal_line,
            "macd_hist": hist,
        }

    @staticmethod
    def atr(df: pd.DataFrame, length: int = 14) -> pd.Series:
        high = IndicatorCalculator._clean_series(df["high"])
        low = IndicatorCalculator._clean_series(df["low"])
        close = IndicatorCalculator._clean_series(df["close"])
        prev_close = close.shift(1)
        tr1 = (high - low).abs()
        tr2 = (high - prev_close).abs()
        tr3 = (low - prev_close).abs()

        true_range = pd.concat([tr1, tr2, tr3], axis=1).max(axis=1).fillna(0.0)
        atr_ewm = true_range.ewm(alpha=1.0 / length, min_periods=length, adjust=False).mean()
        fallback_tr = true_range.expanding(min_periods=1).mean()
        return (
            atr_ewm.bfill()
            .fillna(fallback_tr)
            .replace([np.inf, -np.inf], np.nan)
            .fillna(0.0)
        )

    @staticmethod
    def bollinger_bands(series: pd.Series, length: int = 20, std_dev: float = 2.0) -> Dict[str, pd.Series]:
        clean = IndicatorCalculator._clean_series(series)
        mid_raw = clean.rolling(window=length, min_periods=5).mean()
        std_raw = clean.rolling(window=length, min_periods=5).std(ddof=0)
        mid = mid_raw.bfill().fillna(clean.expanding(min_periods=1).mean()).fillna(clean)
        std = std_raw.bfill().fillna(clean.expanding(min_periods=1).std(ddof=0)).fillna(0.0)
        upper = mid + std_dev * std
        lower = mid - std_dev * std
        band_span = upper - lower
        flat_eps = np.maximum(1e-18, mid.abs() * 1e-10)
        band_width = pd.Series(
            np.where(
                (mid.abs() <= 1e-18) | (band_span <= flat_eps),
                0.0,
                (band_span / mid.where(mid.abs() > 1e-18, np.nan)) * 100.0,
            ),
            index=series.index,
            dtype=float,
        ).replace([np.inf, -np.inf], np.nan).fillna(0.0)
        pct_b = pd.Series(
            np.where(band_span <= flat_eps, 0.5, (clean - lower) / band_span.where(band_span > flat_eps, np.nan)),
            index=series.index,
            dtype=float,
        ).replace([np.inf, -np.inf], np.nan).fillna(0.5)
        return {
            "bb_upper": upper,
            "bb_mid": mid,
            "bb_lower": lower,
            "bb_width": band_width,
            "bb_pct_b": pct_b,
        }

    @staticmethod
    def adx(df: pd.DataFrame, length: int = 14) -> Dict[str, pd.Series]:
        """Tính chỉ báo cường độ xu hướng ADX(14) cùng +DI và -DI theo chuẩn Wilder."""
        high = IndicatorCalculator._clean_series(df["high"])
        low = IndicatorCalculator._clean_series(df["low"])
        up_move = high.diff()
        down_move = -low.diff()

        plus_dm = np.where((up_move > down_move) & (up_move > 0), up_move, 0.0)
        minus_dm = np.where((down_move > up_move) & (down_move > 0), down_move, 0.0)

        eff_min = length if len(df) >= length else max(1, len(df))
        atr_raw = IndicatorCalculator.atr(df, length)
        atr_safe = atr_raw.where(atr_raw > 1e-20, np.nan)

        plus_dm_ewm = pd.Series(plus_dm, index=df.index, dtype=float).ewm(
            alpha=1.0 / length, min_periods=eff_min, adjust=False
        ).mean()
        minus_dm_ewm = pd.Series(minus_dm, index=df.index, dtype=float).ewm(
            alpha=1.0 / length, min_periods=eff_min, adjust=False
        ).mean()

        plus_di = pd.Series(
            np.where(
                plus_dm_ewm.isna(),
                np.nan,
                np.where(atr_raw <= 1e-20, 0.0, 100.0 * (plus_dm_ewm / atr_safe)),
            ),
            index=df.index,
            dtype=float,
        )
        minus_di = pd.Series(
            np.where(
                minus_dm_ewm.isna(),
                np.nan,
                np.where(atr_raw <= 1e-20, 0.0, 100.0 * (minus_dm_ewm / atr_safe)),
            ),
            index=df.index,
            dtype=float,
        )

        di_sum = plus_di + minus_di
        dx = pd.Series(
            np.where(
                di_sum.isna(),
                np.nan,
                np.where(di_sum <= 1e-12, 0.0, 100.0 * ((plus_di - minus_di).abs() / di_sum.where(di_sum > 1e-12, np.nan))),
            ),
            index=df.index,
            dtype=float,
        )
        adx_series = dx.ewm(alpha=1.0 / length, min_periods=eff_min, adjust=False).mean()

        return {
            "adx": adx_series.bfill().replace([np.inf, -np.inf], np.nan).fillna(0.0),
            "plus_di": plus_di.bfill().replace([np.inf, -np.inf], np.nan).fillna(0.0),
            "minus_di": minus_di.bfill().replace([np.inf, -np.inf], np.nan).fillna(0.0),
        }

    @staticmethod
    def supertrend(df: pd.DataFrame, period: int = 10, multiplier: float = 3.0) -> Dict[str, pd.Series]:
        """Tính chỉ báo Supertrend (ATR Period=10, Multiplier=3.0)."""
        high = IndicatorCalculator._clean_series(df["high"])
        low = IndicatorCalculator._clean_series(df["low"])
        close_s = IndicatorCalculator._clean_series(df["close"])
        open_s = IndicatorCalculator._clean_series(df["open"]) if "open" in df.columns else close_s

        hl2 = (high + low) / 2.0
        atr_val = IndicatorCalculator.atr(df, period)

        basic_upper = (hl2 + multiplier * atr_val).to_numpy()
        basic_lower = (hl2 - multiplier * atr_val).to_numpy()
        close_arr = close_s.to_numpy()
        open_arr = open_s.to_numpy()
        n = len(df)

        final_upper = np.zeros(n)
        final_lower = np.zeros(n)
        st_line = np.zeros(n)
        st_dir = np.ones(n, dtype=int)

        if n > 0:
            final_upper[0] = basic_upper[0]
            final_lower[0] = basic_lower[0]
            if close_arr[0] > open_arr[0]:
                st_dir[0] = 1
            elif close_arr[0] < open_arr[0]:
                st_dir[0] = -1
            else:
                st_dir[0] = next(
                    (1 if c > close_arr[0] else -1 for c in close_arr[1:] if c != close_arr[0]),
                    1,
                )
            st_line[0] = final_lower[0] if st_dir[0] == 1 else final_upper[0]

        for i in range(1, n):
            if basic_upper[i] < final_upper[i - 1] or close_arr[i - 1] > final_upper[i - 1]:
                final_upper[i] = basic_upper[i]
            else:
                final_upper[i] = final_upper[i - 1]

            if basic_lower[i] > final_lower[i - 1] or close_arr[i - 1] < final_lower[i - 1]:
                final_lower[i] = basic_lower[i]
            else:
                final_lower[i] = final_lower[i - 1]

            if st_dir[i - 1] == 1:
                if close_arr[i] < final_lower[i]:
                    st_dir[i] = -1
                    st_line[i] = final_upper[i]
                else:
                    st_dir[i] = 1
                    st_line[i] = final_lower[i]
            else:
                if close_arr[i] > final_upper[i]:
                    st_dir[i] = 1
                    st_line[i] = final_lower[i]
                else:
                    st_dir[i] = -1
                    st_line[i] = final_upper[i]

        return {
            "supertrend_line": pd.Series(st_line, index=df.index, dtype=float),
            "supertrend_dir": pd.Series(st_dir, index=df.index, dtype=int),
        }

    @staticmethod
    def vwap_and_rvol(df: pd.DataFrame, vwap_window: int = 24, vol_window: int = 20) -> Dict[str, pd.Series]:
        """Tính giá trung bình trọng số khối lượng (Rolling VWAP) và Khối lượng tương đối (RVOL)."""
        high = IndicatorCalculator._clean_series(df["high"])
        low = IndicatorCalculator._clean_series(df["low"])
        close = IndicatorCalculator._clean_series(df["close"])
        vol = (
            df["volume"]
            .astype(float)
            .replace([np.inf, -np.inf], np.nan)
            .fillna(0.0)
            .clip(lower=0.0)
        )
        typical_price = close + ((high - close) + (low - close)) / 3.0
        twap = typical_price.rolling(window=vwap_window, min_periods=1).mean()
        tp_vol = typical_price * vol
        vol_sum = vol.rolling(window=vwap_window, min_periods=1).sum()
        vwap = (
            (tp_vol.rolling(window=vwap_window, min_periods=1).sum() / vol_sum.where(vol_sum > 1e-12, np.nan))
            .replace([np.inf, -np.inf], np.nan)
            .fillna(twap)
            .fillna(close)
        )

        avg_vol = vol.rolling(window=vol_window, min_periods=1).mean()
        rvol = (
            (vol / avg_vol.where(avg_vol > 1e-12, np.nan))
            .replace([np.inf, -np.inf], np.nan)
            .fillna(1.0)
        )

        return {"vwap": vwap, "rvol": rvol}

    @staticmethod
    def enrich_dataframe(
        df: pd.DataFrame,
        ema_fast: int = 50,
        ema_slow: int = 200,
        rsi_period: int = 14,
        atr_period: int = 14,
    ) -> pd.DataFrame:
        """Tính toán đầy đủ bộ chỉ báo định lượng trên DataFrame OHLCV."""
        if df.empty:
            return df

        df["ema_21"] = IndicatorCalculator.ema(df["close"], 21)
        df["ema_50"] = IndicatorCalculator.ema(df["close"], ema_fast)
        df["ema_200"] = IndicatorCalculator.ema(df["close"], ema_slow)
        df["rsi"] = IndicatorCalculator.rsi(df["close"], rsi_period)
        df["atr"] = IndicatorCalculator.atr(df, atr_period)

        stoch = IndicatorCalculator.stoch_rsi(df["close"], rsi_period)
        df["stoch_k"] = stoch["stoch_k"]
        df["stoch_d"] = stoch["stoch_d"]

        macd_data = IndicatorCalculator.macd(df["close"])
        df["macd_line"] = macd_data["macd_line"]
        df["macd_signal"] = macd_data["macd_signal"]
        df["macd_hist"] = macd_data["macd_hist"]

        bb_data = IndicatorCalculator.bollinger_bands(df["close"], 20, 2.0)
        df["bb_upper"] = bb_data["bb_upper"]
        df["bb_mid"] = bb_data["bb_mid"]
        df["bb_lower"] = bb_data["bb_lower"]
        df["bb_width"] = bb_data["bb_width"]
        df["bb_pct_b"] = bb_data["bb_pct_b"]

        adx_data = IndicatorCalculator.adx(df, 14)
        df["adx"] = adx_data["adx"]
        df["plus_di"] = adx_data["plus_di"]
        df["minus_di"] = adx_data["minus_di"]

        st_data = IndicatorCalculator.supertrend(df, 10, 3.0)
        df["supertrend_line"] = st_data["supertrend_line"]
        df["supertrend_dir"] = st_data["supertrend_dir"]

        vol_data = IndicatorCalculator.vwap_and_rvol(df, 24, 20)
        df["vwap"] = vol_data["vwap"]
        df["rvol"] = vol_data["rvol"]

        return df
