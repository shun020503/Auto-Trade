import glob
import logging
import math
import os
import threading
import time
from typing import Any, Dict, List, Optional, Set, Tuple

try:
    import MetaTrader5 as mt5
except ImportError:  # pragma: no cover
    mt5 = None  # type: ignore[assignment]

from src.core.config import BotConfig
from src.core.credential_vault import get_platform_credentials
from src.exchange.base_adapter import BasePlatformAdapter
from src.exchange.market_data import PublicMarketDataProvider
from src.exchange.mt5_symbol_mapper import (
    MT5_DEFAULT_SYMBOLS,
    compute_mt5_unit_economics,
    generate_mt5_synthetic_ohlcv,
    get_mt5_contract_spec,
    get_mt5_synthetic_live_price,
    map_broker_symbol_to_canonical,
    normalize_mt5_canonical_symbol,
    resolve_mt5_broker_symbol,
)
from src.exchange.order_executor import OrderExecutionError


_MT5_DISCOVERY_LOCK = threading.Lock()
_MT5_DISCOVERED_CACHE: List[str] = []
_MT5_DISCOVERED_TS: float = 0.0
_MT5_DISCOVERY_TTL_SEC: float = 30.0


def discover_installed_mt5_terminals(force_refresh: bool = False) -> List[str]:
    """
    Tự động quét các đường dẫn cài đặt MetaTrader 5 Desktop (terminal64.exe) phổ biến trên Windows
    (MetaQuotes, Exness, ICMarkets, FTMO, XM, Vantage, Pepperstone...) kèm cache TTL 30s để tối ưu /api/status.
    """
    global _MT5_DISCOVERED_CACHE, _MT5_DISCOVERED_TS
    now = time.time()
    if not force_refresh:
        with _MT5_DISCOVERY_LOCK:
            if _MT5_DISCOVERED_TS > 0.0 and (now - _MT5_DISCOVERED_TS) < _MT5_DISCOVERY_TTL_SEC:
                return list(_MT5_DISCOVERED_CACHE)

    patterns = [
        r"C:\Program Files\MetaTrader 5\terminal64.exe",
        r"C:\Program Files\*MetaTrader*\terminal64.exe",
        r"C:\Program Files\*MT5*\terminal64.exe",
        r"C:\Program Files\*Exness*\terminal64.exe",
        r"C:\Program Files\*ICMarkets*\terminal64.exe",
        r"C:\Program Files\*FTMO*\terminal64.exe",
        r"C:\Program Files\*XM*\terminal64.exe",
        r"C:\Program Files\*Vantage*\terminal64.exe",
        r"C:\Program Files\*Pepperstone*\terminal64.exe",
        r"C:\Program Files (x86)\*MetaTrader*\terminal64.exe",
        r"C:\Program Files (x86)\*MT5*\terminal64.exe",
        os.path.expandvars(r"%LOCALAPPDATA%\Programs\*\terminal64.exe"),
        os.path.expandvars(r"%APPDATA%\MetaQuotes\Terminal\*\terminal64.exe"),
    ]
    found: List[str] = []
    seen = set()
    for pat in patterns:
        if not pat:
            continue
        try:
            matches = [pat] if ("*" not in pat and os.path.isfile(pat)) else glob.glob(pat)
            for m in matches:
                norm_p = os.path.normpath(m)
                key = norm_p.lower()
                if key not in seen and os.path.isfile(norm_p):
                    seen.add(key)
                    found.append(norm_p)
        except Exception:
            pass

    with _MT5_DISCOVERY_LOCK:
        _MT5_DISCOVERED_CACHE = list(found)
        _MT5_DISCOVERED_TS = now
    return found


class _DummyCCXTMarketHolder:
    """Đối tượng giữ thuộc tính .markets rỗng để tương thích ngược với các hàm đọc client.exchange.markets."""

    def __init__(self) -> None:
        self.markets: Dict[str, Any] = {}


class MT5PlatformAdapter(BasePlatformAdapter):
    """
    Adapter kết nối trực tiếp phần mềm MetaTrader 5 Desktop (IPC qua thư viện MetaTrader5)
    kèm cơ chế High-Fidelity MT5 Demo Engine (Vàng XAU/USD, Forex, US30/NAS100/SPX500, Dầu WTI, Crypto CFD):
    1. Nếu MT5 Desktop đang mở và kết nối thành công:
       - Đọc trực tiếp Balance, Equity, Margin, Free Margin, Server, Login và vị thế thực từ MT5 Terminal.
       - Lấy giá Bid/Ask/Last & nến OHLCV trực tiếp từ Broker; khớp lệnh thật qua TRADE_ACTION_DEAL
         và cập nhật SL/TP trực tiếp lên máy chủ MT5 qua TRADE_ACTION_SLTP.
    2. Nếu MT5 Desktop chưa bật và đang ở chế độ TESTNET (Demo MT5):
       - Tự động vận hành ở chế độ MT5 Demo Engine ($10,000.00 USD khả dụng, giá Vàng XAU/USD & Crypto CFD
         đồng bộ thời gian thực từ thị trường quốc tế + bộ sinh nến Forex/Chỉ số chuẩn định lượng, khối lượng chuẩn Lot 0.01).
    3. Trên MAINNET (Live MT5): Tuyệt đối chặn giả lập — nếu chưa kết nối được MT5 Terminal sẽ trả về chẩn đoán mã lỗi chi tiết.
    """

    platform_id: str = "MT5"

    def __init__(
        self,
        config: BotConfig,
        logger: logging.Logger,
        market_data: Optional[PublicMarketDataProvider] = None,
    ):
        self.config = config
        self.logger = logger
        self.market_data = market_data or PublicMarketDataProvider(logger)
        self._lock = threading.RLock()

        self._is_testnet: bool = bool(config.use_testnet)
        self.live_terminal_connected: bool = False
        self._last_init_attempt_ts: float = 0.0
        self._init_retry_cooldown: float = 10.0
        self._last_error_code: int = 0
        self._last_error_desc: str = ""

        self._broker_symbols_cache: List[str] = []
        self._last_resolved_broker_symbol: str = ""
        self._selected_broker_symbols: Set[str] = set()
        self._resolved_symbol_cache: Dict[Tuple[str, str], str] = {}
        self._terminal_account_info: Dict[str, Any] = {}
        self._demo_balance_usd: float = 10000.0
        self._tickers_cache: Dict[str, Dict[str, Any]] = {}
        self._tickers_cache_ts: float = 0.0

        self.exchange = _DummyCCXTMarketHolder()
        self.futures_account: Optional[Any] = None
        self.wallet_api = self

        self._try_connect_mt5_terminal(force=True)

    @property
    def is_testnet(self) -> bool:
        return self._is_testnet

    @property
    def public_spot(self) -> Any:
        return self.market_data.public_spot

    @property
    def public_futures(self) -> Any:
        return self.market_data.public_futures

    def _build_mt5_init_kwargs(self, creds: Dict[str, Any]) -> Dict[str, Any]:
        kwargs: Dict[str, Any] = {"timeout": 5000}
        terminal_path = str(creds.get("terminal_path", "") or "").strip()
        login_str = str(creds.get("login", "") or "").strip()
        password = str(creds.get("password", "") or "").strip()
        server = str(creds.get("server", "") or "").strip()

        if terminal_path and os.path.isfile(terminal_path):
            kwargs["path"] = terminal_path
        else:
            discovered = discover_installed_mt5_terminals()
            if discovered:
                kwargs["path"] = discovered[0]

        if login_str and login_str.upper() != "AUTO_ATTACH" and login_str.isdigit() and password and server:
            kwargs["login"] = int(login_str)
            kwargs["password"] = password
            kwargs["server"] = server
        return kwargs

    def _record_mt5_last_error(self) -> None:
        if mt5 is None or not hasattr(mt5, "last_error"):
            return
        try:
            err = mt5.last_error()
            if isinstance(err, (tuple, list)) and len(err) >= 2:
                self._last_error_code = int(err[0])
                self._last_error_desc = str(err[1])
        except Exception:
            pass

    def _build_vietnamese_mt5_diagnosis(self, discovered: Optional[List[str]] = None) -> str:
        if self.live_terminal_connected:
            info = self._terminal_account_info
            return (
                f"Đã kết nối trực tiếp MetaTrader 5 Desktop (Login #{info.get('login')} @ {info.get('server')})."
            )
        if mt5 is None:
            return (
                "Chưa cài đặt gói thư viện Python 'MetaTrader5'. Vui lòng chạy 'pip install MetaTrader5' "
                "hoặc sử dụng Chế độ MT5 Demo Engine tích hợp sẵn."
            )

        code = int(self._last_error_code)
        desc = str(self._last_error_desc or "IPC initialize failed")
        if code == -10003 or "not found" in desc.lower() or not (discovered or []):
            return (
                "Mã lỗi MT5 -10003 (MetaTrader 5 x64 not found): Máy tính của bạn hiện chưa cài đặt phần mềm "
                "MetaTrader 5 Desktop 64-bit (terminal64.exe). Thư viện MetaTrader5 của Python kết nối qua giao thức "
                "IPC nội bộ với phần mềm MT5 trên Windows. 👉 Giải pháp: (1) Chọn '🧪 MT5 DEMO' để dùng ngay "
                "Bộ Giả Lập MT5 Demo Tích Hợp Sẵn ($10,000 USD, Giá Vàng XAU/USD & Forex Live) mà KHÔNG CẦN cài MT5; "
                "hoặc (2) Tải và cài đặt phần mềm MetaTrader 5 Desktop từ sàn của bạn (Exness, ICMarkets, FTMO, "
                "metatrader5.com), mở MT5 đăng nhập tài khoản và bật nút 'Algo Trading'."
            )
        if code in (-10004, -10005):
            return (
                f"Mã lỗi MT5 {code} ({desc}): Đã tìm thấy phần mềm MT5 trên máy nhưng không thể mở kênh giao tiếp IPC. "
                f"👉 Giải pháp: Hãy mở sẵn phần mềm MetaTrader 5 Desktop, đăng nhập tài khoản, bấm bật nút "
                f"'Algo Trading' màu xanh trên thanh công cụ MT5 (Tools -> Options -> Expert Advisors -> "
                f"Allow Algorithmic Trading) và không chạy MT5 ở quyền Administrator lệch với App."
            )
        if code == -6:
            return (
                "Mã lỗi MT5 -6 (Authorization failed): Đăng nhập thất bại do sai Số Tài Khoản (Login ID), "
                "Mật khẩu (Password) hoặc Tên Máy Chủ (Server). 👉 Giải pháp: Kiểm tra lại đúng tên Server của sàn "
                "(VD: Exness-MT5Trial7, Exness-MT5Real, ICMarketsSC-Demo) và dùng mật khẩu giao dịch chính (Master Password)."
            )
        return (
            f"Không thể kết nối phần mềm MetaTrader 5 Desktop (Mã lỗi {code}: {desc}). "
            f"👉 Giải pháp: Hãy mở sẵn phần mềm MT5 (terminal64.exe), đăng nhập tài khoản và bật 'Algo Trading', "
            f"hoặc chuyển sang '🧪 MT5 DEMO' để sử dụng Bộ Giả Lập MT5 Demo Tích Hợp Sẵn ($10,000 USD)."
        )

    def get_mt5_diagnostics(self) -> Dict[str, Any]:
        discovered = discover_installed_mt5_terminals()
        diagnosis_vi = self._build_vietnamese_mt5_diagnosis(discovered=discovered)
        pkg_installed = bool(mt5 is not None)
        pkg_version = str(getattr(mt5, "__version__", "") or "") if pkg_installed else ""
        err_detail = str(self._last_error_desc or "")
        return {
            "mt5_package_installed": pkg_installed,
            "package_installed": pkg_installed,
            "mt5_package_version": pkg_version,
            "terminal_connected": bool(self.live_terminal_connected),
            "terminal_exe_found": bool(len(discovered) > 0),
            "discovered_terminals": discovered,
            "last_error_code": int(self._last_error_code),
            "last_error_detail": err_detail,
            "last_error_desc": err_detail,
            "diagnosis_vi": diagnosis_vi,
            "demo_engine_available": True,
            "demo_balance_usd": round(float(self._demo_balance_usd), 2),
            "active_mode": (
                "MT5_LIVE_IPC"
                if self.live_terminal_connected
                else ("MT5_DEMO_ENGINE" if self._is_testnet else "MT5_DISCONNECTED")
            ),
        }

    def _try_connect_mt5_terminal(
        self,
        force: bool = False,
        override_creds: Optional[Dict[str, Any]] = None,
    ) -> bool:
        if mt5 is None:
            self.live_terminal_connected = False
            self._last_error_code = -1
            self._last_error_desc = "MetaTrader5 package not installed"
            return False

        now = time.time()
        with self._lock:
            if not force and (now - self._last_init_attempt_ts) < self._init_retry_cooldown:
                return self.live_terminal_connected
            self._last_init_attempt_ts = now

        creds = override_creds or get_platform_credentials(
            "MT5", is_testnet=self._is_testnet, env_path=self.config.env_path
        )
        init_kwargs = self._build_mt5_init_kwargs(creds)

        try:
            path_arg = init_kwargs.pop("path", None)
            if path_arg:
                ok = mt5.initialize(path_arg, **init_kwargs)
            else:
                ok = mt5.initialize(**init_kwargs)

            if not ok:
                self._record_mt5_last_error()

            if not ok and self._is_testnet and init_kwargs:
                # Dự phòng Auto-Attach vào cửa sổ MT5 đang mở sẵn nếu chưa truyền đúng login/server
                ok = mt5.initialize(path_arg, timeout=4000) if path_arg else mt5.initialize(timeout=4000)
                if not ok:
                    self._record_mt5_last_error()

            if ok:
                acct = mt5.account_info()
                if acct is not None:
                    with self._lock:
                        self.live_terminal_connected = True
                        self._last_error_code = 0
                        self._last_error_desc = "OK"
                        self._terminal_account_info = {
                            "login": int(getattr(acct, "login", 0) or 0),
                            "server": str(getattr(acct, "server", "") or ""),
                            "name": str(getattr(acct, "name", "") or ""),
                            "currency": str(getattr(acct, "currency", "USD") or "USD"),
                            "leverage": int(getattr(acct, "leverage", 100) or 100),
                            "balance": float(getattr(acct, "balance", 0.0) or 0.0),
                            "equity": float(getattr(acct, "equity", 0.0) or 0.0),
                            "margin": float(getattr(acct, "margin", 0.0) or 0.0),
                            "margin_free": float(getattr(acct, "margin_free", 0.0) or 0.0),
                            "profit": float(getattr(acct, "profit", 0.0) or 0.0),
                            "trade_mode": int(getattr(acct, "trade_mode", 0) or 0),
                        }
                        if not self._broker_symbols_cache:
                            try:
                                raw_syms = mt5.symbols_get() or []
                                self._broker_symbols_cache = [
                                    str(getattr(s, "name", ""))
                                    for s in raw_syms
                                    if getattr(s, "name", "")
                                ]
                            except Exception:
                                self._broker_symbols_cache = []
                        self.futures_account = self
                    return True
                self._record_mt5_last_error()
        except Exception as e:
            self._last_error_code = -10003
            self._last_error_desc = str(e)
            self.logger.debug(f"MT5 Terminal IPC chưa sẵn sàng ({e}) — sử dụng chế độ MT5 Demo Engine nếu là Testnet.")

        with self._lock:
            self.live_terminal_connected = False
            self.futures_account = None
            if hasattr(self, "_selected_broker_symbols"):
                self._selected_broker_symbols.clear()
            if hasattr(self, "_resolved_symbol_cache"):
                self._resolved_symbol_cache.clear()
        return False

    def switch_account_mode(self, use_testnet: bool) -> bool:
        with self._lock:
            self._is_testnet = bool(use_testnet)
        connected = self._try_connect_mt5_terminal(force=True)
        if connected:
            info = self._terminal_account_info
            self.logger.info(
                f"[MT5 TERMINAL CONNECTED] Login: #{info.get('login')} | Server: {info.get('server')} | "
                f"Balance: ${info.get('balance', 0.0):,.2f} {info.get('currency', 'USD')}"
            )
        elif self._is_testnet:
            self.logger.info(
                f"[MT5 DEMO ENGINE ACTIVE] Chế độ Mô phỏng MT5 Độ Chính Xác Cao | "
                f"Số dư Demo: ${self._demo_balance_usd:,.2f} USD | Chuẩn khối lượng: 0.01 Lot"
            )
        else:
            diag = self.get_mt5_diagnostics()
            self.logger.warning(
                f"[MT5 LIVE CHƯA KẾT NỐI] Mã lỗi {diag.get('last_error_code')}: {diag.get('last_error_desc')}"
            )
        return self._is_testnet

    def reload_credentials(self, use_testnet: Optional[bool] = None) -> bool:
        target = self._is_testnet if use_testnet is None else bool(use_testnet)
        return self.switch_account_mode(target)

    def verify_candidate_credentials(
        self,
        is_testnet: bool,
        api_key: str = "",
        api_secret: str = "",
        login: str = "",
        password: str = "",
        server: str = "",
        terminal_path: str = "",
        auto_attach: bool = True,
        **kwargs: Any,
    ) -> Dict[str, Any]:
        env_code = "TESTNET" if is_testnet else "MAINNET"
        saved = get_platform_credentials("MT5", is_testnet=is_testnet, env_path=self.config.env_path)

        eff_login = str(login or api_key or saved.get("login", "") or "").strip()
        eff_password = str(password or api_secret or saved.get("password", "") or "").strip()
        eff_server = str(server or saved.get("server", "") or "").strip()
        eff_path = str(terminal_path or saved.get("terminal_path", "") or "").strip()
        has_explicit = bool(eff_login and eff_login.upper() != "AUTO_ATTACH")
        eff_auto_attach = bool(auto_attach) if not has_explicit else False

        candidate = {
            "login": eff_login if has_explicit else "AUTO_ATTACH",
            "password": eff_password,
            "server": eff_server,
            "terminal_path": eff_path,
            "auto_attach": eff_auto_attach,
        }

        connected = self._try_connect_mt5_terminal(force=True, override_creds=candidate)
        diag = self.get_mt5_diagnostics()
        if connected:
            info = self._terminal_account_info
            bal = float(info.get("balance", 0.0))
            eq = float(info.get("equity", bal))
            free_m = float(info.get("margin_free", bal))
            srv = str(info.get("server", eff_server or "MT5-Server"))
            acc_login = info.get("login", eff_login)
            return {
                "ok": True,
                "platform": "MT5",
                "env": env_code,
                "mt5_terminal_connected": True,
                "mt5_diagnostics": diag,
                "usdt_free": round(free_m, 2),
                "usdt_total": round(eq, 2),
                "spot_usdt": 0.0,
                "futures_usdt": round(bal, 2),
                "login": str(acc_login),
                "server": srv,
                "masked_key": f"MT5#{acc_login}@{srv}",
                "message": (
                    f"✅ Đã kết nối trực tiếp MetaTrader 5 Desktop (#{acc_login} @ {srv})! "
                    f"Balance: ${bal:,.2f} USD | Equity: ${eq:,.2f} USD."
                ),
            }

        if is_testnet:
            masked = f"MT5#{eff_login}@{eff_server or 'Demo'}" if has_explicit else "MT5-DEMO-ENGINE"
            code_note = (
                f" (Chưa cài MT5 Desktop trên máy [Mã {diag.get('last_error_code')}] — đang chạy Bộ Giả Lập MT5 Demo Tích Hợp Sẵn)"
                if not diag.get("terminal_exe_found")
                else " (Chưa bật cửa sổ MT5 Desktop — đang chạy Bộ Giả Lập MT5 Demo Tích Hợp Sẵn)"
            )
            return {
                "ok": True,
                "platform": "MT5",
                "env": "TESTNET",
                "mt5_terminal_connected": False,
                "mt5_diagnostics": diag,
                "usdt_free": round(self._demo_balance_usd, 2),
                "usdt_total": round(self._demo_balance_usd, 2),
                "spot_usdt": round(self._demo_balance_usd, 2),
                "futures_usdt": round(self._demo_balance_usd, 2),
                "login": eff_login or "AUTO_ATTACH",
                "server": eff_server or "MT5-Demo-Engine",
                "masked_key": masked,
                "message": (
                    f"✅ Đã kích hoạt Chế độ MT5 Demo Engine (${self._demo_balance_usd:,.2f} USD khả dụng, "
                    f"giá Vàng XAU/USD & Forex Live){code_note}!"
                ),
            }

        return {
            "ok": False,
            "platform": "MT5",
            "env": "MAINNET",
            "mt5_terminal_connected": False,
            "mt5_diagnostics": diag,
            "message": diag.get("diagnosis_vi") or (
                "Không thể kết nối phần mềm MetaTrader 5 Desktop (Live). "
                "Vui lòng mở sẵn phần mềm MT5 trên Windows hoặc kiểm tra lại Số Tài Khoản (Login), Mật khẩu & Máy chủ (Server)!"
            ),
        }

    def fetch_account_snapshot(self) -> Dict[str, Any]:
        connected = self._try_connect_mt5_terminal(force=False)
        if connected and mt5 is not None:
            try:
                acct = mt5.account_info()
                if acct is not None:
                    bal = float(getattr(acct, "balance", 0.0) or 0.0)
                    eq = float(getattr(acct, "equity", bal) or bal)
                    margin = float(getattr(acct, "margin", 0.0) or 0.0)
                    free_m = float(getattr(acct, "margin_free", max(0.0, eq - margin)) or 0.0)
                    upnl = float(getattr(acct, "profit", 0.0) or 0.0)
                    with self._lock:
                        self._terminal_account_info.update({
                            "balance": bal,
                            "equity": eq,
                            "margin": margin,
                            "margin_free": free_m,
                            "profit": upnl,
                        })
                    assets = {
                        "USDT": {
                            "free": free_m,
                            "locked": margin,
                            "total": bal,
                            "wallet_source": "MT5 LIVE TERMINAL",
                        }
                    }
                    dual_summary = {
                        "spot_usdt_free": free_m if self._is_testnet else 0.0,
                        "spot_usdt_locked": margin if self._is_testnet else 0.0,
                        "spot_usdt_total": bal if self._is_testnet else 0.0,
                        "spot_earn_usdt_direct": 0.0,
                        "btc_free": 0.0,
                        "futures_wallet_balance": bal,
                        "futures_available_balance": free_m,
                        "futures_margin_used": margin,
                        "futures_unrealized_pnl": upnl,
                        "futures_equity": eq,
                        "combined_usdt_wallet": bal,
                        "combined_usdt_available": free_m,
                    }
                    return {
                        "balances": assets,
                        "dual_summary": dual_summary,
                        "fetch_ok": True,
                        "spot_ok": True,
                        "futures_ok": True,
                    }
            except Exception as e:
                self.logger.warning(f"Lỗi đọc thông tin tài khoản từ MT5 Terminal: {e}")

        if self._is_testnet:
            bal = float(self._demo_balance_usd)
            assets = {
                "USDT": {
                    "free": bal,
                    "locked": 0.0,
                    "total": bal,
                    "wallet_source": "MT5 DEMO USD",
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
        if not self._try_connect_mt5_terminal(force=False) or mt5 is None:
            return []

        active_positions: List[Dict[str, Any]] = []
        try:
            raw_positions = mt5.positions_get() or []
            acct_lev = int(self._terminal_account_info.get("leverage", 100) or 100)
            for pos in raw_positions:
                vol = float(getattr(pos, "volume", 0.0) or 0.0)
                if vol <= 0:
                    continue
                pos_type = int(getattr(pos, "type", 0) or 0)
                side = "LONG" if pos_type == getattr(mt5, "POSITION_TYPE_BUY", 0) else "SHORT"
                broker_sym = str(getattr(pos, "symbol", "XAUUSD") or "XAUUSD")
                canonical_sym = map_broker_symbol_to_canonical(broker_sym)
                entry_price = float(getattr(pos, "price_open", 0.0) or 0.0)
                mark_price = float(getattr(pos, "price_current", entry_price) or entry_price)
                econ = compute_mt5_unit_economics(canonical_sym, mark_price)
                contract_size = econ["contract_size"]
                sl_price = float(getattr(pos, "sl", 0.0) or 0.0)
                tp_price = float(getattr(pos, "tp", 0.0) or 0.0)
                upnl = float(getattr(pos, "profit", 0.0) or 0.0)
                ticket = int(getattr(pos, "ticket", 0) or 0)
                open_ts = int(getattr(pos, "time", int(time.time())) or int(time.time()))
                notional = vol * econ["margin_per_unit"]
                init_margin = notional / max(1, acct_lev)

                active_positions.append({
                    "symbol": canonical_sym,
                    "broker_symbol": broker_sym,
                    "mt5_ticket": ticket,
                    "side": side,
                    "market_mode": "FUTURES",
                    "leverage": acct_lev,
                    "amount": round(vol, 2),
                    "contract_size": contract_size,
                    "value_per_point": round(econ["value_per_point"], 6),
                    "notional_value": round(notional, 2),
                    "margin_used": round(init_margin, 2),
                    "entry_price": entry_price,
                    "mark_price": mark_price,
                    "stop_loss": sl_price,
                    "take_profit": tp_price,
                    "liq_price": 0.0,
                    "unrealized_pnl": round(upnl, 2),
                    "entry_time": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(open_ts)),
                    "is_exchange_live": True,
                })
        except Exception as e:
            self.logger.warning(f"Lỗi đồng bộ vị thế từ MT5 Terminal: {e}")

        return active_positions

    def settle_testnet_usdt_delta(self, delta_usdt: float) -> Optional[float]:
        with self._lock:
            if not self._is_testnet:
                return None
            self._demo_balance_usd = round(max(0.0, self._demo_balance_usd + float(delta_usdt)), 2)
            return self._demo_balance_usd

    def rebalance_testnet_usdt(self, target_usdt: float = 10000.0) -> float:
        with self._lock:
            if not self._is_testnet:
                snap = self.fetch_account_snapshot()
                return float(snap["dual_summary"]["combined_usdt_available"])
            self._demo_balance_usd = round(max(100.0, float(target_usdt or 10000.0)), 2)
            return self._demo_balance_usd

    def get_current_price(self, symbol: str) -> float:
        canonical = normalize_mt5_canonical_symbol(symbol)
        spec = get_mt5_contract_spec(canonical)

        if self._try_connect_mt5_terminal(force=False) and mt5 is not None:
            try:
                b_sym = resolve_mt5_broker_symbol(canonical, self._broker_symbols_cache)
                mt5.symbol_select(b_sym, True)
                tick = mt5.symbol_info_tick(b_sym)
                if tick is not None:
                    p = float(
                        getattr(tick, "last", 0.0)
                        or getattr(tick, "bid", 0.0)
                        or getattr(tick, "ask", 0.0)
                        or 0.0
                    )
                    if p > 0:
                        return self.format_price(canonical, p)
            except Exception:
                pass

        proxy_sym = spec.get("binance_proxy_symbol")
        if proxy_sym:
            try:
                proxy_price = self.market_data.get_current_price(str(proxy_sym))
                if proxy_price > 0:
                    return self.format_price(canonical, proxy_price)
            except Exception:
                pass

        return self.format_price(
            canonical,
            get_mt5_synthetic_live_price(canonical, base_price=float(spec.get("default_price", 100.0))),
        )

    @staticmethod
    def _map_mt5_timeframe(timeframe: str) -> int:
        if mt5 is None:
            return 16388
        tf = str(timeframe or "4h").strip().lower()
        mapping = {
            "1m": getattr(mt5, "TIMEFRAME_M1", 1),
            "3m": getattr(mt5, "TIMEFRAME_M3", 3),
            "5m": getattr(mt5, "TIMEFRAME_M5", 5),
            "15m": getattr(mt5, "TIMEFRAME_M15", 15),
            "30m": getattr(mt5, "TIMEFRAME_M30", 30),
            "1h": getattr(mt5, "TIMEFRAME_H1", 16385),
            "2h": getattr(mt5, "TIMEFRAME_H2", 16386),
            "4h": getattr(mt5, "TIMEFRAME_H4", 16388),
            "6h": getattr(mt5, "TIMEFRAME_H6", 16390),
            "8h": getattr(mt5, "TIMEFRAME_H8", 16392),
            "12h": getattr(mt5, "TIMEFRAME_H12", 16396),
            "1d": getattr(mt5, "TIMEFRAME_D1", 16408),
            "3d": getattr(mt5, "TIMEFRAME_D1", 16408),
            "1w": getattr(mt5, "TIMEFRAME_W1", 32769),
        }
        return int(mapping.get(tf, getattr(mt5, "TIMEFRAME_H4", 16388)))

    def fetch_ohlcv(self, symbol: str, timeframe: str, limit: int) -> List[List[Any]]:
        canonical = normalize_mt5_canonical_symbol(symbol)
        spec = get_mt5_contract_spec(canonical)

        if self._try_connect_mt5_terminal(force=False) and mt5 is not None:
            try:
                b_sym = resolve_mt5_broker_symbol(canonical, self._broker_symbols_cache)
                mt5.symbol_select(b_sym, True)
                mt5_tf = self._map_mt5_timeframe(timeframe)
                rates = mt5.copy_rates_from_pos(b_sym, mt5_tf, 0, int(limit or 200))
                if rates is not None and len(rates) > 0:
                    bars: List[List[Any]] = []
                    for r in rates:
                        bars.append([
                            int(r["time"]) * 1000,
                            float(r["open"]),
                            float(r["high"]),
                            float(r["low"]),
                            float(r["close"]),
                            float(r["tick_volume"]),
                        ])
                    return bars
            except Exception as e:
                self.logger.debug(f"Không thể đọc OHLCV trực tiếp từ MT5 cho {canonical}: {e}")

        proxy_sym = spec.get("binance_proxy_symbol")
        if proxy_sym:
            try:
                proxy_bars = self.market_data.fetch_ohlcv(str(proxy_sym), timeframe, limit)
                if proxy_bars:
                    return proxy_bars
            except Exception:
                pass

        return generate_mt5_synthetic_ohlcv(
            canonical,
            timeframe=timeframe,
            limit=limit,
            anchor_price=float(spec.get("default_price", 100.0)),
        )

    def fetch_all_usdt_tickers(
        self,
        market_mode: str = "SPOT",
        cache_ttl: float = 6.0,
    ) -> Dict[str, Dict[str, Any]]:
        now = time.time()
        with self._lock:
            if (now - self._tickers_cache_ts < cache_ttl) and self._tickers_cache:
                return {
                    sym: {**info, "market_type": market_mode}
                    for sym, info in self._tickers_cache.items()
                }

        binance_tickers: Dict[str, Dict[str, Any]] = {}
        try:
            binance_tickers = self.market_data.fetch_all_usdt_tickers(market_mode="SPOT", cache_ttl=cache_ttl)
        except Exception:
            binance_tickers = {}

        result: Dict[str, Dict[str, Any]] = {}
        for idx, sym in enumerate(MT5_DEFAULT_SYMBOLS):
            spec = get_mt5_contract_spec(sym)
            proxy_sym = spec.get("binance_proxy_symbol")
            default_p = float(spec.get("default_price", 100.0))
            vol_pct = float(spec.get("volatility_pct", 0.004))

            if not self.live_terminal_connected and proxy_sym and proxy_sym in binance_tickers:
                bt = binance_tickers[proxy_sym]
                live_p = self.format_price(sym, float(bt.get("price", default_p)))
                chg_24h = float(bt.get("change_24h", 0.0))
                high_24h = self.format_price(sym, float(bt.get("high_24h", live_p * (1.0 + vol_pct))))
                low_24h = self.format_price(sym, float(bt.get("low_24h", live_p * (1.0 - vol_pct))))
                vol_usd = max(50_000_000.0, float(bt.get("volume_usdt", 120_000_000.0)))
            else:
                live_p = self.get_current_price(sym)
                chg_24h = round(((live_p - default_p) / max(default_p, 1e-8)) * 100.0, 2)
                high_24h = self.format_price(sym, max(live_p, default_p) * (1.0 + vol_pct * 0.85))
                low_24h = self.format_price(sym, min(live_p, default_p) * (1.0 - vol_pct * 0.85))
                vol_usd = round(250_000_000.0 / (1.0 + idx * 0.25), 2)

            result[sym] = {
                "symbol": sym,
                "price": live_p,
                "change_24h": chg_24h,
                "high_24h": high_24h,
                "low_24h": low_24h,
                "volume_usdt": vol_usd,
                "market_type": market_mode,
            }

        with self._lock:
            self._tickers_cache = result
            self._tickers_cache_ts = now

        return {
            sym: {**info, "market_type": market_mode}
            for sym, info in result.items()
        }

    def get_all_usdt_symbols(self, priority_coins: Optional[List[str]] = None) -> List[str]:
        return list(MT5_DEFAULT_SYMBOLS)

    def get_market_limits(self, symbol: str, market_mode: str = "SPOT") -> Dict[str, float]:
        canonical = normalize_mt5_canonical_symbol(symbol)
        spec = get_mt5_contract_spec(canonical)
        with self._lock:
            cached_p = float((self._tickers_cache.get(canonical) or {}).get("price", 0.0) or 0.0)
            usdjpy_p = float((self._tickers_cache.get("USD/JPY") or {}).get("price", 0.0) or 0.0)
        ref_price = cached_p
        if ref_price <= 0:
            try:
                ref_price = self.get_current_price(canonical)
            except Exception:
                ref_price = float(spec.get("default_price", 100.0) or 100.0)
        econ = compute_mt5_unit_economics(canonical, ref_price, usdjpy_rate=usdjpy_p)
        return {
            "min_amount": float(spec.get("min_lot", 0.01) or 0.01),
            "min_cost": 1.0,
            "contract_size": econ["contract_size"],
            "value_per_point": econ["value_per_point"],
            "margin_per_unit": econ["margin_per_unit"],
            "is_lot_unit": 1.0,
        }

    def format_amount(self, symbol: str, amount: float, market_mode: str = "SPOT") -> float:
        val = float(amount or 0.0)
        if val <= 0:
            return 0.0
        rounded = round(round(val / 0.01) * 0.01, 2)
        return max(0.01, rounded)

    def format_price(self, symbol: str, price: float) -> float:
        spec = get_mt5_contract_spec(symbol)
        decimals = int(spec.get("price_decimals", 2))
        return round(float(price or 0.0), decimals)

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
        canonical = normalize_mt5_canonical_symbol(symbol)
        norm_side = str(side or "").strip().upper()
        if norm_side not in ("LONG", "SHORT"):
            raise OrderExecutionError(f"Chiều lệnh MT5 không hợp lệ: {side}")

        lot_amount = self.format_amount(canonical, amount, market_mode=market_mode)
        if lot_amount <= 0:
            raise OrderExecutionError(f"Khối lượng Lot MT5 không hợp lệ: {amount}")

        order_side = (
            "buy"
            if ((norm_side == "LONG" and not is_close) or (norm_side == "SHORT" and is_close))
            else "sell"
        )
        ref_price = live_price if live_price > 0 else self.get_current_price(canonical)

        if self._try_connect_mt5_terminal(force=False) and mt5 is not None:
            b_sym = resolve_mt5_broker_symbol(canonical, self._broker_symbols_cache)
            mt5.symbol_select(b_sym, True)
            tick = mt5.symbol_info_tick(b_sym)
            mt5_type = getattr(mt5, "ORDER_TYPE_BUY", 0) if order_side == "buy" else getattr(mt5, "ORDER_TYPE_SELL", 1)
            exec_price = (
                float(getattr(tick, "ask", 0.0) if order_side == "buy" else getattr(tick, "bid", 0.0))
                if tick is not None
                else 0.0
            ) or ref_price

            last_result = None
            for filling_mode in (
                getattr(mt5, "ORDER_FILLING_IOC", 1),
                getattr(mt5, "ORDER_FILLING_FOK", 0),
                getattr(mt5, "ORDER_FILLING_RETURN", 2),
            ):
                req: Dict[str, Any] = {
                    "action": getattr(mt5, "TRADE_ACTION_DEAL", 1),
                    "symbol": b_sym,
                    "volume": float(lot_amount),
                    "type": mt5_type,
                    "price": float(exec_price),
                    "deviation": 25,
                    "magic": 202605,
                    "comment": f"QuantTerminal {'CLOSE' if is_close else norm_side}",
                    "type_time": getattr(mt5, "ORDER_TIME_GTC", 0),
                    "type_filling": filling_mode,
                }
                res = mt5.order_send(req)
                last_result = res
                if res is not None and getattr(res, "retcode", 0) == getattr(mt5, "TRADE_RETCODE_DONE", 10009):
                    fill_p = float(getattr(res, "price", 0.0) or exec_price)
                    ticket_id = int(getattr(res, "order", 0) or getattr(res, "deal", 0) or int(time.time() * 1000))
                    return {
                        "id": str(ticket_id),
                        "mt5_ticket": ticket_id,
                        "price": fill_p,
                        "average": fill_p,
                        "filled": lot_amount,
                        "side": order_side,
                        "status": "closed",
                        "live_ref_price": fill_p,
                        "simulated": False,
                    }

            if not self._is_testnet:
                retcode = getattr(last_result, "retcode", "N/A") if last_result else "NO_RESPONSE"
                comment = getattr(last_result, "comment", "Không rõ nguyên nhân") if last_result else "order_send trả về None"
                raise OrderExecutionError(
                    f"Máy chủ MetaTrader 5 từ chối lệnh {order_side.upper()} {lot_amount} Lot {b_sym} "
                    f"(retcode={retcode}): {comment}"
                )

        if not self._is_testnet:
            diag = self.get_mt5_diagnostics()
            raise OrderExecutionError(
                diag.get("diagnosis_vi")
                or "Chưa kết nối được phần mềm MetaTrader 5 Desktop (Live). Vui lòng mở MT5 hoặc kiểm tra Login/Server!"
            )

        # High-Fidelity MT5 Demo Engine (khi chạy Testnet/Demo mà chưa mở terminal64.exe)
        demo_ticket = f"MT5-DEMO-{int(time.time() * 1000)}"
        return {
            "id": demo_ticket,
            "price": ref_price,
            "average": ref_price,
            "filled": lot_amount,
            "side": order_side,
            "status": "closed",
            "live_ref_price": ref_price,
            "simulated": True,
        }

    def modify_position_sl_tp(
        self,
        position: Dict[str, Any],
        new_sl: float,
        new_tp: float,
    ) -> bool:
        """Đẩy cập nhật SL/TP trực tiếp lên máy chủ MT5 qua TRADE_ACTION_SLTP khi kết nối MT5 Terminal."""
        if not self._try_connect_mt5_terminal(force=False) or mt5 is None:
            return bool(self._is_testnet)

        try:
            canonical = normalize_mt5_canonical_symbol(str(position.get("symbol", "XAU/USD")))
            b_sym = str(position.get("broker_symbol") or resolve_mt5_broker_symbol(canonical, self._broker_symbols_cache))
            ticket = int(position.get("mt5_ticket", 0) or 0)
            raw_oid = str(position.get("entry_order_id", "") or "")
            if ticket <= 0 and raw_oid.isdigit():
                ticket = int(raw_oid)

            if ticket <= 0:
                for p in mt5.positions_get(symbol=b_sym) or []:
                    ticket = int(getattr(p, "ticket", 0) or 0)
                    if ticket > 0:
                        break

            if ticket <= 0:
                return False

            req = {
                "action": getattr(mt5, "TRADE_ACTION_SLTP", 6),
                "position": ticket,
                "symbol": b_sym,
                "sl": float(self.format_price(canonical, new_sl)) if new_sl > 0 else 0.0,
                "tp": float(self.format_price(canonical, new_tp)) if new_tp > 0 else 0.0,
            }
            res = mt5.order_send(req)
            return bool(res is not None and getattr(res, "retcode", 0) == getattr(mt5, "TRADE_RETCODE_DONE", 10009))
        except Exception as e:
            self.logger.warning(f"Không thể đẩy SL/TP trực tiếp lên MT5 Server: {e}")
            return False

    modify_position_tp_sl = modify_position_sl_tp

    # ------------------------------------------------------------------
    # Exness MT5 Live Bridge Helpers (Android Mt5ExchangeStrategy / Remote)
    # 100% an toàn khi chạy trên Linux VPS (mt5 is None) — không bao giờ crash.
    # ------------------------------------------------------------------
    @staticmethod
    def _extract_rate_field(rate_row: Any, field: str, default: Any = 0.0) -> Any:
        if isinstance(rate_row, dict):
            return rate_row.get(field, default)
        try:
            return rate_row[field]
        except (TypeError, KeyError, IndexError, ValueError):
            return getattr(rate_row, field, default)

    def resolve_broker_symbol_with_suffix(self, symbol: str, suffix: str = "m") -> str:
        """
        Khớp mã Exness MT5 ưu tiên đúng hậu tố tài khoản:
        - Exness Standard: suffix='m' (VD: XAUUSDm, EURUSDm, USTECm, USOILm)
        - Exness Cent: suffix='c' (VD: XAUUSDc, EURUSDc)
        - Exness Pro / Raw Spread: suffix='' (VD: XAUUSD, EURUSD)
        Thử dò trực tiếp qua mt5.symbol_select(...) theo thứ tự ưu tiên trước khi fallback sang alias sàn.
        """
        raw_input = str(symbol or "XAU/USD").strip()
        canonical = normalize_mt5_canonical_symbol(raw_input)
        spec = get_mt5_contract_spec(canonical)
        bare = canonical.replace("/", "")
        clean_suffix = str("" if suffix is None else suffix).strip()

        aliases: List[str] = list(spec.get("broker_aliases", []))
        exness_root_map: Dict[str, List[str]] = {
            "XAU/USD": ["XAUUSD", "GOLD"],
            "XAG/USD": ["XAGUSD", "SILVER"],
            "WTI/USD": ["USOIL", "WTIUSD", "XTIUSD"],
            "NAS100": ["USTEC", "NAS100", "US100"],
            "SPX500": ["US500", "SPX500", "SP500"],
            "US30": ["US30", "DJ30", "WS30"],
        }
        primary_roots = list(exness_root_map.get(canonical, [bare]))
        if bare not in primary_roots:
            primary_roots.insert(0, bare)

        candidates: List[str] = []
        seen_lower = set()

        def _add_cand(sym_name: str) -> None:
            s = str(sym_name or "").strip()
            if not s:
                return
            key = s.lower()
            if key not in seen_lower:
                seen_lower.add(key)
                candidates.append(s)

        # 1. Ưu tiên cao nhất: ứng viên gắn đúng suffix mong muốn (Exness m / c / rỗng Pro-Raw)
        if clean_suffix:
            _add_cand(f"{bare}{clean_suffix}")
            for root in primary_roots:
                _add_cand(f"{root}{clean_suffix}")
            for alias in aliases:
                if alias.endswith(clean_suffix):
                    _add_cand(alias)
        else:
            _add_cand(bare)
            for root in primary_roots:
                _add_cand(root)

        # 2. Nếu người dùng truyền trực tiếp tên mã broker (VD: XAUUSDm, USTECm)
        raw_no_slash = raw_input.replace("/", "")
        if raw_no_slash:
            _add_cand(raw_no_slash)

        # 3. Các alias dự phòng của broker
        for alias in aliases:
            _add_cand(alias)
        for fallback_sfx in ("m", "c", "", ".pro", ".raw"):
            _add_cand(f"{bare}{fallback_sfx}")

        avail_map = {s.lower(): s for s in self._broker_symbols_cache if s}

        if mt5 is not None and self._try_connect_mt5_terminal(force=False):
            selected_set = getattr(self, "_selected_broker_symbols", None)
            if selected_set is None:
                selected_set = set()
                self._selected_broker_symbols = selected_set

            for cand in candidates:
                probe_sym = avail_map.get(cand.lower(), cand)
                if probe_sym in selected_set:
                    self._last_resolved_broker_symbol = probe_sym
                    return probe_sym
                try:
                    if mt5.symbol_select(probe_sym, True):
                        selected_set.add(probe_sym)
                        self._last_resolved_broker_symbol = probe_sym
                        return probe_sym
                except Exception:
                    continue

            fallback_sym = resolve_mt5_broker_symbol(canonical, self._broker_symbols_cache)
            try:
                if mt5.symbol_select(fallback_sym, True):
                    selected_set.add(fallback_sym)
            except Exception:
                pass
            self._last_resolved_broker_symbol = fallback_sym
            return fallback_sym

        # Khi mt5 không có mặt (Linux VPS) hoặc chưa kết nối terminal
        for cand in candidates:
            if cand.lower() in avail_map:
                resolved = avail_map[cand.lower()]
                self._last_resolved_broker_symbol = resolved
                return resolved

        resolved = candidates[0] if candidates else f"{bare}{clean_suffix}"
        self._last_resolved_broker_symbol = resolved
        return resolved

    def fetch_live_candles_for_bridge(
        self,
        symbol: str,
        timeframe: str = "15m",
        limit: int = 160,
        suffix: str = "m",
    ) -> List[Dict[str, Any]]:
        """
        Đọc chuỗi nến thật trực tiếp từ Exness MT5 Terminal qua mt5.copy_rates_from_pos(...).
        Trả về danh sách nến sắp xếp tăng dần tuyệt đối theo timestamp ms:
        [{"time": int(ts_ms), "open": float, "high": float, "low": float, "close": float, "volume": float}]
        Trả về [] an toàn (không crash) nếu mt5 chưa cài đặt (Linux VPS) hoặc terminal chưa kết nối.
        """
        if mt5 is None or not self._try_connect_mt5_terminal(force=False):
            return []

        try:
            canonical = normalize_mt5_canonical_symbol(symbol)
            b_sym = self.resolve_broker_symbol_with_suffix(canonical, suffix=suffix)
            selected_set = getattr(self, "_selected_broker_symbols", None)
            if selected_set is None or b_sym not in selected_set:
                if mt5.symbol_select(b_sym, True) and selected_set is not None:
                    selected_set.add(b_sym)
            mt5_tf = self._map_mt5_timeframe(timeframe)
            safe_limit = max(1, min(2000, int(limit or 160)))
            rates = mt5.copy_rates_from_pos(b_sym, mt5_tf, 0, safe_limit)
            if rates is None or len(rates) == 0:
                self._record_mt5_last_error()
                return []

            by_time: Dict[int, Dict[str, Any]] = {}
            for r in rates:
                raw_t = int(self._extract_rate_field(r, "time", 0) or 0)
                if raw_t <= 0:
                    continue
                ts_ms = raw_t * 1000 if raw_t < 10_000_000_000 else raw_t
                vol_val = (
                    self._extract_rate_field(r, "tick_volume", 0.0)
                    or self._extract_rate_field(r, "real_volume", 0.0)
                    or self._extract_rate_field(r, "volume", 0.0)
                    or 0.0
                )
                by_time[ts_ms] = {
                    "time": int(ts_ms),
                    "open": float(self._extract_rate_field(r, "open", 0.0) or 0.0),
                    "high": float(self._extract_rate_field(r, "high", 0.0) or 0.0),
                    "low": float(self._extract_rate_field(r, "low", 0.0) or 0.0),
                    "close": float(self._extract_rate_field(r, "close", 0.0) or 0.0),
                    "volume": float(vol_val),
                }

            return [by_time[t] for t in sorted(by_time.keys())]
        except Exception as e:
            self.logger.warning(f"Lỗi đọc nến Exness MT5 Live cho {symbol} ({timeframe}): {e}")
            return []

    def fetch_live_tickers_for_bridge(
        self,
        symbols: Optional[List[str]] = None,
        suffix: str = "m",
    ) -> Dict[str, Any]:
        """
        Đọc giá Bid/Ask/Last/Mid/Spread thời gian thực trực tiếp từ Exness MT5 Terminal qua mt5.symbol_info_tick(...).
        Trả về cấu trúc chuẩn hóa an toàn (không crash trên Linux VPS khi mt5 is None).
        """
        if mt5 is None or not self._try_connect_mt5_terminal(force=False):
            return {
                "ok": False,
                "source": "EXNESS_MT5_LIVE",
                "tickers": {},
                "message": self._build_vietnamese_mt5_diagnosis(),
            }

        if isinstance(symbols, str):
            raw_list = [s.strip() for s in symbols.replace(";", ",").split(",") if s.strip()]
        elif symbols:
            raw_list = [str(s).strip() for s in symbols if str(s).strip()]
        else:
            raw_list = list(MT5_DEFAULT_SYMBOLS)

        tickers: Dict[str, Dict[str, Any]] = {}
        try:
            for raw_sym in raw_list:
                canonical = normalize_mt5_canonical_symbol(raw_sym)
                b_sym = self.resolve_broker_symbol_with_suffix(canonical, suffix=suffix)
                try:
                    mt5.symbol_select(b_sym, True)
                    tick = mt5.symbol_info_tick(b_sym)
                except Exception:
                    continue
                if tick is None:
                    continue

                bid = float(getattr(tick, "bid", 0.0) or 0.0)
                ask = float(getattr(tick, "ask", 0.0) or 0.0)
                last = float(getattr(tick, "last", 0.0) or 0.0)
                mid = (bid + ask) / 2.0 if (bid > 0 and ask > 0) else (last or bid or ask)
                effective_price = last if last > 0 else mid
                if effective_price <= 0:
                    continue

                spread = round(max(0.0, ask - bid), 6) if (bid > 0 and ask > 0) else 0.0
                time_msc = int(getattr(tick, "time_msc", 0) or 0)
                if time_msc <= 0:
                    raw_time = int(getattr(tick, "time", 0) or 0)
                    time_msc = raw_time * 1000 if raw_time > 0 else int(time.time() * 1000)

                tickers[canonical] = {
                    "symbol": canonical,
                    "broker_symbol": b_sym,
                    "price": self.format_price(canonical, effective_price),
                    "bid": self.format_price(canonical, bid) if bid > 0 else 0.0,
                    "ask": self.format_price(canonical, ask) if ask > 0 else 0.0,
                    "last": self.format_price(canonical, last if last > 0 else mid),
                    "mid": self.format_price(canonical, mid) if mid > 0 else 0.0,
                    "spread": spread,
                    "time_msc": time_msc,
                }
        except Exception as e:
            self.logger.warning(f"Lỗi đọc Ticker Exness MT5 Live: {e}")
            return {
                "ok": False,
                "source": "EXNESS_MT5_LIVE",
                "tickers": tickers,
                "message": f"Lỗi đọc Ticker Exness MT5: {e}",
            }

        return {
            "ok": len(tickers) > 0,
            "source": "EXNESS_MT5_LIVE",
            "tickers": tickers,
            "message": "OK" if tickers else "Không đọc được giá Tick live từ Exness MT5 Terminal.",
        }

    def fetch_live_tick_for_bridge(
        self,
        symbol: str,
        suffix: str = "m",
    ) -> Dict[str, Any]:
        """
        Đọc nhanh 1 Tick Bid/Ask/Mid/Spread trực tiếp từ Exness MT5 Terminal qua mt5.symbol_info_tick(...).
        Cache ánh xạ broker_symbol & trạng thái symbol_select theo từng mã để polling 150ms gần như 0ms lag.
        Tuyệt đối KHÔNG sinh giá giả (100.0 / synthetic) khi MT5 Terminal ngắt kết nối hoặc không có tick.
        """
        canonical = normalize_mt5_canonical_symbol(symbol)
        clean_suffix = str("" if suffix is None else suffix).strip()

        if mt5 is None:
            return {
                "ok": False,
                "source": "EXNESS_MT5_LIVE",
                "symbol": canonical,
                "message": self._build_vietnamese_mt5_diagnosis(),
            }

        if not self.live_terminal_connected:
            if not self._try_connect_mt5_terminal(force=False):
                return {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "symbol": canonical,
                    "message": self._build_vietnamese_mt5_diagnosis(),
                }

        cache_key = (canonical, clean_suffix)
        with self._lock:
            resolved_cache = getattr(self, "_resolved_symbol_cache", None)
            if resolved_cache is None:
                resolved_cache = {}
                self._resolved_symbol_cache = resolved_cache
            selected_set = getattr(self, "_selected_broker_symbols", None)
            if selected_set is None:
                selected_set = set()
                self._selected_broker_symbols = selected_set
            broker_sym = resolved_cache.get(cache_key)

        try:
            if not broker_sym:
                broker_sym = self.resolve_broker_symbol_with_suffix(canonical, suffix=clean_suffix)
                with self._lock:
                    resolved_cache[cache_key] = broker_sym

            with self._lock:
                is_selected = broker_sym in selected_set
            if not is_selected:
                if mt5.symbol_select(broker_sym, True):
                    with self._lock:
                        selected_set.add(broker_sym)

            tick = mt5.symbol_info_tick(broker_sym)
            if tick is None:
                # Thử chọn lại symbol đúng 1 lần phòng trường hợp Market Watch vừa reset
                with self._lock:
                    selected_set.discard(broker_sym)
                if mt5.symbol_select(broker_sym, True):
                    with self._lock:
                        selected_set.add(broker_sym)
                    tick = mt5.symbol_info_tick(broker_sym)

            if tick is None:
                self._record_mt5_last_error()
                if hasattr(mt5, "terminal_info"):
                    try:
                        if mt5.terminal_info() is None:
                            with self._lock:
                                self.live_terminal_connected = False
                                selected_set.clear()
                                resolved_cache.clear()
                    except Exception:
                        pass
                return {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "symbol": canonical,
                    "broker_symbol": broker_sym,
                    "message": f"Không có dữ liệu tick trực tiếp từ Exness MT5 cho {broker_sym}.",
                }

            bid = float(getattr(tick, "bid", 0.0) or 0.0)
            ask = float(getattr(tick, "ask", 0.0) or 0.0)
            last = float(getattr(tick, "last", 0.0) or 0.0)
            if bid <= 0.0 and ask <= 0.0:
                if last > 0.0:
                    bid = last
                    ask = last
                else:
                    return {
                        "ok": False,
                        "source": "EXNESS_MT5_LIVE",
                        "symbol": canonical,
                        "broker_symbol": broker_sym,
                        "message": f"Giá tick Exness MT5 cho {broker_sym} chưa sẵn sàng (bid=0, ask=0).",
                    }
            elif bid <= 0.0:
                bid = ask
            elif ask <= 0.0:
                ask = bid

            if not (math.isfinite(bid) and math.isfinite(ask)) or bid <= 0.0 or ask <= 0.0:
                return {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "symbol": canonical,
                    "broker_symbol": broker_sym,
                    "message": f"Giá tick Exness MT5 cho {broker_sym} không hợp lệ.",
                }

            tick_time_ms = int(getattr(tick, "time_msc", 0) or 0)
            if tick_time_ms <= 0:
                raw_time = int(getattr(tick, "time", 0) or 0)
                tick_time_ms = raw_time * 1000 if raw_time > 0 else int(time.time() * 1000)

            self._last_resolved_broker_symbol = broker_sym
            return {
                "ok": True,
                "source": "EXNESS_MT5_LIVE",
                "symbol": canonical,
                "broker_symbol": broker_sym,
                "bid": bid,
                "ask": ask,
                "mid": round((bid + ask) / 2.0, 6),
                "spread": round(max(0.0, ask - bid), 6),
                "time_ms": tick_time_ms,
            }
        except Exception as e:
            self.logger.warning(f"Lỗi đọc Tick Exness MT5 Live cho {canonical}: {e}")
            return {
                "ok": False,
                "source": "EXNESS_MT5_LIVE",
                "symbol": canonical,
                "message": f"Lỗi đọc Tick Exness MT5 cho {canonical}: {e}",
            }

    def modify_position_sltp_for_bridge(
        self,
        symbol: str,
        side: str,
        sl: float,
        tp: float,
        suffix: str = "m",
        ticket: int = 0,
    ) -> Dict[str, Any]:
        """
        Tìm các vị thế MT5 đang mở khớp với (symbol, side[, ticket]) qua mt5.positions_get(...)
        và gửi lệnh TRADE_ACTION_SLTP để máy chủ Exness MT5 tự bảo vệ SL/TP trên từng tick.
        100% an toàn khi mt5 không tồn tại (Linux VPS) hoặc terminal chưa kết nối.
        """
        canonical = normalize_mt5_canonical_symbol(symbol)
        b_sym = self.resolve_broker_symbol_with_suffix(canonical, suffix=suffix)
        norm_side = str(side or "").strip().upper()

        if mt5 is None or not self._try_connect_mt5_terminal(force=False):
            return {
                "ok": False,
                "symbol": canonical,
                "broker_symbol": b_sym,
                "side": norm_side or "ANY",
                "sl": float(sl or 0.0),
                "tp": float(tp or 0.0),
                "modified_tickets": [],
                "message": self._build_vietnamese_mt5_diagnosis(),
            }

        try:
            buy_type = getattr(mt5, "POSITION_TYPE_BUY", 0)
            sell_type = getattr(mt5, "POSITION_TYPE_SELL", 1)
            expected_type: Optional[int] = None
            if norm_side in ("LONG", "BUY"):
                expected_type = buy_type
            elif norm_side in ("SHORT", "SELL"):
                expected_type = sell_type

            raw_positions = list(mt5.positions_get(symbol=b_sym) or [])
            if not raw_positions:
                all_positions = list(mt5.positions_get() or [])
                raw_positions = [
                    p
                    for p in all_positions
                    if map_broker_symbol_to_canonical(str(getattr(p, "symbol", "") or "")) == canonical
                ]

            matched_positions = []
            target_ticket = int(ticket or 0)
            for p in raw_positions:
                pos_ticket = int(getattr(p, "ticket", 0) or 0)
                if pos_ticket <= 0:
                    continue
                if target_ticket > 0 and pos_ticket != target_ticket:
                    continue
                if expected_type is not None and int(getattr(p, "type", -1)) != expected_type:
                    continue
                matched_positions.append(p)

            if not matched_positions:
                return {
                    "ok": False,
                    "symbol": canonical,
                    "broker_symbol": b_sym,
                    "side": norm_side or "ANY",
                    "sl": float(sl or 0.0),
                    "tp": float(tp or 0.0),
                    "modified_tickets": [],
                    "message": f"Không tìm thấy vị thế Exness MT5 đang mở khớp với {canonical} ({norm_side or 'ANY'}).",
                }

            sl_val = float(self.format_price(canonical, sl)) if (sl is not None and float(sl) > 0) else 0.0
            tp_val = float(self.format_price(canonical, tp)) if (tp is not None and float(tp) > 0) else 0.0
            done_codes = {
                int(getattr(mt5, "TRADE_RETCODE_DONE", 10009)),
                int(getattr(mt5, "TRADE_RETCODE_NO_CHANGES", 10025)),
            }

            modified_tickets: List[int] = []
            errors: List[str] = []
            for p in matched_positions:
                pos_ticket = int(getattr(p, "ticket", 0) or 0)
                pos_bsym = str(getattr(p, "symbol", b_sym) or b_sym)
                req = {
                    "action": getattr(mt5, "TRADE_ACTION_SLTP", 6),
                    "position": pos_ticket,
                    "symbol": pos_bsym,
                    "sl": sl_val,
                    "tp": tp_val,
                }
                res = mt5.order_send(req)
                retcode = int(getattr(res, "retcode", 0) or 0) if res is not None else -1
                if res is not None and retcode in done_codes:
                    modified_tickets.append(pos_ticket)
                else:
                    comment = str(getattr(res, "comment", "order_send failed") if res is not None else "order_send returned None")
                    errors.append(f"#{pos_ticket} (retcode={retcode}: {comment})")

            ok = len(modified_tickets) > 0
            return {
                "ok": ok,
                "symbol": canonical,
                "broker_symbol": b_sym,
                "side": norm_side or "ANY",
                "sl": sl_val,
                "tp": tp_val,
                "modified_tickets": modified_tickets,
                "errors": errors,
                "message": (
                    f"Đã cập nhật SL={sl_val} / TP={tp_val} trực tiếp trên máy chủ Exness MT5 "
                    f"cho {len(modified_tickets)} vị thế ({b_sym})."
                    if ok
                    else f"Máy chủ Exness MT5 từ chối cập nhật SL/TP cho {b_sym}: {'; '.join(errors)}"
                ),
            }
        except Exception as e:
            self.logger.warning(f"Lỗi modify_position_sltp_for_bridge ({symbol}): {e}")
            return {
                "ok": False,
                "symbol": canonical,
                "broker_symbol": b_sym,
                "side": norm_side or "ANY",
                "sl": float(sl or 0.0),
                "tp": float(tp or 0.0),
                "modified_tickets": [],
                "message": f"Lỗi gửi TRADE_ACTION_SLTP lên Exness MT5: {e}",
            }

    def get_platform_info(self) -> Dict[str, Any]:
        return {
            "platform": "MT5",
            "label": "MetaTrader 5 (MT5)",
            "unit_label": "Lot",
            "quote_currency": "USD",
            "mt5_terminal_connected": bool(self.live_terminal_connected),
            "account_info": dict(self._terminal_account_info) if self.live_terminal_connected else {},
            "mt5_diagnostics": self.get_mt5_diagnostics(),
        }
