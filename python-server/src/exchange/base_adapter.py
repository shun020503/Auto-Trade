from abc import ABC, abstractmethod
from typing import Any, Dict, List, Optional


class BasePlatformAdapter(ABC):
    """
    Giao diện chuẩn (Abstract Base Interface - SOLID DIP/ISP) cho mọi nền tảng giao dịch:
    - BINANCE (Crypto Spot & USDT-M Futures)
    - MT5 (MetaTrader 5: Vàng XAU/USD, Forex, Chỉ số Mỹ US30/NAS100, Dầu WTI & Crypto CFD)
    - BYBIT, OKX, BITGET (Multi-Exchange Crypto Spot & Derivatives)
    """

    platform_id: str = "BINANCE"

    @property
    @abstractmethod
    def is_testnet(self) -> bool:
        """Trả về True nếu đang ở chế độ Testnet / Demo."""
        raise NotImplementedError

    @abstractmethod
    def switch_account_mode(self, use_testnet: bool) -> bool:
        """Chuyển đổi nóng giữa Testnet/Demo và Mainnet/Live."""
        raise NotImplementedError

    @abstractmethod
    def fetch_account_snapshot(self) -> Dict[str, Any]:
        """Đọc số dư tài khoản theo chuẩn {balances, dual_summary, fetch_ok, spot_ok, futures_ok}."""
        raise NotImplementedError

    @abstractmethod
    def fetch_live_futures_positions(self) -> List[Dict[str, Any]]:
        """Đồng bộ danh sách vị thế đang mở trực tiếp từ sàn/terminal."""
        raise NotImplementedError

    @abstractmethod
    def settle_testnet_usdt_delta(self, delta_usdt: float) -> Optional[float]:
        """Quyết toán lãi/lỗ (PnL) vào số dư ví Testnet/Demo."""
        raise NotImplementedError

    @abstractmethod
    def rebalance_testnet_usdt(self, target_usdt: float = 10000.0) -> float:
        """Đặt lại số dư ví Testnet/Demo về mức mục tiêu."""
        raise NotImplementedError

    @abstractmethod
    def get_current_price(self, symbol: str) -> float:
        """Lấy giá khớp mới nhất của cặp giao dịch."""
        raise NotImplementedError

    @abstractmethod
    def fetch_ohlcv(self, symbol: str, timeframe: str, limit: int) -> List[List[Any]]:
        """Tải danh sách nến lịch sử [[timestamp_ms, open, high, low, close, volume], ...]."""
        raise NotImplementedError

    @abstractmethod
    def fetch_all_usdt_tickers(
        self,
        market_mode: str = "SPOT",
        cache_ttl: float = 6.0,
    ) -> Dict[str, Dict[str, Any]]:
        """Tải bảng giá 24h của toàn bộ danh mục tài sản trên nền tảng hiện tại."""
        raise NotImplementedError

    @abstractmethod
    def get_all_usdt_symbols(self, priority_coins: List[str]) -> List[str]:
        """Lấy danh sách toàn bộ các mã giao dịch hợp lệ trên nền tảng hiện tại."""
        raise NotImplementedError

    @abstractmethod
    def get_market_limits(self, symbol: str, market_mode: str = "SPOT") -> Dict[str, float]:
        """Lấy giới hạn khối lượng tối thiểu (min_amount / Lot) và giá trị tối thiểu (min_cost)."""
        raise NotImplementedError

    @abstractmethod
    def format_amount(self, symbol: str, amount: float, market_mode: str = "SPOT") -> float:
        """Chuẩn hóa khối lượng lệnh (Coin hoặc Lot) theo bước nhảy của sàn."""
        raise NotImplementedError

    @abstractmethod
    def format_price(self, symbol: str, price: float) -> float:
        """Chuẩn hóa số chữ số thập phân của giá theo quy định cặp giao dịch."""
        raise NotImplementedError

    @abstractmethod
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
        """Thực thi lệnh Market (Mở hoặc Đóng vị thế)."""
        raise NotImplementedError

    def modify_position_sl_tp(
        self,
        position: Dict[str, Any],
        new_sl: float,
        new_tp: float,
    ) -> bool:
        """Cập nhật Stop-Loss / Take-Profit trực tiếp lên máy chủ sàn (ví dụ MT5 TRADE_ACTION_SLTP)."""
        return True

    modify_position_tp_sl = modify_position_sl_tp

    def verify_candidate_credentials(
        self,
        is_testnet: bool,
        **kwargs: Any,
    ) -> Dict[str, Any]:
        """Kiểm tra thông tin xác thực ứng viên trước khi lưu vào Credential Vault."""
        return {"ok": False, "message": "Chưa cài đặt verify_candidate_credentials cho adapter này."}

    def reload_credentials(self, use_testnet: Optional[bool] = None) -> bool:
        """Tải lại thông tin đăng nhập mới nhất từ Credential Vault."""
        target = self.is_testnet if use_testnet is None else bool(use_testnet)
        return self.switch_account_mode(target)

    def get_platform_info(self) -> Dict[str, Any]:
        """Trả về siêu dữ liệu hiển thị cho Giao diện Web/Desktop."""
        is_mt5 = self.platform_id == "MT5"
        return {
            "platform": self.platform_id,
            "label": self.platform_id,
            "unit_label": "Lot" if is_mt5 else "Coin",
            "quote_currency": "USD" if is_mt5 else "USDT",
            "mt5_terminal_connected": False,
        }


ExchangePlatformAdapter = BasePlatformAdapter
