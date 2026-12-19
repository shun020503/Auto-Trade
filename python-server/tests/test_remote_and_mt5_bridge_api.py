import json
import logging
import os
import threading
import types
import unittest
import urllib.error
import urllib.request
from typing import Any, Dict, List, Optional, Tuple
from unittest.mock import patch

import src.exchange.mt5_adapter as mt5_adapter_mod
from src.engine.bot_controller import API_VERSION
from src.exchange.mt5_adapter import MT5PlatformAdapter
from src.web.server import DashboardRequestHandler, ReusableThreadingHTTPServer


class _FakeMT5Adapter:
    """Mock MT5 adapter dùng cho kiểm thử HTTP contract của Exness MT5 Bridge."""

    def __init__(self, connected: bool = True) -> None:
        self.live_terminal_connected = connected
        self._last_resolved_broker_symbol = "XAUUSDm"
        self.modify_calls: List[Dict[str, Any]] = []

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


if __name__ == "__main__":
    unittest.main()
