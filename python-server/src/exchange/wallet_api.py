import logging
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

import ccxt

from src.core.credential_vault import (
    get_merged_credentials,
    is_valid_api_credential,
    mask_api_key,
)
from src.exchange.market_data import PublicMarketDataProvider


def load_wallet_credentials(env_path: str) -> Dict[str, Any]:
    """
    Nguồn chân lý duy nhất (SSOT) đọc thông tin API của cả 2 ví:
    1. Ưu tiên đọc từ Credential Vault mã hóa DPAPI (data/credentials_vault.json).
    2. Dự phòng (Read-Only Fallback) từ file .env nếu chưa cấu hình trên giao diện App.
    """
    return get_merged_credentials(env_path)


class BinanceWalletAPI:
    """
    Điểm quản lý DUY NHẤT (SSOT) cho toàn bộ API xác thực của cả Ví TESTNET và Sàn Chính (MAINNET):
    1. Khởi tạo & chuyển đổi nóng nguyên tử (Atomic Hot-Switch) giữa TESTNET và MAINNET (Spot + USDT-M Futures).
    2. Xác thực khóa API trực tiếp từ giao diện (Hot-Verify & Hot-Reload không cần khởi động lại).
    3. Đọc gộp toàn bộ số dư ví (Futures + Spot + Simple Earn LD*) trong 1 lượt snapshot kèm cờ fetch_ok.
    4. Đồng bộ danh sách vị thế USDT-M Futures thực tế đang mở trên sàn gốc Mainnet.
    5. Quyết toán PnL & cân bằng số dư USDT riêng cho Ví Testnet (tuyệt đối chặn trên Mainnet).
    """

    def __init__(
        self,
        env_path: str,
        initial_use_testnet: bool,
        market_data: PublicMarketDataProvider,
        logger: logging.Logger,
    ):
        self.env_path = env_path
        self.market_data = market_data
        self.logger = logger
        self._conn_lock = threading.RLock()
        self._snapshot_cache: Optional[Dict[str, Any]] = None
        self._snapshot_cache_ts: float = 0.0
        self._snapshot_cache_env: Optional[bool] = None

        self.is_testnet: bool = bool(initial_use_testnet)
        self.futures_account: Optional[ccxt.binance] = None
        self.exchange: ccxt.binance

        try:
            spot_client, fut_client = self._build_account_clients(self.is_testnet)
            self.exchange = spot_client
            self.futures_account = fut_client
            self._log_initial_balance()
        except ValueError as init_err:
            self.logger.warning(
                f"Chưa có API Key khởi tạo ({init_err}) — chờ người dùng nhập API Key trên giao diện App."
            )
            placeholder = ccxt.binance({
                "enableRateLimit": True,
                "options": {"defaultType": "spot", "adjustForTimeDifference": True},
            })
            if self.is_testnet:
                placeholder.set_sandbox_mode(True)
            self.exchange = placeholder
            self.futures_account = None

    def get_credentials(self, is_testnet: bool) -> Tuple[str, str]:
        """Trả về cặp (api_key, api_secret) tương ứng với TESTNET hoặc MAINNET từ Vault / .env."""
        creds = load_wallet_credentials(self.env_path)
        if is_testnet:
            return str(creds.get("testnet_api_key", "")), str(creds.get("testnet_api_secret", ""))
        return str(creds.get("mainnet_api_key", "")), str(creds.get("mainnet_api_secret", ""))

    def _create_spot_client(self, sandbox: bool) -> ccxt.binance:
        api_key, api_secret = self.get_credentials(is_testnet=sandbox)
        if not is_valid_api_credential(api_key) or not is_valid_api_credential(api_secret):
            mode_str = "TESTNET" if sandbox else "MAINNET"
            raise ValueError(
                f"Chưa cấu hình API Key & Secret hợp lệ cho tài khoản {mode_str}! Hãy mở mục 🔑 Cài đặt API Key để nhập."
            )

        client = ccxt.binance({
            "apiKey": api_key,
            "secret": api_secret,
            "enableRateLimit": True,
            "options": {
                "defaultType": "spot",
                "adjustForTimeDifference": True,
            },
        })
        if sandbox:
            client.set_sandbox_mode(True)
        return client

    def _create_futures_client(self) -> Optional[ccxt.binance]:
        api_key, api_secret = self.get_credentials(is_testnet=False)
        if not is_valid_api_credential(api_key) or not is_valid_api_credential(api_secret):
            return None
        try:
            fut = ccxt.binance({
                "apiKey": api_key,
                "secret": api_secret,
                "enableRateLimit": True,
                "options": {
                    "defaultType": "future",
                    "adjustForTimeDifference": True,
                },
            })
            fut.load_markets()
            return fut
        except Exception as e:
            self.logger.warning(f"Không thể khởi tạo kết nối Ví Futures Mainnet: {e}")
            return None

    def _build_account_clients(self, sandbox: bool) -> Tuple[ccxt.binance, Optional[ccxt.binance]]:
        spot_client = self._create_spot_client(sandbox=sandbox)
        try:
            spot_client.load_markets()
        except Exception as e:
            self.logger.warning(
                f"Lưu ý khi tải markets tài khoản ({'TESTNET' if sandbox else 'MAINNET'}): {e}"
            )

        if sandbox:
            self.logger.info(
                "Đã kích hoạt chế độ BINANCE TESTNET (Tài khoản thử nghiệm + Giá Live Mainnet)."
            )
            return spot_client, None

        self.logger.warning(
            "ĐANG KẾT NỐI TRỰC TIẾP TÀI KHOẢN BINANCE CHÍNH (MAINNET - TIỀN THẬT)."
        )
        fut_client = self._create_futures_client()
        return spot_client, fut_client

    def switch_account_mode(self, use_testnet: bool) -> bool:
        """
        Chuyển đổi nóng nguyên tử (Atomic Hot-Switch) giữa Mainnet và Testnet.
        Chỉ cập nhật trạng thái nội bộ sau khi khởi tạo kết nối mới thành công.
        """
        target_mode = bool(use_testnet)
        new_spot, new_fut = self._build_account_clients(sandbox=target_mode)
        with self._conn_lock:
            self.is_testnet = target_mode
            self.exchange = new_spot
            self.futures_account = new_fut
            self._snapshot_cache = None
            self._snapshot_cache_ts = 0.0
        self._log_initial_balance()
        return self.is_testnet

    def reload_credentials(self, use_testnet: Optional[bool] = None) -> bool:
        """Tải lại khóa API mới nhất từ Vault/.env và hot-swap kết nối sàn ngay lập tức."""
        target_mode = self.is_testnet if use_testnet is None else bool(use_testnet)
        return self.switch_account_mode(use_testnet=target_mode)

    @staticmethod
    def _translate_binance_auth_error(err: Exception, is_testnet: bool) -> str:
        raw = str(err)
        env_label = "BINANCE TESTNET (testnet.binance.vision)" if is_testnet else "SÀN CHÍNH BINANCE (Mainnet)"
        if "-2015" in raw:
            return (
                f"Từ chối xác thực (-2015) trên {env_label}: Sai API Key, IP chưa được cấp quyền, "
                f"hoặc bạn đang dán nhầm Key Testnet sang Mainnet (hoặc ngược lại)!"
            )
        if "-2014" in raw:
            return f"Định dạng API Key không hợp lệ (-2014) trên {env_label}. Vui lòng kiểm tra lại khoảng trắng thừa!"
        if "-1022" in raw:
            return f"Chữ ký Secret Key không khớp (-1022) trên {env_label}. Vui lòng kiểm tra lại Secret Key!"
        if "-1021" in raw:
            return "Lệch đồng hồ hệ thống Windows (-1021). Vui lòng bật đồng bộ giờ tự động (Sync Now) trên Windows!"
        return f"Không thể kết nối {env_label}: {raw}"

    def verify_candidate_credentials(
        self,
        is_testnet: bool,
        api_key: str = "",
        api_secret: str = "",
    ) -> Dict[str, Any]:
        """
        Kiểm tra kết nối thực tế tới Binance (Testnet hoặc Mainnet) bằng cặp khóa ứng viên
        (hoặc khóa đang lưu nếu người dùng để trống để test nhanh).
        """
        env_code = "TESTNET" if is_testnet else "MAINNET"
        cand_key = str(api_key or "").strip()
        cand_secret = str(api_secret or "").strip()

        if not cand_key and not cand_secret:
            cand_key, cand_secret = self.get_credentials(is_testnet=is_testnet)
        elif not cand_key or not cand_secret:
            return {
                "ok": False,
                "env": env_code,
                "message": "Vui lòng nhập đầy đủ cả API Key và Secret Key để kiểm tra kết nối!",
            }

        if not is_valid_api_credential(cand_key) or not is_valid_api_credential(cand_secret):
            return {
                "ok": False,
                "env": env_code,
                "message": f"Tài khoản {env_code} chưa có API Key & Secret hợp lệ. Vui lòng dán khóa vào ô bên dưới!",
            }

        try:
            probe_spot = ccxt.binance({
                "apiKey": cand_key,
                "secret": cand_secret,
                "enableRateLimit": True,
                "timeout": 12000,
                "options": {
                    "defaultType": "spot",
                    "adjustForTimeDifference": True,
                },
            })
            if is_testnet:
                probe_spot.set_sandbox_mode(True)

            bal = probe_spot.fetch_balance()
            free_map = bal.get("free", {}) or {}
            total_map = bal.get("total", {}) or {}
            spot_free = float(free_map.get("USDT", 0.0) or 0.0)
            spot_total = float(total_map.get("USDT", 0.0) or 0.0)
            assets_count = sum(1 for v in total_map.values() if float(v or 0.0) > 0)

            fut_usdt = 0.0
            fut_free = 0.0
            if not is_testnet:
                try:
                    probe_fut = ccxt.binance({
                        "apiKey": cand_key,
                        "secret": cand_secret,
                        "enableRateLimit": True,
                        "timeout": 10000,
                        "options": {
                            "defaultType": "future",
                            "adjustForTimeDifference": True,
                        },
                    })
                    f_bal = probe_fut.fetch_balance()
                    f_info = f_bal.get("info", {}) or {}
                    fut_usdt = float(
                        f_info.get("totalWalletBalance") or (f_bal.get("total") or {}).get("USDT") or 0.0
                    )
                    fut_free = float(
                        f_info.get("availableBalance") or (f_bal.get("free") or {}).get("USDT") or 0.0
                    )
                except Exception:
                    pass

            total_usdt = spot_total + fut_usdt
            avail_usdt = spot_free + fut_free
            env_title = "BINANCE TESTNET (Tiền Ảo)" if is_testnet else "SÀN CHÍNH MAINNET (Ví Gốc)"
            detail = (
                f"Spot: {spot_total:,.2f} USDT | Futures: {fut_usdt:,.2f} USDT"
                if not is_testnet
                else f"Khả dụng: {avail_usdt:,.2f} USDT | {assets_count} tài sản"
            )
            return {
                "ok": True,
                "env": env_code,
                "usdt_free": round(avail_usdt, 2),
                "usdt_total": round(total_usdt, 2),
                "spot_usdt": round(spot_total, 2),
                "futures_usdt": round(fut_usdt, 2),
                "assets_count": assets_count,
                "masked_key": mask_api_key(cand_key),
                "message": f"✅ Kết nối {env_title} thành công! Tổng USDT: {total_usdt:,.2f} USDT ({detail}).",
            }
        except Exception as e:
            return {
                "ok": False,
                "env": env_code,
                "message": self._translate_binance_auth_error(e, is_testnet=is_testnet),
            }

    def _log_initial_balance(self) -> None:
        try:
            summary = self.fetch_account_snapshot()["dual_summary"]
            fut_total = summary["futures_wallet_balance"]
            fut_free = summary["futures_available_balance"]
            fut_margin = summary["futures_margin_used"]
            spot_usdt = summary["spot_usdt_total"]
            btc_free = summary["btc_free"]
            if self.is_testnet:
                self.logger.info(
                    f"[ĐỒNG BỘ TÀI KHOẢN TESTNET THÀNH CÔNG] "
                    f"Số dư khả dụng: {spot_usdt:.2f} USDT | {btc_free:.6f} BTC"
                )
            else:
                self.logger.info(
                    f"[ĐỒNG BỘ SÀN CHÍNH MAINNET THÀNH CÔNG] "
                    f"Ví Futures: {fut_total:.2f} USDT (Khả dụng: {fut_free:.2f} USDT | Đang ký quỹ: {fut_margin:.2f} USDT) | "
                    f"Ví Spot USDT: {spot_usdt:.2f} USDT | BTC: {btc_free:.6f}"
                )
        except Exception as e:
            self.logger.warning(f"Không thể đọc số dư khởi tạo: {e}")

    def _resolve_spot_coin_tag(self, coin: str, is_testnet: bool) -> Tuple[str, str]:
        """Quy đổi mã Simple Earn (LD<COIN>) trên Mainnet về tên đồng coin thật để định giá USDT."""
        if not is_testnet and coin.startswith("LD") and len(coin) > 2:
            real_coin = coin[2:]
            spot_markets = self.market_data.public_spot.markets or {}
            if f"{real_coin}/USDT" in spot_markets or real_coin == "USDT":
                return real_coin, "EARN/SPOT"
        return coin, ("TESTNET" if is_testnet else "SPOT")

    def fetch_account_snapshot(self, max_age_sec: float = 2.0) -> Dict[str, Any]:
        """
        Đọc đồng thời cả Ví Futures + Ví Spot + Simple Earn trong MỘT lượt gọi API duy nhất.
        Trả về: { balances, dual_summary, fetch_ok, spot_ok, futures_ok }.
        """
        now = time.time()
        with self._conn_lock:
            is_testnet = self.is_testnet
            spot_client = self.exchange
            fut_client = self.futures_account
            if (
                max_age_sec > 0
                and self._snapshot_cache is not None
                and self._snapshot_cache_env == is_testnet
                and (now - self._snapshot_cache_ts) < max_age_sec
            ):
                return self._snapshot_cache

        assets: Dict[str, Dict[str, Any]] = {}
        spot_earn_usdt_only = 0.0

        def _merge_asset(coin_name: str, free_v: float, locked_v: float, total_v: float, wallet_tag: str) -> None:
            if total_v <= 0 and free_v <= 0 and locked_v <= 0:
                return
            eff_total = total_v if total_v > 0 else (free_v + locked_v)
            if eff_total <= 1e-7 and coin_name == "USDT":
                return
            if coin_name not in assets:
                assets[coin_name] = {
                    "free": free_v,
                    "locked": locked_v,
                    "total": eff_total,
                    "wallet_source": wallet_tag,
                }
            else:
                assets[coin_name]["free"] += free_v
                assets[coin_name]["locked"] += locked_v
                assets[coin_name]["total"] += eff_total
                if wallet_tag not in assets[coin_name]["wallet_source"]:
                    assets[coin_name]["wallet_source"] += f" + {wallet_tag}"

        futures_wallet_balance = 0.0
        futures_available_balance = 0.0
        futures_margin_used = 0.0
        futures_unrealized_pnl = 0.0
        futures_equity = 0.0
        futures_ok = False

        if not is_testnet and fut_client is not None:
            try:
                fut_bal = fut_client.fetch_balance()
                info = fut_bal.get("info", {}) or {}
                futures_wallet_balance = float(
                    info.get("totalWalletBalance") or (fut_bal.get("total") or {}).get("USDT") or 0.0
                )
                futures_available_balance = float(
                    info.get("availableBalance") or (fut_bal.get("free") or {}).get("USDT") or 0.0
                )
                futures_margin_used = float(
                    info.get("totalInitialMargin") or (fut_bal.get("used") or {}).get("USDT") or 0.0
                )
                futures_unrealized_pnl = float(info.get("totalUnrealizedProfit") or 0.0)
                futures_equity = float(
                    info.get("totalMarginBalance") or (futures_wallet_balance + futures_unrealized_pnl)
                )
                futures_ok = True

                if futures_wallet_balance > 0 or futures_available_balance > 0:
                    _merge_asset(
                        "USDT", futures_available_balance, futures_margin_used, futures_wallet_balance, "FUTURES"
                    )

                for c_name, t_val in (fut_bal.get("total") or {}).items():
                    if c_name == "USDT":
                        continue
                    tv = float(t_val or 0.0)
                    if tv > 0:
                        fv = float((fut_bal.get("free") or {}).get(c_name, 0.0) or 0.0)
                        uv = float((fut_bal.get("used") or {}).get(c_name, 0.0) or 0.0)
                        _merge_asset(c_name, fv, uv, tv, "FUTURES")
            except Exception as e:
                self.logger.warning(f"Lỗi đọc Ví Futures: {e}")

        spot_usdt_free = 0.0
        spot_usdt_locked = 0.0
        spot_usdt_total = 0.0
        btc_free = 0.0
        spot_ok = False

        try:
            balance = spot_client.fetch_balance()
            free_map = balance.get("free", {}) or {}
            used_map = balance.get("used", {}) or {}
            total_map = balance.get("total", {}) or {}

            spot_usdt_free = float(free_map.get("USDT", 0.0) or 0.0)
            spot_usdt_locked = float(used_map.get("USDT", 0.0) or 0.0)
            spot_usdt_total = float(total_map.get("USDT", 0.0) or 0.0)
            btc_free = float(free_map.get("BTC", 0.0) or 0.0)
            spot_ok = True

            raw_balances = (balance.get("info", {}) or {}).get("balances", [])
            parsed_spot_coins = set()

            if isinstance(raw_balances, list) and len(raw_balances) > 0:
                for item in raw_balances:
                    coin = str(item.get("asset", "")).strip()
                    if not coin:
                        continue
                    f_val = float(item.get("free", 0.0) or 0.0)
                    u_val = float(item.get("locked", 0.0) or 0.0)
                    t_val = f_val + u_val
                    if t_val <= 0:
                        continue
                    parsed_spot_coins.add(coin)
                    mapped_coin, tag = self._resolve_spot_coin_tag(coin, is_testnet)
                    if mapped_coin == "USDT" and ("SPOT" in tag or "EARN" in tag):
                        spot_earn_usdt_only += t_val
                    _merge_asset(mapped_coin, f_val, u_val, t_val, tag)

            for coin, total_val in total_map.items():
                if coin in parsed_spot_coins:
                    continue
                t_val = float(total_val or 0.0)
                f_val = float(free_map.get(coin, 0.0) or 0.0)
                u_val = float(used_map.get(coin, 0.0) or 0.0)
                if t_val <= 0 and f_val <= 0 and u_val <= 0:
                    continue
                mapped_coin, tag = self._resolve_spot_coin_tag(coin, is_testnet)
                if mapped_coin == "USDT" and ("SPOT" in tag or "EARN" in tag):
                    spot_earn_usdt_only += (t_val if t_val > 0 else (f_val + u_val))
                _merge_asset(mapped_coin, f_val, u_val, t_val, tag)
        except Exception as e:
            self.logger.warning(f"Lỗi đọc Ví Spot: {e}")

        dual_summary = {
            "spot_usdt_free": spot_usdt_free,
            "spot_usdt_locked": spot_usdt_locked,
            "spot_usdt_total": spot_usdt_total,
            "spot_earn_usdt_direct": spot_earn_usdt_only if spot_earn_usdt_only > 0 else spot_usdt_total,
            "btc_free": btc_free,
            "futures_wallet_balance": futures_wallet_balance,
            "futures_available_balance": futures_available_balance,
            "futures_margin_used": futures_margin_used,
            "futures_unrealized_pnl": futures_unrealized_pnl,
            "futures_equity": futures_equity,
            "combined_usdt_wallet": futures_wallet_balance + spot_usdt_total,
            "combined_usdt_available": futures_available_balance + spot_usdt_free,
        }

        result = {
            "balances": assets,
            "dual_summary": dual_summary,
            "fetch_ok": spot_ok or futures_ok,
            "spot_ok": spot_ok,
            "futures_ok": futures_ok,
        }
        if result["fetch_ok"]:
            with self._conn_lock:
                if self.is_testnet == is_testnet:
                    self._snapshot_cache = result
                    self._snapshot_cache_ts = time.time()
                    self._snapshot_cache_env = is_testnet
        return result

    def fetch_live_futures_positions(self) -> List[Dict[str, Any]]:
        """Đồng bộ trực tiếp các vị thế Hợp đồng Tương lai (Futures) đang mở trên sàn Binance gốc."""
        with self._conn_lock:
            is_testnet = self.is_testnet
            fut_client = self.futures_account

        if is_testnet or fut_client is None:
            return []

        active_positions: List[Dict[str, Any]] = []
        try:
            raw_positions = fut_client.fetch_positions()
            for pos in raw_positions:
                info = pos.get("info", {}) or {}
                raw_amt = float(info.get("positionAmt") or pos.get("contracts") or 0.0)
                contracts = abs(float(pos.get("contracts") or raw_amt))
                if contracts <= 0:
                    continue

                pos_side_raw = str(pos.get("side") or "").strip().lower()
                if pos_side_raw in ("long", "short"):
                    side = pos_side_raw.upper()
                else:
                    side = "LONG" if raw_amt > 0 else "SHORT"

                clean_sym = (pos.get("symbol") or "BTC/USDT").split(":")[0]
                entry_price = float(pos.get("entryPrice") or info.get("entryPrice") or 0.0)
                mark_price = float(pos.get("markPrice") or info.get("markPrice") or entry_price)
                notional = abs(float(pos.get("notional") or info.get("notional") or (contracts * mark_price)))
                init_margin = float(pos.get("initialMargin") or info.get("initialMargin") or 0.0)
                liq_price = float(pos.get("liquidationPrice") or info.get("liquidationPrice") or 0.0)
                upnl = float(pos.get("unrealizedPnl") or info.get("unRealizedProfit") or 0.0)

                lev = int(pos.get("leverage") or 0)
                if lev <= 0 and init_margin > 0 and notional > 0:
                    lev = max(1, int(round(notional / init_margin)))
                elif lev <= 0:
                    lev = 5

                update_ts = int(info.get("updateTime") or (time.time() * 1000))
                entry_time_str = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(update_ts / 1000.0))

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
                    "entry_time": entry_time_str,
                    "is_exchange_live": True,
                })
        except Exception as e:
            self.logger.warning(f"Lỗi đọc vị thế Futures từ sàn gốc: {e}")

        return active_positions

    def settle_testnet_usdt_delta(self, delta_usdt: float) -> Optional[float]:
        """Quyết toán chênh lệch PnL (USDT) vào số dư thực tế trên tài khoản Spot Testnet (tuyệt đối chặn trên Mainnet)."""
        with self._conn_lock:
            if not self.is_testnet or abs(delta_usdt) < 0.01:
                return None
            spot_client = self.exchange

        spot_markets = spot_client.markets or {}
        bridge_pair = "USDC/USDT" if "USDC/USDT" in spot_markets else "FDUSD/USDT"
        if bridge_pair not in spot_markets:
            return None

        try:
            if abs(delta_usdt) >= 6.0:
                if delta_usdt > 0:
                    spot_client.create_order(
                        bridge_pair, "market", "sell", None, None, {"quoteOrderQty": round(delta_usdt, 2)}
                    )
                else:
                    spot_client.create_order(
                        bridge_pair, "market", "buy", None, None, {"quoteOrderQty": round(abs(delta_usdt), 2)}
                    )
            else:
                spot_client.create_order(
                    bridge_pair, "market", "buy", None, None, {"quoteOrderQty": 10.00}
                )
                target_sell = round(10.00 + delta_usdt, 2)
                if target_sell >= 5.0:
                    spot_client.create_order(
                        bridge_pair, "market", "sell", None, None, {"quoteOrderQty": target_sell}
                    )

            with self._conn_lock:
                self._snapshot_cache = None
                self._snapshot_cache_ts = 0.0
            return float(self.fetch_account_snapshot(max_age_sec=0.0)["dual_summary"]["spot_usdt_free"])
        except Exception as e:
            self.logger.warning(f"Không thể cân bằng USDT trực tiếp qua {bridge_pair} trên Testnet: {e}")
            return None

    def rebalance_testnet_usdt(self, target_usdt: float = 10000.0) -> float:
        """Cân bằng lại số dư USDT trên tài khoản Testnet về mức mục tiêu (không chạy trên Mainnet)."""
        if not self.is_testnet:
            return float(self.fetch_account_snapshot(max_age_sec=0.0)["dual_summary"]["combined_usdt_available"])
        current_usdt = float(self.fetch_account_snapshot(max_age_sec=0.0)["dual_summary"]["spot_usdt_free"])
        diff = round(target_usdt - current_usdt, 2)
        if abs(diff) >= 0.01:
            settled = self.settle_testnet_usdt_delta(diff)
            if settled is not None and settled > 0:
                return settled
            current_usdt = float(self.fetch_account_snapshot(max_age_sec=0.0)["dual_summary"]["spot_usdt_free"])
        return current_usdt
