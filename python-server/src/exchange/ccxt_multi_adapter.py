import logging
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

import ccxt

from src.core.config import BotConfig
from src.core.credential_vault import (
    get_platform_credentials,
    is_valid_api_credential,
    mask_api_key,
    normalize_platform_id,
)
from src.exchange.base_adapter import BasePlatformAdapter
from src.exchange.market_data import PublicMarketDataProvider
from src.exchange.order_executor import OrderExecutionError


_CCXT_CLASS_MAP = {
    "BYBIT": ccxt.bybit,
    "OKX": ccxt.okx,
    "BITGET": ccxt.bitget,
}

_PLATFORM_LABELS = {
    "BYBIT": "Bybit (Spot & UTA Futures)",
    "OKX": "OKX (Spot & Perpetual Swap)",
    "BITGET": "Bitget (Spot & USDT-M Futures)",
}


class CCXTMultiExchangeAdapter(BasePlatformAdapter):
    """
    Adapter đa sàn Crypto (BYBIT, OKX, BITGET) qua CCXT:
    - Tái sử dụng PublicMarketDataProvider làm lớp dữ liệu thị trường tốc độ cao & chống giới hạn vùng,
      kết hợp đọc trực tiếp từ sàn khi cần.
    - Hỗ trợ đầy đủ API Key + Secret (+ Passphrase cho OKX/Bitget) lưu mã hóa DPAPI trong Credential Vault.
    - Trong chế độ TESTNET: hỗ trợ cả Sandbox API chính thức của sàn lẫn chế độ Demo Paper-Trading
      ($10,000.00 USDT khả dụng ngay lập tức khi người dùng chưa nhập khóa Testnet).
    - Trong chế độ MAINNET (Tiền thật): bắt buộc phải có khóa API hợp lệ và fail-fast bằng OrderExecutionError.
    """

    def __init__(
        self,
        platform_id: str,
        config: BotConfig,
        logger: logging.Logger,
        market_data: Optional[PublicMarketDataProvider] = None,
    ):
        norm_plat = normalize_platform_id(platform_id)
        if norm_plat not in _CCXT_CLASS_MAP:
            raise ValueError(f"CCXTMultiExchangeAdapter không hỗ trợ nền tảng: {platform_id}")

        self.platform_id = norm_plat
        self.config = config
        self.logger = logger
        self.market_data = market_data or PublicMarketDataProvider(logger)
        self._lock = threading.RLock()

        self._is_testnet: bool = bool(config.use_testnet)
        self._demo_balance_usdt: float = 10000.0
        self._has_authenticated_client: bool = False

        self.exchange: Any = None
        self.futures_account: Optional[Any] = None
        self.wallet_api = self

        self._rebuild_clients(self._is_testnet)

    @property
    def is_testnet(self) -> bool:
        return self._is_testnet

    @property
    def public_spot(self) -> Any:
        return self.market_data.public_spot

    @property
    def public_futures(self) -> Any:
        return self.market_data.public_futures

    def _create_ccxt_instance(
        self,
        is_testnet: bool,
        default_type: str = "spot",
        override_creds: Optional[Dict[str, Any]] = None,
    ) -> Tuple[Any, bool]:
        creds = override_creds or get_platform_credentials(
            self.platform_id, is_testnet=is_testnet, env_path=self.config.env_path
        )
        api_key = str(creds.get("api_key", "") or "").strip()
        api_secret = str(creds.get("api_secret", "") or "").strip()
        passphrase = str(creds.get("passphrase", "") or "").strip()

        has_keys = bool(is_valid_api_credential(api_key) and is_valid_api_credential(api_secret))

        ccxt_cls = _CCXT_CLASS_MAP[self.platform_id]
        params: Dict[str, Any] = {
            "enableRateLimit": True,
            "timeout": 10000,
            "options": {"defaultType": default_type},
        }
        if has_keys:
            params["apiKey"] = api_key
            params["secret"] = api_secret
            if passphrase:
                params["password"] = passphrase

        client = ccxt_cls(params)
        if is_testnet:
            try:
                client.set_sandbox_mode(True)
            except Exception:
                pass
        return client, has_keys

    def _rebuild_clients(self, use_testnet: bool) -> None:
        spot_client, has_keys = self._create_ccxt_instance(is_testnet=use_testnet, default_type="spot")
        fut_type = "swap" if self.platform_id in ("BYBIT", "OKX", "BITGET") else "future"
        fut_client, _ = self._create_ccxt_instance(is_testnet=use_testnet, default_type=fut_type)

        with self._lock:
            self._is_testnet = bool(use_testnet)
            self._has_authenticated_client = has_keys
            self.exchange = spot_client
            self.futures_account = fut_client if has_keys else None

    def switch_account_mode(self, use_testnet: bool) -> bool:
        self._rebuild_clients(bool(use_testnet))
        mode_tag = "TESTNET / DEMO" if self._is_testnet else "MAINNET (TIỀN THẬT)"
        self.logger.info(f"[{self.platform_id}] Đã chuyển sang chế độ {mode_tag}.")
        return self._is_testnet

    def reload_credentials(self, use_testnet: Optional[bool] = None) -> bool:
        target = self._is_testnet if use_testnet is None else bool(use_testnet)
        return self.switch_account_mode(target)

    def verify_candidate_credentials(
        self,
        is_testnet: bool,
        api_key: str = "",
        api_secret: str = "",
        passphrase: str = "",
        **kwargs: Any,
    ) -> Dict[str, Any]:
        env_code = "TESTNET" if is_testnet else "MAINNET"
        saved = get_platform_credentials(self.platform_id, is_testnet=is_testnet, env_path=self.config.env_path)

        cand_key = str(api_key or saved.get("api_key", "") or "").strip()
        cand_secret = str(api_secret or saved.get("api_secret", "") or "").strip()
        cand_pass = str(passphrase or saved.get("passphrase", "") or "").strip()

        if not cand_key and not cand_secret and is_testnet:
            return {
                "ok": True,
                "platform": self.platform_id,
                "env": "TESTNET",
                "usdt_free": round(self._demo_balance_usdt, 2),
                "usdt_total": round(self._demo_balance_usdt, 2),
                "spot_usdt": round(self._demo_balance_usdt, 2),
                "futures_usdt": round(self._demo_balance_usdt, 2),
                "masked_key": f"{self.platform_id}-DEMO",
                "message": (
                    f"✅ Đã kích hoạt Ví Demo {self.platform_id} (${self._demo_balance_usdt:,.2f} USDT khả dụng, "
                    f"giá Live chuẩn thị trường)!"
                ),
            }

        if not is_valid_api_credential(cand_key) or not is_valid_api_credential(cand_secret):
            return {
                "ok": False,
                "platform": self.platform_id,
                "env": env_code,
                "message": f"Vui lòng nhập đầy đủ API Key & Secret Key hợp lệ cho sàn {self.platform_id} ({env_code})!",
            }

        if self.platform_id in ("OKX", "BITGET") and not cand_pass:
            return {
                "ok": False,
                "platform": self.platform_id,
                "env": env_code,
                "message": f"Sàn {self.platform_id} yêu cầu nhập thêm Passphrase (Mật khẩu API) khi tạo khóa!",
            }

        try:
            probe_client, _ = self._create_ccxt_instance(
                is_testnet=is_testnet,
                default_type="spot",
                override_creds={
                    "api_key": cand_key,
                    "api_secret": cand_secret,
                    "passphrase": cand_pass,
                },
            )
            bal = probe_client.fetch_balance()
            free_map = bal.get("free", {}) or {}
            total_map = bal.get("total", {}) or {}
            usdt_free = float(free_map.get("USDT", 0.0) or 0.0)
            usdt_total = float(total_map.get("USDT", 0.0) or 0.0)
            return {
                "ok": True,
                "platform": self.platform_id,
                "env": env_code,
                "usdt_free": round(usdt_free, 2),
                "usdt_total": round(usdt_total, 2),
                "spot_usdt": round(usdt_total, 2),
                "futures_usdt": 0.0,
                "masked_key": mask_api_key(cand_key),
                "message": (
                    f"✅ Kết nối {self.platform_id} ({env_code}) thành công! "
                    f"Số dư: {usdt_total:,.2f} USDT (Khả dụng: {usdt_free:,.2f} USDT)."
                ),
            }
        except Exception as e:
            return {
                "ok": False,
                "platform": self.platform_id,
                "env": env_code,
                "message": f"Không thể xác thực API trên sàn {self.platform_id} ({env_code}): {e}",
            }

    def fetch_account_snapshot(self) -> Dict[str, Any]:
        with self._lock:
            is_testnet = self._is_testnet
            has_keys = self._has_authenticated_client
            spot_client = self.exchange
            fut_client = self.futures_account

        if has_keys and spot_client is not None:
            try:
                bal = spot_client.fetch_balance()
                free_map = bal.get("free", {}) or {}
                used_map = bal.get("used", {}) or {}
                total_map = bal.get("total", {}) or {}

                spot_free = float(free_map.get("USDT", 0.0) or 0.0)
                spot_locked = float(used_map.get("USDT", 0.0) or 0.0)
                spot_total = float(total_map.get("USDT", 0.0) or (spot_free + spot_locked))
                btc_free = float(free_map.get("BTC", 0.0) or 0.0)

                fut_total = 0.0
                fut_free = 0.0
                fut_margin = 0.0
                if not is_testnet and fut_client is not None:
                    try:
                        f_bal = fut_client.fetch_balance()
                        fut_free = float((f_bal.get("free") or {}).get("USDT", 0.0) or 0.0)
                        fut_margin = float((f_bal.get("used") or {}).get("USDT", 0.0) or 0.0)
                        fut_total = float((f_bal.get("total") or {}).get("USDT", 0.0) or (fut_free + fut_margin))
                    except Exception:
                        pass

                assets: Dict[str, Dict[str, Any]] = {}
                for coin, t_val in total_map.items():
                    tv = float(t_val or 0.0)
                    if tv > 0:
                        assets[coin] = {
                            "free": float(free_map.get(coin, 0.0) or 0.0),
                            "locked": float(used_map.get(coin, 0.0) or 0.0),
                            "total": tv,
                            "wallet_source": f"{self.platform_id} {'TESTNET' if is_testnet else 'SPOT'}",
                        }

                if fut_total > 0:
                    if "USDT" in assets:
                        assets["USDT"]["free"] += fut_free
                        assets["USDT"]["locked"] += fut_margin
                        assets["USDT"]["total"] += fut_total
                    else:
                        assets["USDT"] = {
                            "free": fut_free,
                            "locked": fut_margin,
                            "total": fut_total,
                            "wallet_source": f"{self.platform_id} FUTURES",
                        }

                dual_summary = {
                    "spot_usdt_free": spot_free,
                    "spot_usdt_locked": spot_locked,
                    "spot_usdt_total": spot_total,
                    "spot_earn_usdt_direct": spot_total,
                    "btc_free": btc_free,
                    "futures_wallet_balance": fut_total,
                    "futures_available_balance": fut_free,
                    "futures_margin_used": fut_margin,
                    "futures_unrealized_pnl": 0.0,
                    "futures_equity": fut_total,
                    "combined_usdt_wallet": fut_total + spot_total,
                    "combined_usdt_available": fut_free + spot_free,
                }
                return {
                    "balances": assets,
                    "dual_summary": dual_summary,
                    "fetch_ok": True,
                    "spot_ok": True,
                    "futures_ok": fut_total > 0,
                }
            except Exception as e:
                self.logger.warning(f"Lỗi đọc số dư từ {self.platform_id}: {e}")

        if is_testnet:
            bal = float(self._demo_balance_usdt)
            assets = {
                "USDT": {
                    "free": bal,
                    "locked": 0.0,
                    "total": bal,
                    "wallet_source": f"{self.platform_id} DEMO",
                }
            }
            dual_summary = {
                "spot_usdt_free": bal,
                "spot_usdt_locked": 0.0,
                "spot_usdt_total": bal,
                "spot_earn_usdt_direct": bal,
                "btc_free": 0.0,
                "futures_wallet_balance": bal,
                "futures_available_balance": bal,
                "futures_margin_used": 0.0,
                "futures_unrealized_pnl": 0.0,
                "futures_equity": bal,
                "combined_usdt_wallet": bal,
                "combined_usdt_available": bal,
            }
            return {
                "balances": assets,
                "dual_summary": dual_summary,
                "fetch_ok": True,
                "spot_ok": True,
                "futures_ok": True,
            }

        empty_summary = {
            "spot_usdt_free": 0.0,
            "spot_usdt_locked": 0.0,
            "spot_usdt_total": 0.0,
            "spot_earn_usdt_direct": 0.0,
            "btc_free": 0.0,
            "futures_wallet_balance": 0.0,
            "futures_available_balance": 0.0,
            "futures_margin_used": 0.0,
            "futures_unrealized_pnl": 0.0,
            "futures_equity": 0.0,
            "combined_usdt_wallet": 0.0,
            "combined_usdt_available": 0.0,
        }
        return {
            "balances": {},
            "dual_summary": empty_summary,
            "fetch_ok": False,
            "spot_ok": False,
            "futures_ok": False,
        }

    def fetch_live_futures_positions(self) -> List[Dict[str, Any]]:
        with self._lock:
            is_testnet = self._is_testnet
            has_keys = self._has_authenticated_client
            fut_client = self.futures_account

        if is_testnet or not has_keys or fut_client is None:
            return []

        active_positions: List[Dict[str, Any]] = []
        try:
            raw_positions = fut_client.fetch_positions()
            for pos in raw_positions:
                contracts = abs(float(pos.get("contracts") or 0.0))
                if contracts <= 0:
                    continue
                pos_side = str(pos.get("side") or "long").strip().upper()
                side = "SHORT" if pos_side == "SHORT" else "LONG"
                clean_sym = str(pos.get("symbol") or "BTC/USDT").split(":")[0]
                entry_price = float(pos.get("entryPrice") or 0.0)
                mark_price = float(pos.get("markPrice") or entry_price)
                notional = abs(float(pos.get("notional") or (contracts * mark_price)))
                init_margin = float(pos.get("initialMargin") or 0.0)
                liq_price = float(pos.get("liquidationPrice") or 0.0)
                upnl = float(pos.get("unrealizedPnl") or 0.0)
                lev = max(1, int(pos.get("leverage") or 5))

                active_positions.append({
                    "symbol": clean_sym,
                    "side": side,
                    "market_mode": "FUTURES",
                    "leverage": lev,
                    "amount": contracts,
                    "notional_value": round(notional, 2),
                    "margin_used": round(init_margin, 2),
                    "entry_price": entry_price,
                    "mark_price": mark_price,
                    "liq_price": round(liq_price, 2),
                    "unrealized_pnl": round(upnl, 2),
                    "entry_time": time.strftime("%Y-%m-%d %H:%M:%S"),
                    "is_exchange_live": True,
                })
        except Exception as e:
            self.logger.warning(f"Lỗi đọc vị thế Futures từ {self.platform_id}: {e}")

        return active_positions

    def settle_testnet_usdt_delta(self, delta_usdt: float) -> Optional[float]:
        with self._lock:
            if not self._is_testnet:
                return None
            self._demo_balance_usdt = round(max(0.0, self._demo_balance_usdt + float(delta_usdt)), 2)
            return self._demo_balance_usdt

    def rebalance_testnet_usdt(self, target_usdt: float = 10000.0) -> float:
        with self._lock:
            if not self._is_testnet:
                return float(self.fetch_account_snapshot()["dual_summary"]["combined_usdt_available"])
            self._demo_balance_usdt = round(max(100.0, float(target_usdt or 10000.0)), 2)
            return self._demo_balance_usdt

    def get_current_price(self, symbol: str) -> float:
        return self.market_data.get_current_price(symbol)

    def fetch_ohlcv(self, symbol: str, timeframe: str, limit: int) -> List[List[Any]]:
        return self.market_data.fetch_ohlcv(symbol, timeframe, limit)

    def fetch_all_usdt_tickers(
        self,
        market_mode: str = "SPOT",
        cache_ttl: float = 6.0,
    ) -> Dict[str, Dict[str, Any]]:
        return self.market_data.fetch_all_usdt_tickers(market_mode=market_mode, cache_ttl=cache_ttl)

    def get_all_usdt_symbols(self, priority_coins: List[str]) -> List[str]:
        return self.market_data.get_all_usdt_symbols(priority_coins=priority_coins)

    def get_market_limits(self, symbol: str, market_mode: str = "SPOT") -> Dict[str, float]:
        return self.market_data.get_market_limits(symbol, market_mode=market_mode)

    def format_amount(self, symbol: str, amount: float, market_mode: str = "SPOT") -> float:
        return self.market_data.format_amount(symbol, amount, market_mode=market_mode)

    def format_price(self, symbol: str, price: float) -> float:
        return self.market_data.format_price(symbol, price)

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
        clean_sym = symbol.split(":")[0]
        norm_side = str(side or "").strip().upper()
        if norm_side not in ("LONG", "SHORT"):
            raise OrderExecutionError(f"Chiều lệnh không hợp lệ: {side}")

        order_side = (
            "buy"
            if ((norm_side == "LONG" and not is_close) or (norm_side == "SHORT" and is_close))
            else "sell"
        )
        ref_price = live_price if live_price > 0 else self.get_current_price(clean_sym)
        formatted_amt = self.format_amount(clean_sym, amount, market_mode=market_mode)
        if formatted_amt <= 0:
            raise OrderExecutionError(f"Khối lượng lệnh không hợp lệ ({amount} -> {formatted_amt}).")

        with self._lock:
            is_testnet = self._is_testnet
            has_keys = self._has_authenticated_client
            spot_client = self.exchange
            fut_client = self.futures_account

        if has_keys:
            target_client = spot_client if market_mode == "SPOT" else (fut_client or spot_client)
            target_sym = clean_sym if market_mode == "SPOT" else f"{clean_sym}:USDT"
            try:
                if market_mode == "FUTURES" and not is_close and leverage >= 1:
                    try:
                        target_client.set_leverage(int(leverage), target_sym)
                    except Exception:
                        pass
                params = {"reduceOnly": True} if (market_mode == "FUTURES" and is_close) else {}
                order = target_client.create_order(target_sym, "market", order_side, formatted_amt, None, params)
                fill_p = float(order.get("average") or order.get("price") or ref_price)
                order["live_ref_price"] = fill_p if fill_p > 0 else ref_price
                order["simulated"] = False
                return order
            except Exception as e:
                if not is_testnet:
                    raise OrderExecutionError(
                        f"Sàn {self.platform_id} Mainnet ({market_mode}) từ chối lệnh {order_side.upper()} {clean_sym}: {e}"
                    ) from e
                self.logger.warning(f"Lệnh {self.platform_id} Testnet fallback sang Demo khớp theo giá Live ({e}).")

        if not is_testnet:
            raise OrderExecutionError(
                f"Chưa cấu hình API Key & Secret hợp lệ cho sàn {self.platform_id} Mainnet! "
                f"Vui lòng mở mục 🔑 Cài đặt API Key để kết nối tài khoản {self.platform_id}."
            )

        return {
            "id": f"{self.platform_id}-DEMO-{int(time.time() * 1000)}",
            "price": ref_price,
            "average": ref_price,
            "filled": formatted_amt,
            "side": order_side,
            "status": "closed",
            "live_ref_price": ref_price,
            "simulated": True,
        }

    def get_platform_info(self) -> Dict[str, Any]:
        return {
            "platform": self.platform_id,
            "label": _PLATFORM_LABELS.get(self.platform_id, self.platform_id),
            "unit_label": "Coin",
            "quote_currency": "USDT",
            "mt5_terminal_connected": False,
        }
