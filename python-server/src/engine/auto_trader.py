import logging
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

from src.analysis.market_cap import extract_base_coin, is_stablecoin_symbol, rank_auto_candidate
from src.analysis.signal_scorer import is_downtrend_recommendation
from src.core.config import BotConfig
from src.engine.account_manager import AccountEnvironmentManager, ensure_positions_list
from src.engine.market_state import MarketDataManager
from src.engine.position_manager import PositionRiskManager
from src.exchange.mt5_symbol_mapper import (
    MT5_CONTRACT_SPECS,
    MT5_DEFAULT_SYMBOLS,
    normalize_mt5_canonical_symbol,
    resolve_market_limits_economics,
)

_KNOWN_MT5_RAW_SYMBOLS = frozenset(
    {
        "XAUUSD", "XAGUSD", "WTIUSD", "EURUSD", "GBPUSD", "USDJPY",
        "AUDUSD", "USDCAD", "USDCHF", "NZDUSD", "EURJPY", "GBPJPY",
        "US30", "NAS100", "SPX500", "USOIL", "XTIUSD", "BTCUSD", "ETHUSD",
        "BNBUSD", "SOLUSD", "GOLD", "SILVER", "USTEC", "US100", "US500",
        "DJ30", "WS30", "XAU", "XAG", "WTI",
        *MT5_DEFAULT_SYMBOLS,
        *(s.replace("/", "") for s in MT5_DEFAULT_SYMBOLS),
        *(
            alias.upper()
            for spec in MT5_CONTRACT_SPECS.values()
            for alias in spec.get("broker_aliases", [])
        ),
    }
)


class AutoTradingEngine:
    """
    Bộ máy Giao dịch Tự động Toàn Thị Trường (Whole-Market Auto-Trading Engine):
    - Đánh giá toàn bộ danh sách coin đã quét từ `scanner_results` thay vì chỉ 1 biểu đồ đang mở.
    - Xếp hạng ứng viên theo `auto_rank_score` kết hợp Xác suất thắng (Win Probability),
      Điểm hợp lưu 7 lớp và ưu tiên vốn hóa lớn (Tier 1: BTC/ETH/BNB -> Tier 2 Large-Cap -> Mid/Alt).
    - Giới hạn cứng tối đa `config.max_auto_positions` (mặc định 2) vị thế mở đồng thời.
    - Loại trừ tuyệt đối Stablecoin neo giá, coin đang có vị thế mở, coin đang cooldown,
      và chặn chiều SHORT / xu hướng giảm khi ở chế độ SPOT.
    - Mở lệnh chéo cặp (cross-symbol) mà không thay đổi biểu đồ người dùng đang theo dõi.
    - An toàn tiền thật: khởi động lạnh (cold-start) luôn mặc định TẮT (`enabled=False`)
      để không bao giờ tự động bắn lệnh ngoài ý muốn khi khởi động lại trên Mainnet.
    """

    def __init__(
        self,
        config: BotConfig,
        market_state: MarketDataManager,
        account_manager: AccountEnvironmentManager,
        position_manager: PositionRiskManager,
        logger: logging.Logger,
        lock: threading.RLock,
    ):
        self.config = config
        self.market_state = market_state
        self.account_manager = account_manager
        self.position_manager = position_manager
        self.logger = logger
        self.lock = lock

        # Luôn mặc định TẮT khi khởi động mới vì an toàn tiền thật trên Mainnet
        self._enabled: bool = False
        self._symbol_cooldowns: Dict[str, float] = {}
        self._last_run_at: str = "--:--:--"
        self._last_run_ts: float = 0.0
        self._last_decision: str = "Auto Bot đang TẮT (Chế độ đánh tay)"
        self._last_opened_symbols: List[str] = []
        self._top_candidates: List[Dict[str, Any]] = []

        saved_cfg = (
            self.account_manager.state.get("auto_bot_config")
            if isinstance(self.account_manager.state.get("auto_bot_config"), dict)
            else {}
        )
        self._max_positions: int = self._clamp_int(
            saved_cfg.get("max_positions"), 1, 10, int(self.config.max_auto_positions)
        )
        self._max_coins: int = self._clamp_int(
            saved_cfg.get("max_coins"), 1, 60, int(self.config.auto_scan_universe_size)
        )
        self._allowed_symbols: List[str] = self._normalize_allowed_symbols(
            saved_cfg.get("allowed_symbols", [])
        )
        self._capital_per_trade_pct: float = self._clamp_float(
            saved_cfg.get("capital_per_trade_pct"),
            2.0,
            95.0,
            round(float(self.config.max_position_exposure) * 100.0, 2),
        )
        self._risk_per_trade_pct: float = self._clamp_float(
            saved_cfg.get("risk_per_trade_pct"),
            0.2,
            15.0,
            round(float(self.config.risk_per_trade) * 100.0, 2),
        )
        self._min_confluence_score: int = self._clamp_int(
            saved_cfg.get("min_confluence_score"), 45, 95, int(self.config.auto_min_confluence_score)
        )
        self._min_win_probability: int = self._clamp_int(
            saved_cfg.get("min_win_probability"), 50, 90, int(self.config.auto_min_win_probability)
        )

    @staticmethod
    def _clamp_int(val: Any, low: int, high: int, default: int) -> int:
        if val is None or str(val).strip() == "":
            return default
        try:
            return max(low, min(high, int(float(val))))
        except (TypeError, ValueError):
            return default

    @staticmethod
    def _clamp_float(val: Any, low: float, high: float, default: float) -> float:
        if val is None or str(val).strip() == "":
            return default
        try:
            return round(max(low, min(high, float(val))), 2)
        except (TypeError, ValueError):
            return default

    def _is_mt5_platform_active(self) -> bool:
        client = getattr(self.market_state, "client", None)
        return str(getattr(client, "active_platform", getattr(client, "platform_id", "")) or "").strip().upper() == "MT5"

    @staticmethod
    def _extract_base_asset(symbol: str) -> str:
        """Trích xuất tài sản cơ sở chuẩn hóa (VD: BTC từ BTC/USDT hoặc BTC/USD, XAU từ XAU/USD hoặc GOLD)."""
        raw = str(symbol or "").strip().upper().split(":")[0]
        if not raw:
            return ""
        if raw in _KNOWN_MT5_RAW_SYMBOLS:
            raw = normalize_mt5_canonical_symbol(raw)
        return extract_base_coin(raw)

    def _normalize_allowed_symbols(self, raw_symbols: Any) -> List[str]:
        if raw_symbols is None:
            return []
        if isinstance(raw_symbols, str):
            raw_items = [
                part.strip()
                for chunk in raw_symbols.replace(";", ",").split(",")
                for part in chunk.split()
                if part.strip()
            ]
        elif isinstance(raw_symbols, (list, tuple, set)):
            raw_items = []
            for item in raw_symbols:
                s = str(item or "").strip()
                if not s:
                    continue
                for chunk in s.replace(";", ",").split(","):
                    for part in chunk.split():
                        if part.strip():
                            raw_items.append(part.strip())
        else:
            return []

        is_mt5_active = self._is_mt5_platform_active()
        normalized: List[str] = []
        seen = set()
        for tok in raw_items:
            sym = tok.strip().upper()
            if not sym:
                continue
            is_mt5_sym = (
                is_mt5_active
                or sym in _KNOWN_MT5_RAW_SYMBOLS
                or sym.endswith(("/USD", "/JPY", "/CAD", "/CHF"))
            )
            if is_mt5_sym:
                if "/" not in sym and f"{sym}/USD" in MT5_CONTRACT_SPECS:
                    sym = f"{sym}/USD"
                else:
                    sym = normalize_mt5_canonical_symbol(sym)
                    if "/" not in sym and sym not in MT5_CONTRACT_SPECS and f"{sym}/USD" in MT5_CONTRACT_SPECS:
                        sym = f"{sym}/USD"
            else:
                if "/" not in sym:
                    if sym.endswith("USDT") and len(sym) > 4:
                        sym = f"{sym[:-4]}/USDT"
                    else:
                        sym = f"{sym}/USDT"

            if is_stablecoin_symbol(sym) and sym not in MT5_CONTRACT_SPECS:
                continue
            if sym not in seen:
                seen.add(sym)
                normalized.append(sym)
        return normalized

    def update_config(
        self,
        max_positions: Optional[int] = None,
        max_coins: Optional[int] = None,
        allowed_symbols: Optional[Any] = None,
        capital_per_trade_pct: Optional[float] = None,
        risk_per_trade_pct: Optional[float] = None,
        min_confluence_score: Optional[int] = None,
        min_win_probability: Optional[int] = None,
    ) -> Dict[str, Any]:
        """Cập nhật cấu hình Auto Bot thời gian thực và lưu bền vững vào state."""
        with self.lock:
            if max_positions is not None:
                self._max_positions = self._clamp_int(max_positions, 1, 10, self._max_positions)
            if max_coins is not None:
                self._max_coins = self._clamp_int(max_coins, 1, 60, self._max_coins)
            if allowed_symbols is not None:
                self._allowed_symbols = self._normalize_allowed_symbols(allowed_symbols)
            if capital_per_trade_pct is not None:
                self._capital_per_trade_pct = self._clamp_float(
                    capital_per_trade_pct, 2.0, 95.0, self._capital_per_trade_pct
                )
            if risk_per_trade_pct is not None:
                self._risk_per_trade_pct = self._clamp_float(
                    risk_per_trade_pct, 0.2, 15.0, self._risk_per_trade_pct
                )
            if min_confluence_score is not None:
                self._min_confluence_score = self._clamp_int(
                    min_confluence_score, 45, 95, self._min_confluence_score
                )
            if min_win_probability is not None:
                self._min_win_probability = self._clamp_int(
                    min_win_probability, 50, 90, self._min_win_probability
                )

            self.account_manager.state["auto_bot_config"] = {
                "max_positions": self._max_positions,
                "max_coins": self._max_coins,
                "allowed_symbols": list(self._allowed_symbols),
                "capital_per_trade_pct": self._capital_per_trade_pct,
                "risk_per_trade_pct": self._risk_per_trade_pct,
                "min_confluence_score": self._min_confluence_score,
                "min_win_probability": self._min_win_probability,
            }
            self.position_manager.state_repo.save(self.account_manager.state)

            coins_desc = (
                ",".join(self._allowed_symbols)
                if self._allowed_symbols
                else f"Top {self._max_coins} coin"
            )
            self.logger.info(
                f"[AUTO BOT CONFIG] MaxPos={self._max_positions} | Phạm vi={coins_desc} | "
                f"Vốn/lệnh={self._capital_per_trade_pct}% | Rủi ro SL/lệnh={self._risk_per_trade_pct}% | "
                f"Score>={self._min_confluence_score} | WinProb>={self._min_win_probability}%"
            )
            return self.get_status()

    @property
    def enabled(self) -> bool:
        with self.lock:
            return self._enabled

    @enabled.setter
    def enabled(self, value: bool) -> None:
        self.set_enabled(bool(value))

    def set_enabled(self, enabled: bool) -> bool:
        with self.lock:
            self._enabled = bool(enabled)
            if self._enabled:
                self._last_decision = "Auto Bot ĐÃ BẬT — sẵn sàng chọn coin tốt nhất toàn sàn"
                self.logger.info(
                    f"[AUTO BOT] ĐÃ KÍCH HOẠT (Tối đa {self._max_positions} vị thế | Top {self._max_coins} coin | "
                    f"Vốn/lệnh {self._capital_per_trade_pct}% | Rủi ro SL/lệnh {self._risk_per_trade_pct}% | "
                    f"Score >= {self._min_confluence_score} | WinProb >= {self._min_win_probability}%)"
                )
            else:
                self._last_decision = "Auto Bot đang TẮT (Chế độ đánh tay)"
                self.logger.info("[AUTO BOT] ĐÃ TẮT — chuyển về chế độ giao dịch thủ công.")
            return self._enabled

    def toggle(self) -> bool:
        with self.lock:
            return self.set_enabled(not self._enabled)

    def record_symbol_cooldown(self, symbol: str, ts: Optional[float] = None) -> None:
        """Ghi nhận thời điểm cooldown cho 1 đồng coin sau khi đóng vị thế hoặc thử mở lệnh."""
        norm_sym = str(symbol or "").strip().upper()
        if not norm_sym:
            return
        with self.lock:
            self._symbol_cooldowns[norm_sym] = float(ts) if ts is not None else time.time()

    def clear_cooldown(self, symbol: str = "") -> None:
        """Xóa cooldown của 1 cặp chỉ định hoặc toàn bộ (dùng khi đổi môi trường TESTNET/MAINNET)."""
        with self.lock:
            norm_sym = str(symbol or "").strip().upper()
            if norm_sym:
                self._symbol_cooldowns.pop(norm_sym, None)
            else:
                self._symbol_cooldowns.clear()

    def is_symbol_on_cooldown(self, symbol: str, now: Optional[float] = None) -> bool:
        norm_sym = str(symbol or "").strip().upper()
        if not norm_sym:
            return False
        cur_ts = float(now) if now is not None else time.time()
        cooldown_sec = max(0.0, float(self.config.auto_symbol_cooldown_seconds))
        with self.lock:
            last_ts = self._symbol_cooldowns.get(norm_sym)
            if last_ts is None:
                return False
            if (cur_ts - last_ts) >= cooldown_sec:
                self._symbol_cooldowns.pop(norm_sym, None)
                return False
            return True

    def _prune_expired_cooldowns(self, now: float) -> None:
        cooldown_sec = max(0.0, float(self.config.auto_symbol_cooldown_seconds))
        expired = [s for s, ts in self._symbol_cooldowns.items() if (now - ts) >= cooldown_sec]
        for sym in expired:
            self._symbol_cooldowns.pop(sym, None)

    def _resolve_entry_price(self, symbol: str, rec: Dict[str, Any], side: str) -> Tuple[float, str]:
        """
        Xác thực giá vào lệnh thực tế (ưu tiên giá Live mới nhất).
        Từ chối kèo cũ nếu giá Live đã đâm thủng SL/TP hoặc trượt quá xa (> 3%) so với giá lúc quét.
        """
        rec_price = float(rec.get("current_price", 0.0) or 0.0)
        live_price = self.market_state.get_live_price(symbol, 0.0)
        sl = float(rec.get("stop_loss", 0.0) or 0.0)
        tp = float(rec.get("tp2_price", 0.0) or 0.0)

        eff_price = live_price if live_price > 0 else rec_price
        if eff_price <= 0:
            return 0.0, "Giá vào lệnh không hợp lệ"

        if side == "LONG":
            if sl > 0 and eff_price <= sl:
                return 0.0, f"Giá Live ({eff_price}) đã xuyên thủng Stop-Loss ({sl})"
            if tp > 0 and eff_price >= tp:
                return 0.0, f"Giá Live ({eff_price}) đã vượt qua mục tiêu Take-Profit ({tp})"
        else:
            if sl > 0 and eff_price >= sl:
                return 0.0, f"Giá Live ({eff_price}) đã xuyên thủng Stop-Loss ({sl})"
            if tp > 0 and eff_price <= tp:
                return 0.0, f"Giá Live ({eff_price}) đã vượt qua mục tiêu Take-Profit ({tp})"

        if live_price > 0 and rec_price > 0:
            drift_pct = abs(live_price - rec_price) / rec_price
            if drift_pct > 0.03:
                return 0.0, f"Giá Live trượt quá xa ({drift_pct * 100:.1f}%) so với giá quét"

        return eff_price, ""

    def _compute_safe_order_amount(
        self,
        symbol: str,
        rec: Dict[str, Any],
        entry_price: float,
        avail_balance: float,
        market_mode: str,
        leverage: int,
        force_recalc: bool = False,
    ) -> Tuple[float, float, str]:
        """
        Tính khối lượng vào lệnh an toàn theo số dư khả dụng còn lại, chuẩn kinh tế học hợp đồng (Coin / Lot MT5),
        và cấu hình `capital_per_trade_pct` (trần vốn ký quỹ mỗi lệnh) + `risk_per_trade_pct` (rủi ro thua tối đa khi chạm SL).
        """
        _ = force_recalc
        eff_lev = max(1, int(leverage)) if market_mode == "FUTURES" else 1
        rec_amt = float(rec.get("suggested_amount", 0.0) or 0.0)
        if entry_price <= 0 or avail_balance <= 0:
            return 0.0, 0.0, "Khối lượng đề xuất hoặc số dư khả dụng không hợp lệ"

        limits = self.position_manager.client.get_market_limits(symbol, market_mode=market_mode)
        econ = resolve_market_limits_economics(symbol, entry_price, limits)
        value_per_point = max(float(econ["value_per_point"]), 1e-8)
        margin_per_unit = max(float(econ["margin_per_unit"]), 1e-8)
        is_lot_unit = bool(econ.get("is_lot_unit"))
        quote_unit = "USD" if (is_lot_unit or self._is_mt5_platform_active()) else "USDT"

        risk_fraction = float(self._risk_per_trade_pct) / 100.0
        exposure_fraction = float(self._capital_per_trade_pct) / 100.0
        max_risk_usdt = avail_balance * risk_fraction
        max_capital_usdt = avail_balance * exposure_fraction
        max_safe_margin = avail_balance * 0.95

        sl_price = float(rec.get("stop_loss", 0.0) or 0.0)
        sl_dist = abs(entry_price - sl_price) if sl_price > 0 else 0.0
        raw_cap_amt = (max_capital_usdt * eff_lev) / margin_per_unit
        max_safe_amt = (max_safe_margin * eff_lev) / margin_per_unit

        if sl_dist > 0:
            raw_risk_amt = max_risk_usdt / (sl_dist * value_per_point)
            candidate_raw = min(raw_risk_amt, raw_cap_amt, max_safe_amt)
        else:
            candidate_raw = min(raw_cap_amt, max_safe_amt)

        if candidate_raw <= 0:
            candidate_raw = rec_amt
        if candidate_raw <= 0:
            return 0.0, 0.0, "Khối lượng đề xuất hoặc số dư khả dụng không hợp lệ"

        formatted_amt = self.position_manager.client.format_amount(
            symbol, candidate_raw, market_mode=market_mode
        )
        if formatted_amt <= 0:
            return 0.0, 0.0, "Khối lượng sau khi làm tròn bằng 0"

        min_amount = float(limits.get("min_amount", 0.0) or 0.0)
        min_cost = float(limits.get("min_cost", 5.0) or 5.0)
        if min_amount > 0 and formatted_amt < min_amount:
            return 0.0, 0.0, f"Khối lượng {formatted_amt} nhỏ hơn mức tối thiểu sàn ({min_amount})"

        notional = formatted_amt * margin_per_unit
        if min_cost > 0 and notional < min_cost:
            return 0.0, 0.0, f"Giá trị lệnh {notional:.2f} {quote_unit} nhỏ hơn mức tối thiểu ({min_cost:.2f} {quote_unit})"

        margin_req = notional / eff_lev
        if margin_req > avail_balance:
            return 0.0, margin_req, f"Ký quỹ {margin_req:.2f} {quote_unit} vượt quá số dư khả dụng ({avail_balance:.2f} {quote_unit})"

        return formatted_amt, margin_req, ""

    _compute_trade_amount = _compute_safe_order_amount

    def _evaluate_candidates(
        self,
        source_results: List[Dict[str, Any]],
        open_symbols: set,
        market_mode: str,
        now: float,
    ) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]]]:
        """
        Chấm hạng và lọc toàn bộ kết quả quét thị trường.
        Trả về:
        - eligible_entries: Danh sách ứng viên đủ điều kiện đã sắp xếp giảm dần theo chất lượng + vốn hóa.
        - top_candidates: Top 5 ứng viên hàng đầu (phi stablecoin) phục vụ hiển thị trạng thái.
        """
        min_score = int(self._min_confluence_score)
        min_win = int(self._min_win_probability)
        max_coins_limit = max(1, int(self._max_coins))
        allowed_set = set(self._allowed_symbols)
        norm_open_symbols = {str(s or "").strip().upper() for s in open_symbols if s}
        open_base_assets = {
            self._extract_base_asset(s)
            for s in norm_open_symbols
            if self._extract_base_asset(s)
        }
        pool = source_results if allowed_set else source_results[:max_coins_limit]
        ranked_entries: List[Dict[str, Any]] = []

        for raw_rec in pool:
            if not isinstance(raw_rec, dict):
                continue
            sym = str(raw_rec.get("symbol", "")).strip().upper()
            if not sym or is_stablecoin_symbol(sym):
                continue

            rank_info = rank_auto_candidate(raw_rec)
            if rank_info["is_stablecoin"]:
                continue

            side = str(raw_rec.get("recommended_side", "")).strip().upper()
            score = int(raw_rec.get("confluence_score", 0) or 0)
            win_prob = int(raw_rec.get("win_probability", 0) or 0)
            suggested_amt = float(raw_rec.get("suggested_amount", 0.0) or 0.0)
            volume_usdt = float(raw_rec.get("volume_usdt", 0.0) or 0.0)
            cand_base = self._extract_base_asset(sym)

            rec_mode = str(raw_rec.get("market_mode", "")).strip().upper()
            rec_tf = str(raw_rec.get("timeframe", "")).strip().lower()
            cur_tf = str(self.market_state.timeframe or "").strip().lower()

            skip_reason = ""
            if allowed_set and sym not in allowed_set:
                skip_reason = "Ngoài danh sách coin chỉ định"
            elif rec_mode and rec_mode != market_mode:
                skip_reason = f"Kết quả quét cũ ({rec_mode} != {market_mode})"
            elif rec_tf and cur_tf and rec_tf != cur_tf:
                skip_reason = f"Khung giờ quét cũ ({rec_tf} != {cur_tf})"
            elif sym in norm_open_symbols:
                skip_reason = "Đang có vị thế mở"
            elif cand_base and cand_base in open_base_assets:
                skip_reason = "Đang có vị thế mở cùng tài sản cơ sở"
            elif self.is_symbol_on_cooldown(sym, now=now):
                skip_reason = "Đang trong thời gian cooldown"
            elif side not in ("LONG", "SHORT"):
                skip_reason = f"Chiều lệnh không hợp lệ ({side})"
            elif market_mode == "SPOT" and side != "LONG":
                skip_reason = "Chế độ SPOT chỉ hỗ trợ LONG"
            elif market_mode == "SPOT" and is_downtrend_recommendation(raw_rec):
                skip_reason = "Chế độ SPOT bỏ qua xu hướng giảm (DOWNTREND)"
            elif bool(raw_rec.get("is_overextended", False)):
                skip_reason = "Giá đang kéo căng quá đà (>2.4 ATR / RSI cực trị) — chờ nhịp hồi"
            elif score < min_score:
                skip_reason = f"Điểm hợp lưu {score} < {min_score}"
            elif win_prob < min_win:
                skip_reason = f"Xác suất thắng {win_prob}% < {min_win}%"
            elif suggested_amt <= 0:
                skip_reason = "Khối lượng đề xuất = 0"

            ranked_entries.append({
                "symbol": sym,
                "side": side,
                "score": score,
                "win_prob": win_prob,
                "volume_usdt": volume_usdt,
                "rank_info": rank_info,
                "rec": raw_rec,
                "eligible": (skip_reason == ""),
                "skip_reason": skip_reason,
            })

        ranked_entries.sort(
            key=lambda e: (
                1 if (allowed_set and e["symbol"] in allowed_set) else 0,
                float(e["rank_info"]["auto_rank_score"]),
                int(e["win_prob"]),
                int(e["score"]),
                -int(e["rank_info"]["tier"]),
                float(e["volume_usdt"]),
            ),
            reverse=True,
        )

        top_candidates: List[Dict[str, Any]] = [
            {
                "symbol": e["symbol"],
                "recommended_side": e["side"],
                "win_probability": e["win_prob"],
                "confluence_score": e["score"],
                "signal_grade": str(e["rec"].get("signal_grade", "")),
                "cap_tier": int(e["rank_info"]["tier"]),
                "cap_tier_label": str(e["rank_info"]["tier_label"]),
                "auto_rank_score": float(e["rank_info"]["auto_rank_score"]),
                "volume_usdt": round(float(e["volume_usdt"]), 2),
                "eligible": bool(e["eligible"]),
                "skip_reason": str(e["skip_reason"]),
            }
            for e in ranked_entries[:5]
        ]

        eligible_entries = [e for e in ranked_entries if e["eligible"]][:max_coins_limit]
        return eligible_entries, top_candidates

    def evaluate_and_trade(
        self,
        scanner_results: Optional[List[Dict[str, Any]]] = None,
    ) -> Dict[str, Any]:
        """
        Đánh giá toàn bộ kết quả quét thị trường và tự động mở các vị thế tốt nhất
        cho đến khi đủ giới hạn `_max_positions` đã cấu hình.
        """
        with self.lock:
            now = time.time()
            self._last_run_ts = now
            self._last_run_at = time.strftime("%H:%M:%S")
            self._prune_expired_cooldowns(now)

            if not self._enabled:
                self._last_decision = "Auto Bot đang TẮT (Chế độ đánh tay)"
                return {
                    "ok": True,
                    "enabled": False,
                    "opened": [],
                    "decision": self._last_decision,
                    "status": self.get_status(),
                }

            state = self.account_manager.state
            positions = ensure_positions_list(state)
            open_count = len(positions)
            max_pos = max(1, int(self._max_positions))
            open_symbols = {str(p.get("symbol", "")).upper() for p in positions if p.get("symbol")}
            market_mode = self.market_state.market_mode
            leverage = self.market_state.leverage

            source_results = (
                list(scanner_results)
                if scanner_results is not None
                else list(self.market_state.scanner_results)
            )

            if source_results:
                eligible, top_candidates = self._evaluate_candidates(
                    source_results=source_results,
                    open_symbols=open_symbols,
                    market_mode=market_mode,
                    now=now,
                )
                self._top_candidates = top_candidates
            else:
                eligible = []
                self._top_candidates = []

            if open_count >= max_pos:
                self._last_decision = f"Đã đạt giới hạn tối đa {max_pos} vị thế đang mở ({open_count}/{max_pos})"
                return {
                    "ok": True,
                    "enabled": True,
                    "opened": [],
                    "decision": self._last_decision,
                    "status": self.get_status(),
                }

            if not source_results:
                self._last_decision = "Đang chờ kết quả quét toàn sàn..."
                return {
                    "ok": True,
                    "enabled": True,
                    "opened": [],
                    "decision": self._last_decision,
                    "status": self.get_status(),
                }

            if not eligible:
                self._last_decision = (
                    f"Chưa có đồng coin đạt chuẩn Auto "
                    f"(Score >= {self._min_confluence_score}, "
                    f"WinProb >= {self._min_win_probability}%)"
                )
                return {
                    "ok": True,
                    "enabled": True,
                    "opened": [],
                    "decision": self._last_decision,
                    "status": self.get_status(),
                }

            opened_results: List[Dict[str, Any]] = []
            skip_notes: List[str] = []
            open_base_assets = {
                self._extract_base_asset(s)
                for s in open_symbols
                if self._extract_base_asset(s)
            }
            quote_unit = "USD" if self._is_mt5_platform_active() else "USDT"

            for entry in eligible:
                cur_positions = ensure_positions_list(state)
                if len(cur_positions) >= max_pos:
                    break

                sym = entry["symbol"]
                cand_base = self._extract_base_asset(sym)
                if sym in open_symbols or (cand_base and cand_base in open_base_assets):
                    continue

                acct = self.account_manager.get_account_summary()
                avail_balance = float(acct.get("available_balance", 0.0))
                if avail_balance <= 0:
                    skip_notes.append(f"Số dư khả dụng = 0 {quote_unit}")
                    break

                rec = entry["rec"]
                side = entry["side"]
                rank_info = entry["rank_info"]
                entry_price, price_err = self._resolve_entry_price(sym, rec, side)
                if entry_price <= 0:
                    skip_notes.append(f"{sym}: {price_err or 'Giá vào lệnh không hợp lệ'}")
                    continue

                trade_amount, _margin_req, size_err = self._compute_safe_order_amount(
                    symbol=sym,
                    rec=rec,
                    entry_price=entry_price,
                    avail_balance=avail_balance,
                    market_mode=market_mode,
                    leverage=leverage,
                    force_recalc=(len(opened_results) > 0),
                )
                if trade_amount <= 0:
                    skip_notes.append(f"{sym}: {size_err}")
                    continue

                reason = (
                    f"Auto Bot [{rank_info['tier_label']}] {rec.get('signal_grade', 'A')} "
                    f"(Win {entry['win_prob']}%, Score {entry['score']}, Rank {rank_info['auto_rank_score']})"
                )

                res = self.position_manager.open_position(
                    side=side,
                    current_price=entry_price,
                    custom_sl=float(rec.get("stop_loss", 0.0) or 0.0),
                    custom_tp=float(rec.get("tp2_price", 0.0) or 0.0),
                    custom_amount=trade_amount,
                    reason=reason,
                    target_symbol=sym,
                    recommendation_override=rec,
                )
                # Ghi cooldown dù thành công hay thất bại để chống spam mở lệnh lặp lại
                self._symbol_cooldowns[sym] = time.time()

                if res.get("ok"):
                    open_symbols.add(sym)
                    if cand_base:
                        open_base_assets.add(cand_base)
                    opened_results.append({
                        "symbol": sym,
                        "side": side,
                        "position_id": res.get("position_id", ""),
                        "amount": trade_amount,
                        "entry_price": entry_price,
                        "cap_tier": rank_info["tier"],
                        "cap_tier_label": rank_info["tier_label"],
                        "auto_rank_score": rank_info["auto_rank_score"],
                        "win_probability": entry["win_prob"],
                        "confluence_score": entry["score"],
                    })
                    self._last_opened_symbols.insert(0, sym)
                    self._last_opened_symbols = self._last_opened_symbols[:10]
                    self.logger.info(
                        f"🤖 [AUTO BOT ĐÃ MỞ LỆNH] {sym} ({side}) | {rank_info['tier_label']} | "
                        f"WinProb: {entry['win_prob']}% | Score: {entry['score']} | Rank: {rank_info['auto_rank_score']}"
                    )
                else:
                    msg = str(res.get("message", "Lỗi mở lệnh"))
                    skip_notes.append(f"{sym}: {msg}")
                    self.logger.warning(f"🤖 [AUTO BOT BỎ QUA {sym}] {msg}")

            final_open = len(ensure_positions_list(state))
            if opened_results:
                syms_str = ", ".join(o["symbol"] for o in opened_results)
                self._last_decision = (
                    f"Đã tự động mở {len(opened_results)} vị thế: {syms_str} ({final_open}/{max_pos})"
                )
            elif skip_notes:
                self._last_decision = f"Chưa mở được lệnh mới ({skip_notes[0]})"
            else:
                self._last_decision = f"Đang theo dõi toàn sàn ({final_open}/{max_pos} vị thế)"

            return {
                "ok": True,
                "enabled": True,
                "opened": opened_results,
                "decision": self._last_decision,
                "status": self.get_status(),
            }

    def get_status(self) -> Dict[str, Any]:
        """Trả về ảnh chụp trạng thái chi tiết của AutoTradingEngine (an toàn đa luồng)."""
        with self.lock:
            open_count = len(ensure_positions_list(self.account_manager.state))
            max_pos = int(self._max_positions)
            cap_pct = float(self._capital_per_trade_pct)
            risk_pct = float(self._risk_per_trade_pct)
            acct = self.account_manager.get_account_summary()
            avail_usdt = float(acct.get("available_balance", 0.0) or 0.0)
            wallet_usdt = float(acct.get("wallet_balance", 0.0) or 0.0)
            base_usdt = avail_usdt if avail_usdt > 0 else wallet_usdt
            return {
                "enabled": self._enabled,
                "max_positions": max_pos,
                "max_coins": int(self._max_coins),
                "allowed_symbols": list(self._allowed_symbols),
                "capital_per_trade_pct": cap_pct,
                "risk_per_trade_pct": risk_pct,
                "max_total_capital_pct": round(min(95.0, max_pos * cap_pct), 2),
                "max_total_risk_pct": round(max_pos * risk_pct, 2),
                "est_capital_per_trade_usdt": round(base_usdt * (cap_pct / 100.0), 2),
                "est_max_loss_per_trade_usdt": round(base_usdt * (risk_pct / 100.0), 2),
                "est_max_total_loss_usdt": round(base_usdt * (max_pos * risk_pct / 100.0), 2),
                "open_positions_count": open_count,
                "min_confluence_score": int(self._min_confluence_score),
                "min_win_probability": int(self._min_win_probability),
                "cooldown_seconds": int(self.config.auto_symbol_cooldown_seconds),
                "last_run_at": self._last_run_at,
                "last_decision": self._last_decision,
                "last_opened_symbols": list(self._last_opened_symbols),
                "top_candidates": [dict(c) for c in self._top_candidates],
            }
