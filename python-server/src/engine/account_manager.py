import copy
import logging
import threading
import time
import uuid
from typing import Any, Dict, List, Optional

from src.core.config import BotConfig
from src.core.state_manager import BaseStateRepository
from src.engine.market_state import MarketDataManager
from src.exchange.binance_client import MultiMarketBinanceClient
from src.exchange.mt5_symbol_mapper import resolve_position_economics
from src.exchange.portfolio_tracker import PortfolioTracker


LEGACY_POS_FIELDS = (
    "synced_from_exchange", "symbol", "side", "market_mode",
    "leverage", "amount", "contract_size", "value_per_point",
    "notional_value", "margin_used", "entry_price",
    "liq_price", "stop_loss", "initial_stop_loss", "tp1_price", "take_profit",
    "tp3_price", "breakeven_activated", "entry_order_id", "mt5_ticket", "entry_time",
    "entry_timestamp",
)

ENV_PROFILE_KEYS = (
    "in_position", "open_positions_count", "positions", "last_auto_candles",
    *LEGACY_POS_FIELDS,
    "realized_pnl_total", "trade_history",
)


def make_position_id(prefix: str = "POS") -> str:
    return f"{prefix}-{int(time.time() * 1000)}-{uuid.uuid4().hex[:4]}"


def ensure_positions_list(state: Dict[str, Any]) -> List[Dict[str, Any]]:
    """
    Đảm bảo state['positions'] luôn là danh sách hợp lệ các vị thế đang mở.
    Tự động di chuyển dữ liệu cũ (1 vị thế phẳng) sang danh sách positions mà không làm mất lệnh.
    """
    active_plat = str(state.get("active_platform", "") or "").strip().upper()
    raw = state.get("positions")
    if isinstance(raw, list):
        positions = [p for p in raw if isinstance(p, dict) and p.get("symbol") and float(p.get("amount", 0.0)) > 0]
        for idx, p in enumerate(positions):
            if not p.get("id"):
                p["id"] = str(p.get("entry_order_id") or f"POS-MIG-{idx + 1}")
            if "contract_size" not in p or "value_per_point" not in p:
                econ = resolve_position_economics(p, float(p.get("entry_price", 0.0) or 0.0), active_platform=active_plat)
                p.setdefault("contract_size", econ["contract_size"])
                p.setdefault("value_per_point", round(econ["value_per_point"], 6))
        state["positions"] = positions
        return positions

    positions = []
    if state.get("in_position", False) and state.get("symbol") and float(state.get("amount", 0.0)) > 0:
        legacy_pos: Dict[str, Any] = {
            "id": str(state.get("entry_order_id") or make_position_id("POS")),
        }
        for k in LEGACY_POS_FIELDS:
            if k in state:
                legacy_pos[k] = copy.deepcopy(state[k])
        econ = resolve_position_economics(legacy_pos, float(legacy_pos.get("entry_price", 0.0) or 0.0), active_platform=active_plat)
        legacy_pos.setdefault("contract_size", econ["contract_size"])
        legacy_pos.setdefault("value_per_point", round(econ["value_per_point"], 6))
        positions.append(legacy_pos)

    state["positions"] = positions
    return positions


def sync_legacy_position_fields(state: Dict[str, Any], preferred_symbol: str = "") -> None:
    """
    Đồng bộ trường tổng hợp (in_position, open_positions_count) và gương vị thế ưu tiên ra root state
    để tương thích ngược hoàn toàn với mọi caller cũ.
    """
    positions = ensure_positions_list(state)
    state["in_position"] = len(positions) > 0
    state["open_positions_count"] = len(positions)

    if not positions:
        for k in LEGACY_POS_FIELDS:
            if k not in ("market_mode", "leverage"):
                state.pop(k, None)
        state["synced_from_exchange"] = False
        return

    primary = positions[0]
    if preferred_symbol:
        for p in positions:
            if p.get("symbol") == preferred_symbol:
                primary = p
                break

    for k in LEGACY_POS_FIELDS:
        if k in primary and k not in ("market_mode", "leverage"):
            state[k] = primary[k]
    state["synced_from_exchange"] = any(bool(p.get("synced_from_exchange", False)) for p in positions)


class AccountEnvironmentManager:
    """
    Quản lý Số dư Tài khoản, Hồ sơ Môi trường (TESTNET <-> MAINNET) & Đồng bộ Vị thế thực từ Sàn:
    - Cô lập hoàn toàn hồ sơ vị thế & lịch sử giao dịch giữa TESTNET và MAINNET (deepcopy chống alias).
    - Chuyển đổi nóng nguyên tử: kết nối sàn mới thành công trước khi đổi profile.
    - Không bao giờ ghi đè wallet_balance về 0 khi API gặp sự cố tạm thời.
    - Sử dụng RLock xuyên suốt (không deadlock khi reset/sync gọi lẫn nhau).
    """

    def __init__(
        self,
        client: MultiMarketBinanceClient,
        portfolio_tracker: PortfolioTracker,
        state_repo: BaseStateRepository,
        market_state: MarketDataManager,
        state: Dict[str, Any],
        logger: logging.Logger,
        lock: threading.RLock,
        config: Optional[BotConfig] = None,
    ):
        self.config = config or BotConfig()
        self.client = client
        self.portfolio_tracker = portfolio_tracker
        self.state_repo = state_repo
        self.market_state = market_state
        self.state = state
        self.logger = logger
        self.lock = lock

        self.wallet_balance: float = float(self.state.get("wallet_balance", 0.0))
        cur_env_key = "TESTNET" if self.client.is_testnet else "MAINNET"
        cur_plat = getattr(self.client, "active_platform", "BINANCE")
        cur_prof_key = self._make_profile_key(cur_plat, self.client.is_testnet)
        saved_prof_key = self.state.get("_active_profile_key") or self.state.get("account_env", cur_env_key)
        if saved_prof_key != cur_prof_key:
            self._swap_env_profile(saved_prof_key, cur_prof_key)
        self.state["account_env"] = cur_env_key
        self.state["active_platform"] = cur_plat
        self.state["_active_profile_key"] = cur_prof_key
        sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
        self.realized_pnl_total: float = float(self.state.get("realized_pnl_total", 0.0))
        self.trade_history: List[Dict[str, Any]] = list(self.state.get("trade_history", []))
        self.state["trade_history"] = self.trade_history

    @staticmethod
    def _make_profile_key(platform: str, is_testnet: bool) -> str:
        env_key = "TESTNET" if is_testnet else "MAINNET"
        norm_plat = str(platform or "BINANCE").strip().upper()
        if norm_plat == "BINANCE":
            return env_key
        return f"{norm_plat}_{env_key}"

    def _swap_env_profile(self, old_env: str, new_env: str) -> None:
        """Lưu riêng trạng thái nhiều vị thế & lịch sử của từng môi trường (MAINNET vs TESTNET) bằng deepcopy."""
        with self.lock:
            sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
            profiles = copy.deepcopy(self.state.get("_env_profiles", {}) or {})
            profiles[old_env] = {
                k: copy.deepcopy(self.state.get(k))
                for k in ENV_PROFILE_KEYS
                if k in self.state
            }

            target_prof = copy.deepcopy(profiles.get(new_env, {}))
            for k in ENV_PROFILE_KEYS:
                self.state.pop(k, None)

            if target_prof:
                self.state.update(target_prof)
            else:
                self.state["in_position"] = False
                self.state["open_positions_count"] = 0
                self.state["positions"] = []
                self.state["last_auto_candles"] = {}
                self.state["realized_pnl_total"] = 0.0
                self.state["trade_history"] = []

            self.state.setdefault("market_mode", self.market_state.market_mode)
            self.state.setdefault("leverage", self.market_state.leverage)
            self.state["_env_profiles"] = profiles
            self.state["_active_profile_key"] = new_env
            self.state["account_env"] = "TESTNET" if new_env.endswith("TESTNET") else "MAINNET"
            sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)

            self.realized_pnl_total = float(self.state.get("realized_pnl_total", 0.0))
            self.trade_history = list(self.state.get("trade_history", []))
            self.state["trade_history"] = self.trade_history

    def apply_wallet_snapshot(self, portfolio: Dict[str, Any], fetch_ok: bool = True) -> None:
        """Cập nhật wallet_balance & latest_portfolio mà không ghi đè về 0 khi mạng gặp sự cố."""
        usdt_total = float(portfolio.get("usdt_total", 0.0))
        usdt_free = float(portfolio.get("usdt_free", 0.0))
        spot_earn = float(portfolio.get("spot_earn_usdt", 0.0))

        with self.lock:
            if fetch_ok or self.wallet_balance <= 0:
                if usdt_total > 0:
                    self.wallet_balance = usdt_total
                elif usdt_free > 0:
                    self.wallet_balance = usdt_free
                else:
                    self.wallet_balance = spot_earn if not self.client.is_testnet else 0.0
                self.state["wallet_balance"] = self.wallet_balance
            self.market_state.latest_portfolio = portfolio

    def sync_wallet_from_exchange(self, force_portfolio: bool = True) -> Dict[str, Any]:
        """Đồng bộ trực tiếp số dư USDT (Ví Futures + Ví Spot/Earn) và toàn bộ tài sản từ sàn Binance."""
        with self.lock:
            cur_mode = self.market_state.market_mode

        portfolio = self.portfolio_tracker.get_testnet_portfolio(
            market_mode=cur_mode, force_refresh=force_portfolio
        )
        self.apply_wallet_snapshot(portfolio, fetch_ok=self.portfolio_tracker.last_fetch_ok)
        return portfolio

    def sync_live_exchange_positions(self) -> None:
        """Đồng bộ toàn bộ các vị thế Futures/MT5 đang mở trên sàn gốc vào giao diện Web."""
        active_plat = getattr(self.client, "active_platform", "BINANCE")
        mt5_live_connected = (
            active_plat == "MT5"
            and bool(self.client.get_platform_info().get("mt5_terminal_connected", False))
            if hasattr(self.client, "get_platform_info")
            else False
        )
        if (self.client.is_testnet and not mt5_live_connected) or self.client.futures_account is None:
            return
        try:
            live_positions = self.client.fetch_live_futures_positions()
        except Exception as e:
            self.logger.warning(f"Lỗi tải vị thế trực tiếp từ sàn ({active_plat}): {e}")
            return

        with self.lock:
            existing_positions = ensure_positions_list(self.state)
            # Giữ lại các vị thế cục bộ không đồng bộ từ sàn Futures (ví dụ lệnh Spot)
            local_non_synced = [p for p in existing_positions if not p.get("synced_from_exchange", False)]
            existing_synced_by_key: Dict[str, Dict[str, Any]] = {}
            for p in existing_positions:
                if p.get("synced_from_exchange", False):
                    key = f"{p.get('symbol')}|{p.get('side')}"
                    existing_synced_by_key[key] = p

            next_synced: List[Dict[str, Any]] = []
            for chosen in live_positions:
                pos_sym = chosen["symbol"]
                side = chosen["side"]
                amt = float(chosen["amount"])
                entry = float(chosen["entry_price"])
                mark_p = float(chosen.get("mark_price", entry)) or entry
                lev = int(chosen.get("leverage", self.market_state.leverage))
                entry_econ = resolve_position_economics(chosen, entry, active_platform=active_plat)
                mark_econ = resolve_position_economics(chosen, mark_p, active_platform=active_plat)
                margin_used = float(chosen.get("margin_used", (amt * entry_econ["margin_per_unit"]) / max(1, lev)))
                notional = float(chosen.get("notional_value", amt * mark_econ["margin_per_unit"]))
                liq_p = float(chosen.get("liq_price", 0.0))

                self.market_state.record_live_price(pos_sym, mark_p)
                key = f"{pos_sym}|{side}"
                prev_pos = existing_synced_by_key.get(key)

                same_pos = (
                    prev_pos is not None
                    and entry > 0
                    and abs(float(prev_pos.get("entry_price", 0.0)) - entry) < (entry * 0.001)
                    and float(prev_pos.get("stop_loss", 0.0)) > 0
                    and float(prev_pos.get("take_profit", 0.0)) > 0
                )

                if same_pos and prev_pos is not None:
                    updated_pos = dict(prev_pos)
                    updated_pos["amount"] = amt
                    updated_pos["leverage"] = lev
                    updated_pos["contract_size"] = mark_econ["contract_size"]
                    updated_pos["value_per_point"] = round(mark_econ["value_per_point"], 6)
                    updated_pos["margin_used"] = round(margin_used, 2)
                    updated_pos["notional_value"] = round(notional, 2)
                    if chosen.get("mt5_ticket"):
                        updated_pos["mt5_ticket"] = int(chosen["mt5_ticket"])
                    if chosen.get("broker_symbol"):
                        updated_pos["broker_symbol"] = str(chosen["broker_symbol"])
                    if liq_p > 0:
                        updated_pos["liq_price"] = self.client.format_price(pos_sym, liq_p)
                    updated_pos["synced_from_exchange"] = True
                    next_synced.append(updated_pos)
                else:
                    sl_pct_default = 0.024
                    rr_tp1 = float(self.config.rr_tp1)
                    rr_tp2 = float(self.config.rr_tp2_strong)
                    rr_tp3 = float(self.config.rr_tp3_strong)
                    if side == "LONG":
                        ref_low = min(entry, mark_p)
                        sl_price = self.client.format_price(pos_sym, ref_low * (1.0 - sl_pct_default))
                        sl_dist = abs(entry - sl_price)
                        tp1_p = self.client.format_price(pos_sym, max(entry, mark_p) + sl_dist * rr_tp1)
                        tp2_p = self.client.format_price(pos_sym, max(entry, mark_p) + sl_dist * rr_tp2)
                        tp3_p = self.client.format_price(pos_sym, max(entry, mark_p) + sl_dist * rr_tp3)
                    else:
                        ref_high = max(entry, mark_p)
                        sl_price = self.client.format_price(pos_sym, ref_high * (1.0 + sl_pct_default))
                        sl_dist = abs(sl_price - entry)
                        tp1_p = self.client.format_price(pos_sym, max(entry * 0.05, min(entry, mark_p) - sl_dist * rr_tp1))
                        tp2_p = self.client.format_price(pos_sym, max(entry * 0.05, min(entry, mark_p) - sl_dist * rr_tp2))
                        tp3_p = self.client.format_price(pos_sym, max(entry * 0.05, min(entry, mark_p) - sl_dist * rr_tp3))

                    mt5_ticket = int(chosen.get("mt5_ticket", 0) or 0)
                    live_sl = float(chosen.get("stop_loss", 0.0) or 0.0)
                    live_tp = float(chosen.get("take_profit", 0.0) or 0.0)
                    eff_sl = live_sl if live_sl > 0 else sl_price
                    eff_tp = live_tp if live_tp > 0 else tp2_p

                    next_synced.append({
                        "id": make_position_id("LIVE"),
                        "synced_from_exchange": True,
                        "symbol": pos_sym,
                        "broker_symbol": str(chosen.get("broker_symbol", "") or ""),
                        "side": side,
                        "market_mode": "FUTURES",
                        "leverage": lev,
                        "amount": amt,
                        "contract_size": mark_econ["contract_size"],
                        "value_per_point": round(mark_econ["value_per_point"], 6),
                        "notional_value": round(notional, 2),
                        "margin_used": round(margin_used, 2),
                        "entry_price": entry,
                        "liq_price": self.client.format_price(pos_sym, liq_p) if liq_p > 0 else 0.0,
                        "stop_loss": eff_sl,
                        "initial_stop_loss": eff_sl,
                        "tp1_price": tp1_p,
                        "take_profit": eff_tp,
                        "tp3_price": tp3_p,
                        "breakeven_activated": False,
                        "entry_order_id": str(mt5_ticket) if mt5_ticket > 0 else f"{active_plat}-LIVE-POS",
                        "mt5_ticket": mt5_ticket,
                        "entry_time": chosen.get("entry_time") or time.strftime("%Y-%m-%d %H:%M:%S"),
                        "entry_timestamp": time.time(),
                    })

            merged = next_synced + local_non_synced
            changed = (len(merged) != len(existing_positions)) or (
                [
                    (p.get("symbol"), p.get("side"), p.get("amount"), p.get("entry_price"), p.get("stop_loss"))
                    for p in merged
                ]
                != [
                    (p.get("symbol"), p.get("side"), p.get("amount"), p.get("entry_price"), p.get("stop_loss"))
                    for p in existing_positions
                ]
            )
            if changed:
                self.state["positions"] = merged
                sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
                self.state_repo.save(self.state)

    def switch_account_environment(
        self,
        use_testnet: bool,
        platform: str = "",
        skip_client_switch: bool = False,
    ) -> Dict[str, Any]:
        """Chuyển đổi nóng an toàn giữa TESTNET và MAINNET (và giữa các nền tảng)."""
        target_is_testnet = bool(use_testnet)
        with self.lock:
            cur_plat = str(platform or getattr(self.client, "active_platform", "BINANCE")).strip().upper()
            old_prof = str(
                self.state.get("_active_profile_key")
                or self.state.get("account_env")
                or ("TESTNET" if self.client.is_testnet else "MAINNET")
            )
            new_prof = self._make_profile_key(cur_plat, target_is_testnet)

            if not skip_client_switch:
                self.client.switch_account_mode(target_is_testnet)
            if old_prof != new_prof:
                self._swap_env_profile(old_prof, new_prof)
            self.state["active_platform"] = cur_plat
            self.state["account_env"] = "TESTNET" if target_is_testnet else "MAINNET"
            self.portfolio_tracker.invalidate_cache()
            self.wallet_balance = 0.0

        self.sync_wallet_from_exchange(force_portfolio=True)
        if not target_is_testnet or cur_plat == "MT5":
            self.sync_live_exchange_positions()

        with self.lock:
            self.state["wallet_balance"] = self.wallet_balance
            self.state_repo.save(self.state)
            acct = self.get_account_summary()
            portfolio_copy = copy.deepcopy(self.market_state.latest_portfolio)

        quote_unit = "USD" if cur_plat == "MT5" else "USDT"
        mode_title = "TÀI KHOẢN THỬ NGHIỆM (TESTNET/DEMO)" if target_is_testnet else "TÀI KHOẢN SÀN CHÍNH (MAINNET/LIVE)"
        return {
            "ok": True,
            "platform": cur_plat,
            "is_testnet": target_is_testnet,
            "account": acct,
            "portfolio": portfolio_copy,
            "message": (
                f"Đã chuyển sang [{cur_plat}] {mode_title} thành công! "
                f"Số dư: {acct.get('wallet_balance', 0.0):.2f} {quote_unit} "
                f"(Khả dụng: {acct.get('available_balance', 0.0):.2f} {quote_unit})"
            ),
        }

    def get_account_summary(self) -> Dict[str, Any]:
        """Tính toán chi tiết Tổng tài sản, Vốn đang ký quỹ (Margin) và Số dư còn lại trên Sàn Gốc / Testnet."""
        with self.lock:
            margin_used = 0.0
            unrealized_pnl = 0.0
            position_notional = 0.0

            portfolio = self.market_state.latest_portfolio
            fut_wallet = float(portfolio.get("futures_wallet_balance", self.wallet_balance))
            fut_avail = float(portfolio.get("futures_available_balance", 0.0))
            fut_margin = float(portfolio.get("futures_margin_used", 0.0))
            fut_upnl = float(portfolio.get("futures_unrealized_pnl", 0.0))
            spot_free = float(portfolio.get("spot_usdt_free", 0.0))
            spot_earn = float(portfolio.get("spot_earn_usdt", 0.0))

            cur_plat = getattr(self.client, "active_platform", getattr(self.client, "platform_id", "BINANCE"))
            positions = ensure_positions_list(self.state)
            if positions:
                for pos in positions:
                    pos_sym = pos.get("symbol", self.market_state.symbol)
                    side = pos.get("side", "LONG")
                    entry = float(pos.get("entry_price", 0.0))
                    amt = float(pos.get("amount", 0.0))
                    lev = max(1, int(pos.get("leverage", 1)))
                    cur_price = self.market_state.live_prices.get(pos_sym, entry)

                    cur_econ = resolve_position_economics(pos, cur_price, active_platform=cur_plat)
                    entry_econ = resolve_position_economics(pos, entry, active_platform=cur_plat)
                    vpp = float(cur_econ["value_per_point"] or 1.0)
                    position_notional += amt * cur_econ["margin_per_unit"]
                    margin_used += float(pos.get("margin_used") or ((amt * entry_econ["margin_per_unit"]) / lev))
                    if side == "LONG":
                        unrealized_pnl += (cur_price - entry) * amt * vpp
                    else:
                        unrealized_pnl += (entry - cur_price) * amt * vpp
            elif fut_margin > 0:
                margin_used = fut_margin
                unrealized_pnl = fut_upnl

            if not self.client.is_testnet and fut_wallet > 0:
                base_wallet = fut_wallet + spot_free
                if self.market_state.market_mode == "FUTURES":
                    available_balance = fut_avail if fut_avail > 0 else max(0.0, fut_wallet - margin_used)
                else:
                    available_balance = spot_free if spot_free > 0 else fut_avail
            else:
                base_wallet = self.wallet_balance
                available_balance = max(0.0, base_wallet - margin_used)

            total_equity = base_wallet + unrealized_pnl

            base_coin = self.market_state.symbol.split("/")[0]
            base_coin_free = 0.0
            btc_free = float(portfolio.get("btc_free", 0.0))
            for asset in portfolio.get("assets", []):
                if asset["coin"] == base_coin:
                    base_coin_free = float(asset["free"])
                    break

            return {
                "platform": cur_plat,
                "quote_currency": "USD" if cur_plat == "MT5" else "USDT",
                "unit_label": "Lot" if cur_plat == "MT5" else "Coin",
                "is_testnet": bool(self.client.is_testnet),
                "market_mode": self.market_state.market_mode,
                "open_positions_count": len(positions),
                "wallet_balance": round(base_wallet, 2),
                "available_balance": round(available_balance, 2),
                "futures_wallet_balance": round(fut_wallet, 2),
                "futures_available_balance": round(fut_avail, 2),
                "spot_usdt_free": round(spot_free, 2),
                "spot_earn_usdt": round(spot_earn, 2),
                "margin_used": round(margin_used, 2),
                "position_notional": round(position_notional, 2),
                "unrealized_pnl": round(unrealized_pnl, 2),
                "total_equity": round(total_equity, 2),
                "realized_pnl_total": round(self.realized_pnl_total, 2),
                "btc_free": round(btc_free, 6),
                "base_coin": base_coin,
                "base_coin_free": round(base_coin_free, 6),
                "total_portfolio_usdt": round(float(portfolio.get("total_portfolio_usdt", total_equity + spot_earn)), 2),
                "core_portfolio_usdt": round(float(portfolio.get("core_portfolio_usdt", total_equity + spot_earn)), 2),
                "total_assets_count": int(portfolio.get("total_assets_count", 0)),
                "tradeable_assets_count": int(portfolio.get("tradeable_assets_count", 0)),
            }

    def reset_account_and_history(self, new_balance: float = 10000.0) -> Dict[str, Any]:
        """Đồng bộ lại số dư thực từ Sàn Gốc (Mainnet) hoặc cân bằng lại số dư trên Sàn Testnet."""
        with self.lock:
            cur_plat = str(getattr(self.client, "active_platform", getattr(self.client, "platform_id", "BINANCE")) or "BINANCE").upper()
            quote_unit = "USD" if cur_plat == "MT5" else "USDT"
            if not self.client.is_testnet:
                self.sync_wallet_from_exchange(force_portfolio=True)
                self.sync_live_exchange_positions()
                self.state_repo.save(self.state)
                fut_w = float(self.market_state.latest_portfolio.get("futures_wallet_balance", 0.0))
                spot_e = float(self.market_state.latest_portfolio.get("spot_earn_usdt", 0.0))
                return {
                    "ok": True,
                    "message": (
                        f"Đã đồng bộ Sàn Gốc {cur_plat} (Mainnet): Ví Futures = {fut_w:.2f} {quote_unit} | "
                        f"Ví Spot/Earn = {spot_e:.2f} {quote_unit}!"
                    ),
                }

            open_positions = ensure_positions_list(self.state)
            if open_positions:
                return {
                    "ok": False,
                    "message": f"Hãy đóng toàn bộ {len(open_positions)} vị thế đang mở trước khi đặt lại số dư ví Testnet!",
                }

            target_bal = new_balance if new_balance > 0 else 10000.0
            synced_usdt = self.client.rebalance_testnet_usdt(target_bal)
            self.wallet_balance = synced_usdt if synced_usdt > 0 else target_bal
            self.realized_pnl_total = 0.0
            self.trade_history = []
            self.state.update({
                "wallet_balance": self.wallet_balance,
                "realized_pnl_total": 0.0,
                "trade_history": self.trade_history,
            })
            self.state_repo.save(self.state)

            try:
                self.market_state.latest_portfolio = self.portfolio_tracker.get_testnet_portfolio(
                    market_mode=self.market_state.market_mode, force_refresh=True
                )
            except Exception as e:
                self.logger.warning(f"Không thể làm mới danh mục Testnet sau khi đặt lại ví: {e}")

            self.logger.info(
                f"[ĐỒNG BỘ & ĐẶT LẠI VÍ TESTNET] Số dư khả dụng mới trên sàn Testnet & Web: {self.wallet_balance:.2f} {quote_unit}"
            )
            return {
                "ok": True,
                "message": f"Đã cân bằng số dư thực trên Sàn Testnet & Web = {self.wallet_balance:.2f} {quote_unit}!",
            }
