import copy
import threading
from typing import Any, Dict, List, Optional

from src.analysis.market_scanner import MarketAdvisor
from src.core.config import BotConfig
from src.core.credential_vault import (
    SUPPORTED_PLATFORMS,
    clear_platform_credentials,
    get_merged_credentials,
    get_platform_credentials,
    get_public_auth_status,
    is_valid_api_credential,
    normalize_platform_id,
    save_platform_credentials,
    set_onboarding_preference,
)
from src.core.logger import get_logger, read_recent_log_lines
from src.core.state_manager import BaseStateRepository, JsonStateRepository
from src.engine.account_manager import AccountEnvironmentManager, ensure_positions_list, sync_legacy_position_fields
from src.engine.auto_trader import AutoTradingEngine
from src.engine.market_state import MarketDataManager
from src.engine.position_manager import PositionRiskManager
from src.exchange.platform_router import PlatformClientRouter
from src.exchange.portfolio_tracker import PortfolioTracker

API_VERSION = "3.3.0-mt5-ict-docs"


class DashboardBotController:
    """
    Bộ điều phối trung tâm (Orchestrator Facade) kết nối Giao diện Web Terminal với 4 thành phần chuyên biệt:
    - MarketDataManager: Giá Live, nến OHLCV, chỉ báo, khuyến nghị định lượng & kết quả quét radar.
    - AccountEnvironmentManager: Số dư ví, lịch sử, hồ sơ TESTNET/MAINNET & đồng bộ vị thế sàn thật.
    - PositionRiskManager: Mở/đóng đa vị thế (hỗ trợ chéo cặp), kiểm tra SL/TP & Auto-Breakeven.
    - AutoTradingEngine: Giao dịch tự động toàn thị trường (tối đa 2 vị thế, ưu tiên xác suất thắng cao & vốn hóa lớn).
    """

    def __init__(
        self,
        config: Optional[BotConfig] = None,
        state_repo: Optional[BaseStateRepository] = None,
    ):
        self.config = config or BotConfig()
        self.logger = get_logger("QuantBot", self.config.log_file)
        self.state_repo: BaseStateRepository = state_repo or JsonStateRepository(self.config.state_file, self.logger)
        self.lock = threading.RLock()
        self._auto_trigger_lock = threading.Lock()

        loaded_state: Dict[str, Any] = self.state_repo.load()
        init_plat = str(loaded_state.get("active_platform", "BINANCE") or "BINANCE").strip().upper()
        if init_plat not in SUPPORTED_PLATFORMS:
            init_plat = "BINANCE"

        self.client = PlatformClientRouter(self.config, self.logger, initial_platform=init_plat)
        self.portfolio_tracker = PortfolioTracker(self.client)
        self.advisor = MarketAdvisor(self.config, self.client)

        self.market_state = MarketDataManager(
            config=self.config,
            client=self.client,
            advisor=self.advisor,
            initial_state=loaded_state,
            lock=self.lock,
        )
        if self.market_state.all_symbols and self.market_state.symbol not in self.market_state.all_symbols:
            default_sym = "XAU/USD" if self.client.active_platform == "MT5" else "BTC/USDT"
            self.market_state.symbol = (
                default_sym if default_sym in self.market_state.all_symbols else self.market_state.all_symbols[0]
            )
            loaded_state["active_symbol"] = self.market_state.symbol
        self.account_manager = AccountEnvironmentManager(
            client=self.client,
            portfolio_tracker=self.portfolio_tracker,
            state_repo=self.state_repo,
            market_state=self.market_state,
            state=loaded_state,
            logger=self.logger,
            lock=self.lock,
            config=self.config,
        )
        self.position_manager = PositionRiskManager(
            config=self.config,
            client=self.client,
            portfolio_tracker=self.portfolio_tracker,
            state_repo=self.state_repo,
            market_state=self.market_state,
            account_manager=self.account_manager,
            logger=self.logger,
            lock=self.lock,
        )
        self.auto_trader = AutoTradingEngine(
            config=self.config,
            market_state=self.market_state,
            account_manager=self.account_manager,
            position_manager=self.position_manager,
            logger=self.logger,
            lock=self.lock,
        )
        self.position_manager.set_on_position_closed(
            lambda sym, _reason: self.auto_trader.record_symbol_cooldown(sym)
        )

        self.sync_wallet_from_exchange(force_portfolio=True)
        self.sync_live_exchange_positions()
        with self.lock:
            self.state["wallet_balance"] = self.wallet_balance
            self.state_repo.save(self.state)

    # ------------------------------------------------------------------
    # Properties tương thích ngược trỏ trực tiếp sang các manager chuyên biệt
    # ------------------------------------------------------------------
    @property
    def active_platform(self) -> str:
        return getattr(self.client, "active_platform", "BINANCE")

    @property
    def auto_trading(self) -> bool:
        return self.auto_trader.enabled

    @auto_trading.setter
    def auto_trading(self, value: bool) -> None:
        self.auto_trader.set_enabled(bool(value))

    @property
    def symbol(self) -> str:
        return self.market_state.symbol

    @symbol.setter
    def symbol(self, value: str) -> None:
        self.market_state.symbol = value

    @property
    def timeframe(self) -> str:
        return self.market_state.timeframe

    @timeframe.setter
    def timeframe(self, value: str) -> None:
        self.market_state.timeframe = value

    @property
    def market_mode(self) -> str:
        return self.market_state.market_mode

    @market_mode.setter
    def market_mode(self, value: str) -> None:
        self.market_state.market_mode = value

    @property
    def leverage(self) -> int:
        return self.market_state.leverage

    @leverage.setter
    def leverage(self, value: int) -> None:
        self.market_state.leverage = value

    @property
    def all_symbols(self) -> List[str]:
        return self.market_state.all_symbols

    @property
    def live_prices(self) -> Dict[str, float]:
        return self.market_state.live_prices

    @property
    def live_price_ts(self) -> Dict[str, float]:
        return self.market_state.live_price_ts

    @property
    def latest_chart_candles(self) -> List[Dict[str, Any]]:
        return self.market_state.latest_chart_candles

    @property
    def latest_recommendation(self) -> Dict[str, Any]:
        return self.market_state.latest_recommendation

    @property
    def scanner_results(self) -> List[Dict[str, Any]]:
        return self.market_state.scanner_results

    @property
    def latest_portfolio(self) -> Dict[str, Any]:
        return self.market_state.latest_portfolio

    @property
    def exchange_pairs_overview(self) -> List[Dict[str, Any]]:
        return self.market_state.exchange_pairs_overview

    @property
    def updated_at(self) -> str:
        return self.market_state.updated_at

    @property
    def state(self) -> Dict[str, Any]:
        return self.account_manager.state

    @property
    def wallet_balance(self) -> float:
        return self.account_manager.wallet_balance

    @wallet_balance.setter
    def wallet_balance(self, value: float) -> None:
        self.account_manager.wallet_balance = value

    @property
    def realized_pnl_total(self) -> float:
        return self.account_manager.realized_pnl_total

    @property
    def trade_history(self) -> List[Dict[str, Any]]:
        return self.account_manager.trade_history

    # ------------------------------------------------------------------
    # Luồng dữ liệu thị trường & quét radar
    # ------------------------------------------------------------------
    def refresh_fast_tick(self, force_ohlcv: bool = False) -> None:
        """Cập nhật nhịp giá nhanh, biểu đồ, khuyến nghị định lượng và kiểm tra SL/TP mọi vị thế đang mở."""
        with self.lock:
            acct = self.account_manager.get_account_summary()
            avail_usdt = max(float(acct["available_balance"]), float(acct["wallet_balance"]), 50.0)
            positions = ensure_positions_list(self.state)
            open_pos_syms = list(dict.fromkeys([str(p.get("symbol", "")) for p in positions if p.get("symbol")]))

        tick = self.market_state.refresh_fast_tick(
            avail_usdt=avail_usdt,
            in_position=bool(open_pos_syms),
            pos_symbol=open_pos_syms[0] if open_pos_syms else "",
            open_pos_symbols=open_pos_syms,
            force_ohlcv=force_ohlcv,
        )
        if not tick.get("ok"):
            return

        with self.lock:
            # Kiểm tra SL/TP & Auto-Breakeven cho TẤT CẢ các vị thế đang mở
            if ensure_positions_list(self.state):
                self.position_manager.check_sl_tp(tick["synced_price"], symbol="")

    def refresh_all_markets_and_portfolio(self) -> None:
        """Đồng bộ toàn bộ cặp trên sàn, số dư Ví Thực/Testnet và vị thế đang mở chỉ trong 1 lượt build."""
        with self.lock:
            cur_mode = self.market_mode

        portfolio, pairs_overview = self.portfolio_tracker.get_portfolio_and_pairs_overview(
            market_mode=cur_mode, force_refresh=False
        )
        self.account_manager.apply_wallet_snapshot(portfolio, fetch_ok=self.portfolio_tracker.last_fetch_ok)
        self.account_manager.sync_live_exchange_positions()
        self.market_state.update_pairs_and_portfolio(pairs_overview, portfolio)

    def refresh_market_data(self, force_ohlcv: bool = False) -> None:
        """Cập nhật toàn diện cả cặp đang xem lẫn bảng giá toàn sàn."""
        self.refresh_fast_tick(force_ohlcv=force_ohlcv)
        self.refresh_all_markets_and_portfolio()

    def run_market_scan(
        self,
        custom_symbols: Optional[List[str]] = None,
        scan_mode: str = "dynamic",
    ) -> List[Dict[str, Any]]:
        """Quét đa luồng các đồng coin tiềm năng trên sàn Binance và xếp hạng theo Điểm Hợp Lưu."""
        with self.lock:
            acct = self.account_manager.get_account_summary()
            scan_usdt = max(float(acct["available_balance"]), float(acct["wallet_balance"]), 50.0)
        return self.market_state.run_market_scan(
            scan_usdt=scan_usdt,
            custom_symbols=custom_symbols,
            scan_mode=scan_mode,
        )

    def run_auto_trading_cycle(
        self,
        scanner_results: Optional[List[Dict[str, Any]]] = None,
    ) -> Dict[str, Any]:
        """Chạy 1 chu kỳ đánh giá toàn thị trường và tự động mở tối đa 2 vị thế tốt nhất."""
        return self.auto_trader.evaluate_and_trade(scanner_results=scanner_results)

    def _trigger_auto_trading_async(self) -> None:
        """Kích hoạt ngay luồng nền quét (nếu chưa có) & đánh giá Auto Bot ngay sau khi bật hoặc đổi chế độ."""
        if not self._auto_trigger_lock.acquire(blocking=False):
            return

        def _worker() -> None:
            try:
                if not self.auto_trading:
                    return
                if not self.market_state.scanner_results:
                    self.run_market_scan()
                if self.auto_trading:
                    self.run_auto_trading_cycle()
            except Exception as e:
                self.logger.warning(f"Lỗi kích hoạt nhanh Auto Bot: {e}")
            finally:
                self._auto_trigger_lock.release()

        threading.Thread(target=_worker, name="auto-bot-immediate-trigger", daemon=True).start()

    # ------------------------------------------------------------------
    # Hành động người dùng & quản trị tài khoản / vị thế
    # ------------------------------------------------------------------
    def switch_trading_platform(
        self,
        platform: str,
        use_testnet: Optional[bool] = None,
    ) -> Dict[str, Any]:
        """
        Chuyển đổi nóng giữa các nền tảng (BINANCE, MT5, BYBIT, OKX, BITGET):
        - Tắt Auto Bot an toàn, xóa cooldown và kết quả quét cũ.
        - Chuyển router sang adapter đích và đổi hồ sơ tài khoản độc lập.
        - Chọn mã giao dịch mặc định hợp lệ ("XAU/USD" trên MT5, "BTC/USDT" trên sàn Crypto).
        - Đồng bộ ví, vị thế và làm mới biểu đồ nến / khuyến nghị định lượng.
        """
        try:
            norm_plat = normalize_platform_id(platform)
        except ValueError as e:
            return {"ok": False, "message": str(e)}

        with self.lock:
            if self.auto_trader.enabled:
                self.auto_trader.set_enabled(False)
            self.auto_trader.clear_cooldown()
            self.market_state.scanner_results = []
            target_testnet = self.client.is_testnet if use_testnet is None else bool(use_testnet)

        auto_fallback_to_demo = False
        fallback_diag: Dict[str, Any] = {}

        self.client.switch_platform(norm_plat, use_testnet=target_testnet)
        if norm_plat == "MT5" and not target_testnet:
            p_check = self.client.get_platform_info()
            if not p_check.get("mt5_terminal_connected"):
                auto_fallback_to_demo = True
                fallback_diag = dict(p_check.get("mt5_diagnostics") or {})
                target_testnet = True
                self.client.switch_platform("MT5", use_testnet=True)

        env_code = "TESTNET" if target_testnet else "MAINNET"
        try:
            save_platform_credentials(
                platform=norm_plat,
                target_env=env_code,
                creds={},
                set_active=True,
            )
        except Exception:
            pass

        with self.lock:
            new_symbols = self.advisor.get_all_available_symbols()
            self.market_state.all_symbols = new_symbols
            cur_sym = self.market_state.symbol
            if norm_plat == "MT5":
                target_sym = cur_sym if cur_sym in new_symbols else ("XAU/USD" if "XAU/USD" in new_symbols else new_symbols[0])
                target_mode = "FUTURES"
            else:
                target_sym = cur_sym if cur_sym in new_symbols else ("BTC/USDT" if "BTC/USDT" in new_symbols else new_symbols[0])
                target_mode = self.market_state.market_mode

            self.market_state.apply_settings(
                symbol=target_sym,
                timeframe=self.market_state.timeframe,
                market_mode=target_mode,
                leverage=self.market_state.leverage,
                clear_stale=True,
            )
            self.state["active_platform"] = norm_plat
            self.state["active_symbol"] = target_sym
            self.state["market_mode"] = target_mode

        self.account_manager.switch_account_environment(
            use_testnet=target_testnet,
            platform=norm_plat,
            skip_client_switch=True,
        )
        try:
            self.refresh_fast_tick(force_ohlcv=True)
            self.refresh_all_markets_and_portfolio()
        except Exception as e:
            self.logger.warning(f"Lưu ý khi làm mới dữ liệu sau khi chuyển sang nền tảng {norm_plat}: {e}")

        with self.lock:
            sync_legacy_position_fields(self.state, preferred_symbol=self.symbol)
            self.state_repo.save(self.state)

        p_info = self.client.get_platform_info()
        acct = self.get_account_summary()
        quote_unit = p_info.get("quote_currency", "USD" if norm_plat == "MT5" else "USDT")
        env_tag = "DEMO / TESTNET" if self.client.is_testnet else "LIVE / MAINNET"
        mt5_note = (
            " (Kết nối trực tiếp MT5 Desktop)"
            if (norm_plat == "MT5" and p_info.get("mt5_terminal_connected"))
            else (" (Chế độ MT5 Demo Engine)" if norm_plat == "MT5" and self.client.is_testnet else "")
        )
        mt5_diag = (p_info.get("mt5_diagnostics") or fallback_diag) if norm_plat == "MT5" else {}
        if auto_fallback_to_demo:
            err_code = mt5_diag.get("last_error_code", -10003)
            avail_bal = float(acct.get("available_balance", 10000.0) or 10000.0)
            reason_prefix = (
                f"Chưa phát hiện phần mềm MetaTrader 5 Desktop (terminal64.exe — mã lỗi IPC {err_code})"
                if not mt5_diag.get("terminal_exe_found")
                else f"Chưa kết nối được phần mềm MetaTrader 5 Desktop (terminal64.exe — mã lỗi IPC {err_code})"
            )
            msg = (
                f"{reason_prefix} nên hệ thống đã tự động bật chế độ MT5 Demo Engine "
                f"(${avail_bal:,.0f} USD, giá XAU/USD Live) an toàn. "
                f"Bấm '📘 Hướng Dẫn & Kết Nối MT5' nếu muốn kết nối tài khoản sàn!"
            )
        else:
            msg = (
                f"Đã chuyển sang nền tảng {p_info.get('label', norm_plat)} [{env_tag}]{mt5_note} | "
                f"Cặp: {self.symbol} | Số dư khả dụng: {float(acct.get('available_balance', 0.0)):,.2f} {quote_unit}."
            )

        resp: Dict[str, Any] = {
            "ok": True,
            "platform": self.active_platform,
            "platform_info": p_info,
            "is_testnet": bool(self.client.is_testnet),
            "auto_fallback_to_demo": bool(auto_fallback_to_demo),
            "symbol": self.symbol,
            "all_symbols": list(self.all_symbols),
            "auth_status": self.get_auth_status(),
            "account": acct,
            "message": msg,
        }
        if norm_plat == "MT5":
            resp["mt5_diagnostics"] = mt5_diag
        return resp

    def switch_account_environment(self, use_testnet: bool) -> Dict[str, Any]:
        # AN TOÀN TIỀN THẬT: Tắt Auto Bot ngay trước khi chuyển môi trường để không tự bắn lệnh sang Mainnet
        with self.lock:
            was_auto = self.auto_trader.enabled
            if was_auto:
                self.auto_trader.set_enabled(False)
            self.auto_trader.clear_cooldown()
            self.market_state.scanner_results = []

        result = self.account_manager.switch_account_environment(
            use_testnet=use_testnet,
            platform=self.active_platform,
        )
        if self.active_platform == "MT5" and not use_testnet:
            p_check = self.client.get_platform_info()
            if not p_check.get("mt5_terminal_connected"):
                diag = dict(p_check.get("mt5_diagnostics") or {})
                fallback_res = self.account_manager.switch_account_environment(
                    use_testnet=True,
                    platform="MT5",
                )
                try:
                    save_platform_credentials(
                        platform="MT5",
                        target_env="TESTNET",
                        creds={},
                        set_active=True,
                    )
                except Exception:
                    pass
                try:
                    self.refresh_all_markets_and_portfolio()
                except Exception as e:
                    self.logger.warning(f"Lưu ý khi làm mới danh sách cặp sau khi giữ chế độ MT5 Demo: {e}")
                p_info = self.client.get_platform_info()
                return {
                    "ok": False,
                    "is_testnet": True,
                    "platform": "MT5",
                    "platform_info": p_info,
                    "mt5_diagnostics": diag or p_info.get("mt5_diagnostics", {}),
                    "account": self.get_account_summary(),
                    "portfolio": fallback_res.get("portfolio", {}),
                    "message": diag.get("diagnosis_vi") or (
                        "Chưa kết nối được phần mềm MetaTrader 5 Desktop (terminal64.exe) để chạy MT5 LIVE. "
                        "Hệ thống giữ an toàn ở chế độ MT5 Demo ($10,000 USD)!"
                    ),
                }

        try:
            self.refresh_all_markets_and_portfolio()
        except Exception as e:
            self.logger.warning(f"Lưu ý khi làm mới danh sách cặp sau khi chuyển môi trường: {e}")
        return result

    def sync_wallet_from_exchange(self, force_portfolio: bool = True) -> Dict[str, Any]:
        return self.account_manager.sync_wallet_from_exchange(force_portfolio=force_portfolio)

    def sync_live_exchange_positions(self) -> None:
        self.account_manager.sync_live_exchange_positions()

    def get_account_summary(self) -> Dict[str, Any]:
        return self.account_manager.get_account_summary()

    def open_position(
        self,
        side: str,
        current_price: float,
        custom_sl: float = 0.0,
        custom_tp: float = 0.0,
        custom_amount: float = 0.0,
        reason: str = "Vào lệnh tay",
        target_symbol: str = "",
        recommendation_override: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        return self.position_manager.open_position(
            side=side,
            current_price=current_price,
            custom_sl=custom_sl,
            custom_tp=custom_tp,
            custom_amount=custom_amount,
            reason=reason,
            target_symbol=target_symbol,
            recommendation_override=recommendation_override,
        )

    def move_sl_to_breakeven(self, position_id: str = "") -> Dict[str, Any]:
        return self.position_manager.move_sl_to_breakeven(position_id=position_id)

    def update_position_tp_sl(
        self,
        position_id: str = "",
        new_sl: float = 0.0,
        new_tp: float = 0.0,
    ) -> Dict[str, Any]:
        return self.position_manager.update_position_tp_sl(
            position_id=position_id,
            new_sl=new_sl,
            new_tp=new_tp,
        )

    def process_live_tick(self, symbol: str, price: float) -> bool:
        """Ghi nhận giá tick từ WebSocket và kiểm tra SL/TP cho mọi vị thế đang mở khớp với cặp."""
        with self.lock:
            self.market_state.record_live_price(symbol, price)
            positions = ensure_positions_list(self.state)
            if any(p.get("symbol") == symbol for p in positions):
                return self.position_manager.check_sl_tp(price, symbol=symbol)
            return False

    def close_position(
        self,
        current_price: float = 0.0,
        reason: str = "Đóng thủ công trên UI",
        price_symbol: str = "",
        position_id: str = "",
    ) -> Dict[str, Any]:
        return self.position_manager.close_position(
            current_price=current_price,
            reason=reason,
            price_symbol=price_symbol,
            position_id=position_id,
        )

    def close_all_positions(self, reason: str = "Đóng tất cả vị thế trên Giao diện Web") -> Dict[str, Any]:
        return self.position_manager.close_all_positions(reason=reason)

    def reset_account_and_history(self, new_balance: float = 10000.0) -> Dict[str, Any]:
        return self.account_manager.reset_account_and_history(new_balance=new_balance)

    def toggle_auto_trading(self) -> bool:
        with self.lock:
            enabled = self.auto_trader.toggle()
        if enabled:
            self._trigger_auto_trading_async()
        return enabled

    def configure_auto_trading(
        self,
        config_params: Optional[Dict[str, Any]] = None,
        enable: Optional[bool] = None,
    ) -> Dict[str, Any]:
        with self.lock:
            if config_params:
                self.auto_trader.update_config(**config_params)
            if enable is not None:
                self.auto_trader.set_enabled(bool(enable))
            is_enabled = self.auto_trader.enabled
            status = self.auto_trader.get_status()

        if is_enabled:
            self._trigger_auto_trading_async()

        is_mt5 = self.active_platform == "MT5"
        quote_unit = "USD" if is_mt5 else "USDT"
        asset_word = "cặp" if is_mt5 else "coin"
        coins_label = (
            f"Chỉ định {len(status['allowed_symbols'])} {asset_word} ({', '.join(status['allowed_symbols'][:4])}{'...' if len(status['allowed_symbols']) > 4 else ''})"
            if status.get("allowed_symbols")
            else f"Top {status['max_coins']} {asset_word}"
        )
        summary = (
            f"Tối đa {status['max_positions']} vị thế | {coins_label} | "
            f"Vốn/lệnh: {status['capital_per_trade_pct']}% (~{status['est_capital_per_trade_usdt']:.2f} {quote_unit}) | "
            f"Rủi ro SL/lệnh: {status['risk_per_trade_pct']}% (tối đa -{status['est_max_loss_per_trade_usdt']:.2f} {quote_unit})"
        )
        if enable is True:
            msg = f"Đã BẬT AUTO BOT ({summary})."
        elif enable is False:
            msg = f"Đã TẮT AUTO BOT — chuyển về ĐÁNH TAY ({summary})."
        else:
            msg = f"Đã lưu cấu hình Auto Bot ({summary})."

        return {
            "ok": True,
            "auto_trading": is_enabled,
            "auto_trading_status": status,
            "message": msg,
        }

    def update_settings(
        self,
        symbol: str,
        timeframe: str,
        market_mode: str,
        leverage: int,
    ) -> Dict[str, Any]:
        prev = self.market_state.apply_settings(symbol, timeframe, market_mode, leverage, clear_stale=True)
        changed_mode_or_tf = (prev["timeframe"] != timeframe) or (prev["market_mode"] != market_mode)
        try:
            self.refresh_fast_tick(force_ohlcv=True)
            with self.lock:
                if not self.latest_recommendation or self.latest_recommendation.get("symbol") != symbol:
                    raise RuntimeError(f"Không nhận được dữ liệu nến hợp lệ cho {symbol}")
                self.state["active_symbol"] = symbol
                self.state["active_timeframe"] = timeframe
                self.state["market_mode"] = market_mode
                self.state["leverage"] = leverage
                sync_legacy_position_fields(self.state, preferred_symbol=symbol)
                self.state_repo.save(self.state)
            if changed_mode_or_tf and self.auto_trading:
                self._trigger_auto_trading_async()
            return {
                "ok": True,
                "message": f"Đã chuyển sang {symbol} ({timeframe}) | {market_mode} x{leverage}",
            }
        except Exception as e:
            self.market_state.restore_settings_snapshot(prev)
            return {"ok": False, "message": f"Lỗi tải dữ liệu {symbol}: {e}"}

    def get_recent_logs(self, lines_count: int = 50) -> List[str]:
        return read_recent_log_lines(self.config.log_file, lines_count=lines_count)

    # ------------------------------------------------------------------
    # Quản trị Khóa API & Chọn Tài Khoản (Credential Vault & Hot-Auth)
    # ------------------------------------------------------------------
    def get_auth_status(self) -> Dict[str, Any]:
        return get_public_auth_status(
            self.config.env_path,
            active_is_testnet=bool(self.client.is_testnet),
            active_platform=self.active_platform,
        )

    def verify_api_credentials(
        self,
        target_env: str,
        api_key: str = "",
        api_secret: str = "",
        platform: str = "",
        passphrase: str = "",
        login: str = "",
        password: str = "",
        server: str = "",
        terminal_path: str = "",
        auto_attach: bool = True,
    ) -> Dict[str, Any]:
        norm_env = str(target_env or "TESTNET").strip().upper()
        if norm_env not in ("TESTNET", "MAINNET"):
            return {"ok": False, "message": f"Môi trường không hợp lệ: {target_env}"}
        try:
            norm_plat = normalize_platform_id(platform or self.active_platform)
        except ValueError as e:
            return {"ok": False, "message": str(e)}

        is_test = norm_env == "TESTNET"
        return self.client.verify_candidate_credentials(
            is_testnet=is_test,
            platform=norm_plat,
            api_key=api_key,
            api_secret=api_secret,
            passphrase=passphrase,
            login=login,
            password=password,
            server=server,
            terminal_path=terminal_path,
            auto_attach=auto_attach,
        )

    def save_and_activate_credentials(
        self,
        target_env: str,
        api_key: str = "",
        api_secret: str = "",
        activate: bool = True,
        show_onboarding_on_startup: Optional[bool] = None,
        platform: str = "",
        passphrase: str = "",
        login: str = "",
        password: str = "",
        server: str = "",
        terminal_path: str = "",
        auto_attach: Optional[bool] = None,
    ) -> Dict[str, Any]:
        norm_env = str(target_env or "TESTNET").strip().upper()
        if norm_env not in ("TESTNET", "MAINNET"):
            return {"ok": False, "message": f"Môi trường không hợp lệ: {target_env}"}
        try:
            norm_plat = normalize_platform_id(platform or self.active_platform)
        except ValueError as e:
            return {"ok": False, "message": str(e)}

        is_test = norm_env == "TESTNET"

        if norm_plat == "MT5":
            clean_login = str(login or api_key or "").strip()
            clean_password = str(password or api_secret or "").strip()
            clean_server = str(server or "").strip()
            clean_path = str(terminal_path or "").strip()
            has_explicit_login = bool(clean_login and clean_login.upper() != "AUTO_ATTACH")
            eff_auto = bool(auto_attach) if auto_attach is not None else (not has_explicit_login)

            verify_res = self.verify_api_credentials(
                target_env=norm_env,
                platform="MT5",
                login=clean_login,
                password=clean_password,
                server=clean_server,
                terminal_path=clean_path,
                auto_attach=eff_auto,
            )
            if not verify_res.get("ok"):
                return verify_res

            save_platform_credentials(
                platform="MT5",
                target_env=norm_env,
                creds={
                    "login": clean_login if has_explicit_login else "AUTO_ATTACH",
                    "password": clean_password,
                    "server": clean_server,
                    "terminal_path": clean_path,
                    "auto_attach": eff_auto,
                },
                set_active=bool(activate),
                show_onboarding_on_startup=show_onboarding_on_startup,
            )
            self.logger.info(f"[CREDENTIAL VAULT] Đã lưu cấu hình MetaTrader 5 ({norm_env}).")
        else:
            clean_key = str(api_key or "").strip()
            clean_secret = str(api_secret or "").strip()
            clean_pass = str(passphrase or "").strip()

            if clean_key or clean_secret:
                if not (clean_key and clean_secret):
                    return {
                        "ok": False,
                        "platform": norm_plat,
                        "env": norm_env,
                        "message": "Vui lòng nhập đầy đủ cả API Key và Secret Key!",
                    }
                verify_res = self.verify_api_credentials(
                    target_env=norm_env,
                    api_key=clean_key,
                    api_secret=clean_secret,
                    platform=norm_plat,
                    passphrase=clean_pass,
                )
                if not verify_res.get("ok"):
                    return verify_res

                save_platform_credentials(
                    platform=norm_plat,
                    target_env=norm_env,
                    creds={
                        "api_key": clean_key,
                        "api_secret": clean_secret,
                        "passphrase": clean_pass,
                    },
                    set_active=bool(activate),
                    show_onboarding_on_startup=show_onboarding_on_startup,
                )
                self.logger.info(
                    f"[CREDENTIAL VAULT] Đã xác thực & lưu mã hóa DPAPI cặp khóa API cho {norm_plat} ({norm_env})."
                )
            else:
                if norm_plat == "BINANCE":
                    merged = get_merged_credentials(self.config.env_path)
                    if is_test:
                        has_saved = is_valid_api_credential(
                            merged.get("testnet_api_key", "")
                        ) and is_valid_api_credential(merged.get("testnet_api_secret", ""))
                    else:
                        has_saved = is_valid_api_credential(
                            merged.get("mainnet_api_key", "")
                        ) and is_valid_api_credential(merged.get("mainnet_api_secret", ""))
                    if not has_saved:
                        return {
                            "ok": False,
                            "platform": "BINANCE",
                            "env": norm_env,
                            "message": f"Tài khoản {norm_env} chưa có API Key. Vui lòng nhập API Key và Secret Key!",
                        }
                else:
                    saved_plat = get_platform_credentials(
                        norm_plat, is_testnet=is_test, env_path=self.config.env_path
                    )
                    if not saved_plat.get("configured") and not is_test:
                        return {
                            "ok": False,
                            "platform": norm_plat,
                            "env": norm_env,
                            "message": f"Tài khoản {norm_plat} ({norm_env}) chưa có API Key. Vui lòng nhập API Key và Secret Key!",
                        }
                save_platform_credentials(
                    platform=norm_plat,
                    target_env=norm_env,
                    creds={},
                    set_active=bool(activate),
                    show_onboarding_on_startup=show_onboarding_on_startup,
                )

        switch_res: Dict[str, Any] = {}
        if activate:
            try:
                if norm_plat != self.active_platform:
                    switch_res = self.switch_trading_platform(norm_plat, use_testnet=is_test)
                else:
                    switch_res = self.switch_account_environment(use_testnet=is_test)
                    self.refresh_fast_tick(force_ohlcv=False)
                if not switch_res.get("ok"):
                    return switch_res
            except Exception as e:
                return {
                    "ok": False,
                    "platform": norm_plat,
                    "env": norm_env,
                    "message": f"Lỗi khi kích hoạt tài khoản {norm_plat} ({norm_env}): {e}",
                }

        active_env_str = "TESTNET" if self.client.is_testnet else "MAINNET"
        p_info = self.client.get_platform_info()
        quote_unit = p_info.get("quote_currency", "USD" if self.active_platform == "MT5" else "USDT")
        env_label = (
            f"{self.active_platform} TESTNET/DEMO (Tiền Ảo)"
            if self.client.is_testnet
            else f"SÀN CHÍNH {self.active_platform} MAINNET/LIVE (Ví Gốc)"
        )
        acct = self.get_account_summary()
        auto_fb = bool(switch_res.get("auto_fallback_to_demo"))
        resp_out: Dict[str, Any] = {
            "ok": True,
            "platform": self.active_platform,
            "platform_info": p_info,
            "active_env": active_env_str,
            "auto_fallback_to_demo": auto_fb,
            "auth_status": self.get_auth_status(),
            "account": acct,
            "message": (
                str(switch_res.get("message"))
                if (activate and auto_fb and switch_res.get("message"))
                else (
                    f"Đã lưu & kích hoạt {env_label} thành công! "
                    f"Số dư khả dụng: {float(acct.get('available_balance', 0.0)):,.2f} {quote_unit}."
                    if activate
                    else f"Đã lưu cấu hình {norm_plat} ({norm_env}) vào két sắt DPAPI của App!"
                )
            ),
        }
        if self.active_platform == "MT5":
            resp_out["mt5_diagnostics"] = p_info.get("mt5_diagnostics") or switch_res.get("mt5_diagnostics") or {}
        return resp_out

    def clear_saved_credentials(self, target_env: str, platform: str = "") -> Dict[str, Any]:
        norm_env = str(target_env or "TESTNET").strip().upper()
        if norm_env not in ("TESTNET", "MAINNET"):
            return {"ok": False, "message": f"Môi trường không hợp lệ: {target_env}"}
        try:
            norm_plat = normalize_platform_id(platform or self.active_platform)
        except ValueError as e:
            return {"ok": False, "message": str(e)}

        clear_platform_credentials(norm_plat, norm_env)

        self.logger.info(f"[CREDENTIAL VAULT] Đã xóa khóa API lưu riêng trong App của {norm_plat} ({norm_env}).")
        active_is_target = (norm_plat == self.active_platform) and (
            (norm_env == "TESTNET" and self.client.is_testnet)
            or (norm_env == "MAINNET" and not self.client.is_testnet)
        )
        if active_is_target:
            try:
                self.client.reload_credentials(use_testnet=self.client.is_testnet, platform=norm_plat)
                self.sync_wallet_from_exchange(force_portfolio=True)
            except Exception:
                pass
        return {
            "ok": True,
            "platform": norm_plat,
            "env": norm_env,
            "auth_status": self.get_auth_status(),
            "message": f"Đã xóa khóa API lưu riêng trong App cho {norm_plat} ({norm_env}).",
        }

    def update_onboarding_preference(self, show_on_startup: bool) -> Dict[str, Any]:
        set_onboarding_preference(bool(show_on_startup))
        return {
            "ok": True,
            "auth_status": self.get_auth_status(),
            "message": (
                "Sẽ hiển thị bảng Chọn Ví & API Key mỗi khi mở App."
                if show_on_startup
                else "Đã ghi nhớ lựa chọn — lần sau mở App sẽ vào thẳng Terminal."
            ),
        }

    def get_status_snapshot(self, ws_live_sym: str = "", ws_live_price: float = 0.0) -> Dict[str, Any]:
        """Tạo bản chụp trạng thái bất biến dưới RLock để serialize JSON ngoài lock mà không bị race condition."""
        with self.lock:
            if ws_live_price > 0 and ws_live_sym and ws_live_sym == self.symbol:
                self.market_state.record_live_price(ws_live_sym, ws_live_price)
            return {
                "api_version": API_VERSION,
                "platform": self.active_platform,
                "platform_info": self.client.get_platform_info(),
                "is_testnet": bool(self.client.is_testnet),
                "auth_status": self.get_auth_status(),
                "symbol": self.symbol,
                "timeframe": self.timeframe,
                "market_mode": self.market_mode,
                "leverage": self.leverage,
                "auto_trading": self.auto_trading,
                "auto_trading_status": self.auto_trader.get_status(),
                "updated_at": self.updated_at,
                "account": self.get_account_summary(),
                "recommendation": copy.deepcopy(self.latest_recommendation),
                "state": copy.deepcopy(self.state),
                "candles": list(self.latest_chart_candles),
                "scanner": list(self.scanner_results),
                "all_symbols": list(self.all_symbols),
                "history": list(self.trade_history),
                "logs": self.get_recent_logs(),
                "portfolio": copy.deepcopy(self.latest_portfolio),
                "exchange_pairs": [dict(p) for p in self.exchange_pairs_overview],
            }
