import base64
import hashlib
import json
import logging
import os
import socket
import struct
import threading
import time
import types
import unittest
import urllib.error
import urllib.request
from typing import Any, Dict, List, Optional, Tuple
from unittest.mock import patch

import src.exchange.mt5_adapter as mt5_adapter_mod
from src.engine.bot_controller import API_VERSION
from src.exchange.mt5_adapter import MT5PlatformAdapter
import src.web.server as web_server_mod
from src.web.server import (
    DashboardRequestHandler,
    ReusableThreadingHTTPServer,
    WS_MAGIC_GUID,
    WS_OPCODE_CLOSE,
    WS_OPCODE_PING,
    WS_OPCODE_PONG,
    WS_OPCODE_TEXT,
    try_decode_websocket_frame,
)


class _FakeMT5Adapter:
    """Mock MT5 adapter dùng cho kiểm thử HTTP contract của Exness MT5 Bridge."""

    def __init__(self, connected: bool = True) -> None:
        self.live_terminal_connected = connected
        self._last_resolved_broker_symbol = "XAUUSDm"
        self.modify_calls: List[Dict[str, Any]] = []
        self._tick_lock = threading.Lock()
        self._tick_seq: int = 0
        self.freeze_ticks: bool = False

    def resolve_broker_symbol_with_suffix(self, symbol: str, suffix: str = "m") -> str:
        bare = str(symbol or "XAU/USD").replace("/", "").upper()
        sfx = str("" if suffix is None else suffix).strip()
        resolved = f"{bare}{sfx}"
        self._last_resolved_broker_symbol = resolved
        return resolved

    def fetch_live_candles_for_bridge(
        self,
        symbol: str,
        timeframe: str = "15m",
        limit: int = 160,
        suffix: str = "m",
    ) -> List[Dict[str, Any]]:
        self.resolve_broker_symbol_with_suffix(symbol, suffix=suffix)
        if not self.live_terminal_connected:
            return []
        return [
            {
                "time": 1730000000000,
                "open": 2910.0,
                "high": 2915.5,
                "low": 2908.2,
                "close": 2914.0,
                "volume": 320.0,
            },
            {
                "time": 1730000900000,
                "open": 2914.0,
                "high": 2920.0,
                "low": 2912.5,
                "close": 2918.5,
                "volume": 410.0,
            },
        ][: max(1, int(limit))]

    def fetch_live_tickers_for_bridge(
        self,
        symbols: Optional[List[str]] = None,
        suffix: str = "m",
    ) -> Dict[str, Any]:
        if not self.live_terminal_connected:
            return {
                "ok": False,
                "source": "EXNESS_MT5_LIVE",
                "tickers": {},
                "message": "MetaTrader 5 Terminal chưa kết nối",
            }
        sym = (symbols[0] if symbols else "XAU/USD").upper()
        bsym = self.resolve_broker_symbol_with_suffix(sym, suffix=suffix)
        return {
            "ok": True,
            "source": "EXNESS_MT5_LIVE",
            "tickers": {
                sym: {
                    "symbol": sym,
                    "broker_symbol": bsym,
                    "price": 2918.50,
                    "bid": 2918.35,
                    "ask": 2918.65,
                    "last": 2918.50,
                    "mid": 2918.50,
                    "spread": 0.30,
                    "time_msc": 1730000912345,
                }
            },
        }

    def fetch_live_tick_for_bridge(
        self,
        symbol: str,
        suffix: str = "m",
    ) -> Dict[str, Any]:
        canonical = str(symbol or "XAU/USD").strip().upper()
        if not self.live_terminal_connected:
            return {
                "ok": False,
                "source": "EXNESS_MT5_LIVE",
                "symbol": canonical,
                "message": "MetaTrader 5 Terminal chưa kết nối",
            }

        bsym = self.resolve_broker_symbol_with_suffix(canonical, suffix=suffix)
        with self._tick_lock:
            if not self.freeze_ticks:
                self._tick_seq += 1
            step = max(1, self._tick_seq)

        if canonical == "EUR/USD":
            bid = round(1.08420 + step * 0.00005, 5)
            ask = round(bid + 0.00010, 5)
        else:
            bid = round(2918.35 + step * 0.05, 2)
            ask = round(bid + 0.30, 2)

        return {
            "ok": True,
            "source": "EXNESS_MT5_LIVE",
            "symbol": canonical,
            "broker_symbol": bsym,
            "bid": bid,
            "ask": ask,
            "mid": round((bid + ask) / 2.0, 6),
            "spread": round(max(0.0, ask - bid), 6),
            "time_ms": 1730000912000 + step * 100,
        }

    def fetch_live_futures_positions(self) -> List[Dict[str, Any]]:
        if not self.live_terminal_connected:
            return []
        return [
            {
                "mt5_ticket": 88442211,
                "symbol": "XAU/USD",
                "broker_symbol": "XAUUSDm",
                "side": "LONG",
                "amount": 0.05,
                "entry_price": 2910.25,
                "mark_price": 2918.50,
                "stop_loss": 2895.00,
                "take_profit": 2945.00,
                "leverage": 200,
                "unrealized_pnl": 41.25,
            }
        ]

    def modify_position_sltp_for_bridge(
        self,
        symbol: str,
        side: str,
        sl: float,
        tp: float,
        suffix: str = "m",
    ) -> Dict[str, Any]:
        bsym = self.resolve_broker_symbol_with_suffix(symbol, suffix=suffix)
        self.modify_calls.append({
            "symbol": symbol,
            "side": side,
            "sl": sl,
            "tp": tp,
            "suffix": suffix,
        })
        if not self.live_terminal_connected:
            return {
                "ok": False,
                "symbol": symbol,
                "broker_symbol": bsym,
                "modified_tickets": [],
                "message": "MetaTrader 5 Terminal chưa kết nối",
            }
        return {
            "ok": True,
            "symbol": symbol,
            "broker_symbol": bsym,
            "side": side,
            "sl": sl,
            "tp": tp,
            "modified_tickets": [88442211],
            "message": f"Đã cập nhật SL={sl} / TP={tp} trên Exness MT5 ({bsym}).",
        }

    def get_mt5_diagnostics(self) -> Dict[str, Any]:
        return {
            "terminal_connected": self.live_terminal_connected,
            "diagnosis_vi": "MT5 Terminal chưa mở hoặc chưa đăng nhập Exness.",
        }


class _FakeAutoTrader:
    def __init__(self, enabled: bool = True) -> None:
        self._enabled = enabled
        self.enabled = enabled

    def get_status(self) -> Dict[str, Any]:
        return {
            "enabled": self._enabled,
            "max_positions": 2,
            "max_coins": 20,
            "allowed_symbols": ["XAU/USD", "BTC/USDT"],
            "capital_per_trade_pct": 15.0,
            "risk_per_trade_pct": 1.5,
            "last_decision": "Đang theo dõi toàn sàn",
        }


class _FakeClientRouter:
    def __init__(self, mt5_adapter: _FakeMT5Adapter, platform: str = "MT5") -> None:
        self.active_platform = platform
        self._active_platform = platform
        self.is_testnet = False
        self._mt5_adapter = mt5_adapter

    def get_mt5_adapter(self, create_if_missing: bool = True) -> Optional[_FakeMT5Adapter]:
        return self._mt5_adapter

    def get_platform_info(self) -> Dict[str, Any]:
        return {
            "platform": self.active_platform,
            "mt5_terminal_connected": self._mt5_adapter.live_terminal_connected,
        }


class _FakeController:
    def __init__(self, mt5_connected: bool = True) -> None:
        self.lock = threading.RLock()
        self.logger = logging.getLogger("test_remote_bridge")
        self.mt5_adapter = _FakeMT5Adapter(connected=mt5_connected)
        self.client = _FakeClientRouter(self.mt5_adapter, platform="MT5")
        self.active_platform = "MT5"
        self.symbol = "XAU/USD"
        self.timeframe = "15m"
        self.market_mode = "FUTURES"
        self.leverage = 100
        self.updated_at = "2026-12-19 08:00:00"
        self.auto_trader = _FakeAutoTrader(enabled=True)
        self.auto_trading = True
        self.realized_pnl_total = 128.40
        self.trade_history = [
            {
                "symbol": "XAU/USD",
                "side": "LONG",
                "pnl": -12.50,
                "reason": "Chạm SL tự động",
                "closed_at": "2026-12-19 07:30:00",
            },
            {
                "symbol": "BTC/USDT",
                "side": "LONG",
                "pnl": 45.00,
                "reason": "Chốt lời TP2",
                "closed_at": "2026-12-19 06:15:00",
            },
        ]
        self.state = {
            "positions": [
                {
                    "id": "POS-1",
                    "symbol": "XAU/USD",
                    "side": "LONG",
                    "amount": 0.05,
                    "entry_price": 2910.25,
                    "stop_loss": 2895.0,
                    "take_profit": 2945.0,
                }
            ],
            "trade_history": self.trade_history,
        }

    def get_account_summary(self) -> Dict[str, Any]:
        return {
            "platform": self.active_platform,
            "quote_currency": "USD",
            "open_positions_count": len(self.state["positions"]),
            "wallet_balance": 1000.00,
            "available_balance": 920.00,
            "margin_used": 80.00,
            "unrealized_pnl": 41.25,
            "total_equity": 1041.25,
            "realized_pnl_total": self.realized_pnl_total,
        }

    def get_status_snapshot(self, ws_live_sym: str = "", ws_live_price: float = 0.0) -> Dict[str, Any]:
        return {
            "api_version": API_VERSION,
            "platform": self.active_platform,
            "symbol": ws_live_sym or self.symbol,
            "ws_live_price": ws_live_price,
            "account": self.get_account_summary(),
        }


class _FakeActionDispatcher:
    def __init__(self) -> None:
        self.dispatched: List[Dict[str, List[str]]] = []

    def dispatch(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        self.dispatched.append(dict(qs))
        cmd = (qs.get("cmd", [""])[0] or "").strip()
        return {"ok": True, "cmd": cmd, "received": qs}


class TestRemoteAndMT5BridgeHTTPAPI(unittest.TestCase):
    def setUp(self) -> None:
        self._prev_token = os.environ.get("QUANT_SERVER_TOKEN")
        os.environ.pop("QUANT_SERVER_TOKEN", None)

        self.controller = _FakeController(mt5_connected=True)
        self.dispatcher = _FakeActionDispatcher()
        self.server = ReusableThreadingHTTPServer(
            ("127.0.0.1", 0),
            DashboardRequestHandler,
            controller=self.controller,
            action_dispatcher=self.dispatcher,
        )
        self.port = int(self.server.server_address[1])
        self.base_url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(
            target=self.server.serve_forever,
            kwargs={"poll_interval": 0.05},
            daemon=True,
        )
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2.0)
        if self._prev_token is None:
            os.environ.pop("QUANT_SERVER_TOKEN", None)
        else:
            os.environ["QUANT_SERVER_TOKEN"] = self._prev_token

    def _http_request(
        self,
        method: str,
        path: str,
        body: Optional[Dict[str, Any]] = None,
        headers: Optional[Dict[str, str]] = None,
    ) -> Tuple[int, Any]:
        req_headers = dict(headers or {})
        raw_data = None
        if body is not None:
            raw_data = json.dumps(body).encode("utf-8")
            req_headers.setdefault("Content-Type", "application/json")
        req = urllib.request.Request(
            f"{self.base_url}{path}",
            data=raw_data,
            headers=req_headers,
            method=method,
        )
        try:
            with urllib.request.urlopen(req, timeout=5.0) as resp:
                return resp.status, json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as err:
            try:
                raw_err = err.read().decode("utf-8", errors="replace")
            finally:
                err.close()
            try:
                parsed = json.loads(raw_err)
            except json.JSONDecodeError:
                parsed = raw_err
            return err.code, parsed

    def test_remote_health_returns_all_expected_fields(self) -> None:
        status, data = self._http_request("GET", "/api/remote/health")
        self.assertEqual(status, 200)
        self.assertTrue(data["ok"])
        self.assertEqual(data["api_version"], API_VERSION)
        self.assertEqual(data["platform"], "MT5")
        self.assertTrue(data["auto_trading"])
        self.assertEqual(data["open_positions_count"], 1)
        self.assertAlmostEqual(data["total_equity_usd"], 1041.25, places=2)
        self.assertAlmostEqual(data["unrealized_pnl_usd"], 41.25, places=2)
        self.assertTrue(data["mt5_exness_connected"])
        self.assertGreaterEqual(data["uptime_sec"], 0.0)
        self.assertIn("Quant Bot Server 24/7", data["message"])

    def test_remote_state_and_action_contracts(self) -> None:
        status, state = self._http_request("GET", "/api/remote/state")
        self.assertEqual(status, 200)
        self.assertTrue(state["ok"])
        self.assertEqual(state["platform"], "MT5")
        self.assertEqual(state["open_positions_count"], 1)
        self.assertEqual(len(state["positions"]), 1)
        self.assertAlmostEqual(state["total_equity_usd"], 1041.25, places=2)
        self.assertAlmostEqual(state["realized_pnl_usd"], 128.40, places=2)
        self.assertTrue(state["auto_bot"]["enabled"])
        self.assertEqual(len(state["recent_sl_history"]), 1)
        self.assertIn("SL", state["recent_sl_history"][0]["reason"])

        post_status, post_data = self._http_request(
            "POST",
            "/api/remote/action",
            body={"cmd": "toggle_auto", "enable": True},
        )
        self.assertEqual(post_status, 200)
        self.assertTrue(post_data["ok"])
        self.assertEqual(post_data["cmd"], "toggle_auto")
        self.assertEqual(self.dispatcher.dispatched[-1]["enable"], ["true"])

    def test_token_enforcement_missing_wrong_x_quant_token_and_bearer(self) -> None:
        test_token = "unit-test-secret-token-24-7"
        os.environ["QUANT_SERVER_TOKEN"] = test_token

        # 1. Thiếu token -> 401 trên tất cả /api/*
        for path in ("/api/remote/health", "/api/remote/state", "/api/mt5/candles?symbol=XAU/USD", "/api/positions"):
            code, payload = self._http_request("GET", path)
            self.assertEqual(code, 401, f"Expected 401 for {path}")
            self.assertFalse(payload["ok"])
            self.assertIn("QUANT_SERVER_TOKEN", payload["message"])

        # 2. Sai token -> 401
        code_wrong, payload_wrong = self._http_request(
            "GET",
            "/api/remote/health",
            headers={"X-Quant-Token": "wrong-token"},
        )
        self.assertEqual(code_wrong, 401)
        self.assertFalse(payload_wrong["ok"])

        code_wrong_post, _ = self._http_request(
            "POST",
            "/api/remote/action",
            body={"cmd": "scan"},
            headers={"Authorization": "Bearer wrong-token"},
        )
        self.assertEqual(code_wrong_post, 401)

        # 3. Đúng X-Quant-Token -> 200
        code_x, data_x = self._http_request(
            "GET",
            "/api/remote/health",
            headers={"X-Quant-Token": test_token},
        )
        self.assertEqual(code_x, 200)
        self.assertTrue(data_x["ok"])

        # 4. Đúng Authorization: Bearer <token> -> 200
        code_b, data_b = self._http_request(
            "GET",
            "/api/remote/health",
            headers={"Authorization": f"Bearer {test_token}"},
        )
        self.assertEqual(code_b, 200)
        self.assertTrue(data_b["ok"])

    def test_mt5_bridge_candles_tickers_positions_and_modify_sltp(self) -> None:
        # 1. GET /api/mt5/candles
        code_c, data_c = self._http_request(
            "GET",
            "/api/mt5/candles?symbol=XAU/USD&timeframe=15m&limit=160&suffix=m",
        )
        self.assertEqual(code_c, 200)
        self.assertTrue(data_c["ok"])
        self.assertEqual(data_c["source"], "EXNESS_MT5_LIVE")
        self.assertEqual(data_c["symbol"], "XAU/USD")
        self.assertEqual(data_c["broker_symbol"], "XAUUSDm")
        self.assertEqual(data_c["timeframe"], "15m")
        self.assertEqual(len(data_c["candles"]), 2)
        self.assertLess(data_c["candles"][0]["time"], data_c["candles"][1]["time"])
        for key in ("time", "open", "high", "low", "close", "volume"):
            self.assertIn(key, data_c["candles"][0])

        # 2. GET /api/mt5/tickers
        code_t, data_t = self._http_request(
            "GET",
            "/api/mt5/tickers?symbol=XAU/USD&suffix=m",
        )
        self.assertEqual(code_t, 200)
        self.assertTrue(data_t["ok"])
        self.assertEqual(data_t["source"], "EXNESS_MT5_LIVE")
        tick = data_t["tickers"]["XAU/USD"]
        self.assertEqual(tick["broker_symbol"], "XAUUSDm")
        self.assertAlmostEqual(tick["bid"], 2918.35, places=2)
        self.assertAlmostEqual(tick["ask"], 2918.65, places=2)
        self.assertAlmostEqual(tick["spread"], 0.30, places=2)

        # 3. GET /api/positions (JSON array matching Android Mt5ExchangeStrategy)
        code_p, data_p = self._http_request("GET", "/api/positions")
        self.assertEqual(code_p, 200)
        self.assertIsInstance(data_p, list)
        self.assertEqual(len(data_p), 1)
        pos = data_p[0]
        self.assertEqual(pos["ticket"], 88442211)
        self.assertEqual(pos["symbol"], "XAU/USD")
        self.assertEqual(pos["side"], "LONG")
        self.assertAlmostEqual(pos["volume"], 0.05, places=2)
        self.assertAlmostEqual(pos["entryPrice"], 2910.25, places=2)
        self.assertAlmostEqual(pos["markPrice"], 2918.50, places=2)
        self.assertAlmostEqual(pos["sl"], 2895.00, places=2)
        self.assertAlmostEqual(pos["tp"], 2945.00, places=2)
        self.assertEqual(pos["leverage"], 200)

        # 4. POST /api/mt5/modify_sltp
        code_m, data_m = self._http_request(
            "POST",
            "/api/mt5/modify_sltp",
            body={
                "symbol": "XAU/USD",
                "side": "LONG",
                "sl": 2905.50,
                "tp": 2950.00,
                "suffix": "m",
            },
        )
        self.assertEqual(code_m, 200)
        self.assertTrue(data_m["ok"])
        self.assertEqual(data_m["modified_tickets"], [88442211])
        self.assertEqual(len(self.controller.mt5_adapter.modify_calls), 1)

        # 5. Khi MT5 terminal ngắt kết nối -> /api/mt5/candles trả 503 rõ ràng
        self.controller.mt5_adapter.live_terminal_connected = False
        code_503, data_503 = self._http_request("GET", "/api/mt5/candles?symbol=XAU/USD&timeframe=15m&suffix=m")
        self.assertEqual(code_503, 503)
        self.assertFalse(data_503["ok"])
        self.assertEqual(data_503["candles"], [])

    def test_legacy_dashboard_endpoints_backward_compatible(self) -> None:
        code_h, data_h = self._http_request("GET", "/api/health")
        self.assertEqual(code_h, 200)
        self.assertTrue(data_h["ok"])
        self.assertEqual(data_h["api_version"], API_VERSION)

        code_s, data_s = self._http_request("GET", "/api/status?symbol=XAU/USD&live_price=2920.0")
        self.assertEqual(code_s, 200)
        self.assertEqual(data_s["symbol"], "XAU/USD")

        code_a, data_a = self._http_request("POST", "/api/action", body={"cmd": "scan"})
        self.assertEqual(code_a, 200)
        self.assertTrue(data_a["ok"])
        self.assertEqual(data_a["cmd"], "scan")

    def _ws_raw_handshake(
        self,
        path: str,
        ws_key: str = "dGhlIHNhbXBsZSBub25jZQ==",
        headers: Optional[Dict[str, str]] = None,
        include_upgrade_headers: bool = True,
    ) -> Tuple[socket.socket, int, Dict[str, str], bytearray]:
        sock = socket.create_connection(("127.0.0.1", self.port), timeout=5.0)
        sock.settimeout(5.0)
        lines = [
            f"GET {path} HTTP/1.1",
            f"Host: 127.0.0.1:{self.port}",
        ]
        if include_upgrade_headers:
            lines.extend([
                "Upgrade: websocket",
                "Connection: Upgrade",
                f"Sec-WebSocket-Key: {ws_key}",
                "Sec-WebSocket-Version: 13",
            ])
        for k, v in (headers or {}).items():
            lines.append(f"{k}: {v}")
        raw_req = ("\r\n".join(lines) + "\r\n\r\n").encode("ascii")
        sock.sendall(raw_req)

        buf = bytearray()
        while b"\r\n\r\n" not in buf:
            chunk = sock.recv(4096)
            if not chunk:
                break
            buf.extend(chunk)

        sep_idx = buf.find(b"\r\n\r\n")
        self.assertNotEqual(sep_idx, -1, "Missing HTTP header terminator in WebSocket handshake response")
        header_block = bytes(buf[:sep_idx]).decode("iso-8859-1")
        trailing = bytearray(buf[sep_idx + 4 :])

        header_lines = header_block.split("\r\n")
        status_parts = header_lines[0].split(" ", 2)
        status_code = int(status_parts[1])
        resp_headers: Dict[str, str] = {}
        for line in header_lines[1:]:
            if ":" in line:
                hk, hv = line.split(":", 1)
                resp_headers[hk.strip().lower()] = hv.strip()
        return sock, status_code, resp_headers, trailing

    @staticmethod
    def _ws_send_client_frame(sock: socket.socket, opcode: int, payload: bytes = b"") -> None:
        mask_key = b"\x37\xfa\x21\x3d"
        first_byte = 0x80 | (opcode & 0x0F)
        length = len(payload)
        if length < 126:
            header = struct.pack("!BB", first_byte, 0x80 | length)
        elif length < 65536:
            header = struct.pack("!BBH", first_byte, 0x80 | 126, length)
        else:
            header = struct.pack("!BBQ", first_byte, 0x80 | 127, length)
        masked = bytes(b ^ mask_key[i & 3] for i, b in enumerate(payload))
        sock.sendall(header + mask_key + masked)

    @staticmethod
    def _ws_recv_server_frame(
        sock: socket.socket,
        buf: bytearray,
        timeout: float = 3.0,
    ) -> Tuple[int, bytes]:
        deadline = time.monotonic() + timeout
        while True:
            frame, err = try_decode_websocket_frame(buf)
            if err is not None:
                raise AssertionError(f"Server sent invalid WebSocket frame: {err}")
            if frame is not None:
                _fin, opcode, payload = frame
                return opcode, payload
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("Timed out waiting for WebSocket server frame")
            sock.settimeout(min(remaining, 1.0))
            chunk = sock.recv(4096)
            if not chunk:
                raise EOFError("WebSocket server closed connection before frame arrived")
            buf.extend(chunk)

    def test_mt5_tick_rest_endpoint_with_mocked_mt5_disconnect_and_auth(self) -> None:
        # Dùng MT5PlatformAdapter thật với mt5.symbol_info_tick được mock để kiểm tra end-to-end
        real_adapter = MT5PlatformAdapter.__new__(MT5PlatformAdapter)
        real_adapter.logger = logging.getLogger("test_mt5_tick_rest")
        real_adapter._lock = threading.RLock()
        real_adapter._is_testnet = False
        real_adapter.live_terminal_connected = True
        real_adapter._last_init_attempt_ts = time.time()
        real_adapter._init_retry_cooldown = 10.0
        real_adapter._last_error_code = 0
        real_adapter._last_error_desc = ""
        real_adapter._broker_symbols_cache = ["XAUUSDm", "EURUSDm"]
        real_adapter._last_resolved_broker_symbol = ""
        real_adapter._selected_broker_symbols = set()
        real_adapter._resolved_symbol_cache = {}
        real_adapter._terminal_account_info = {"login": 12345, "server": "Exness-MT5Real"}
        real_adapter._demo_balance_usd = 10000.0

        fake_mt5 = types.SimpleNamespace(
            symbol_select=lambda sym, enable=True: sym in ("XAUUSDm", "EURUSDm"),
            symbol_info_tick=lambda sym: types.SimpleNamespace(
                bid=2925.40, ask=2925.70, last=0.0, time=1730001000, time_msc=1730001000456
            ),
            last_error=lambda: (0, "OK"),
        )

        prev_adapter = self.controller.mt5_adapter
        self.controller.mt5_adapter = real_adapter
        try:
            with patch.object(mt5_adapter_mod, "mt5", fake_mt5), patch.object(
                real_adapter, "_try_connect_mt5_terminal", return_value=True
            ):
                code, data = self._http_request("GET", "/api/mt5/tick?symbol=XAU/USD&suffix=m")
                self.assertEqual(code, 200)
                self.assertTrue(data["ok"])
                self.assertEqual(data["source"], "EXNESS_MT5_LIVE")
                self.assertEqual(data["symbol"], "XAU/USD")
                self.assertEqual(data["broker_symbol"], "XAUUSDm")
                self.assertAlmostEqual(data["bid"], 2925.40, places=4)
                self.assertAlmostEqual(data["ask"], 2925.70, places=4)
                self.assertAlmostEqual(data["mid"], 2925.55, places=6)
                self.assertAlmostEqual(data["spread"], 0.30, places=6)
                self.assertEqual(data["time_ms"], 1730001000456)

                # Hỗ trợ truyền trực tiếp mã Exness broker (XAUUSDm)
                code_raw, data_raw = self._http_request("GET", "/api/mt5/tick?symbol=XAUUSDm&suffix=m")
                self.assertEqual(code_raw, 200)
                self.assertEqual(data_raw["symbol"], "XAU/USD")
                self.assertEqual(data_raw["broker_symbol"], "XAUUSDm")

                # Xác thực QUANT_SERVER_TOKEN (thiếu -> 401, sai -> 401, đúng -> 200)
                os.environ["QUANT_SERVER_TOKEN"] = "tick-secret-token"
                code_401, err_401 = self._http_request("GET", "/api/mt5/tick?symbol=XAU/USD&suffix=m")
                self.assertEqual(code_401, 401)
                self.assertFalse(err_401["ok"])

                code_wrong, _ = self._http_request(
                    "GET",
                    "/api/mt5/tick?symbol=XAU/USD&suffix=m",
                    headers={"X-Quant-Token": "wrong-secret"},
                )
                self.assertEqual(code_wrong, 401)

                code_ok, data_ok = self._http_request(
                    "GET",
                    "/api/mt5/tick?symbol=XAU/USD&suffix=m",
                    headers={"Authorization": "Bearer tick-secret-token"},
                )
                self.assertEqual(code_ok, 200)
                self.assertTrue(data_ok["ok"])
                os.environ.pop("QUANT_SERVER_TOKEN", None)

            # Ngắt kết nối MT5 Terminal -> 503 sạch, không sinh giá giả 100.0
            real_adapter.live_terminal_connected = False
            with patch.object(mt5_adapter_mod, "mt5", fake_mt5), patch.object(
                real_adapter, "_try_connect_mt5_terminal", return_value=False
            ):
                code_503, data_503 = self._http_request("GET", "/api/mt5/tick?symbol=XAU/USD&suffix=m")
                self.assertEqual(code_503, 503)
                self.assertFalse(data_503["ok"])
                self.assertEqual(data_503["source"], "EXNESS_MT5_LIVE")
                self.assertNotIn("bid", data_503)
                self.assertNotIn("ask", data_503)
        finally:
            os.environ.pop("QUANT_SERVER_TOKEN", None)
            self.controller.mt5_adapter = prev_adapter

    def test_mt5_ticks_websocket_handshake_streaming_switch_ping_pong_and_close(self) -> None:
        ws_key = "dGhlIHNhbXBsZSBub25jZQ=="
        expected_accept = base64.b64encode(
            hashlib.sha1((ws_key + WS_MAGIC_GUID).encode("ascii")).digest()
        ).decode("ascii")
        self.assertEqual(expected_accept, "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")

        sock, status_code, resp_headers, recv_buf = self._ws_raw_handshake(
            "/ws/mt5/ticks?symbol=XAU/USD&suffix=m&interval_ms=100",
            ws_key=ws_key,
        )
        try:
            # 1. Xác minh RFC-6455 Handshake 101 Switching Protocols + Sec-WebSocket-Accept chính xác
            self.assertEqual(status_code, 101)
            self.assertEqual(resp_headers.get("upgrade", "").lower(), "websocket")
            self.assertEqual(resp_headers.get("connection", "").lower(), "upgrade")
            self.assertEqual(resp_headers.get("sec-websocket-accept"), expected_accept)

            # 2. Xác minh nhiều khung Tick live đến theo nhịp ~100ms
            xau_ticks: List[Dict[str, Any]] = []
            t_start = time.monotonic()
            for _ in range(3):
                opcode, payload = self._ws_recv_server_frame(sock, recv_buf, timeout=2.5)
                self.assertEqual(opcode, WS_OPCODE_TEXT)
                tick = json.loads(payload.decode("utf-8"))
                self.assertTrue(tick["ok"])
                self.assertEqual(tick["source"], "EXNESS_MT5_LIVE")
                self.assertEqual(tick["symbol"], "XAU/USD")
                self.assertEqual(tick["broker_symbol"], "XAUUSDm")
                self.assertAlmostEqual(tick["mid"], round((tick["bid"] + tick["ask"]) / 2.0, 6), places=6)
                self.assertAlmostEqual(tick["spread"], round(tick["ask"] - tick["bid"], 6), places=6)
                self.assertGreater(tick["time_ms"], 0)
                xau_ticks.append(tick)
            elapsed = time.monotonic() - t_start
            self.assertGreaterEqual(elapsed, 0.12)
            self.assertLess(elapsed, 2.0)
            self.assertLess(xau_ticks[0]["bid"], xau_ticks[1]["bid"])
            self.assertLess(xau_ticks[1]["bid"], xau_ticks[2]["bid"])

            # 3. Đổi symbol trực tiếp (live subscription update) không cần ngắt kết nối
            self._ws_send_client_frame(
                sock,
                WS_OPCODE_TEXT,
                json.dumps({"symbol": "EUR/USD", "suffix": "m"}).encode("utf-8"),
            )
            eur_ticks: List[Dict[str, Any]] = []
            deadline = time.monotonic() + 2.5
            while len(eur_ticks) < 2 and time.monotonic() < deadline:
                opcode, payload = self._ws_recv_server_frame(sock, recv_buf, timeout=1.5)
                if opcode == WS_OPCODE_TEXT:
                    tick = json.loads(payload.decode("utf-8"))
                    if tick.get("symbol") == "EUR/USD":
                        eur_ticks.append(tick)
            self.assertEqual(len(eur_ticks), 2, "Expected live ticks after switching symbol to EUR/USD")
            self.assertEqual(eur_ticks[0]["broker_symbol"], "EURUSDm")
            self.assertEqual(eur_ticks[0]["source"], "EXNESS_MT5_LIVE")
            self.assertLess(eur_ticks[0]["bid"], 2.0)
            self.assertLess(eur_ticks[0]["bid"], eur_ticks[1]["bid"])

            # 4. Kiểm tra RFC-6455 Ping (0x9) -> nhận Pong (0xA) với nguyên payload
            ping_payload = b"exness-mt5-ping"
            self._ws_send_client_frame(sock, WS_OPCODE_PING, ping_payload)
            pong_received: Optional[bytes] = None
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline:
                opcode, payload = self._ws_recv_server_frame(sock, recv_buf, timeout=1.5)
                if opcode == WS_OPCODE_PONG:
                    pong_received = payload
                    break
            self.assertEqual(pong_received, ping_payload)

            # 5. Kiểm tra RFC-6455 Close (0x8) -> server phản hồi Close (0x8) và đóng sạch
            self._ws_send_client_frame(sock, WS_OPCODE_CLOSE, struct.pack("!H", 1000))
            close_received = False
            deadline = time.monotonic() + 2.0
            while time.monotonic() < deadline:
                opcode, payload = self._ws_recv_server_frame(sock, recv_buf, timeout=1.5)
                if opcode == WS_OPCODE_CLOSE:
                    close_received = True
                    if len(payload) >= 2:
                        self.assertEqual(struct.unpack("!H", payload[:2])[0], 1000)
                    break
            self.assertTrue(close_received, "Expected Close (0x8) frame reply from server")
        finally:
            sock.close()

    def test_mt5_ticks_websocket_token_auth_and_invalid_upgrade(self) -> None:
        ws_token = "ws-bridge-secret-token-150ms"
        os.environ["QUANT_SERVER_TOKEN"] = ws_token

        # 1. Thiếu token -> 401 Unauthorized
        sock_no, status_no, _, _ = self._ws_raw_handshake("/ws/mt5/ticks?symbol=XAU/USD&suffix=m")
        sock_no.close()
        self.assertEqual(status_no, 401)

        # 2. Sai token query -> 401 Unauthorized
        sock_bad, status_bad, _, _ = self._ws_raw_handshake(
            "/ws/mt5/ticks?symbol=XAU/USD&suffix=m&token=invalid-token"
        )
        sock_bad.close()
        self.assertEqual(status_bad, 401)

        # 3. Đúng Authorization: Bearer <token> -> 101 Switching Protocols + nhận tick
        sock_bearer, status_bearer, _, buf_bearer = self._ws_raw_handshake(
            "/ws/mt5/ticks?symbol=XAU/USD&suffix=m&interval_ms=100",
            headers={"Authorization": f"Bearer {ws_token}"},
        )
        try:
            self.assertEqual(status_bearer, 101)
            opcode, payload = self._ws_recv_server_frame(sock_bearer, buf_bearer, timeout=2.0)
            self.assertEqual(opcode, WS_OPCODE_TEXT)
            tick = json.loads(payload.decode("utf-8"))
            self.assertTrue(tick["ok"])
            self.assertEqual(tick["broker_symbol"], "XAUUSDm")
            self._ws_send_client_frame(sock_bearer, WS_OPCODE_CLOSE, struct.pack("!H", 1000))
        finally:
            sock_bearer.close()

        # 4. Đúng ?token=<token> -> 101 Switching Protocols + nhận tick
        sock_q, status_q, _, buf_q = self._ws_raw_handshake(
            f"/ws/mt5/ticks?symbol=XAU/USD&suffix=m&interval_ms=100&token={ws_token}",
        )
        try:
            self.assertEqual(status_q, 101)
            opcode, payload = self._ws_recv_server_frame(sock_q, buf_q, timeout=2.0)
            self.assertEqual(opcode, WS_OPCODE_TEXT)
            tick = json.loads(payload.decode("utf-8"))
            self.assertTrue(tick["ok"])
            self.assertEqual(tick["broker_symbol"], "XAUUSDm")
            self._ws_send_client_frame(sock_q, WS_OPCODE_CLOSE, struct.pack("!H", 1000))
        finally:
            sock_q.close()

        # 5. Đúng X-Quant-Token -> 101 Switching Protocols
        sock_x, status_x, _, buf_x = self._ws_raw_handshake(
            "/ws/mt5/ticks?symbol=XAU/USD&suffix=m&interval_ms=100",
            headers={"X-Quant-Token": ws_token},
        )
        try:
            self.assertEqual(status_x, 101)
            opcode, _ = self._ws_recv_server_frame(sock_x, buf_x, timeout=2.0)
            self.assertEqual(opcode, WS_OPCODE_TEXT)
            self._ws_send_client_frame(sock_x, WS_OPCODE_CLOSE, struct.pack("!H", 1000))
        finally:
            sock_x.close()

        # 6. Thiếu Upgrade: websocket header -> 400 Bad Request
        sock_400, status_400, _, _ = self._ws_raw_handshake(
            f"/ws/mt5/ticks?symbol=XAU/USD&token={ws_token}",
            include_upgrade_headers=False,
        )
        sock_400.close()
        self.assertEqual(status_400, 400)

    def test_mt5_ticks_websocket_deduplicates_idle_ticks_and_sends_heartbeat(self) -> None:
        self.controller.mt5_adapter.freeze_ticks = True
        try:
            with patch.object(web_server_mod, "WS_HEARTBEAT_INTERVAL_SEC", 0.35):
                sock, status_code, _, recv_buf = self._ws_raw_handshake(
                    "/ws/mt5/ticks?symbol=XAU/USD&suffix=m&interval_ms=100",
                )
                try:
                    self.assertEqual(status_code, 101)
                    # Frame 1: gửi ngay lập tức khi kết nối
                    op1, p1 = self._ws_recv_server_frame(sock, recv_buf, timeout=1.5)
                    t1 = time.monotonic()
                    self.assertEqual(op1, WS_OPCODE_TEXT)
                    tick1 = json.loads(p1.decode("utf-8"))
                    self.assertTrue(tick1["ok"])

                    # Frame 2: giá đứng yên -> KHÔNG spam mỗi 100ms, chỉ gửi lại khi đủ chu kỳ heartbeat (~0.35s)
                    op2, p2 = self._ws_recv_server_frame(sock, recv_buf, timeout=1.5)
                    t2 = time.monotonic()
                    self.assertEqual(op2, WS_OPCODE_TEXT)
                    tick2 = json.loads(p2.decode("utf-8"))
                    self.assertEqual(tick1["bid"], tick2["bid"])
                    self.assertEqual(tick1["time_ms"], tick2["time_ms"])
                    self.assertGreaterEqual(t2 - t1, 0.25)

                    self._ws_send_client_frame(sock, WS_OPCODE_CLOSE, struct.pack("!H", 1000))
                finally:
                    sock.close()
        finally:
            self.controller.mt5_adapter.freeze_ticks = False


class TestMT5AdapterBridgeMethods(unittest.TestCase):
    def _make_adapter_without_init(self) -> MT5PlatformAdapter:
        adapter = MT5PlatformAdapter.__new__(MT5PlatformAdapter)
        adapter.logger = logging.getLogger("test_mt5_adapter")
        adapter._lock = threading.RLock()
        adapter._is_testnet = False
        adapter.live_terminal_connected = False
        adapter._last_init_attempt_ts = 0.0
        adapter._init_retry_cooldown = 10.0
        adapter._last_error_code = 0
        adapter._last_error_desc = ""
        adapter._broker_symbols_cache = []
        adapter._last_resolved_broker_symbol = ""
        adapter._terminal_account_info = {}
        adapter._demo_balance_usd = 10000.0
        return adapter

    def test_linux_safe_when_mt5_package_missing(self) -> None:
        adapter = self._make_adapter_without_init()
        with patch.object(mt5_adapter_mod, "mt5", None):
            self.assertEqual(adapter.resolve_broker_symbol_with_suffix("XAU/USD", suffix="m"), "XAUUSDm")
            self.assertEqual(adapter.resolve_broker_symbol_with_suffix("XAU/USD", suffix="c"), "XAUUSDc")
            self.assertEqual(adapter.resolve_broker_symbol_with_suffix("XAU/USD", suffix=""), "XAUUSD")

            candles = adapter.fetch_live_candles_for_bridge("XAU/USD", timeframe="15m", limit=50, suffix="m")
            self.assertEqual(candles, [])

            tickers = adapter.fetch_live_tickers_for_bridge(["XAU/USD"], suffix="m")
            self.assertFalse(tickers["ok"])
            self.assertEqual(tickers["tickers"], {})

            single_tick = adapter.fetch_live_tick_for_bridge("XAU/USD", suffix="m")
            self.assertFalse(single_tick["ok"])
            self.assertEqual(single_tick["source"], "EXNESS_MT5_LIVE")
            self.assertEqual(single_tick["symbol"], "XAU/USD")
            self.assertNotIn("bid", single_tick)
            self.assertNotIn("ask", single_tick)

            mod = adapter.modify_position_sltp_for_bridge("XAU/USD", "LONG", 2900.0, 2950.0, suffix="m")
            self.assertFalse(mod["ok"])
            self.assertEqual(mod["modified_tickets"], [])

    def test_exness_live_bridge_helpers_with_mocked_mt5(self) -> None:
        adapter = self._make_adapter_without_init()
        adapter.live_terminal_connected = True

        sent_orders: List[Dict[str, Any]] = []
        selected_probes: List[str] = []

        fake_mt5 = types.SimpleNamespace(
            TIMEFRAME_M15=15,
            POSITION_TYPE_BUY=0,
            POSITION_TYPE_SELL=1,
            TRADE_ACTION_SLTP=6,
            TRADE_RETCODE_DONE=10009,
            TRADE_RETCODE_NO_CHANGES=10025,
            symbol_select=lambda sym, enable=True: (selected_probes.append(sym) or sym in ("XAUUSDm", "XAUUSDc", "XAUUSD")),
            copy_rates_from_pos=lambda sym, tf, pos, count: [
                # Cố tình đảo thứ tự để kiểm tra hàm sắp xếp tăng dần nghiêm ngặt
                {"time": 1730000900, "open": 2914.0, "high": 2919.0, "low": 2913.0, "close": 2918.5, "tick_volume": 420},
                {"time": 1730000000, "open": 2910.0, "high": 2915.0, "low": 2909.0, "close": 2914.0, "tick_volume": 310},
            ],
            symbol_info_tick=lambda sym: types.SimpleNamespace(
                bid=2918.20, ask=2918.50, last=0.0, time=1730000905, time_msc=1730000905123
            ),
            positions_get=lambda symbol=None: [
                types.SimpleNamespace(ticket=556677, symbol="XAUUSDm", type=0, volume=0.02)
            ],
            order_send=lambda req: (sent_orders.append(req) or types.SimpleNamespace(retcode=10009, comment="Done")),
            last_error=lambda: (0, "OK"),
        )

        with patch.object(mt5_adapter_mod, "mt5", fake_mt5), patch.object(
            adapter, "_try_connect_mt5_terminal", return_value=True
        ):
            self.assertEqual(adapter.resolve_broker_symbol_with_suffix("XAU/USD", suffix="m"), "XAUUSDm")
            self.assertEqual(adapter.resolve_broker_symbol_with_suffix("XAU/USD", suffix="c"), "XAUUSDc")
            self.assertEqual(adapter.resolve_broker_symbol_with_suffix("XAU/USD", suffix=""), "XAUUSD")

            candles = adapter.fetch_live_candles_for_bridge("XAU/USD", timeframe="15m", limit=160, suffix="m")
            self.assertEqual(len(candles), 2)
            self.assertEqual(candles[0]["time"], 1730000000000)
            self.assertEqual(candles[1]["time"], 1730000900000)
            self.assertAlmostEqual(candles[1]["close"], 2918.5)

            tickers_res = adapter.fetch_live_tickers_for_bridge(["XAU/USD"], suffix="m")
            self.assertTrue(tickers_res["ok"])
            t = tickers_res["tickers"]["XAU/USD"]
            self.assertEqual(t["broker_symbol"], "XAUUSDm")
            self.assertAlmostEqual(t["bid"], 2918.20)
            self.assertAlmostEqual(t["ask"], 2918.50)
            self.assertAlmostEqual(t["mid"], 2918.35)
            self.assertAlmostEqual(t["spread"], 0.30)
            self.assertEqual(t["time_msc"], 1730000905123)

            sltp_res = adapter.modify_position_sltp_for_bridge(
                symbol="XAU/USD", side="LONG", sl=2902.0, tp=2948.0, suffix="m"
            )
            self.assertTrue(sltp_res["ok"])
            self.assertEqual(sltp_res["modified_tickets"], [556677])
            self.assertEqual(len(sent_orders), 1)
            self.assertEqual(sent_orders[0]["action"], 6)
            self.assertEqual(sent_orders[0]["position"], 556677)
            self.assertEqual(sent_orders[0]["symbol"], "XAUUSDm")
            self.assertAlmostEqual(sent_orders[0]["sl"], 2902.0)
            self.assertAlmostEqual(sent_orders[0]["tp"], 2948.0)

    def test_fetch_live_tick_for_bridge_caches_symbol_select_and_blocks_fake_prices(self) -> None:
        adapter = self._make_adapter_without_init()
        adapter.live_terminal_connected = True

        select_calls: List[str] = []
        tick_seq = [0]

        def _fake_select(sym: str, enable: bool = True) -> bool:
            select_calls.append(sym)
            return sym in ("XAUUSDm", "EURUSDm")

        def _fake_tick(sym: str):
            tick_seq[0] += 1
            step = tick_seq[0]
            if sym == "XAUUSDm":
                return types.SimpleNamespace(
                    bid=2918.20 + step * 0.05,
                    ask=2918.50 + step * 0.05,
                    last=0.0,
                    time=1730000905 + step,
                    time_msc=1730000905000 + step * 150,
                )
            if sym == "EURUSDm":
                return types.SimpleNamespace(
                    bid=1.08420,
                    ask=1.08432,
                    last=0.0,
                    time=1730000910,
                    time_msc=1730000910150,
                )
            return None

        fake_mt5 = types.SimpleNamespace(
            symbol_select=_fake_select,
            symbol_info_tick=_fake_tick,
            last_error=lambda: (0, "OK"),
        )

        with patch.object(mt5_adapter_mod, "mt5", fake_mt5), patch.object(
            adapter, "_try_connect_mt5_terminal", return_value=True
        ):
            for idx in range(5):
                res = adapter.fetch_live_tick_for_bridge("XAU/USD" if idx % 2 == 0 else "XAUUSDm", suffix="m")
                self.assertTrue(res["ok"])
                self.assertEqual(res["source"], "EXNESS_MT5_LIVE")
                self.assertEqual(res["symbol"], "XAU/USD")
                self.assertEqual(res["broker_symbol"], "XAUUSDm")
                self.assertAlmostEqual(res["mid"], round((res["bid"] + res["ask"]) / 2.0, 6), places=6)
                self.assertAlmostEqual(res["spread"], round(res["ask"] - res["bid"], 6), places=6)
                self.assertEqual(res["time_ms"], 1730000905000 + (idx + 1) * 150)

            # symbol_select phải được cache: chỉ gọi ĐÚNG 1 LẦN cho XAUUSDm qua 5 lần polling 150ms!
            self.assertEqual(select_calls, ["XAUUSDm"])

            eur_res = adapter.fetch_live_tick_for_bridge("EUR/USD", suffix="m")
            self.assertTrue(eur_res["ok"])
            self.assertEqual(eur_res["broker_symbol"], "EURUSDm")
            self.assertAlmostEqual(eur_res["spread"], 0.00012, places=6)
            self.assertEqual(select_calls, ["XAUUSDm", "EURUSDm"])

        # Khi symbol_info_tick trả về None -> trả ok=False, KHÔNG bao giờ tạo giá giả 100.0
        none_mt5 = types.SimpleNamespace(
            symbol_select=lambda sym, enable=True: True,
            symbol_info_tick=lambda sym: None,
            terminal_info=lambda: types.SimpleNamespace(connected=True),
            last_error=lambda: (-1, "No tick"),
        )
        with patch.object(mt5_adapter_mod, "mt5", none_mt5):
            miss = adapter.fetch_live_tick_for_bridge("XAU/USD", suffix="m")
            self.assertFalse(miss["ok"])
            self.assertEqual(miss["source"], "EXNESS_MT5_LIVE")
            self.assertEqual(miss["symbol"], "XAU/USD")
            self.assertNotIn("bid", miss)
            self.assertNotIn("ask", miss)


if __name__ == "__main__":
    unittest.main()
