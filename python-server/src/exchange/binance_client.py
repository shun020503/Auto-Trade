import logging
import threading
from typing import Any, Dict, List, Optional

import ccxt

from src.core.config import BotConfig
from src.exchange.market_data import PublicMarketDataProvider
from src.exchange.order_executor import OrderExecutor
from src.exchange.wallet_api import BinanceWalletAPI


class BinanceClient:
    """
    Facade thống nhất kết nối Binance kết hợp đúng 3 thành phần chuyên biệt (SRP):
    1. PublicMarketDataProvider: Giá Live, Ticker 24h, OHLCV, Market Limits & Precision chuẩn Mainnet.
    2. BinanceWalletAPI (SSOT Ví Testnet & Sàn Chính): Khóa API, Hot-Switch Testnet <-> Mainnet,
       đồng bộ số dư 1 lượt (Spot + Futures + Simple Earn), vị thế Futures trực tiếp và quyết toán Testnet.
    3. OrderExecutor: Thực thi lệnh Market đa chế độ SPOT & FUTURES (fail-fast trên Mainnet).
    """

    def __init__(self, config: BotConfig, logger: logging.Logger):
        self.config = config
        self.logger = logger
        self.market_data = PublicMarketDataProvider(logger, preload_markets=False)
        preload_thread = threading.Thread(
            target=self.market_data._ensure_public_markets_loaded,
            name="preload-binance-public-markets",
            daemon=True,
        )
        preload_thread.start()
        try:
            self.wallet_api = BinanceWalletAPI(
                env_path=config.env_path,
                initial_use_testnet=config.use_testnet,
                market_data=self.market_data,
                logger=logger,
            )
        finally:
            preload_thread.join()
        self.order_executor = OrderExecutor(self.wallet_api, self.market_data, logger)

    @property
    def is_testnet(self) -> bool:
        return self.wallet_api.is_testnet

    @property
    def public_spot(self) -> ccxt.binance:
        return self.market_data.public_spot

    @property
    def public_futures(self) -> ccxt.binance:
        return self.market_data.public_futures

    @property
    def exchange(self) -> ccxt.binance:
        return self.wallet_api.exchange

    @property
    def futures_account(self) -> Optional[ccxt.binance]:
        return self.wallet_api.futures_account

    # --- Wallet API (Testnet & Mainnet SSOT) ---
    def switch_account_mode(self, use_testnet: bool) -> bool:
        return self.wallet_api.switch_account_mode(use_testnet)

    def fetch_account_snapshot(self) -> Dict[str, Any]:
        return self.wallet_api.fetch_account_snapshot()

    def fetch_live_futures_positions(self) -> List[Dict[str, Any]]:
        return self.wallet_api.fetch_live_futures_positions()

    def settle_testnet_usdt_delta(self, delta_usdt: float) -> Optional[float]:
        return self.wallet_api.settle_testnet_usdt_delta(delta_usdt)

    def rebalance_testnet_usdt(self, target_usdt: float = 10000.0) -> float:
        return self.wallet_api.rebalance_testnet_usdt(target_usdt)

    # --- Public Market Data ---
    def _testnet_fallback(self) -> Optional[ccxt.binance]:
        return self.exchange if self.is_testnet else None

    def get_current_price(self, symbol: str) -> float:
        return self.market_data.get_current_price(symbol, fallback_exchange=self._testnet_fallback())

    def fetch_ohlcv(self, symbol: str, timeframe: str, limit: int) -> List[List[Any]]:
        return self.market_data.fetch_ohlcv(symbol, timeframe, limit, fallback_exchange=self._testnet_fallback())

    def fetch_all_usdt_tickers(
        self,
        market_mode: str = "SPOT",
        cache_ttl: float = 6.0,
    ) -> Dict[str, Dict[str, Any]]:
        return self.market_data.fetch_all_usdt_tickers(
            market_mode=market_mode,
            cache_ttl=cache_ttl,
            fallback_exchange=self._testnet_fallback(),
        )

    def get_all_usdt_symbols(self, priority_coins: List[str]) -> List[str]:
        return self.market_data.get_all_usdt_symbols(
            priority_coins=priority_coins,
            fallback_markets=self.exchange.markets,
        )

    def get_market_limits(self, symbol: str, market_mode: str = "SPOT") -> Dict[str, float]:
        return self.market_data.get_market_limits(
            symbol, market_mode=market_mode, fallback_exchange=self.exchange
        )

    def format_amount(self, symbol: str, amount: float, market_mode: str = "SPOT") -> float:
        return self.market_data.format_amount(
            symbol, amount, market_mode=market_mode, fallback_exchange=self.exchange
        )

    def format_price(self, symbol: str, price: float) -> float:
        return self.market_data.format_price(symbol, price, fallback_exchange=self.exchange)

    # --- Order Execution ---
    def execute_order(
        self,
        symbol: str,
        side: str,
        amount: float,
        market_mode: str = "FUTURES",
        is_close: bool = False,
        live_price: float = 0.0,
        leverage: int = 5,
    ) -> Dict[str, Any]:
        return self.order_executor.execute_order(
            symbol=symbol,
            side=side,
            amount=amount,
            market_mode=market_mode,
            is_close=is_close,
            live_price=live_price,
            leverage=leverage,
        )

    def modify_position_sl_tp(
        self,
        position: Dict[str, Any],
        new_sl: float,
        new_tp: float,
    ) -> bool:
        return True

    modify_position_tp_sl = modify_position_sl_tp


# Tương thích ngược tên gọi cũ
MultiMarketBinanceClient = BinanceClient
