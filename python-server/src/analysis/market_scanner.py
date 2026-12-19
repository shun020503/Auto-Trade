from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
from typing import TYPE_CHECKING, Any, Dict, List, Optional

import pandas as pd

from src.analysis.indicators import IndicatorCalculator
from src.analysis.market_cap import (
    CRYPTO_LARGE_CAP_COINS,
    CRYPTO_MEGA_CAP_COINS,
    MT5_NON_STABLE_SYMBOLS,
    PRIORITY_COINS,
    attach_market_cap_rank,
    is_stablecoin_symbol,
)
from src.analysis.signal_scorer import QuantitativeSignalScorer
from src.analysis.trade_plan import TradePlanBuilder
from src.core.config import BotConfig

if TYPE_CHECKING:
    from src.exchange.binance_client import BinanceClient


class MarketAdvisor:
    """
    Hệ thống Cố Vấn Định Lượng & Bộ Quét Toàn Thị Trường (MarketAdvisor / MarketScanner):
    Kết hợp 3 thành phần chuyên biệt:
    - QuantitativeSignalScorer: Chấm điểm hợp lưu 5 trụ cột (kèm Lớp 8 ICT kiểm toán) & xu hướng vĩ mô
    - TradePlanBuilder: Lập kế hoạch Entry / SL / TP1-2-3 & định cỡ khối lượng đa nền tảng (Coin / Lot MT5)
    - Multi-threaded Scanner: Xây dựng danh sách tài sản động và quét xếp hạng song song toàn sàn
    """

    def __init__(self, config: BotConfig, client: BinanceClient | Any):
        self.config = config
        self.client = client
        self.scorer = QuantitativeSignalScorer()
        self.plan_builder = TradePlanBuilder(config)

    def get_all_available_symbols(self) -> List[str]:
        """Lấy toàn bộ danh sách các cặp giao dịch đang hoạt động trên nền tảng hiện tại."""
        return self.client.get_all_usdt_symbols(PRIORITY_COINS)

    def analyze_dataframe(
        self,
        df: pd.DataFrame,
        symbol: str,
        timeframe: str,
        usdt_balance: float,
        leverage: int = 5,
        market_mode: str = "FUTURES",
        current_price: float = 0.0,
    ) -> Dict[str, Any]:
        """Phân tích định lượng đa tầng & lập kế hoạch giao dịch mà không mutate DataFrame gốc."""
        if df is None or df.empty:
            return {}

        work_df = df.copy()
        orig_close = float(work_df.iloc[-1]["close"])
        if current_price <= 0:
            current_price = orig_close

        work_df.iloc[-1, work_df.columns.get_loc("close")] = current_price
        if current_price > float(work_df.iloc[-1]["high"]):
            work_df.iloc[-1, work_df.columns.get_loc("high")] = current_price
        if current_price < float(work_df.iloc[-1]["low"]):
            work_df.iloc[-1, work_df.columns.get_loc("low")] = current_price

        if (
            abs(current_price - orig_close) > 1e-12
            or "supertrend_dir" not in work_df.columns
            or "adx" not in work_df.columns
            or "vwap" not in work_df.columns
        ):
            IndicatorCalculator.enrich_dataframe(
                work_df,
                ema_fast=self.config.ema_fast,
                ema_slow=self.config.ema_slow,
                rsi_period=self.config.rsi_period,
                atr_period=self.config.atr_period,
            )

        try:
            limits = (
                self.client.get_market_limits(symbol, market_mode=market_mode)
                if hasattr(self.client, "get_market_limits")
                else {}
            )
            if not isinstance(limits, dict):
                limits = {}
        except Exception:
            limits = {}

        def _fmt_amount(sym: str, amt: float) -> float:
            try:
                return self.client.format_amount(sym, amt, market_mode=market_mode)
            except TypeError:
                return self.client.format_amount(sym, amt)

        snap = self.scorer.extract_snapshot(work_df, current_price)
        signal = self.scorer.evaluate(
            snap=snap,
            symbol=symbol,
            market_mode=market_mode,
            leverage=leverage,
            format_price=self.client.format_price,
        )
        plan = self.plan_builder.build_plan(
            symbol=symbol,
            timeframe=timeframe,
            snap=snap,
            signal=signal,
            usdt_balance=usdt_balance,
            leverage=leverage,
            market_mode=market_mode,
            format_price=self.client.format_price,
            format_amount=_fmt_amount,
            contract_size=float(limits.get("contract_size", 1.0) or 1.0),
            value_per_point=float(limits.get("value_per_point", 0.0) or 0.0),
            margin_per_unit=float(limits.get("margin_per_unit", 0.0) or 0.0),
        )
        plan.setdefault("timeframe", timeframe)
        plan.setdefault("market_mode", market_mode)
        return attach_market_cap_rank(plan)

    def generate_recommendation(
        self,
        symbol: str,
        timeframe: str,
        usdt_balance: float,
        leverage: int = 5,
        market_mode: str = "FUTURES",
        live_price_override: float = 0.0,
    ) -> Dict[str, Any]:
        """Tải dữ liệu nến OHLCV của 1 cặp bất kỳ và chạy phân tích định lượng (enrich 1 lần sau live tick)."""
        ohlcv = self.client.fetch_ohlcv(symbol, timeframe, self.config.candle_limit)
        if not ohlcv:
            return {}

        current_price = (
            live_price_override
            if live_price_override > 0
            else self.client.get_current_price(symbol)
        )
        df = pd.DataFrame(ohlcv, columns=["timestamp", "open", "high", "low", "close", "volume"])
        return self.analyze_dataframe(
            df=df,
            symbol=symbol,
            timeframe=timeframe,
            usdt_balance=usdt_balance,
            leverage=leverage,
            market_mode=market_mode,
            current_price=current_price,
        )

    def build_dynamic_scan_universe(
        self,
        market_mode: str = "FUTURES",
        wallet_symbols: Optional[List[str]] = None,
        max_count: int = 40,
    ) -> List[str]:
        """
        Tự động chọn danh sách các cặp giao dịch đáng chú ý nhất toàn sàn để quét:
        1. Luôn đảm bảo Tier 1 Mega-Cap (BTC/USDT, ETH/USDT, BNB/USDT + XAU/EUR/GBP/JPY trên MT5) đứng đầu.
        2. Tiếp theo là toàn bộ Tier 2 Large-Cap thanh khoản hàng đầu.
        3. Bổ sung tài sản đang nắm giữ trong ví, top khối lượng 24h và top biến động thanh khoản cao.
        4. Loại trừ hoàn toàn các cặp Stablecoin neo giá để 100% slot quét là tài sản thực sự giao dịch được.
        """
        tickers = self.client.fetch_all_usdt_tickers(market_mode=market_mode)
        universe: List[str] = []
        seen = set()

        def _add(sym: str) -> None:
            norm_sym = str(sym or "").strip().upper()
            if not norm_sym or norm_sym in seen:
                return
            is_mt5_pair = (norm_sym in MT5_NON_STABLE_SYMBOLS) or (tickers and norm_sym in tickers)
            if not norm_sym.endswith("/USDT") and not is_mt5_pair:
                return
            if is_stablecoin_symbol(norm_sym):
                return
            if tickers and norm_sym not in tickers:
                return
            seen.add(norm_sym)
            universe.append(norm_sym)

        # 1. Tier 1 Mega-Cap (BTC, ETH, BNB + MT5 Flagships nếu sàn hỗ trợ)
        for coin in CRYPTO_MEGA_CAP_COINS:
            _add(f"{coin}/USDT")
        for mt5_t1 in ("XAU/USD", "EUR/USD", "GBP/USD", "USD/JPY"):
            if tickers and mt5_t1 in tickers:
                _add(mt5_t1)

        # 2. Tier 2 Large-Cap majors
        for coin in CRYPTO_LARGE_CAP_COINS:
            _add(f"{coin}/USDT")
        for mt5_t2 in ("US30", "NAS100", "SPX500", "WTI/USD", "XAG/USD", "AUD/USD", "USD/CAD", "USD/CHF", "NZD/USD"):
            if tickers and mt5_t2 in tickers:
                _add(mt5_t2)

        # 3. Các tài sản đang có trong ví người dùng
        if wallet_symbols:
            for sym in wallet_symbols[:10]:
                _add(sym)

        # 4. Top khối lượng giao dịch 24h toàn sàn
        all_items = list(tickers.values())
        by_vol = sorted(all_items, key=lambda x: float(x.get("volume_usdt", 0.0)), reverse=True)
        for item in by_vol[:20]:
            _add(item["symbol"])

        # 5. Top biến động mạnh có thanh khoản tối thiểu >= 5M USDT
        liquid_items = [x for x in all_items if float(x.get("volume_usdt", 0.0)) >= 5_000_000]
        by_gain = sorted(liquid_items, key=lambda x: abs(float(x.get("change_24h", 0.0))), reverse=True)
        for item in by_gain[:15]:
            _add(item["symbol"])

        return universe[:max_count]

    def scan_watchlist(
        self,
        symbols: List[str],
        timeframe: str,
        usdt_balance: float,
        leverage: int = 5,
        market_mode: str = "FUTURES",
    ) -> List[Dict[str, Any]]:
        """Quét đa luồng tốc độ cao nhiều cặp tiền cùng lúc và xếp hạng theo Auto Rank (WinProb + Hợp Lưu + Vốn Hóa)."""
        results: List[Dict[str, Any]] = []
        tickers = self.client.fetch_all_usdt_tickers(market_mode=market_mode)

        def _worker(sym: str) -> Dict[str, Any]:
            live_p = float(tickers.get(sym, {}).get("price", 0.0))
            rec = self.generate_recommendation(
                sym, timeframe, usdt_balance, leverage, market_mode=market_mode, live_price_override=live_p
            )
            if not rec:
                return {}
            rec["change_24h"] = tickers.get(sym, {}).get("change_24h", 0.0)
            rec["volume_usdt"] = tickers.get(sym, {}).get("volume_usdt", 0.0)
            return attach_market_cap_rank(rec)

        with ThreadPoolExecutor(max_workers=5) as executor:
            futures = {executor.submit(_worker, sym): sym for sym in symbols}
            for fut in as_completed(futures):
                sym = futures[fut]
                try:
                    res = fut.result()
                    if res and res.get("symbol"):
                        results.append(res)
                except Exception as e:
                    self.client.logger.debug(f"Bỏ qua {sym} khi quét radar: {e}")

        results.sort(
            key=lambda x: (
                float(x.get("auto_rank_score", 0.0)),
                int(x.get("win_probability", 0)),
                int(x.get("confluence_score", 0)),
                -int(x.get("cap_tier", 4)),
                float(x.get("volume_usdt", 0.0)),
            ),
            reverse=True,
        )
        return results


MarketScanner = MarketAdvisor
