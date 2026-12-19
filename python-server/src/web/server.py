import copy
import hmac
import inspect
import json
import math
import os
import sys
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import parse_qs, unquote, urlparse

from src.engine.bot_controller import API_VERSION, DashboardBotController
from src.exchange.mt5_symbol_mapper import normalize_mt5_canonical_symbol
from src.web.action_handler import ApiActionDispatcher, parse_optional_int, parse_safe_float
from src.web.workers import BackgroundWorkerManager

STATIC_DIR = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "static"))

CONTENT_TYPES = {
    ".js": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".html": "text/html; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".ico": "image/x-icon",
}


class ReusableThreadingHTTPServer(ThreadingHTTPServer):
    """ThreadingHTTPServer cho phép tái sử dụng cổng nhanh và tự thoát các daemon thread khi tắt server."""

    allow_reuse_address = True
    daemon_threads = True
    request_queue_size = 64

    def __init__(
        self,
        server_address,
        handler_cls,
        controller: DashboardBotController,
        action_dispatcher: ApiActionDispatcher,
    ):
        self.controller = controller
        self.action_dispatcher = action_dispatcher
        self.started_at: float = time.time()
        super().__init__(server_address, handler_cls)

    def handle_error(self, request, client_address) -> None:
        exc_type, _exc_val, _tb = sys.exc_info()
        if exc_type is not None and issubclass(
            exc_type, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError)
        ):
            return
        super().handle_error(request, client_address)


class DashboardRequestHandler(BaseHTTPRequestHandler):
    """
    Xử lý HTTP tĩnh (/static/*, /) và các API JSON:
    - Desktop/Web Dashboard: /api/health, /api/status, /api/action
    - 24/7 Remote Cloud Engine: /api/remote/health, /api/remote/state, /api/remote/action
    - Exness MT5 Live Bridge: /api/mt5/candles, /api/mt5/tickers, /api/positions, /api/mt5/modify_sltp
    """

    def log_message(self, format, *args):
        pass

    def _send_json(self, payload: Any, status: int = 200) -> None:
        raw = json.dumps(payload, ensure_ascii=False, default=str).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass

    def _check_remote_auth(self) -> bool:
        """
        Xác thực tùy chọn cho chế độ Cloud/VPS 24/7 bằng QUANT_SERVER_TOKEN:
        - Nếu QUANT_SERVER_TOKEN rỗng (chế độ Desktop Localhost): cho phép truy cập như cũ.
        - Nếu QUANT_SERVER_TOKEN được thiết lập: bắt buộc khớp X-Quant-Token hoặc Authorization: Bearer <token>
          bằng hmac.compare_digest; trả về HTTP 401 khi thiếu hoặc sai token.
        """
        expected_token = os.environ.get("QUANT_SERVER_TOKEN", "").strip()
        if not expected_token:
            return True

        candidates: List[str] = []
        x_token = (self.headers.get("X-Quant-Token") or "").strip()
        if x_token:
            candidates.append(x_token)

        auth_header = (self.headers.get("Authorization") or "").strip()
        if auth_header.lower().startswith("bearer "):
            bearer_token = auth_header[7:].strip()
            if bearer_token:
                candidates.append(bearer_token)

        expected_bytes = expected_token.encode("utf-8")
        for cand in candidates:
            if hmac.compare_digest(cand.encode("utf-8"), expected_bytes):
                return True

        self._send_json(
            {"ok": False, "message": "Unauthorized — thiếu hoặc sai QUANT_SERVER_TOKEN"},
            status=401,
        )
        return False

    def _resolve_mt5_adapter(self, create_if_missing: bool = True) -> Optional[Any]:
        ctrl = getattr(self.server, "controller", None)
        if ctrl is None:
            return None

        explicit = getattr(ctrl, "mt5_adapter", None)
        if explicit is not None:
            return explicit

        client_obj = getattr(ctrl, "client", None)
        if client_obj is None:
            return None

        if hasattr(client_obj, "get_mt5_adapter"):
            try:
                return client_obj.get_mt5_adapter(create_if_missing=create_if_missing)
            except Exception:
                return None

        if hasattr(client_obj, "fetch_live_candles_for_bridge"):
            return client_obj

        adapters = getattr(client_obj, "_adapters", None)
        if isinstance(adapters, dict) and "MT5" in adapters:
            return adapters["MT5"]

        return None

    def _is_mt5_exness_connected(self, ctrl: Any) -> bool:
        mt5_adapter = self._resolve_mt5_adapter(create_if_missing=False)
        if mt5_adapter is not None:
            return bool(getattr(mt5_adapter, "live_terminal_connected", False))

        client_obj = getattr(ctrl, "client", None)
        if client_obj is not None and hasattr(client_obj, "get_platform_info"):
            try:
                p_info = client_obj.get_platform_info()
                if isinstance(p_info, dict) and "mt5_terminal_connected" in p_info:
                    return bool(p_info.get("mt5_terminal_connected"))
            except Exception:
                pass
        return False

    def _get_uptime_sec(self) -> float:
        started_at = float(getattr(self.server, "started_at", time.time()) or time.time())
        return round(max(0.0, time.time() - started_at), 2)

    def _build_remote_health_payload(self) -> Dict[str, Any]:
        ctrl = getattr(self.server, "controller", None)
        client_obj = getattr(ctrl, "client", None)
        plat = (
            getattr(client_obj, "active_platform", None)
            or getattr(client_obj, "_active_platform", None)
            or getattr(ctrl, "active_platform", "BINANCE")
        )
        auto_trader_obj = getattr(ctrl, "auto_trader", None)
        auto_flag = (
            bool(getattr(auto_trader_obj, "enabled", getattr(auto_trader_obj, "_enabled", False)))
            if auto_trader_obj is not None
            else bool(getattr(ctrl, "auto_trading", False))
        )

        acct: Dict[str, Any] = {}
        if ctrl is not None and hasattr(ctrl, "get_account_summary"):
            try:
                raw_acct = ctrl.get_account_summary()
                if isinstance(raw_acct, dict):
                    acct = raw_acct
            except Exception:
                acct = {}

        state_obj = getattr(ctrl, "state", {})
        positions_list = state_obj.get("positions", []) if isinstance(state_obj, dict) else []
        open_positions_count = int(
            acct.get("open_positions_count", len(positions_list) if isinstance(positions_list, list) else 0) or 0
        )
        total_equity_usd = float(acct.get("total_equity", acct.get("wallet_balance", 0.0)) or 0.0)
        unrealized_pnl_usd = float(acct.get("unrealized_pnl", 0.0) or 0.0)

        return {
            "ok": True,
            "api_version": API_VERSION,
            "platform": str(plat or "BINANCE"),
            "auto_trading": auto_flag,
            "open_positions_count": open_positions_count,
            "total_equity_usd": round(total_equity_usd, 2),
            "unrealized_pnl_usd": round(unrealized_pnl_usd, 2),
            "mt5_exness_connected": self._is_mt5_exness_connected(ctrl),
            "uptime_sec": self._get_uptime_sec(),
            "message": "Quant Bot Server 24/7 đang hoạt động ổn định",
        }

    def _build_remote_state_payload(self) -> Dict[str, Any]:
        ctrl = getattr(self.server, "controller", None)
        lock = getattr(ctrl, "lock", None)

        def _collect() -> Dict[str, Any]:
            client_obj = getattr(ctrl, "client", None)
            plat = (
                getattr(client_obj, "active_platform", None)
                or getattr(client_obj, "_active_platform", None)
                or getattr(ctrl, "active_platform", "BINANCE")
            )
            is_testnet = bool(getattr(client_obj, "is_testnet", True)) if client_obj is not None else True

            acct: Dict[str, Any] = {}
            if ctrl is not None and hasattr(ctrl, "get_account_summary"):
                try:
                    raw_acct = ctrl.get_account_summary()
                    if isinstance(raw_acct, dict):
                        acct = raw_acct
                except Exception:
                    acct = {}

            raw_state = getattr(ctrl, "state", {}) if ctrl is not None else {}
            positions = copy.deepcopy(raw_state.get("positions", [])) if isinstance(raw_state, dict) else []
            if not isinstance(positions, list):
                positions = []

            raw_history = getattr(ctrl, "trade_history", None)
            if raw_history is None and isinstance(raw_state, dict):
                raw_history = raw_state.get("trade_history", [])
            history_list = list(raw_history or []) if isinstance(raw_history, list) else []
            recent_history = copy.deepcopy(history_list[:20])

            sl_keywords = ("SL", "STOP", "DỪNG LỖ", "BREAKEVEN", "HÒA VỐN")
            recent_sl_history = [
                copy.deepcopy(item)
                for item in history_list
                if isinstance(item, dict)
                and any(
                    kw in str(item.get("reason", item.get("close_reason", "")) or "").upper()
                    for kw in sl_keywords
                )
            ][:20]

            auto_trader_obj = getattr(ctrl, "auto_trader", None)
            auto_status: Dict[str, Any] = {}
            if auto_trader_obj is not None and hasattr(auto_trader_obj, "get_status"):
                try:
                    st = auto_trader_obj.get_status()
                    if isinstance(st, dict):
                        auto_status = st
                except Exception:
                    auto_status = {}
            auto_flag = (
                bool(auto_status.get("enabled", getattr(auto_trader_obj, "_enabled", False)))
                if auto_trader_obj is not None
                else bool(getattr(ctrl, "auto_trading", False))
            )

            wallet_bal = round(float(acct.get("wallet_balance", 0.0) or 0.0), 2)
            avail_bal = round(float(acct.get("available_balance", wallet_bal) or 0.0), 2)
            total_eq = round(float(acct.get("total_equity", wallet_bal) or 0.0), 2)
            upnl = round(float(acct.get("unrealized_pnl", 0.0) or 0.0), 2)
            rpnl = round(float(acct.get("realized_pnl_total", getattr(ctrl, "realized_pnl_total", 0.0)) or 0.0), 2)
            margin_used = round(float(acct.get("margin_used", 0.0) or 0.0), 2)
            quote_ccy = str(acct.get("quote_currency") or ("USD" if str(plat).upper() == "MT5" else "USDT"))

            return {
                "ok": True,
                "api_version": API_VERSION,
                "platform": str(plat or "BINANCE"),
                "is_testnet": is_testnet,
                "symbol": str(getattr(ctrl, "symbol", "BTC/USDT") or "BTC/USDT"),
                "timeframe": str(getattr(ctrl, "timeframe", "4h") or "4h"),
                "market_mode": str(getattr(ctrl, "market_mode", "FUTURES") or "FUTURES"),
                "leverage": int(getattr(ctrl, "leverage", 5) or 5),
                "updated_at": str(getattr(ctrl, "updated_at", "") or ""),
                "uptime_sec": self._get_uptime_sec(),
                "mt5_exness_connected": self._is_mt5_exness_connected(ctrl),
                "open_positions_count": len(positions),
                "positions": positions,
                "total_equity_usd": total_eq,
                "wallet_balance_usd": wallet_bal,
                "available_balance_usd": avail_bal,
                "unrealized_pnl_usd": upnl,
                "realized_pnl_usd": rpnl,
                "margin_used_usd": margin_used,
                "quote_currency": quote_ccy,
                "equity": {
                    "wallet_balance": wallet_bal,
                    "available_balance": avail_bal,
                    "total_equity_usd": total_eq,
                    "unrealized_pnl_usd": upnl,
                    "realized_pnl_usd": rpnl,
                    "margin_used": margin_used,
                    "quote_currency": quote_ccy,
                },
                "auto_trading": auto_flag,
                "auto_bot": auto_status,
                "recent_history": recent_history,
                "recent_sl_history": recent_sl_history,
            }

        if lock is not None:
            with lock:
                return _collect()
        return _collect()

    def _handle_mt5_candles_get(self, qs: Dict[str, List[str]]) -> None:
        raw_symbol = (qs.get("symbol", ["XAU/USD"])[0] or "XAU/USD").strip()
        canonical = normalize_mt5_canonical_symbol(raw_symbol)
        timeframe = (qs.get("timeframe", qs.get("tf", ["15m"]))[0] or "15m").strip().lower()
        limit_val, ok_lim = parse_optional_int(qs, "limit", 160)
        limit = max(1, min(2000, limit_val if ok_lim and limit_val > 0 else 160))
        suffix = qs["suffix"][0].strip() if "suffix" in qs else "m"

        mt5_adapter = self._resolve_mt5_adapter(create_if_missing=True)
        if mt5_adapter is None or not hasattr(mt5_adapter, "fetch_live_candles_for_bridge"):
            self._send_json(
                {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "symbol": canonical,
                    "broker_symbol": "",
                    "timeframe": timeframe,
                    "candles": [],
                    "message": "Bộ chuyển đổi Exness MT5 chưa khả dụng trên máy chủ này.",
                },
                status=503,
            )
            return

        broker_sym = (
            mt5_adapter.resolve_broker_symbol_with_suffix(canonical, suffix=suffix)
            if hasattr(mt5_adapter, "resolve_broker_symbol_with_suffix")
            else canonical.replace("/", "")
        )
        candles = mt5_adapter.fetch_live_candles_for_bridge(
            symbol=canonical,
            timeframe=timeframe,
            limit=limit,
            suffix=suffix,
        )
        resolved_after = str(getattr(mt5_adapter, "_last_resolved_broker_symbol", "") or broker_sym)

        if not candles:
            diag_msg = ""
            if hasattr(mt5_adapter, "get_mt5_diagnostics"):
                try:
                    diag = mt5_adapter.get_mt5_diagnostics()
                    diag_msg = str((diag or {}).get("diagnosis_vi") or "")
                except Exception:
                    diag_msg = ""
            self._send_json(
                {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "symbol": canonical,
                    "broker_symbol": resolved_after,
                    "timeframe": timeframe,
                    "candles": [],
                    "message": diag_msg
                    or f"Chưa kết nối Exness MT5 Terminal hoặc không có dữ liệu nến cho {resolved_after} ({timeframe}).",
                },
                status=503,
            )
            return

        self._send_json(
            {
                "ok": True,
                "source": "EXNESS_MT5_LIVE",
                "symbol": canonical,
                "broker_symbol": resolved_after,
                "timeframe": timeframe,
                "candles": candles,
            },
            status=200,
        )

    def _handle_mt5_tickers_get(self, qs: Dict[str, List[str]]) -> None:
        raw_syms = (qs.get("symbols", qs.get("symbol", [""]))[0] or "").strip()
        sym_list: Optional[List[str]] = (
            [s.strip() for s in raw_syms.replace(";", ",").split(",") if s.strip()]
            if raw_syms
            else None
        )
        suffix = qs["suffix"][0].strip() if "suffix" in qs else "m"

        mt5_adapter = self._resolve_mt5_adapter(create_if_missing=True)
        if mt5_adapter is None or not hasattr(mt5_adapter, "fetch_live_tickers_for_bridge"):
            self._send_json(
                {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "tickers": {},
                    "message": "Bộ chuyển đổi Exness MT5 chưa khả dụng trên máy chủ này.",
                },
                status=503,
            )
            return

        result = mt5_adapter.fetch_live_tickers_for_bridge(symbols=sym_list, suffix=suffix)
        if not isinstance(result, dict):
            self._send_json(
                {
                    "ok": False,
                    "source": "EXNESS_MT5_LIVE",
                    "tickers": {},
                    "message": "Phản hồi Ticker MT5 không hợp lệ.",
                },
                status=503,
            )
            return

        if not result.get("ok"):
            self._send_json(
                {
                    "ok": False,
                    "source": str(result.get("source") or "EXNESS_MT5_LIVE"),
                    "tickers": result.get("tickers", {}),
                    "message": str(result.get("message") or "MetaTrader 5 Terminal chưa kết nối."),
                },
                status=503,
            )
            return

        self._send_json(
            {
                "ok": True,
                "source": str(result.get("source") or "EXNESS_MT5_LIVE"),
                "tickers": result.get("tickers", {}),
            },
            status=200,
        )

    def _handle_positions_get(self) -> None:
        mt5_adapter = self._resolve_mt5_adapter(create_if_missing=True)
        raw_positions: List[Dict[str, Any]] = []
        if mt5_adapter is not None and hasattr(mt5_adapter, "fetch_live_futures_positions"):
            try:
                raw_positions = list(mt5_adapter.fetch_live_futures_positions() or [])
            except Exception:
                raw_positions = []

        mapped: List[Dict[str, Any]] = []
        for p in raw_positions:
            if not isinstance(p, dict):
                continue
            entry_p = float(p.get("entry_price", p.get("entryPrice", 0.0)) or 0.0)
            mark_p = float(p.get("mark_price", p.get("markPrice", entry_p)) or entry_p)
            mapped.append(
                {
                    "ticket": int(p.get("mt5_ticket", p.get("ticket", 0)) or 0),
                    "symbol": str(p.get("symbol", "") or ""),
                    "broker_symbol": str(p.get("broker_symbol", "") or ""),
                    "side": str(p.get("side", "LONG") or "LONG").strip().upper(),
                    "volume": float(p.get("amount", p.get("volume", 0.0)) or 0.0),
                    "entryPrice": entry_p,
                    "markPrice": mark_p,
                    "sl": float(p.get("stop_loss", p.get("sl", 0.0)) or 0.0),
                    "tp": float(p.get("take_profit", p.get("tp", 0.0)) or 0.0),
                    "leverage": int(p.get("leverage", 100) or 100),
                    "unrealizedPnl": float(p.get("unrealized_pnl", p.get("unrealizedPnl", 0.0)) or 0.0),
                }
            )
        self._send_json(mapped, status=200)

    def _read_post_body(self, max_bytes: int = 65536) -> str:
        try:
            content_len = int(self.headers.get("Content-Length", "0") or "0")
        except ValueError:
            content_len = 0
        if 0 < content_len <= max_bytes:
            return self.rfile.read(content_len).decode("utf-8", errors="replace").strip()
        return ""

    def _parse_action_post_qs(self, parsed) -> Tuple[Optional[Dict[str, List[str]]], Optional[str]]:
        qs: Dict[str, List[str]] = parse_qs(parsed.query, keep_blank_values=True)
        raw_body = self._read_post_body()
        if raw_body:
            content_type = (self.headers.get("Content-Type", "") or "").lower()
            if "application/json" in content_type or raw_body.startswith("{"):
                try:
                    body_obj = json.loads(raw_body)
                    if isinstance(body_obj, dict):
                        for k, v in body_obj.items():
                            if v is None:
                                qs[str(k)] = [""]
                            elif isinstance(v, bool):
                                qs[str(k)] = ["true" if v else "false"]
                            elif isinstance(v, (list, tuple)):
                                qs[str(k)] = [",".join(str(x) for x in v)]
                            else:
                                qs[str(k)] = [str(v)]
                except json.JSONDecodeError:
                    return None, "Dữ liệu JSON gửi lên không hợp lệ!"
            else:
                form_qs = parse_qs(raw_body, keep_blank_values=True)
                qs.update(form_qs)
        return qs, None

    def _handle_mt5_modify_sltp_post(self) -> None:
        raw_body = self._read_post_body()
        if not raw_body:
            self._send_json({"ok": False, "message": "Thiếu JSON body cho /api/mt5/modify_sltp."}, status=400)
            return
        try:
            payload = json.loads(raw_body)
        except json.JSONDecodeError:
            self._send_json({"ok": False, "message": "Dữ liệu JSON gửi lên không hợp lệ!"}, status=400)
            return
        if not isinstance(payload, dict):
            self._send_json({"ok": False, "message": "Body phải là JSON object."}, status=400)
            return

        symbol = str(payload.get("symbol", "") or "").strip()
        if not symbol:
            self._send_json({"ok": False, "message": "Thiếu tham số 'symbol'."}, status=400)
            return

        side = str(payload.get("side", "") or "").strip().upper()
        suffix = str(payload["suffix"]).strip() if "suffix" in payload and payload["suffix"] is not None else "m"

        try:
            sl_val = float(payload.get("sl", 0.0) or 0.0)
            tp_val = float(payload.get("tp", 0.0) or 0.0)
            if not (math.isfinite(sl_val) and math.isfinite(tp_val)):
                raise ValueError("non-finite")
        except (TypeError, ValueError):
            self._send_json({"ok": False, "message": "Giá trị SL hoặc TP không hợp lệ."}, status=400)
            return

        ticket_val = 0
        if payload.get("ticket") not in (None, ""):
            try:
                ticket_val = int(payload["ticket"])
            except (TypeError, ValueError):
                ticket_val = 0

        mt5_adapter = self._resolve_mt5_adapter(create_if_missing=True)
        if mt5_adapter is None or not hasattr(mt5_adapter, "modify_position_sltp_for_bridge"):
            self._send_json(
                {
                    "ok": False,
                    "symbol": normalize_mt5_canonical_symbol(symbol),
                    "message": "Bộ chuyển đổi Exness MT5 chưa khả dụng trên máy chủ này.",
                },
                status=503,
            )
            return

        fn = mt5_adapter.modify_position_sltp_for_bridge
        kwargs: Dict[str, Any] = {
            "symbol": symbol,
            "side": side,
            "sl": sl_val,
            "tp": tp_val,
            "suffix": suffix,
        }
        try:
            sig = inspect.signature(fn)
            if "ticket" in sig.parameters and ticket_val > 0:
                kwargs["ticket"] = ticket_val
        except (TypeError, ValueError):
            pass

        result = fn(**kwargs)
        if not isinstance(result, dict):
            result = {"ok": bool(result), "message": "OK" if result else "Cập nhật SL/TP thất bại."}

        if not result.get("ok") and not bool(getattr(mt5_adapter, "live_terminal_connected", True)):
            self._send_json(result, status=503)
            return

        self._send_json(result, status=200)

    def _serve_static_file(self, full_path: str, content_type: str) -> None:
        try:
            if not os.path.isfile(full_path):
                self.send_error(404, "File not found")
                return
            with open(full_path, "rb") as f:
                content = f.read()
            self.send_response(200)
            self.send_header("Content-Type", content_type)
            self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            self.wfile.write(content)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass

    @staticmethod
    def _resolve_safe_static_path(rel_path: str) -> Optional[str]:
        decoded = unquote(rel_path).lstrip("/\\")
        if not decoded:
            return None
        full_path = os.path.normpath(os.path.join(STATIC_DIR, decoded))
        try:
            common = os.path.commonpath([os.path.normcase(STATIC_DIR), os.path.normcase(full_path)])
        except ValueError:
            return None
        if common != os.path.normcase(STATIC_DIR):
            return None
        return full_path

    def do_GET(self) -> None:
        try:
            parsed = urlparse(self.path)

            if parsed.path.startswith("/api/"):
                if not self._check_remote_auth():
                    return

            if parsed.path == "/api/health":
                ctrl = getattr(self.server, "controller", None)
                client_obj = getattr(ctrl, "client", None)
                plat = (
                    getattr(client_obj, "active_platform", None)
                    or getattr(client_obj, "_active_platform", None)
                    or getattr(ctrl, "active_platform", "BINANCE")
                )
                auto_trader_obj = getattr(ctrl, "auto_trader", None)
                auto_flag = (
                    bool(getattr(auto_trader_obj, "enabled", getattr(auto_trader_obj, "_enabled", False)))
                    if auto_trader_obj is not None
                    else bool(getattr(ctrl, "auto_trading", False))
                )
                self._send_json({
                    "ok": True,
                    "api_version": API_VERSION,
                    "platform": str(plat or "BINANCE"),
                    "auto_trading": auto_flag,
                })
                return

            if parsed.path == "/api/remote/health":
                self._send_json(self._build_remote_health_payload())
                return

            if parsed.path == "/api/remote/state":
                self._send_json(self._build_remote_state_payload())
                return

            if parsed.path == "/api/mt5/candles":
                qs = parse_qs(parsed.query, keep_blank_values=True)
                self._handle_mt5_candles_get(qs)
                return

            if parsed.path == "/api/mt5/tickers":
                qs = parse_qs(parsed.query, keep_blank_values=True)
                self._handle_mt5_tickers_get(qs)
                return

            if parsed.path == "/api/positions":
                self._handle_positions_get()
                return

            if parsed.path in ("/", "/index.html"):
                self._serve_static_file(os.path.join(STATIC_DIR, "index.html"), "text/html; charset=utf-8")
                return

            if parsed.path.startswith("/static/"):
                rel_path = parsed.path[len("/static/"):]
                full_path = self._resolve_safe_static_path(rel_path)
                if full_path is None:
                    self.send_error(403, "Forbidden")
                    return
                ext = os.path.splitext(full_path)[1].lower()
                self._serve_static_file(full_path, CONTENT_TYPES.get(ext, "application/octet-stream"))
                return

            if parsed.path == "/api/status":
                qs = parse_qs(parsed.query, keep_blank_values=True)
                ws_live_price = parse_safe_float(qs, "live_price", 0.0)
                ws_live_sym = (qs.get("symbol", [""])[0] or "").strip().upper()
                payload = self.server.controller.get_status_snapshot(
                    ws_live_sym=ws_live_sym,
                    ws_live_price=ws_live_price,
                )
                self._send_json(payload)
                return

            if parsed.path == "/api/action":
                qs = parse_qs(parsed.query, keep_blank_values=True)
                result = self.server.action_dispatcher.dispatch(qs)
                self._send_json(result)
                return

            self.send_error(404, "Endpoint not found")
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        except Exception as e:
            ctrl = getattr(self.server, "controller", None)
            if ctrl is not None and hasattr(ctrl, "logger"):
                ctrl.logger.error(f"Lỗi không mong muốn trong do_GET ({self.path}): {e}")
            self._send_json({"ok": False, "message": f"Lỗi xử lý máy chủ: {e}"}, status=500)

    def do_POST(self) -> None:
        try:
            parsed = urlparse(self.path)

            if parsed.path.startswith("/api/"):
                if not self._check_remote_auth():
                    return

            if parsed.path in ("/api/action", "/api/remote/action"):
                qs, err = self._parse_action_post_qs(parsed)
                if err is not None or qs is None:
                    self._send_json({"ok": False, "message": err or "Dữ liệu gửi lên không hợp lệ!"}, status=400)
                    return
                result = self.server.action_dispatcher.dispatch(qs)
                self._send_json(result)
                return

            if parsed.path == "/api/mt5/modify_sltp":
                self._handle_mt5_modify_sltp_post()
                return

            self.send_error(404, "Endpoint not found")
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass
        except Exception as e:
            ctrl = getattr(self.server, "controller", None)
            if ctrl is not None and hasattr(ctrl, "logger"):
                ctrl.logger.error(f"Lỗi không mong muốn trong do_POST ({self.path}): {e}")
            self._send_json({"ok": False, "message": f"Lỗi xử lý máy chủ: {e}"}, status=500)


def run_dashboard(host: str = "127.0.0.1", port: int = 8080, open_browser: bool = True) -> None:
    bind_host = str(host or "127.0.0.1").strip()
    bind_port = int(port)

    controller = DashboardBotController()
    action_dispatcher = ApiActionDispatcher(controller)
    workers = BackgroundWorkerManager(controller)

    try:
        controller.refresh_market_data(force_ohlcv=True)
    except Exception as e:
        controller.logger.warning(f"Khởi tạo dữ liệu lần đầu: {e}")

    workers.start()

    display_host = "127.0.0.1" if bind_host in ("0.0.0.0", "::", "") else bind_host
    url = f"http://{display_host}:{bind_port}"
    token_active = bool(os.environ.get("QUANT_SERVER_TOKEN", "").strip())
    controller.logger.info("=================================================================")
    controller.logger.info(f"GIAO DIỆN QUANT TRADING TERMINAL ĐÃ SẴN SÀNG TẠI: {url} (bind={bind_host}:{bind_port})")
    controller.logger.info(
        "Bảo mật API Remote (QUANT_SERVER_TOKEN): "
        + ("ĐÃ BẬT (X-Quant-Token / Bearer)" if token_active else "TẮT (Chế độ Localhost Dev)")
    )
    controller.logger.info("=================================================================")
    if open_browser:
        webbrowser.open(url)

    server = ReusableThreadingHTTPServer(
        (bind_host, bind_port),
        DashboardRequestHandler,
        controller=controller,
        action_dispatcher=action_dispatcher,
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        controller.logger.info("Đã tắt Giao diện Web an toàn.")
    finally:
        workers.stop()
        server.server_close()
