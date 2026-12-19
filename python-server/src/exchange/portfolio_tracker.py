import threading
import time
from typing import Any, Dict, List, Tuple

from src.analysis.market_cap import PRIORITY_COINS, USD_STABLECOIN_BASES
from src.exchange.binance_client import MultiMarketBinanceClient


class PortfolioTracker:
    """
    Theo dõi chính xác theo thời gian thực trên cả Sàn Gốc (Mainnet) & Testnet:
    1. Toàn bộ số dư ở Ví Futures, Ví Spot và Simple Earn (LD*) chỉ trong 1 lượt gọi snapshot.
    2. Toàn bộ các cặp giao dịch USDT trên Binance kèm giá Live chuẩn Mainnet.
    3. Bảo vệ bộ nhớ đệm: không ghi đè số dư về 0 khi API gặp sự cố tạm thời.
    """

    def __init__(self, client: MultiMarketBinanceClient):
        self.client = client
        self._lock = threading.Lock()
        self._raw_balances_cache: Dict[str, Dict[str, Any]] = {}
        self._dual_summary_cache: Dict[str, float] = {}
        self._last_raw_balance_ts: float = 0.0
        self._last_is_testnet: bool = bool(client.is_testnet)
        self.last_fetch_ok: bool = True

    def invalidate_cache(self) -> None:
        """Xóa bộ nhớ đệm số dư khi chuyển đổi giữa Tài khoản Sàn Chính (Mainnet) và Testnet."""
        with self._lock:
            self._raw_balances_cache.clear()
            self._dual_summary_cache.clear()
            self._last_raw_balance_ts = 0.0
            self._last_is_testnet = bool(self.client.is_testnet)

    def _get_cached_or_fresh_balances(
        self,
        force_refresh: bool,
    ) -> Tuple[Dict[str, Dict[str, Any]], Dict[str, float]]:
        now = time.time()
        cur_is_testnet = bool(self.client.is_testnet)
        with self._lock:
            mode_changed = self._last_is_testnet != cur_is_testnet
            cache_empty = not self._raw_balances_cache
            cache_stale = (now - self._last_raw_balance_ts) >= 3.0
            need_fetch_raw = force_refresh or mode_changed or cache_empty or cache_stale
            if not need_fetch_raw:
                return dict(self._raw_balances_cache), dict(self._dual_summary_cache)

        try:
            snapshot = self.client.fetch_account_snapshot()
            fetch_ok = bool(snapshot.get("fetch_ok", False))
            raw_balances = snapshot.get("balances", {})
            dual_summary = snapshot.get("dual_summary", {})

            with self._lock:
                self.last_fetch_ok = fetch_ok
                if fetch_ok or mode_changed or not self._raw_balances_cache:
                    self._raw_balances_cache = raw_balances
                    self._dual_summary_cache = dual_summary
                    self._last_raw_balance_ts = now
                    self._last_is_testnet = cur_is_testnet
                    return dict(raw_balances), dict(dual_summary)
                return dict(self._raw_balances_cache), dict(self._dual_summary_cache)
        except Exception as e:
            self.client.logger.warning(f"Lỗi đồng bộ số dư tài khoản sàn: {e}")
            with self._lock:
                self.last_fetch_ok = False
                return dict(self._raw_balances_cache), dict(self._dual_summary_cache)

    def _build_portfolio_summary(
        self,
        raw_balances: Dict[str, Dict[str, Any]],
        dual_summary: Dict[str, float],
        tickers: Dict[str, Dict[str, Any]],
    ) -> Dict[str, Any]:
        priority_index = {c: idx for idx, c in enumerate(PRIORITY_COINS)}

        assets_list: List[Dict[str, Any]] = []
        total_portfolio_usdt = 0.0
        core_portfolio_usdt = 0.0
        spot_earn_total_usdt = 0.0
        tradeable_count = 0
        spot_markets = self.client.public_spot.markets or {}

        for coin, bal in raw_balances.items():
            free_val = float(bal.get("free", 0.0))
            locked_val = float(bal.get("locked", 0.0))
            total_val = float(bal.get("total", 0.0))
            wallet_source = str(bal.get("wallet_source", "SPOT"))
            if total_val <= 0:
                continue

            pair_sym = f"{coin}/USDT"
            is_priority = coin in priority_index

            if coin == "USDT":
                price_usdt = 1.0
                change_24h = 0.0
                is_tradeable = True
            elif pair_sym in tickers:
                t_info = tickers[pair_sym]
                price_usdt = float(t_info.get("price", 0.0))
                change_24h = float(t_info.get("change_24h", 0.0))
                is_tradeable = True
            elif coin in USD_STABLECOIN_BASES:
                price_usdt = 1.0
                change_24h = 0.0
                is_tradeable = pair_sym in spot_markets
            else:
                price_usdt = 0.0
                change_24h = 0.0
                is_tradeable = False

            usdt_value = total_val * price_usdt if price_usdt > 0 else 0.0
            if is_tradeable:
                tradeable_count += 1
                total_portfolio_usdt += usdt_value
                if "SPOT" in wallet_source or "EARN" in wallet_source:
                    if coin != "USDT":
                        spot_earn_total_usdt += usdt_value
                    else:
                        spot_earn_total_usdt += float(
                            dual_summary.get("spot_earn_usdt_direct", dual_summary.get("spot_usdt_total", 0.0))
                        )
            if (is_priority or not self.client.is_testnet) and usdt_value > 0:
                core_portfolio_usdt += usdt_value

            assets_list.append({
                "coin": coin,
                "wallet_source": wallet_source,
                "symbol": f"{coin}/USDT" if coin != "USDT" else "USDT",
                "trade_symbol": f"{coin}/USDT" if coin != "USDT" else "BTC/USDT",
                "free": round(free_val, 6),
                "locked": round(locked_val, 6),
                "total": round(total_val, 6),
                "price_usdt": price_usdt,
                "change_24h": round(change_24h, 2),
                "usdt_value": round(usdt_value, 2),
                "is_tradeable": is_tradeable,
                "is_priority": is_priority,
                "_sort_priority": priority_index.get(coin, 9999),
            })

        assets_list.sort(
            key=lambda x: (
                0 if x["coin"] == "USDT" else (1 if x["is_tradeable"] else 2),
                -x["usdt_value"],
                x["_sort_priority"],
            )
        )
        for item in assets_list:
            item.pop("_sort_priority", None)

        usdt_entry = raw_balances.get("USDT", {"free": 0.0, "locked": 0.0, "total": 0.0})
        btc_entry = raw_balances.get("BTC", {"free": 0.0, "locked": 0.0, "total": 0.0})

        return {
            "is_testnet": self.client.is_testnet,
            "usdt_free": round(float(usdt_entry["free"]), 2),
            "usdt_locked": round(float(usdt_entry["locked"]), 2),
            "usdt_total": round(float(usdt_entry["total"]), 2),
            "futures_wallet_balance": round(float(dual_summary.get("futures_wallet_balance", 0.0)), 2),
            "futures_available_balance": round(float(dual_summary.get("futures_available_balance", 0.0)), 2),
            "futures_margin_used": round(float(dual_summary.get("futures_margin_used", 0.0)), 2),
            "futures_unrealized_pnl": round(float(dual_summary.get("futures_unrealized_pnl", 0.0)), 2),
            "spot_usdt_free": round(float(dual_summary.get("spot_usdt_free", 0.0)), 2),
            "spot_earn_usdt": round(spot_earn_total_usdt, 2),
            "btc_free": round(float(btc_entry["free"]), 6),
            "total_assets_count": len(assets_list),
            "tradeable_assets_count": tradeable_count,
            "core_portfolio_usdt": round(core_portfolio_usdt, 2),
            "total_portfolio_usdt": round(total_portfolio_usdt, 2),
            "assets": assets_list,
            "updated_at": time.strftime("%H:%M:%S"),
        }

    @staticmethod
    def _build_pairs_overview(
        tickers: Dict[str, Dict[str, Any]],
        portfolio: Dict[str, Any],
    ) -> List[Dict[str, Any]]:
        wallet_map: Dict[str, float] = {
            a["coin"]: float(a["total"]) for a in portfolio.get("assets", [])
        }
        priority_symbols = [f"{c}/USDT" for c in PRIORITY_COINS if c != "USDT"]
        priority_rank = {sym: idx for idx, sym in enumerate(priority_symbols)}

        pairs_list: List[Dict[str, Any]] = []
        for sym, t in tickers.items():
            base_coin = sym.split("/")[0]
            pairs_list.append({
                "symbol": sym,
                "base_coin": base_coin,
                "price": t["price"],
                "change_24h": t["change_24h"],
                "high_24h": t["high_24h"],
                "low_24h": t["low_24h"],
                "volume_usdt": t["volume_usdt"],
                "market_type": t["market_type"],
                "wallet_free": wallet_map.get(base_coin, 0.0),
                "_prio": priority_rank.get(sym, 9999),
            })

        pairs_list.sort(key=lambda x: (0 if x["_prio"] < 20 else 1, x["_prio"], -x["volume_usdt"]))
        for p in pairs_list:
            p.pop("_prio", None)
        return pairs_list

    def get_testnet_portfolio(self, market_mode: str = "FUTURES", force_refresh: bool = False) -> Dict[str, Any]:
        """Lấy báo cáo chi tiết toàn bộ tài sản trên tài khoản Binance (Mainnet hoặc Testnet)."""
        raw_balances, dual_summary = self._get_cached_or_fresh_balances(force_refresh=force_refresh)
        tickers = self.client.fetch_all_usdt_tickers(market_mode=market_mode)
        return self._build_portfolio_summary(raw_balances, dual_summary, tickers)

    def get_portfolio_and_pairs_overview(
        self,
        market_mode: str = "FUTURES",
        force_refresh: bool = False,
    ) -> Tuple[Dict[str, Any], List[Dict[str, Any]]]:
        """Tính đồng thời cả danh mục ví và bảng giá toàn sàn chỉ trong 1 lượt xây dựng dữ liệu."""
        raw_balances, dual_summary = self._get_cached_or_fresh_balances(force_refresh=force_refresh)
        tickers = self.client.fetch_all_usdt_tickers(market_mode=market_mode)
        portfolio = self._build_portfolio_summary(raw_balances, dual_summary, tickers)
        pairs = self._build_pairs_overview(tickers, portfolio)
        return portfolio, pairs
