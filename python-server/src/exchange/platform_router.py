import logging
import threading
from typing import Any, Dict, List, Optional

from src.core.config import BotConfig
from src.core.credential_vault import (
    SUPPORTED_PLATFORMS,
    get_merged_credentials,
    normalize_platform_id,
)
from src.exchange.binance_client import BinanceClient
from src.exchange.ccxt_multi_adapter import CCXTMultiExchangeAdapter
from src.exchange.mt5_adapter import MT5PlatformAdapter


class PlatformClientRouter:
    """
    Bộ định tuyến Đa Nền Tảng (Multi-Platform Router - Facade & Strategy Pattern):
    - Đóng gói trong suốt BinanceClient ("BINANCE"), MT5PlatformAdapter ("MT5") và
      CCXTMultiExchangeAdapter ("BYBIT", "OKX", "BITGET").
    - Cung cấp 100% chữ ký phương thức và thuộc tính giống hệt BinanceClient để toàn bộ
      MarketAdvisor, PortfolioTracker, AccountEnvironmentManager, PositionRiskManager và AutoTradingEngine
      hoạt động xuyên suốt không cần thay đổi logic lõi.
    - Hỗ trợ hot-switch nền tảng (switch_platform) và đẩy SL/TP trực tiếp lên máy chủ MT5 (modify_position_sl_tp).
    """

    def __init__(
        self,
        config: BotConfig,
        logger: logging.Logger,
        initial_platform: str = "",
    ):
        self.config = config
        self.logger = logger
        self._lock = threading.RLock()

        # Luôn khởi tạo BinanceClient làm nguồn market_data chung để tái sử dụng kết nối & cache
        self._binance_adapter = BinanceClient(config, logger)
        self.market_data = self._binance_adapter.market_data

        self._adapters: Dict[str, Any] = {
            "BINANCE": self._binance_adapter,
        }

        if initial_platform:
            start_plat = normalize_platform_id(initial_platform)
        else:
            merged = get_merged_credentials(config.env_path)
            saved_plat = str(merged.get("active_platform", "BINANCE") or "BINANCE").strip().upper()
            start_plat = saved_plat if saved_plat in SUPPORTED_PLATFORMS else "BINANCE"

        self._active_platform: str = "BINANCE"
        if start_plat != "BINANCE":
            try:
                self.switch_platform(start_plat, use_testnet=self._binance_adapter.is_testnet)
            except Exception as e:
                self.logger.warning(f"Không thể kích hoạt nền tảng khởi tạo {start_plat}, quay về BINANCE: {e}")
                self._active_platform = "BINANCE"

    def _get_or_create_adapter(self, platform: str) -> Any:
        norm_plat = normalize_platform_id(platform)
        with self._lock:
            adapter = self._adapters.get(norm_plat)
            if adapter is not None:
                return adapter

            if norm_plat == "MT5":
                adapter = MT5PlatformAdapter(
                    config=self.config,
                    logger=self.logger,
                    market_data=self.market_data,
                )
            elif norm_plat in ("BYBIT", "OKX", "BITGET"):
                adapter = CCXTMultiExchangeAdapter(
                    platform_id=norm_plat,
                    config=self.config,
                    logger=self.logger,
                    market_data=self.market_data,
                )
            else:
                adapter = self._binance_adapter

            self._adapters[norm_plat] = adapter
            return adapter

    def get_mt5_adapter(self, create_if_missing: bool = True) -> Optional[MT5PlatformAdapter]:
        """Trả về MT5PlatformAdapter (tạo lười nếu cần) mà không đổi active_platform hiện tại."""
        with self._lock:
            existing = self._adapters.get("MT5")
            if existing is not None:
                return existing
        if not create_if_missing:
            return None
        return self._get_or_create_adapter("MT5")

    @property
    def active_platform(self) -> str:
        with self._lock:
            return self._active_platform

    @property
    def active_adapter(self) -> Any:
        with self._lock:
            return self._adapters.get(self._active_platform, self._binance_adapter)

    @property
    def is_testnet(self) -> bool:
        return bool(self.active_adapter.is_testnet)

    @property
    def public_spot(self) -> Any:
        return self.market_data.public_spot

    @property
    def public_futures(self) -> Any:
        return self.market_data.public_futures

    @property
    def exchange(self) -> Any:
        return getattr(self.active_adapter, "exchange", self._binance_adapter.exchange)

    @property
    def futures_account(self) -> Optional[Any]:
        return getattr(self.active_adapter, "futures_account", None)

    @property
    def wallet_api(self) -> Any:
        adapter = self.active_adapter
        return getattr(adapter, "wallet_api", adapter)

    def get_platform_info(self) -> Dict[str, Any]:
        plat = self.active_platform
        adapter = self.active_adapter
        if hasattr(adapter, "get_platform_info"):
            return adapter.get_platform_info()
        return {
            "platform": plat,
            "label": "Binance (Spot & USDT-M Futures)" if plat == "BINANCE" else plat,
            "unit_label": "Lot" if plat == "MT5" else "Coin",
            "quote_currency": "USD" if plat == "MT5" else "USDT",
            "mt5_terminal_connected": False,
        }

    def switch_platform(
        self,
        platform: str,
        use_testnet: Optional[bool] = None,
    ) -> Dict[str, Any]:
        norm_plat = normalize_platform_id(platform)
        target_testnet = self.is_testnet if use_testnet is None else bool(use_testnet)
        adapter = self._get_or_create_adapter(norm_plat)

        try:
            adapter.switch_account_mode(target_testnet)
        except ValueError as auth_err:
            # Nếu chuyển sang nền tảng chưa cấu hình API Key trên Mainnet, giữ chế độ nhưng ghi log cảnh báo
            self.logger.warning(f"[{norm_plat}] Lưu ý khi chuyển nền tảng: {auth_err}")

        with self._lock:
            self._active_platform = norm_plat

        return {
            "ok": True,
            "platform": norm_plat,
            "is_testnet": bool(adapter.is_testnet),
            "platform_info": self.get_platform_info(),
        }

    def switch_account_mode(self, use_testnet: bool) -> bool:
        return bool(self.active_adapter.switch_account_mode(use_testnet))

    def reload_credentials(self, use_testnet: Optional[bool] = None, platform: str = "") -> bool:
        adapter = self._get_or_create_adapter(platform) if platform else self.active_adapter
        target = adapter.is_testnet if use_testnet is None else bool(use_testnet)
        if hasattr(adapter, "wallet_api") and hasattr(adapter.wallet_api, "reload_credentials"):
            return bool(adapter.wallet_api.reload_credentials(use_testnet=target))
        return bool(adapter.switch_account_mode(target))

    def verify_candidate_credentials(
        self,
        is_testnet: bool,
        platform: str = "",
        **kwargs: Any,
    ) -> Dict[str, Any]:
        target_plat = normalize_platform_id(platform or self.active_platform)
        adapter = self._get_or_create_adapter(target_plat)
        if target_plat == "BINANCE":
            return adapter.wallet_api.verify_candidate_credentials(
                is_testnet=is_testnet,
                api_key=str(kwargs.get("api_key", "") or ""),
                api_secret=str(kwargs.get("api_secret", "") or ""),
            )
        return adapter.verify_candidate_credentials(is_testnet=is_testnet, **kwargs)

    def fetch_account_snapshot(self) -> Dict[str, Any]:
        return self.active_adapter.fetch_account_snapshot()

    def fetch_live_futures_positions(self) -> List[Dict[str, Any]]:
        return self.active_adapter.fetch_live_futures_positions()

    def settle_testnet_usdt_delta(self, delta_usdt: float) -> Optional[float]:
        return self.active_adapter.settle_testnet_usdt_delta(delta_usdt)

    def rebalance_testnet_usdt(self, target_usdt: float = 10000.0) -> float:
        return self.active_adapter.rebalance_testnet_usdt(target_usdt)

    def get_current_price(self, symbol: str) -> float:
        return self.active_adapter.get_current_price(symbol)

    def fetch_ohlcv(self, symbol: str, timeframe: str, limit: int) -> List[List[Any]]:
        return self.active_adapter.fetch_ohlcv(symbol, timeframe, limit)

    def fetch_all_usdt_tickers(
        self,
        market_mode: str = "SPOT",
        cache_ttl: float = 6.0,
    ) -> Dict[str, Dict[str, Any]]:
        return self.active_adapter.fetch_all_usdt_tickers(market_mode=market_mode, cache_ttl=cache_ttl)

    def get_all_usdt_symbols(self, priority_coins: List[str]) -> List[str]:
        return self.active_adapter.get_all_usdt_symbols(priority_coins)

    def get_market_limits(self, symbol: str, market_mode: str = "SPOT") -> Dict[str, float]:
        return self.active_adapter.get_market_limits(symbol, market_mode=market_mode)

    def format_amount(self, symbol: str, amount: float, market_mode: str = "SPOT") -> float:
        return self.active_adapter.format_amount(symbol, amount, market_mode=market_mode)

    def format_price(self, symbol: str, price: float) -> float:
        return self.active_adapter.format_price(symbol, price)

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
        return self.active_adapter.execute_order(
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
        adapter = self.active_adapter
        if hasattr(adapter, "modify_position_sl_tp"):
            return bool(adapter.modify_position_sl_tp(position, new_sl=new_sl, new_tp=new_tp))
        return True

    modify_position_tp_sl = modify_position_sl_tp


MultiPlatformRouter = PlatformClientRouter
