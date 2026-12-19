import threading
import time
from typing import Any, Dict, List, Optional

import pandas as pd

from src.analysis.indicators import IndicatorCalculator
from src.analysis.market_scanner import MarketAdvisor
from src.core.config import BotConfig
from src.exchange.binance_client import MultiMarketBinanceClient


class MarketDataManager:
    """
    Quản lý toàn bộ trạng thái thị trường & dữ liệu real-time của Trading Terminal:
    - Cặp giao dịch, khung thời gian, chế độ thị trường (FUTURES/SPOT) và đòn bẩy đang xem
    - Bộ đệm giá Live (WebSocket + REST) và nến OHLCV an toàn đa luồng
    - Kết quả phân tích định lượng (latest_recommendation), biểu đồ nến, bảng giá toàn sàn và kết quả quét radar.
    """

    def __init__(
        self,
        config: BotConfig,
        client: MultiMarketBinanceClient,
        advisor: MarketAdvisor,
        initial_state: Dict[str, Any],
        lock: threading.RLock,
    ):
        self.config = config
        self.client = client
        self.advisor = advisor
        self.lock = lock

        self.symbol: str = initial_state.get("active_symbol", self.config.symbol)
        if not initial_state.get("long_term_trend_v2"):
            self.timeframe: str = "4h"
            initial_state["active_timeframe"] = "4h"
            initial_state["long_term_trend_v2"] = True
        else:
            self.timeframe = initial_state.get("active_timeframe", self.config.timeframe)
        self.market_mode: str = initial_state.get("market_mode", "FUTURES")
        self.leverage: int = int(initial_state.get("leverage", 5))

        self.all_symbols: List[str] = self.advisor.get_all_available_symbols()

        self.live_prices: Dict[str, float] = {}
        self.live_price_ts: Dict[str, float] = {}
        self._cached_ohlcv: List[List[Any]] = []
        self._cached_ohlcv_key: str = ""
        self._cached_ohlcv_ts: float = 0.0

        self.latest_chart_candles: List[Dict[str, Any]] = []
        self.latest_recommendation: Dict[str, Any] = {}
        self.scanner_results: List[Dict[str, Any]] = []
        self.latest_portfolio: Dict[str, Any] = {}
        self.exchange_pairs_overview: List[Dict[str, Any]] = []
        self.updated_at: str = "--:--:--"

    def record_live_price(self, symbol: str, price: float, ts: Optional[float] = None) -> None:
        if not symbol or price <= 0:
            return
        now = ts if ts is not None else time.time()
        with self.lock:
            self.live_prices[symbol] = price
            self.live_price_ts[symbol] = now

    def get_live_price(self, symbol: str, default: float = 0.0) -> float:
        with self.lock:
            return float(self.live_prices.get(symbol, default))

    def apply_settings(
        self,
        symbol: str,
        timeframe: str,
        market_mode: str,
        leverage: int,
        clear_stale: bool = True,
    ) -> Dict[str, Any]:
        """Cập nhật cặp/khung/mode/leverage và xóa khuyến nghị/nến cũ tránh lệch cặp; trả về snapshot cũ để rollback nếu lỗi."""
        with self.lock:
            prev = {
                "symbol": self.symbol,
                "timeframe": self.timeframe,
                "market_mode": self.market_mode,
                "leverage": self.leverage,
                "latest_recommendation": self.latest_recommendation,
                "latest_chart_candles": self.latest_chart_candles,
                "scanner_results": self.scanner_results,
                "_cached_ohlcv_key": self._cached_ohlcv_key,
            }
            changed_mode_or_tf = timeframe != self.timeframe or market_mode != self.market_mode
            changed_view = symbol != self.symbol or changed_mode_or_tf
            self.symbol = symbol
            self.timeframe = timeframe
            self.market_mode = market_mode
            self.leverage = leverage
            self._cached_ohlcv_key = ""
            if clear_stale and changed_view:
                self.latest_recommendation = {}
                self.latest_chart_candles = []
            if clear_stale and changed_mode_or_tf:
                self.scanner_results = []
            return prev

    def restore_settings_snapshot(self, prev: Dict[str, Any]) -> None:
        with self.lock:
            self.symbol = prev["symbol"]
            self.timeframe = prev["timeframe"]
            self.market_mode = prev["market_mode"]
            self.leverage = prev["leverage"]
            self.latest_recommendation = prev["latest_recommendation"]
            self.latest_chart_candles = prev["latest_chart_candles"]
            self.scanner_results = prev.get("scanner_results", [])
            self._cached_ohlcv_key = prev["_cached_ohlcv_key"]

    def refresh_fast_tick(
        self,
        avail_usdt: float,
        in_position: bool = False,
        pos_symbol: str = "",
        open_pos_symbols: Optional[List[str]] = None,
        force_ohlcv: bool = False,
    ) -> Dict[str, Any]:
        """
        Cập nhật nhịp giá nhanh (~120ms/nhịp) cho cặp đang xem & toàn bộ các vị thế đang mở.
        Trả về thông tin tick (recommendation, synced_price, last_closed_candle_ts, context_matches)
        để controller xử lý SL/TP và auto-trading an toàn.
        """
        tracked_pos_syms: List[str] = []
        if open_pos_symbols:
            tracked_pos_syms = list(dict.fromkeys([s for s in open_pos_symbols if s]))
        elif in_position and pos_symbol:
            tracked_pos_syms = [pos_symbol]

        with self.lock:
            cur_sym = self.symbol
            cur_tf = self.timeframe
            cur_mode = self.market_mode
            cur_lev = self.leverage if cur_mode == "FUTURES" else 1
            ws_recent_ts = self.live_price_ts.get(cur_sym, 0.0)
            ws_cached_price = self.live_prices.get(cur_sym, 0.0)
            pos_ws_ts_map = {s: self.live_price_ts.get(s, 0.0) for s in tracked_pos_syms}
            cached_ohlcv_key = self._cached_ohlcv_key
            cached_ohlcv_ts = self._cached_ohlcv_ts
            cached_ohlcv_copy = [list(row) for row in self._cached_ohlcv] if self._cached_ohlcv else []

        now = time.time()

        # 1. Ưu tiên giá WebSocket tươi (< 2.0s) để đồng nhất 100% với giao diện
        if not force_ohlcv and (now - ws_recent_ts < 2.0) and ws_cached_price > 0:
            synced_price = ws_cached_price
        else:
            synced_price = self.client.get_current_price(cur_sym)
            self.record_live_price(cur_sym, synced_price, now)

        for sym_p in tracked_pos_syms:
            if sym_p == cur_sym:
                continue
            if now - pos_ws_ts_map.get(sym_p, 0.0) >= 2.0:
                try:
                    pos_price = self.client.get_current_price(sym_p)
                    self.record_live_price(sym_p, pos_price, now)
                except Exception:
                    pass

        # 2. Tải mới lịch sử nến mỗi 12 giây hoặc khi đổi cặp/khung/mode
        ohlcv_key = f"{cur_sym}_{cur_tf}_{cur_mode}"
        if force_ohlcv or (ohlcv_key != cached_ohlcv_key) or (now - cached_ohlcv_ts >= 12.0) or not cached_ohlcv_copy:
            ohlcv = self.client.fetch_ohlcv(cur_sym, cur_tf, self.config.candle_limit)
            if ohlcv:
                with self.lock:
                    self._cached_ohlcv = [list(row) for row in ohlcv]
                    self._cached_ohlcv_key = ohlcv_key
                    self._cached_ohlcv_ts = now
        else:
            ohlcv = cached_ohlcv_copy

        if not ohlcv:
            return {"ok": False, "context_matches": False}

        df = pd.DataFrame(ohlcv, columns=["timestamp", "open", "high", "low", "close", "volume"])
        if len(df) > 0 and synced_price > 0:
            df.iloc[-1, df.columns.get_loc("close")] = synced_price
            if synced_price > float(df.iloc[-1]["high"]):
                df.iloc[-1, df.columns.get_loc("high")] = synced_price
            if synced_price < float(df.iloc[-1]["low"]):
                df.iloc[-1, df.columns.get_loc("low")] = synced_price

        IndicatorCalculator.enrich_dataframe(
            df,
            ema_fast=self.config.ema_fast,
            ema_slow=self.config.ema_slow,
            rsi_period=self.config.rsi_period,
            atr_period=self.config.atr_period,
        )
        df_tail = df.tail(180)

        candles = [
            {
                "time": int(row["timestamp"] // 1000),
                "open": float(row["open"]),
                "high": float(row["high"]),
                "low": float(row["low"]),
                "close": float(row["close"]),
                "volume": float(row["volume"]),
                "ema21": float(row["ema_21"]) if pd.notna(row["ema_21"]) else None,
                "ema50": float(row["ema_50"]) if pd.notna(row["ema_50"]) else None,
                "ema200": float(row["ema_200"]) if pd.notna(row["ema_200"]) else None,
            }
            for _, row in df_tail.iterrows()
        ]

        rec = self.advisor.analyze_dataframe(
            df=df,
            symbol=cur_sym,
            timeframe=cur_tf,
            usdt_balance=avail_usdt,
            leverage=cur_lev,
            market_mode=cur_mode,
            current_price=synced_price,
        )

        last_closed_ts = int(df.iloc[-2]["timestamp"]) if len(df) >= 2 else None

        with self.lock:
            context_matches = (
                self.symbol == cur_sym
                and self.timeframe == cur_tf
                and self.market_mode == cur_mode
            )
            if context_matches:
                self.latest_chart_candles = candles
                self.latest_recommendation = rec
            for p in self.exchange_pairs_overview:
                if p["symbol"] == cur_sym:
                    p["price"] = synced_price
                    break
            self.updated_at = time.strftime("%H:%M:%S")

        return {
            "ok": True,
            "context_matches": context_matches,
            "symbol": cur_sym,
            "timeframe": cur_tf,
            "market_mode": cur_mode,
            "synced_price": synced_price,
            "recommendation": rec,
            "last_closed_candle_ts": last_closed_ts,
        }

    def update_pairs_and_portfolio(
        self,
        pairs_overview: List[Dict[str, Any]],
        portfolio: Dict[str, Any],
    ) -> None:
        now = time.time()
        with self.lock:
            for p in pairs_overview:
                sym = p["symbol"]
                if (now - self.live_price_ts.get(sym, 0.0) < 2.5) and self.live_prices.get(sym, 0.0) > 0:
                    p["price"] = self.live_prices[sym]
                else:
                    self.live_prices[sym] = float(p["price"])
            self.exchange_pairs_overview = pairs_overview
            self.latest_portfolio = portfolio

    def run_market_scan(
        self,
        scan_usdt: float,
        custom_symbols: Optional[List[str]] = None,
        scan_mode: str = "dynamic",
    ) -> List[Dict[str, Any]]:
        """Quét đa luồng các đồng coin tiềm năng trên sàn và cập nhật scanner_results."""
        with self.lock:
            eff_lev = self.leverage if self.market_mode == "FUTURES" else 1
            cur_tf = self.timeframe
            cur_mode = self.market_mode
            cur_sym = self.symbol
            wallet_syms = [
                a["trade_symbol"]
                for a in self.latest_portfolio.get("assets", [])
                if a.get("is_tradeable") and a.get("trade_symbol")
            ]

        if custom_symbols:
            target_symbols = [s for s in custom_symbols if s in self.all_symbols]
        elif scan_mode == "wallet" and wallet_syms:
            target_symbols = wallet_syms[: self.config.auto_scan_universe_size]
        else:
            target_symbols = self.advisor.build_dynamic_scan_universe(
                market_mode=cur_mode,
                wallet_symbols=wallet_syms,
                max_count=self.config.auto_scan_universe_size,
            )

        if cur_sym not in target_symbols:
            target_symbols.insert(0, cur_sym)

        results = self.advisor.scan_watchlist(
            target_symbols, cur_tf, scan_usdt, eff_lev, market_mode=cur_mode
        )
        for item in results:
            if isinstance(item, dict):
                item.setdefault("market_mode", cur_mode)
                item.setdefault("timeframe", cur_tf)

        with self.lock:
            if self.timeframe != cur_tf or self.market_mode != cur_mode:
                return []
            self.scanner_results = results
        return results
