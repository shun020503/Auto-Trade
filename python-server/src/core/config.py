import os
from dataclasses import dataclass
from typing import Tuple

from dotenv import load_dotenv

from src.exchange.wallet_api import load_wallet_credentials

# Thư mục gốc của dự án
ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DATA_DIR = os.path.join(ROOT_DIR, "data")
ENV_PATH = os.path.join(ROOT_DIR, ".env")
os.makedirs(DATA_DIR, exist_ok=True)

load_dotenv(ENV_PATH, override=True)

_INITIAL_CREDS = load_wallet_credentials(ENV_PATH)


@dataclass(frozen=True)
class BotConfig:
    """Chứa toàn bộ tham số cấu hình đang hoạt động của hệ thống (SSOT)."""

    use_testnet: bool = _INITIAL_CREDS["use_testnet"] == "true"
    env_path: str = ENV_PATH

    # Cặp giao dịch & Khung thời gian mặc định (4h = Khung chuẩn đánh theo Xu hướng Dài hạn)
    symbol: str = os.getenv("TRADING_SYMBOL", "BTC/USDT").strip()
    timeframe: str = os.getenv("TRADING_TIMEFRAME", "4h").strip()
    candle_limit: int = 300

    # Tham số chỉ báo kỹ thuật
    ema_fast: int = 50
    ema_slow: int = 200
    rsi_period: int = 14
    atr_period: int = 14

    # Tham số Quản trị Rủi ro & Vốn (SL 1.8x ATR, rủi ro 1.5%/lệnh, trần exposure 30%)
    atr_sl_multiplier: float = 1.8
    risk_per_trade: float = 0.015
    max_position_exposure: float = 0.30

    # Tham số Tỷ lệ R:R Chốt lời (TP1 / TP2 / TP3) & Chống giật giá SL (SSOT)
    rr_tp1: float = 1.6
    rr_tp2_strong: float = 2.6
    rr_tp2_normal: float = 2.3
    rr_tp3_strong: float = 4.2
    rr_tp3_normal: float = 3.6
    sl_anti_spike_seconds: float = 3.0

    # Tham số Auto-Trading Toàn Thị Trường (SSOT)
    max_auto_positions: int = 2
    auto_min_win_probability: int = 68
    auto_min_confluence_score: int = 62
    auto_symbol_cooldown_seconds: int = 900
    auto_eval_interval_seconds: float = 15.0
    auto_scan_universe_size: int = 40

    # Đường dẫn file dữ liệu trong thư mục data/
    state_file: str = os.path.join(DATA_DIR, "bot_state.json")
    log_file: str = os.path.join(DATA_DIR, "quant_trading_bot.log")

    def get_credentials(self, is_testnet: bool) -> Tuple[str, str]:
        """Ủy quyền cho nguồn SSOT load_wallet_credentials trong src.exchange.wallet_api."""
        fresh = load_wallet_credentials(self.env_path)
        if is_testnet:
            return fresh["testnet_api_key"], fresh["testnet_api_secret"]
        return fresh["mainnet_api_key"], fresh["mainnet_api_secret"]
