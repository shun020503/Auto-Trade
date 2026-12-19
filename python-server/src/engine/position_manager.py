import logging
import threading
import time
from typing import Any, Callable, Dict, List, Optional

from src.analysis.signal_scorer import is_downtrend_recommendation
from src.core.config import BotConfig
from src.core.state_manager import BaseStateRepository
from src.engine.account_manager import (
    AccountEnvironmentManager,
    ensure_positions_list,
    make_position_id,
    sync_legacy_position_fields,
)
from src.engine.market_state import MarketDataManager
from src.exchange.binance_client import MultiMarketBinanceClient
from src.exchange.mt5_symbol_mapper import (
    MT5_CONTRACT_SPECS,
    normalize_mt5_canonical_symbol,
    resolve_market_limits_economics,
    resolve_position_economics,
)
from src.exchange.order_executor import OrderExecutionError
from src.exchange.portfolio_tracker import PortfolioTracker


class PositionRiskManager:
    """
    Quản lý vòng đời Đa Vị Thế (Multi-Position) & Kiểm soát Rủi ro:
    - Cho phép mở đồng thời nhiều vị thế trên nhiều đồng coin hoặc nhiều tầng lệnh miễn còn đủ số dư khả dụng.
    - Theo dõi SL/TP & Auto-Breakeven độc lập cho từng vị thế (chống giật giá 3s đầu).
    - Hỗ trợ dời SL hòa vốn / đóng từng vị thế theo position_id hoặc đóng toàn bộ cùng lúc.
    """

    def __init__(
        self,
        config: BotConfig,
        client: MultiMarketBinanceClient,
        portfolio_tracker: PortfolioTracker,
        state_repo: BaseStateRepository,
        market_state: MarketDataManager,
        account_manager: AccountEnvironmentManager,
        logger: logging.Logger,
        lock: threading.RLock,
        on_position_closed: Optional[Callable[[str, str], None]] = None,
    ):
        self.config = config
        self.client = client
        self.portfolio_tracker = portfolio_tracker
        self.state_repo = state_repo
        self.market_state = market_state
        self.account_manager = account_manager
        self.logger = logger
        self.lock = lock
        self._on_position_closed = on_position_closed

    def set_on_position_closed(self, callback: Optional[Callable[[str, str], None]]) -> None:
        """Đăng ký callback được gọi mỗi khi có vị thế đóng (ví dụ cập nhật cooldown Auto-Trading)."""
        self._on_position_closed = callback

    @property
    def state(self) -> Dict[str, Any]:
        return self.account_manager.state

    def _active_platform_id(self) -> str:
        return str(
            getattr(self.client, "active_platform", getattr(self.client, "platform_id", "BINANCE")) or "BINANCE"
        ).strip().upper()

    def _find_position(
        self,
        positions: List[Dict[str, Any]],
        position_id: str = "",
        symbol: str = "",
    ) -> Optional[Dict[str, Any]]:
        if not positions:
            return None
        pid = str(position_id or "").strip()
        if pid:
            for p in positions:
                if str(p.get("id", "")) == pid:
                    return p
            return None

        target_sym = str(symbol or "").strip().upper()
        if target_sym:
            for p in positions:
                if str(p.get("symbol", "")).upper() == target_sym:
                    return p

        active_sym = self.market_state.symbol
        for p in positions:
            if p.get("symbol") == active_sym:
                return p
        return positions[0]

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
        with self.lock:
            norm_side = str(side or "").strip().upper()
            if norm_side not in ("LONG", "SHORT"):
                return {"ok": False, "message": f"Chiều lệnh không hợp lệ: {side} (chỉ hỗ trợ LONG hoặc SHORT)."}

            active_plat = self._active_platform_id()
            req_symbol = str(target_symbol or "").strip().upper()
            if req_symbol:
                if active_plat == "MT5":
                    req_symbol = normalize_mt5_canonical_symbol(req_symbol)
                elif "/" not in req_symbol:
                    req_symbol = f"{req_symbol}/USDT"
            active_symbol = req_symbol or self.market_state.symbol
            active_mode = self.market_state.market_mode
            if active_mode == "SPOT" and norm_side == "SHORT":
                return {
                    "ok": False,
                    "message": "Chế độ Giao Ngay (SPOT) chỉ hỗ trợ MUA NẮM GIỮ (LONG). Để đánh SHORT, hãy chuyển sang Chế độ Tương Lai (FUTURES)!",
                }

            eff_leverage = max(1, self.market_state.leverage) if active_mode == "FUTURES" else 1
            rec = (
                recommendation_override
                if isinstance(recommendation_override, dict) and recommendation_override
                else self.market_state.latest_recommendation
            )
            rec_matches_symbol = isinstance(rec, dict) and str(rec.get("symbol", "")).upper() == active_symbol

            if active_mode == "SPOT" and recommendation_override is not None and rec_matches_symbol:
                if is_downtrend_recommendation(rec):
                    return {
                        "ok": False,
                        "message": f"Chế độ SPOT từ chối mở vị thế {active_symbol} đang trong xu hướng giảm (DOWNTREND)!",
                    }
                if "confluence_score" in rec and rec.get("confluence_score") is not None:
                    rec_score = int(rec.get("confluence_score", 0) or 0)
                    auto_cfg = self.state.get("auto_bot_config")
                    min_req_score = int(
                        auto_cfg.get("min_confluence_score", self.config.auto_min_confluence_score)
                        if isinstance(auto_cfg, dict) and auto_cfg.get("min_confluence_score") is not None
                        else self.config.auto_min_confluence_score
                    )
                    if rec_score < min_req_score:
                        return {
                            "ok": False,
                            "message": (
                                f"Chế độ SPOT từ chối mở tự động {active_symbol}: "
                                f"điểm hợp lưu {rec_score} thấp hơn ngưỡng tối thiểu {min_req_score}."
                            ),
                        }

            entry_price = current_price if current_price > 0 else (
                float(rec.get("current_price", 0.0)) if rec_matches_symbol else 0.0
            )
            if entry_price <= 0:
                entry_price = self.client.get_current_price(active_symbol)

            raw_amount = custom_amount if custom_amount > 0 else (
                float(rec.get("suggested_amount", 0.0)) if rec_matches_symbol else 0.0
            )
            amount = self.client.format_amount(active_symbol, raw_amount, market_mode=active_mode) if raw_amount > 0 else 0.0

            rec_matches_side = rec_matches_symbol and str(rec.get("recommended_side", "")).upper() == norm_side
            fallback_atr = (
                float(rec.get("atr", 0.0))
                if (rec_matches_symbol and float(rec.get("atr", 0.0)) > 0)
                else (entry_price * 0.015)
            )
            default_sl_dist = max(entry_price * 0.01, fallback_atr * max(1.8, self.config.atr_sl_multiplier))

            rec_sl = float(rec.get("stop_loss", 0.0) or 0.0) if rec_matches_side else 0.0
            rec_sl_valid = rec_sl > 0 and (
                (norm_side == "LONG" and rec_sl < entry_price)
                or (norm_side == "SHORT" and rec_sl > entry_price)
            )
            if custom_sl > 0:
                stop_loss = self.client.format_price(active_symbol, custom_sl)
            elif rec_sl_valid:
                stop_loss = rec_sl
            else:
                raw_sl = entry_price - default_sl_dist if norm_side == "LONG" else entry_price + default_sl_dist
                stop_loss = self.client.format_price(active_symbol, max(entry_price * 0.05, raw_sl))

            rec_tp = float(rec.get("tp2_price", 0.0) or 0.0) if rec_matches_side else 0.0
            rec_tp_valid = rec_tp > 0 and (
                (norm_side == "LONG" and rec_tp > entry_price)
                or (norm_side == "SHORT" and rec_tp < entry_price)
            )
            if custom_tp > 0:
                take_profit = self.client.format_price(active_symbol, custom_tp)
            elif rec_tp_valid:
                take_profit = rec_tp
            else:
                tp_dist = abs(entry_price - stop_loss) * float(self.config.rr_tp2_normal)
                raw_tp = entry_price + tp_dist if norm_side == "LONG" else max(entry_price * 0.05, entry_price - tp_dist)
                take_profit = self.client.format_price(active_symbol, raw_tp)

            if amount <= 0 or entry_price <= 0:
                return {"ok": False, "message": "Khối lượng hoặc giá vào lệnh không hợp lệ!"}

            limits = self.client.get_market_limits(active_symbol, market_mode=active_mode)
            econ = resolve_market_limits_economics(active_symbol, entry_price, limits)
            contract_size = float(econ["contract_size"])
            value_per_point = float(econ["value_per_point"])
            margin_per_unit = float(econ["margin_per_unit"])
            is_lot_unit = bool(econ.get("is_lot_unit"))
            quote_unit = "USD" if (is_lot_unit or active_plat == "MT5") else "USDT"

            if limits["min_amount"] > 0 and amount < limits["min_amount"]:
                unit_label = "Lot" if is_lot_unit else active_symbol.split("/")[0]
                return {
                    "ok": False,
                    "message": f"Khối lượng {amount} nhỏ hơn mức tối thiểu của sàn ({limits['min_amount']} {unit_label})!",
                }

            notional_value = amount * margin_per_unit
            if limits["min_cost"] > 0 and notional_value < limits["min_cost"]:
                return {
                    "ok": False,
                    "message": f"Giá trị lệnh ({notional_value:.2f} {quote_unit}) nhỏ hơn mức tối thiểu của sàn ({limits['min_cost']:.2f} {quote_unit})!",
                }

            if norm_side == "LONG" and stop_loss >= entry_price:
                return {"ok": False, "message": f"Lệnh LONG: Giá Stop-Loss ({stop_loss}) phải NHỎ HƠN giá vào lệnh ({entry_price})!"}
            if norm_side == "SHORT" and stop_loss <= entry_price:
                return {"ok": False, "message": f"Lệnh SHORT: Giá Stop-Loss ({stop_loss}) phải LỚN HƠN giá vào lệnh ({entry_price})!"}
            if norm_side == "LONG" and take_profit <= entry_price:
                return {"ok": False, "message": f"Lệnh LONG: Giá Take-Profit ({take_profit}) phải LỚN HƠN giá vào lệnh ({entry_price})!"}
            if norm_side == "SHORT" and take_profit >= entry_price:
                return {"ok": False, "message": f"Lệnh SHORT: Giá Take-Profit ({take_profit}) phải NHỎ HƠN giá vào lệnh ({entry_price})!"}

            margin_required = notional_value / eff_leverage
            acct = self.account_manager.get_account_summary()
            avail_balance = float(acct.get("available_balance", 0.0))
            if margin_required > avail_balance:
                return {
                    "ok": False,
                    "message": f"Vốn ký quỹ yêu cầu ({margin_required:.2f} {quote_unit}) vượt quá số dư khả dụng còn lại ({avail_balance:.2f} {quote_unit})!",
                }

            try:
                order = self.client.execute_order(
                    active_symbol,
                    norm_side,
                    amount,
                    market_mode=active_mode,
                    is_close=False,
                    live_price=entry_price,
                    leverage=eff_leverage,
                )
            except OrderExecutionError as e:
                self.logger.error(f"[LỖI MỞ LỆNH {norm_side}] {active_symbol}: {e}")
                return {"ok": False, "message": str(e)}

            order_id = str(order.get("id") or f"ORD-{int(time.time())}")
            actual_fill = float(order.get("live_ref_price") or 0.0)
            if actual_fill > 0 and not order.get("simulated", False):
                entry_price = actual_fill
                econ = resolve_market_limits_economics(active_symbol, entry_price, limits)
                contract_size = float(econ["contract_size"])
                value_per_point = float(econ["value_per_point"])
                margin_per_unit = float(econ["margin_per_unit"])
                notional_value = amount * margin_per_unit
                margin_required = notional_value / eff_leverage

            sl_dist = abs(entry_price - stop_loss)
            rr_tp1 = float(self.config.rr_tp1)
            rr_tp3 = float(self.config.rr_tp3_strong)
            if norm_side == "LONG":
                tp1_target = self.client.format_price(active_symbol, entry_price + sl_dist * rr_tp1)
                tp3_target = self.client.format_price(active_symbol, entry_price + sl_dist * rr_tp3)
                liq_price = (
                    self.client.format_price(active_symbol, entry_price * (1.0 - (0.95 / eff_leverage)))
                    if eff_leverage > 1
                    else 0.0
                )
            else:
                tp1_target = self.client.format_price(active_symbol, max(entry_price * 0.05, entry_price - sl_dist * rr_tp1))
                tp3_target = self.client.format_price(active_symbol, max(entry_price * 0.05, entry_price - sl_dist * rr_tp3))
                liq_price = (
                    self.client.format_price(active_symbol, entry_price * (1.0 + (0.95 / eff_leverage)))
                    if eff_leverage > 1
                    else 0.0
                )

            self.market_state.record_live_price(active_symbol, entry_price)

            pos_id = make_position_id("POS")
            new_pos: Dict[str, Any] = {
                "id": pos_id,
                "synced_from_exchange": (not self.client.is_testnet) and (active_mode == "FUTURES"),
                "symbol": active_symbol,
                "side": norm_side,
                "market_mode": active_mode,
                "leverage": eff_leverage,
                "amount": amount,
                "contract_size": contract_size,
                "value_per_point": round(value_per_point, 6),
                "notional_value": round(notional_value, 2),
                "margin_used": round(margin_required, 2),
                "entry_price": entry_price,
                "liq_price": liq_price,
                "stop_loss": stop_loss,
                "initial_stop_loss": stop_loss,
                "tp1_price": tp1_target,
                "take_profit": take_profit,
                "tp3_price": tp3_target,
                "breakeven_activated": False,
                "entry_order_id": order_id,
                "mt5_ticket": int(order.get("mt5_ticket", 0) or 0),
                "entry_time": time.strftime("%Y-%m-%d %H:%M:%S"),
                "entry_timestamp": time.time(),
            }
            if hasattr(self.client, "modify_position_sl_tp"):
                try:
                    self.client.modify_position_sl_tp(new_pos, stop_loss, take_profit)
                except Exception:
                    pass

            positions = ensure_positions_list(self.state)
            positions.insert(0, new_pos)
            self.state["positions"] = positions
            self.state["wallet_balance"] = self.account_manager.wallet_balance
            self.state["realized_pnl_total"] = self.account_manager.realized_pnl_total
            self.state["trade_history"] = self.account_manager.trade_history
            sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
            self.state_repo.save(self.state)

            open_count = len(positions)
            size_unit = f"{amount} Lot" if is_lot_unit else f"{amount}"
            self.logger.info(
                f"[MỞ VỊ THẾ #{open_count} {norm_side} ({reason})] {active_symbol} ({active_mode} x{eff_leverage}) | "
                f"ID: {pos_id} | Size: {size_unit} ({notional_value:.2f} {quote_unit}) | Ký quỹ: {margin_required:.2f} {quote_unit} | "
                f"Entry: {entry_price} | SL: {stop_loss} | TP1: {tp1_target} | TP2: {take_profit}"
            )
            return {
                "ok": True,
                "position_id": pos_id,
                "open_positions_count": open_count,
                "message": (
                    f"Đã mở {norm_side} ({active_mode}) {size_unit} {active_symbol} @ {entry_price} | "
                    f"Ký quỹ: {margin_required:.2f} {quote_unit} | SL: {stop_loss} | TP: {take_profit} (Đang mở: {open_count} vị thế)"
                ),
            }

    def move_sl_to_breakeven(self, position_id: str = "") -> Dict[str, Any]:
        """Dời Stop-Loss về giá Hòa vốn (Entry) cho vị thế chỉ định (hoặc vị thế ưu tiên nếu không truyền ID)."""
        with self.lock:
            positions = ensure_positions_list(self.state)
            if not positions:
                return {"ok": False, "message": "Hiện không có vị thế nào đang mở."}

            target = self._find_position(positions, position_id=position_id)
            if target is None:
                return {"ok": False, "message": f"Không tìm thấy vị thế có mã {position_id}!"}

            entry_p = float(target.get("entry_price", 0.0))
            if entry_p <= 0:
                return {"ok": False, "message": "Giá Entry của vị thế không hợp lệ."}

            target["stop_loss"] = entry_p
            target["breakeven_activated"] = True
            if hasattr(self.client, "modify_position_sl_tp"):
                try:
                    self.client.modify_position_sl_tp(
                        target,
                        entry_p,
                        float(target.get("take_profit", 0.0) or 0.0),
                    )
                except Exception:
                    pass
            sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
            self.state_repo.save(self.state)
            pos_sym = target.get("symbol", "")
            self.logger.info(
                f"[BẢO TOÀN VỐN] Đã dời Stop-Loss của vị thế {pos_sym} ({target.get('id')}) về giá Entry hòa vốn ({entry_p})."
            )
            return {
                "ok": True,
                "position_id": target.get("id", ""),
                "message": f"Đã dời Stop-Loss {pos_sym} về giá Hòa Vốn ({entry_p}) thành công!",
            }

    def update_position_tp_sl(
        self,
        position_id: str = "",
        new_sl: float = 0.0,
        new_tp: float = 0.0,
    ) -> Dict[str, Any]:
        """Cập nhật giá Stop-Loss và/hoặc Take-Profit trực tiếp cho vị thế đang mở."""
        with self.lock:
            positions = ensure_positions_list(self.state)
            if not positions:
                return {"ok": False, "message": "Hiện không có vị thế nào đang mở."}

            target = self._find_position(positions, position_id=position_id)
            if target is None:
                return {"ok": False, "message": f"Không tìm thấy vị thế có mã {position_id}!"}

            if new_sl <= 0 and new_tp <= 0:
                return {"ok": False, "message": "Vui lòng nhập giá Stop-Loss hoặc Take-Profit mới lớn hơn 0!"}

            pos_sym = str(target.get("symbol", self.market_state.symbol))
            side = str(target.get("side", "LONG")).upper()
            entry_p = float(target.get("entry_price", 0.0) or 0.0)
            live_p = self.market_state.get_live_price(pos_sym, 0.0)
            ref_p = live_p if live_p > 0 else entry_p

            updated_sl = (
                self.client.format_price(pos_sym, new_sl)
                if new_sl > 0
                else float(target.get("stop_loss", 0.0) or 0.0)
            )
            updated_tp = (
                self.client.format_price(pos_sym, new_tp)
                if new_tp > 0
                else float(target.get("take_profit", 0.0) or 0.0)
            )

            if side == "LONG":
                if new_sl > 0 and ref_p > 0 and updated_sl >= ref_p:
                    return {
                        "ok": False,
                        "message": f"Lệnh LONG {pos_sym}: Giá Stop-Loss ({updated_sl}) phải NHỎ HƠN giá thị trường hiện tại ({ref_p})!",
                    }
                if new_tp > 0 and ref_p > 0 and updated_tp <= ref_p:
                    return {
                        "ok": False,
                        "message": f"Lệnh LONG {pos_sym}: Giá Take-Profit ({updated_tp}) phải LỚN HƠN giá thị trường hiện tại ({ref_p})!",
                    }
                if updated_sl > 0 and updated_tp > 0 and updated_sl >= updated_tp:
                    return {
                        "ok": False,
                        "message": f"Lệnh LONG {pos_sym}: Stop-Loss ({updated_sl}) phải nhỏ hơn Take-Profit ({updated_tp})!",
                    }
            else:
                if new_sl > 0 and ref_p > 0 and updated_sl <= ref_p:
                    return {
                        "ok": False,
                        "message": f"Lệnh SHORT {pos_sym}: Giá Stop-Loss ({updated_sl}) phải LỚN HƠN giá thị trường hiện tại ({ref_p})!",
                    }
                if new_tp > 0 and ref_p > 0 and updated_tp >= ref_p:
                    return {
                        "ok": False,
                        "message": f"Lệnh SHORT {pos_sym}: Giá Take-Profit ({updated_tp}) phải NHỎ HƠN giá thị trường hiện tại ({ref_p})!",
                    }
                if updated_sl > 0 and updated_tp > 0 and updated_sl <= updated_tp:
                    return {
                        "ok": False,
                        "message": f"Lệnh SHORT {pos_sym}: Stop-Loss ({updated_sl}) phải lớn hơn Take-Profit ({updated_tp})!",
                    }

            if new_sl > 0:
                target["stop_loss"] = updated_sl
                if side == "LONG":
                    target["breakeven_activated"] = bool(entry_p > 0 and updated_sl >= entry_p)
                else:
                    target["breakeven_activated"] = bool(entry_p > 0 and 0 < updated_sl <= entry_p)

            if new_tp > 0:
                target["take_profit"] = updated_tp

            if hasattr(self.client, "modify_position_sl_tp"):
                try:
                    self.client.modify_position_sl_tp(target, updated_sl, updated_tp)
                except Exception as mt5_err:
                    self.logger.debug(f"Đồng bộ SL/TP lên sàn ghi nhận lưu ý: {mt5_err}")

            sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
            self.state_repo.save(self.state)
            self.logger.info(
                f"[CẬP NHẬT TP/SL] {pos_sym} ({target.get('id')}) | SL mới: {updated_sl} | TP mới: {updated_tp}"
            )
            return {
                "ok": True,
                "position_id": str(target.get("id", "")),
                "symbol": pos_sym,
                "stop_loss": updated_sl,
                "take_profit": updated_tp,
                "breakeven_activated": bool(target.get("breakeven_activated", False)),
                "message": f"Đã cập nhật {pos_sym}: TP = {updated_tp} | SL = {updated_sl} thành công!",
            }

    def check_sl_tp(self, current_price: float, symbol: str = "") -> bool:
        """
        Kiểm tra chạm SL/TP & Auto-Breakeven tại TP1 cho TẤT CẢ các vị thế đang mở khớp với symbol
        (hoặc cho toàn bộ các vị thế nếu symbol rỗng và tự đọc giá từ live_prices).
        """
        with self.lock:
            positions = ensure_positions_list(self.state)
            if not positions:
                return False

            target_sym = str(symbol or "").strip().upper()
            snapshot = list(positions)
            any_closed = False
            any_modified = False
            now = time.time()

            for pos in snapshot:
                pos_sym = str(pos.get("symbol", "")).upper()
                if target_sym and pos_sym != target_sym:
                    continue

                price_to_check = current_price if (target_sym and current_price > 0) else (
                    current_price if (not target_sym and pos_sym == self.market_state.symbol and current_price > 0)
                    else self.market_state.get_live_price(pos_sym, 0.0)
                )
                if price_to_check <= 0:
                    continue

                entry_ts = float(pos.get("entry_timestamp", 0.0))
                if now - entry_ts < float(self.config.sl_anti_spike_seconds):
                    continue

                pos_id = str(pos.get("id", ""))
                side = pos.get("side", "LONG")
                entry = float(pos.get("entry_price", 0.0))
                sl = float(pos.get("stop_loss", 0.0))
                tp = float(pos.get("take_profit", 0.0))
                tp1 = float(pos.get("tp1_price", 0.0))
                be_done = bool(pos.get("breakeven_activated", False))

                if side == "LONG":
                    if sl > 0 and price_to_check <= sl:
                        reason_str = "Chạm SL Hòa Vốn (Sau TP1)" if be_done else "Chạm Stop-Loss (LONG)"
                        res = self.close_position(price_to_check, reason=reason_str, price_symbol=pos_sym, position_id=pos_id)
                        if res.get("ok"):
                            any_closed = True
                        continue
                    if tp > 0 and price_to_check >= tp:
                        res = self.close_position(
                            price_to_check, reason="Chốt lời mục tiêu TP2 (LONG)", price_symbol=pos_sym, position_id=pos_id
                        )
                        if res.get("ok"):
                            any_closed = True
                        continue
                    if not be_done and tp1 > entry > 0 and price_to_check >= tp1 and tp > tp1:
                        pos["stop_loss"] = entry
                        pos["breakeven_activated"] = True
                        any_modified = True
                        if hasattr(self.client, "modify_position_sl_tp"):
                            try:
                                self.client.modify_position_sl_tp(pos, entry, tp)
                            except Exception:
                                pass
                        self.logger.info(
                            f"⚡ [AUTO BREAKEVEN] {pos_sym} ({pos_id}) đạt mốc TP1 ({tp1})! Tự động dời SL về Entry ({entry}) khóa rủi ro = 0."
                        )
                else:
                    if sl > 0 and price_to_check >= sl:
                        reason_str = "Chạm SL Hòa Vốn (Sau TP1)" if be_done else "Chạm Stop-Loss (SHORT)"
                        res = self.close_position(price_to_check, reason=reason_str, price_symbol=pos_sym, position_id=pos_id)
                        if res.get("ok"):
                            any_closed = True
                        continue
                    if tp > 0 and price_to_check <= tp:
                        res = self.close_position(
                            price_to_check, reason="Chốt lời mục tiêu TP2 (SHORT)", price_symbol=pos_sym, position_id=pos_id
                        )
                        if res.get("ok"):
                            any_closed = True
                        continue
                    if not be_done and 0 < tp1 < entry and price_to_check <= tp1 and 0 < tp < tp1:
                        pos["stop_loss"] = entry
                        pos["breakeven_activated"] = True
                        any_modified = True
                        if hasattr(self.client, "modify_position_sl_tp"):
                            try:
                                self.client.modify_position_sl_tp(pos, entry, tp)
                            except Exception:
                                pass
                        self.logger.info(
                            f"⚡ [AUTO BREAKEVEN] {pos_sym} ({pos_id}) đạt mốc TP1 ({tp1})! Tự động dời SL về Entry ({entry}) khóa rủi ro = 0."
                        )

            if any_modified:
                sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
                self.state_repo.save(self.state)

            return any_closed

    def close_position(
        self,
        current_price: float = 0.0,
        reason: str = "Đóng thủ công trên UI",
        price_symbol: str = "",
        position_id: str = "",
    ) -> Dict[str, Any]:
        with self.lock:
            positions = ensure_positions_list(self.state)
            if not positions:
                return {"ok": False, "message": "Hiện không có vị thế nào đang mở."}

            target = self._find_position(positions, position_id=position_id, symbol=price_symbol)
            if target is None:
                return {"ok": False, "message": f"Không tìm thấy vị thế cần đóng ({position_id or price_symbol})!"}

            pos_id = str(target.get("id", ""))
            pos_symbol = str(target.get("symbol", self.market_state.symbol))
            pos_mode = str(target.get("market_mode", self.market_state.market_mode))
            entry_price = float(target.get("entry_price", 0.0))

            live_cached = self.market_state.get_live_price(pos_symbol, 0.0)
            if current_price > 0 and (
                price_symbol.upper() == pos_symbol.upper()
                or (not price_symbol and pos_symbol == self.market_state.symbol)
            ):
                exit_price = current_price
            elif live_cached > 0:
                exit_price = live_cached
            else:
                exit_price = self.client.get_current_price(pos_symbol)

            active_plat = self._active_platform_id()
            is_mt5_pos = bool(
                active_plat == "MT5"
                or target.get("mt5_ticket")
                or float(target.get("contract_size", 1.0) or 1.0) > 1.0
                or pos_symbol.upper() in MT5_CONTRACT_SPECS
            )
            quote_unit = "USD" if (active_plat == "MT5" or is_mt5_pos) else "USDT"

            side = str(target.get("side", "LONG"))
            amount = float(target.get("amount", 0.0))
            leverage = max(1, int(target.get("leverage", 1)))
            entry_econ = resolve_position_economics(target, entry_price, active_platform=active_plat)
            margin_used = float(target.get("margin_used") or ((amount * entry_econ["margin_per_unit"]) / leverage))
            entry_time = str(target.get("entry_time", "--"))

            try:
                order = self.client.execute_order(
                    pos_symbol,
                    side,
                    amount,
                    market_mode=pos_mode,
                    is_close=True,
                    live_price=exit_price,
                    leverage=leverage,
                )
            except OrderExecutionError as e:
                self.logger.error(f"[LỖI ĐÓNG LỆNH {side}] {pos_symbol} ({pos_id}): {e}")
                return {"ok": False, "message": str(e)}

            actual_exit = float(order.get("live_ref_price") or 0.0)
            if actual_exit > 0 and not order.get("simulated", False):
                exit_price = actual_exit

            exit_econ = resolve_position_economics(target, exit_price, active_platform=active_plat)
            value_per_point = float(
                exit_econ["value_per_point"]
                or target.get("value_per_point", 0.0)
                or target.get("contract_size", 1.0)
                or 1.0
            )
            pnl_usdt = (
                (exit_price - entry_price) * amount * value_per_point
                if side == "LONG"
                else (entry_price - exit_price) * amount * value_per_point
            )
            roe_pct = (pnl_usdt / margin_used) * 100.0 if margin_used > 0 else 0.0

            if self.client.is_testnet and pos_mode == "FUTURES":
                expected_wallet = max(0.0, self.account_manager.wallet_balance + pnl_usdt)
                settled_bal = self.client.settle_testnet_usdt_delta(pnl_usdt)
                if settled_bal is not None and settled_bal > 0:
                    self.account_manager.wallet_balance = settled_bal
                else:
                    self.account_manager.wallet_balance = expected_wallet
            else:
                self.account_manager.sync_wallet_from_exchange(force_portfolio=True)

            self.account_manager.realized_pnl_total += pnl_usdt
            wallet_after = self.account_manager.wallet_balance

            record = {
                "entry_time": entry_time,
                "close_time": time.strftime("%Y-%m-%d %H:%M:%S"),
                "symbol": pos_symbol,
                "side": side,
                "leverage": leverage,
                "amount": amount,
                "contract_size": exit_econ["contract_size"],
                "value_per_point": round(value_per_point, 6),
                "margin_used": round(margin_used, 2),
                "entry_price": round(entry_price, 6),
                "exit_price": round(exit_price, 6),
                "pnl_usdt": round(pnl_usdt, 2),
                "roe_pct": round(roe_pct, 2),
                "wallet_after": round(wallet_after, 2),
                "reason": reason,
            }
            self.account_manager.trade_history.insert(0, record)
            self.account_manager.trade_history = self.account_manager.trade_history[:100]

            remaining = [p for p in positions if str(p.get("id", "")) != pos_id]
            self.state["positions"] = remaining
            self.state["wallet_balance"] = wallet_after
            self.state["realized_pnl_total"] = self.account_manager.realized_pnl_total
            self.state["trade_history"] = self.account_manager.trade_history
            sync_legacy_position_fields(self.state, preferred_symbol=self.market_state.symbol)
            self.state_repo.save(self.state)

            if self._on_position_closed is not None:
                try:
                    self._on_position_closed(pos_symbol, reason)
                except Exception as cb_err:
                    self.logger.debug(f"Callback sau khi đóng vị thế {pos_symbol} gặp lỗi nhẹ: {cb_err}")

            self.logger.info(
                f"[ĐÓNG VỊ THẾ {side}] {pos_symbol} ({pos_id}) | Lý do: {reason} | Entry: {entry_price} -> Exit: {exit_price} | "
                f"PnL: {pnl_usdt:+.2f} {quote_unit} ({roe_pct:+.2f}%) | Còn mở: {len(remaining)} | Số dư: {wallet_after:.2f} {quote_unit}"
            )

            try:
                self.market_state.latest_portfolio = self.portfolio_tracker.get_testnet_portfolio(
                    market_mode=self.market_state.market_mode, force_refresh=True
                )
            except Exception as e:
                self.logger.warning(f"Không thể làm mới danh mục sau khi đóng vị thế: {e}")

            return {
                "ok": True,
                "position_id": pos_id,
                "pnl_usdt": round(pnl_usdt, 2),
                "open_positions_count": len(remaining),
                "message": (
                    f"Đã đóng {side} {pos_symbol} @ {exit_price}. "
                    f"PnL: {pnl_usdt:+.2f} {quote_unit} | Còn mở: {len(remaining)} vị thế | Số dư: {wallet_after:.2f} {quote_unit}"
                ),
            }

    _close_single_position = close_position

    def close_all_positions(self, reason: str = "Đóng tất cả vị thế trên Giao diện Web") -> Dict[str, Any]:
        """Đóng toàn bộ các vị thế đang mở cùng lúc."""
        with self.lock:
            positions = list(ensure_positions_list(self.state))
            if not positions:
                return {"ok": False, "message": "Hiện không có vị thế nào đang mở."}

            quote_unit = "USD" if self._active_platform_id() == "MT5" else "USDT"
            closed_count = 0
            failed_msgs: List[str] = []
            total_pnl = 0.0

            for pos in positions:
                pos_id = str(pos.get("id", ""))
                pos_sym = str(pos.get("symbol", ""))
                live_p = self.market_state.get_live_price(pos_sym, 0.0)
                res = self.close_position(
                    current_price=live_p,
                    reason=reason,
                    price_symbol=pos_sym,
                    position_id=pos_id,
                )
                if res.get("ok"):
                    closed_count += 1
                    total_pnl += float(res.get("pnl_usdt", 0.0))
                else:
                    failed_msgs.append(f"{pos_sym}: {res.get('message', 'Lỗi')}")

            if closed_count == 0 and failed_msgs:
                return {"ok": False, "message": "Không thể đóng vị thế: " + " | ".join(failed_msgs)}

            summary = f"Đã đóng {closed_count}/{len(positions)} vị thế! Tổng PnL: {total_pnl:+.2f} {quote_unit}"
            if failed_msgs:
                summary += f" (Lỗi: {'; '.join(failed_msgs)})"
            return {
                "ok": len(failed_msgs) == 0,
                "closed_count": closed_count,
                "total_pnl": round(total_pnl, 2),
                "message": summary,
            }
