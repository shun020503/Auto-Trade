import math
from typing import Any, Dict, List, Optional, Tuple

from src.engine.bot_controller import API_VERSION, DashboardBotController
from src.exchange.mt5_symbol_mapper import normalize_mt5_canonical_symbol


VALID_TIMEFRAMES = {"1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "6h", "8h", "12h", "1d", "3d", "1w"}
VALID_MARKET_MODES = {"FUTURES", "SPOT"}


def parse_safe_float(qs: Dict[str, List[str]], key: str, default: float = 0.0) -> float:
    val, ok = parse_optional_float(qs, key, default=default)
    return val if ok else default


def parse_optional_float(
    qs: Dict[str, List[str]],
    key: str,
    default: float = 0.0,
) -> Tuple[float, bool]:
    """Trả về (value, True) nếu tham số vắng/rỗng hoặc số hữu hạn hợp lệ; ngược lại (default, False)."""
    raw = qs.get(key, [None])[0]
    if raw is None or str(raw).strip() == "":
        return default, True
    try:
        val = float(raw)
        if not math.isfinite(val):
            return default, False
        return val, True
    except (TypeError, ValueError):
        return default, False


def parse_optional_int(
    qs: Dict[str, List[str]],
    key: str,
    default: int = 0,
) -> Tuple[int, bool]:
    raw = qs.get(key, [None])[0]
    if raw is None or str(raw).strip() == "":
        return default, True
    try:
        val_f = float(raw)
        if not math.isfinite(val_f):
            return default, False
        return int(val_f), True
    except (TypeError, ValueError):
        return default, False


class ApiActionDispatcher:
    """
    Điều phối và xác thực đầu vào chặt chẽ cho toàn bộ lệnh /api/action?cmd=...:
    switch_env, scan, breakeven, update_tp_sl, sync_wallet, sync_tick, open, close,
    close_all, reset_account, toggle_auto, auto_config, settings.
    """

    def __init__(self, controller: DashboardBotController):
        self.controller = controller
        self._handlers = {
            "switch_env": self._handle_switch_env,
            "switch_platform": self._handle_switch_platform,
            "auth_status": self._handle_auth_status,
            "auth_verify": self._handle_auth_verify,
            "auth_save": self._handle_auth_save,
            "auth_clear": self._handle_auth_clear,
            "auth_pref": self._handle_auth_pref,
            "scan": self._handle_scan,
            "breakeven": self._handle_breakeven,
            "update_tp_sl": self._handle_update_tp_sl,
            "sync_wallet": self._handle_sync_wallet,
            "sync_tick": self._handle_sync_tick,
            "open": self._handle_open,
            "close": self._handle_close,
            "close_all": self._handle_close_all,
            "reset_account": self._handle_reset_account,
            "toggle_auto": self._handle_toggle_auto,
            "auto_config": self._handle_auto_config,
            "settings": self._handle_settings,
        }

    def dispatch(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        cmd = (qs.get("cmd", [""])[0] or "").strip()
        handler = self._handlers.get(cmd)
        if handler is None:
            return {"ok": False, "message": "Lệnh không hợp lệ"}
        try:
            return handler(qs)
        except Exception as e:
            self.controller.logger.error(f"Lỗi thực thi API action '{cmd}': {e}")
            return {"ok": False, "message": f"Lỗi xử lý lệnh ({cmd}): {e}"}

    def _handle_switch_env(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        target_env = (qs.get("env", ["TESTNET"])[0] or "TESTNET").strip().upper()
        if target_env not in ("TESTNET", "MAINNET"):
            return {"ok": False, "message": f"Môi trường không hợp lệ: {target_env}"}
        use_testnet_flag = (target_env == "TESTNET")
        req_plat = (qs.get("platform", [""])[0] or "").strip().upper()
        try:
            if req_plat and req_plat != getattr(self.controller, "active_platform", "BINANCE"):
                return self.controller.switch_trading_platform(platform=req_plat, use_testnet=use_testnet_flag)
            result = self.controller.switch_account_environment(use_testnet=use_testnet_flag)
            self.controller.refresh_fast_tick(force_ohlcv=False)
            result["auth_status"] = self.controller.get_auth_status()
            return result
        except Exception as e:
            return {"ok": False, "message": f"Lỗi khi chuyển đổi tài khoản ({target_env}): {e}"}

    def _handle_switch_platform(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        target_plat = (qs.get("platform", ["BINANCE"])[0] or "BINANCE").strip().upper()
        raw_env = (qs.get("env", [""])[0] or "").strip().upper()
        use_testnet_opt: Optional[bool] = None
        if raw_env in ("TESTNET", "DEMO"):
            use_testnet_opt = True
        elif raw_env in ("MAINNET", "LIVE"):
            use_testnet_opt = False
        return self.controller.switch_trading_platform(platform=target_plat, use_testnet=use_testnet_opt)

    def _handle_auth_status(self, _qs: Dict[str, List[str]]) -> Dict[str, Any]:
        return {
            "ok": True,
            "api_version": API_VERSION,
            "platform": getattr(self.controller, "active_platform", "BINANCE"),
            "platform_info": self.controller.client.get_platform_info()
            if hasattr(self.controller.client, "get_platform_info")
            else {},
            "auth_status": self.controller.get_auth_status(),
            "account": self.controller.get_account_summary(),
        }

    def _handle_auth_verify(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        target_env = (qs.get("env", ["TESTNET"])[0] or "TESTNET").strip().upper()
        platform = (qs.get("platform", [""])[0] or "").strip().upper()
        api_key = (qs.get("api_key", [""])[0] or "").strip()
        api_secret = (qs.get("api_secret", [""])[0] or "").strip()
        passphrase = (qs.get("passphrase", [""])[0] or "").strip()
        login = (qs.get("login", [""])[0] or "").strip()
        password = (qs.get("password", [""])[0] or "").strip()
        server = (qs.get("server", [""])[0] or "").strip()
        terminal_path = (qs.get("terminal_path", [""])[0] or "").strip()
        raw_auto = str(qs.get("auto_attach", ["true"])[0] or "true").strip().lower()
        auto_attach = raw_auto not in ("0", "false", "no", "off")
        return self.controller.verify_api_credentials(
            target_env=target_env,
            api_key=api_key,
            api_secret=api_secret,
            platform=platform,
            passphrase=passphrase,
            login=login,
            password=password,
            server=server,
            terminal_path=terminal_path,
            auto_attach=auto_attach,
        )

    def _handle_auth_save(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        target_env = (qs.get("env", ["TESTNET"])[0] or "TESTNET").strip().upper()
        platform = (qs.get("platform", [""])[0] or "").strip().upper()
        api_key = (qs.get("api_key", [""])[0] or "").strip()
        api_secret = (qs.get("api_secret", [""])[0] or "").strip()
        passphrase = (qs.get("passphrase", [""])[0] or "").strip()
        login = (qs.get("login", [""])[0] or "").strip()
        password = (qs.get("password", [""])[0] or "").strip()
        server = (qs.get("server", [""])[0] or "").strip()
        terminal_path = (qs.get("terminal_path", [""])[0] or "").strip()

        auto_attach_opt: Optional[bool] = None
        if "auto_attach" in qs:
            raw_auto = str(qs.get("auto_attach", ["true"])[0] or "true").strip().lower()
            auto_attach_opt = raw_auto not in ("0", "false", "no", "off")

        raw_act = str(qs.get("activate", ["true"])[0] or "true").strip().lower()
        activate = raw_act not in ("0", "false", "no", "off")

        show_onboarding: Optional[bool] = None
        if "show_onboarding" in qs:
            raw_onb = str(qs.get("show_onboarding", ["true"])[0] or "").strip().lower()
            if raw_onb in ("1", "true", "yes", "on"):
                show_onboarding = True
            elif raw_onb in ("0", "false", "no", "off"):
                show_onboarding = False

        return self.controller.save_and_activate_credentials(
            target_env=target_env,
            api_key=api_key,
            api_secret=api_secret,
            activate=activate,
            show_onboarding_on_startup=show_onboarding,
            platform=platform,
            passphrase=passphrase,
            login=login,
            password=password,
            server=server,
            terminal_path=terminal_path,
            auto_attach=auto_attach_opt,
        )

    def _handle_auth_clear(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        target_env = (qs.get("env", ["TESTNET"])[0] or "TESTNET").strip().upper()
        platform = (qs.get("platform", [""])[0] or "").strip().upper()
        return self.controller.clear_saved_credentials(target_env=target_env, platform=platform)

    def _handle_auth_pref(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        raw_onb = str(qs.get("show_onboarding", ["true"])[0] or "true").strip().lower()
        show_flag = raw_onb not in ("0", "false", "no", "off")
        return self.controller.update_onboarding_preference(show_on_startup=show_flag)

    def _handle_scan(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        scan_mode = (qs.get("mode", ["dynamic"])[0] or "dynamic").strip().lower()
        scanner_list = self.controller.run_market_scan(scan_mode=scan_mode)
        if scan_mode == "dynamic" and scanner_list and self.controller.auto_trading:
            self.controller.run_auto_trading_cycle(scanner_results=scanner_list)
        return {
            "ok": True,
            "message": f"Đã phân tích 7 lớp chỉ báo & xếp hạng {len(scanner_list)} đồng coin tiềm năng nhất!",
            "scanner": scanner_list,
        }

    def _handle_breakeven(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        pos_id = (qs.get("id", [""])[0] or "").strip()
        return self.controller.move_sl_to_breakeven(position_id=pos_id)

    def _handle_update_tp_sl(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        pos_id = (qs.get("id", [""])[0] or "").strip()
        new_sl, ok_sl = parse_optional_float(qs, "sl", 0.0)
        new_tp, ok_tp = parse_optional_float(qs, "tp", 0.0)
        if not (ok_sl and ok_tp):
            return {"ok": False, "message": "Giá TP hoặc SL không đúng định dạng số!"}
        return self.controller.update_position_tp_sl(
            position_id=pos_id,
            new_sl=new_sl,
            new_tp=new_tp,
        )

    def _handle_sync_wallet(self, _qs: Dict[str, List[str]]) -> Dict[str, Any]:
        portfolio = self.controller.sync_wallet_from_exchange(force_portfolio=True)
        self.controller.sync_live_exchange_positions()
        acct = self.controller.get_account_summary()
        env_tag = "Testnet" if acct.get("is_testnet") else "Sàn Gốc (Mainnet)"
        quote_unit = str(acct.get("quote_currency") or ("USD" if acct.get("platform") == "MT5" else "USDT"))
        return {
            "ok": True,
            "message": (
                f"Đã đồng bộ Ví {env_tag}: Tổng {quote_unit} = {acct.get('wallet_balance', 0.0):.2f} {quote_unit} "
                f"(Khả dụng: {acct.get('available_balance', 0.0):.2f} {quote_unit} | Spot/Earn: {acct.get('spot_earn_usdt', 0.0):.2f} {quote_unit})"
            ),
            "portfolio": portfolio,
            "account": acct,
        }

    def _handle_sync_tick(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        tick_price, price_ok = parse_optional_float(qs, "price", 0.0)
        tick_sym = (qs.get("symbol", [self.controller.symbol])[0] or self.controller.symbol).strip().upper()
        if not price_ok or tick_price <= 0:
            return {"ok": False, "closed": False, "message": "Giá tick không hợp lệ"}

        closed = self.controller.process_live_tick(tick_sym, tick_price)
        return {
            "ok": True,
            "closed": closed,
            "message": "Đã đóng vị thế tự động do giá chạm mốc SL/TP!" if closed else "OK",
        }

    def _handle_open(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        side = (qs.get("side", ["LONG"])[0] or "LONG").strip().upper()
        if side not in ("LONG", "SHORT"):
            return {"ok": False, "message": f"Chiều lệnh không hợp lệ: {side}"}

        ws_price, ok_p = parse_optional_float(qs, "price", 0.0)
        custom_amt, ok_a = parse_optional_float(qs, "amount", 0.0)
        custom_sl, ok_sl = parse_optional_float(qs, "sl", 0.0)
        custom_tp, ok_tp = parse_optional_float(qs, "tp", 0.0)
        if not (ok_p and ok_a and ok_sl and ok_tp):
            return {"ok": False, "message": "Tham số số lượng, giá, SL hoặc TP không đúng định dạng số!"}

        req_sym = (qs.get("symbol", [""])[0] or "").strip().upper()
        if req_sym:
            if getattr(self.controller, "active_platform", "BINANCE") == "MT5":
                req_sym = normalize_mt5_canonical_symbol(req_sym)
            elif "/" not in req_sym:
                req_sym = f"{req_sym}/USDT"

        with self.controller.lock:
            if req_sym and req_sym != self.controller.symbol:
                return {
                    "ok": False,
                    "message": f"Cặp lệnh ({req_sym}) không khớp với cặp đang chọn ({self.controller.symbol}). Vui lòng tải lại!",
                }
            rec = self.controller.latest_recommendation
            rec_price = float(rec.get("current_price", 0.0)) if rec.get("symbol") == self.controller.symbol else 0.0
            price = ws_price if ws_price > 0 else rec_price
            if self.controller.market_mode == "SPOT" and side == "SHORT":
                return {"ok": False, "message": "Chế độ SPOT không hỗ trợ Bán khống (SHORT). Hãy chọn FUTURES!"}
            return self.controller.open_position(side, price, custom_sl, custom_tp, custom_amt)

    def _handle_close(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        ws_price, ok_p = parse_optional_float(qs, "price", 0.0)
        if not ok_p:
            return {"ok": False, "message": "Tham số giá đóng lệnh không hợp lệ!"}
        price_sym = (qs.get("symbol", [""])[0] or "").strip().upper()
        pos_id = (qs.get("id", [""])[0] or "").strip()
        return self.controller.close_position(
            current_price=ws_price,
            reason="Đóng chủ động trên Giao diện Web",
            price_symbol=price_sym,
            position_id=pos_id,
        )

    def _handle_close_all(self, _qs: Dict[str, List[str]]) -> Dict[str, Any]:
        return self.controller.close_all_positions(reason="Đóng tất cả vị thế trên Giao diện Web")

    def _handle_reset_account(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        target_bal, ok_t = parse_optional_float(qs, "target", 10000.0)
        if not ok_t or target_bal <= 0:
            quote_unit = "USD" if getattr(self.controller, "active_platform", "BINANCE") == "MT5" else "USDT"
            return {"ok": False, "message": f"Số dư mục tiêu không hợp lệ (phải lớn hơn 0 {quote_unit})!"}
        return self.controller.reset_account_and_history(target_bal)

    def _extract_auto_config_params(
        self,
        qs: Dict[str, List[str]],
    ) -> Tuple[Dict[str, Any], Optional[bool], Optional[str]]:
        params: Dict[str, Any] = {}
        enable_flag: Optional[bool] = None

        for key in ("max_positions", "max_pos"):
            if key in qs:
                raw = str(qs.get(key, [""])[0] or "").strip()
                if raw != "":
                    val, ok = parse_optional_int(qs, key, 0)
                    if not ok:
                        return {}, None, "Số vị thế tối đa không đúng định dạng số!"
                    params["max_positions"] = val
                break

        for key in ("max_coins", "coins_limit"):
            if key in qs:
                raw = str(qs.get(key, [""])[0] or "").strip()
                if raw != "":
                    val, ok = parse_optional_int(qs, key, 0)
                    if not ok:
                        return {}, None, "Số lượng coin tối đa không đúng định dạng số!"
                    params["max_coins"] = val
                break

        for key in ("symbols", "allowed_symbols"):
            if key in qs:
                raw_syms = str(qs.get(key, [""])[0] or "")
                params["allowed_symbols"] = raw_syms
                break

        for key in ("capital_pct", "capital_per_trade_pct"):
            if key in qs:
                raw = str(qs.get(key, [""])[0] or "").strip()
                if raw != "":
                    val, ok = parse_optional_float(qs, key, 0.0)
                    if not ok:
                        return {}, None, "Tỷ lệ vốn mỗi lệnh không đúng định dạng số!"
                    params["capital_per_trade_pct"] = val
                break

        for key in ("risk_pct", "risk_per_trade_pct"):
            if key in qs:
                raw = str(qs.get(key, [""])[0] or "").strip()
                if raw != "":
                    val, ok = parse_optional_float(qs, key, 0.0)
                    if not ok:
                        return {}, None, "Tỷ lệ rủi ro SL mỗi lệnh không đúng định dạng số!"
                    params["risk_per_trade_pct"] = val
                break

        for key in ("min_score", "min_confluence_score"):
            if key in qs:
                raw = str(qs.get(key, [""])[0] or "").strip()
                if raw != "":
                    val, ok = parse_optional_int(qs, key, 0)
                    if not ok:
                        return {}, None, "Điểm hợp lưu tối thiểu không đúng định dạng số!"
                    params["min_confluence_score"] = val
                break

        for key in ("min_win", "min_win_probability"):
            if key in qs:
                raw = str(qs.get(key, [""])[0] or "").strip()
                if raw != "":
                    val, ok = parse_optional_int(qs, key, 0)
                    if not ok:
                        return {}, None, "Xác suất thắng tối thiểu không đúng định dạng số!"
                    params["min_win_probability"] = val
                break

        for key in ("enable", "enabled"):
            if key in qs:
                raw_en = str(qs.get(key, [""])[0] or "").strip().lower()
                if raw_en in ("1", "true", "yes", "on"):
                    enable_flag = True
                elif raw_en in ("0", "false", "no", "off"):
                    enable_flag = False
                break

        return params, enable_flag, None

    def _handle_auto_config(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        params, enable_flag, err = self._extract_auto_config_params(qs)
        if err:
            return {"ok": False, "message": err}
        return self.controller.configure_auto_trading(
            config_params=params,
            enable=enable_flag,
        )

    def _handle_toggle_auto(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        params, enable_flag, err = self._extract_auto_config_params(qs)
        if err:
            return {"ok": False, "message": err}
        if params or enable_flag is not None:
            if enable_flag is None:
                enable_flag = not self.controller.auto_trading
            return self.controller.configure_auto_trading(
                config_params=params,
                enable=enable_flag,
            )

        enabled = self.controller.toggle_auto_trading()
        status_str = "BẬT AUTO BOT" if enabled else "CHUYỂN VỀ ĐÁNH TAY"
        return {
            "ok": True,
            "auto_trading": enabled,
            "auto_trading_status": self.controller.auto_trader.get_status(),
            "message": f"Đã {status_str}.",
        }

    def _handle_settings(self, qs: Dict[str, List[str]]) -> Dict[str, Any]:
        new_sym = (qs.get("symbol", [self.controller.symbol])[0] or self.controller.symbol).strip().upper()
        active_plat = getattr(self.controller, "active_platform", "BINANCE")
        if active_plat == "MT5":
            new_sym = normalize_mt5_canonical_symbol(new_sym)
        elif "/" not in new_sym:
            new_sym = f"{new_sym}/USDT"

        if new_sym not in self.controller.all_symbols:
            return {
                "ok": False,
                "message": f"Cặp {new_sym} không tồn tại hoặc không hoạt động trên nền tảng {active_plat}!",
            }

        new_tf = (qs.get("tf", [self.controller.timeframe])[0] or self.controller.timeframe).strip().lower()
        if new_tf not in VALID_TIMEFRAMES:
            return {"ok": False, "message": f"Khung thời gian không hợp lệ: {new_tf}"}

        new_mode = (qs.get("mode", [self.controller.market_mode])[0] or self.controller.market_mode).strip().upper()
        if new_mode not in VALID_MARKET_MODES:
            return {"ok": False, "message": f"Chế độ giao dịch không hợp lệ: {new_mode}"}

        raw_lev, ok_lev = parse_optional_int(qs, "lev", self.controller.leverage)
        if not ok_lev:
            return {"ok": False, "message": "Tham số đòn bẩy không hợp lệ!"}
        new_lev = 1 if new_mode == "SPOT" else max(1, min(125, raw_lev if raw_lev > 0 else self.controller.leverage))

        return self.controller.update_settings(new_sym, new_tf, new_mode, new_lev)
