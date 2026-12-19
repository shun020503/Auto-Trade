import logging
import re
import threading
import time
from typing import Any, Dict, List, Optional

import ccxt


_BAN_UNTIL_RE = re.compile(r"banned until\s+(\d+)", re.IGNORECASE)


class PublicMarketDataProvider:
    """
    Cung cấp dữ liệu thị trường Public chuẩn 100% từ Binance Mainnet (Spot & USDT-M Futures):
    - Giá Live, Nến OHLCV, Ticker 24h toàn sàn (kèm bộ nhớ đệm TTL an toàn đa luồng)
    - Tự động nhận diện & tuân thủ ngưỡng giới hạn tốc độ Binance (429 / 418 IP ban cooldown)
      để không bao giờ spam kéo dài thời gian chặn IP, đồng thời fallback sang Testnet/cache khi cần.
    - Danh sách cặp giao dịch USDT, giới hạn khối lượng/giá trị lệnh và chuẩn hóa số thập phân.
    """

    def __init__(self, logger: logging.Logger, preload_markets: bool = True):
        self.logger = logger
        self._markets_load_lock = threading.Lock()
        self._ticker_cache_lock = threading.Lock()
        self._spot_tickers_cache: Dict[str, Dict[str, Any]] = {}
        self._spot_tickers_ts: float = 0.0
        self._ohlcv_cache_lock = threading.Lock()
        self._ohlcv_cache: Dict[str, tuple[float, List[List[Any]]]] = {}
        self._ban_lock = threading.Lock()
        self._ban_until_ts: float = 0.0
        self._last_ban_log_ts: float = 0.0

        self.public_spot = ccxt.binance({
            "enableRateLimit": True,
            "options": {"defaultType": "spot", "adjustForTimeDifference": True},
        })
        self.public_futures = ccxt.binance({
            "enableRateLimit": True,
            "options": {"defaultType": "future", "adjustForTimeDifference": True},
        })
        if preload_markets:
            self._ensure_public_markets_loaded()

    def _is_rate_limited(self) -> bool:
        with self._ban_lock:
            return time.time() < self._ban_until_ts

    def _record_rate_limit_error(self, exc: Exception) -> bool:
        msg = str(exc)
        is_rl = (
            isinstance(exc, (ccxt.DDoSProtection, ccxt.RateLimitExceeded))
            or "418" in msg
            or "429" in msg
            or '"code":-1003' in msg
            or "too much request weight" in msg.lower()
        )
        if not is_rl:
            return False

        now = time.time()
        match = _BAN_UNTIL_RE.search(msg)
        if match:
            ban_until = int(match.group(1)) / 1000.0 + 2.0
        else:
            ban_until = now + 60.0

        with self._ban_lock:
            if ban_until > self._ban_until_ts:
                self._ban_until_ts = ban_until
            should_log = (now - self._last_ban_log_ts) >= 30.0
            if should_log:
                self._last_ban_log_ts = now

        if should_log:
            wait_sec = max(1, int(self._ban_until_ts - now))
            self.logger.warning(
                f"Binance Public API đang giới hạn tốc độ (418/429). Tạm dừng gọi Mainnet REST trong {wait_sec}s để bảo vệ IP."
            )
        return True

    def _ensure_public_markets_loaded(self) -> None:
        if self._is_rate_limited() or (self.public_spot.markets and self.public_futures.markets):
            return
        with self._markets_load_lock:
            if self._is_rate_limited():
                return
            need_spot = not self.public_spot.markets
            need_fut = not self.public_futures.markets
            if not need_spot and not need_fut:
                return

            def _load_spot() -> None:
                try:
                    self.public_spot.load_markets()
                except Exception as e:
                    if not self._record_rate_limit_error(e):
                        self.logger.warning(f"Không thể tải danh sách Spot Mainnet: {e}")

            def _load_fut() -> None:
                if self._is_rate_limited():
                    return
                try:
                    self.public_futures.load_markets()
                except Exception as e:
                    if not self._record_rate_limit_error(e):
                        self.logger.warning(f"Không thể tải danh sách Futures Mainnet: {e}")

            if need_spot and need_fut:
                t_spot = threading.Thread(target=_load_spot, name="preload-public-spot", daemon=True)
                t_fut = threading.Thread(target=_load_fut, name="preload-public-futures", daemon=True)
                t_spot.start()
                t_fut.start()
                t_spot.join()
                t_fut.join()
            elif need_spot:
                _load_spot()
            elif need_fut:
                _load_fut()

    def resolve_market_client(self, symbol: str) -> ccxt.binance:
        """
        Ưu tiên nguồn giá chuẩn Binance Mainnet Spot cho mọi cặp có trên Spot
        để đồng nhất 100% giữa Biểu đồ, Bảng giá, Ví và App Binance;
        fallback sang Futures Mainnet cho các cặp chỉ niêm yết trên Futures.
        """
        clean_sym = symbol.split(":")[0]
        if self.public_spot.markets and clean_sym in self.public_spot.markets:
            return self.public_spot
        if self.public_futures.markets:
            fut_sym = f"{clean_sym}:USDT"
            if fut_sym in self.public_futures.markets or symbol in self.public_futures.markets:
                return self.public_futures
        return self.public_spot

    def normalize_symbol(self, client: ccxt.binance, symbol: str) -> str:
        clean_sym = symbol.split(":")[0]
        if client is self.public_futures and self.public_futures.markets:
            fut_sym = f"{clean_sym}:USDT"
            if fut_sym in self.public_futures.markets:
                return fut_sym
        return clean_sym

    def _cached_ticker_price(self, clean_sym: str) -> float:
        with self._ticker_cache_lock:
            item = self._spot_tickers_cache.get(clean_sym)
            return float(item["price"]) if item else 0.0

    def get_current_price(
        self,
        symbol: str,
        fallback_exchange: Optional[ccxt.binance] = None,
    ) -> float:
        clean_sym = symbol.split(":")[0]
        if not self._is_rate_limited():
            self._ensure_public_markets_loaded()

        if not self._is_rate_limited():
            client = self.resolve_market_client(symbol)
            norm_sym = self.normalize_symbol(client, symbol)
            try:
                ticker = client.fetch_ticker(norm_sym)
                return float(ticker["last"])
            except Exception as e:
                if not self._record_rate_limit_error(e) and client is not self.public_spot:
                    try:
                        ticker = self.public_spot.fetch_ticker(clean_sym)
                        return float(ticker["last"])
                    except Exception as e2:
                        self._record_rate_limit_error(e2)

        if fallback_exchange is not None:
            try:
                if fallback_exchange.markets and clean_sym in fallback_exchange.markets:
                    ticker = fallback_exchange.fetch_ticker(clean_sym)
                    price = float(ticker.get("last") or 0.0)
                    if price > 0:
                        return price
            except Exception:
                pass

        cached = self._cached_ticker_price(clean_sym)
        if cached > 0:
            return cached
        raise RuntimeError(f"Không thể lấy giá hiện tại cho {clean_sym} (Binance API đang tạm giới hạn tốc độ).")

    def fetch_ohlcv(
        self,
        symbol: str,
        timeframe: str,
        limit: int,
        fallback_exchange: Optional[ccxt.binance] = None,
        cache_ttl: float = 15.0,
    ) -> List[List[Any]]:
        clean_sym = symbol.split(":")[0]
        cache_key = f"{clean_sym}|{timeframe}|{limit}"
        now = time.time()

        if cache_ttl > 0:
            with self._ohlcv_cache_lock:
                cached = self._ohlcv_cache.get(cache_key)
                if cached is not None and (now - cached[0]) < cache_ttl:
                    return [list(row) for row in cached[1]]

        bars: List[List[Any]] = []
        if not self._is_rate_limited():
            self._ensure_public_markets_loaded()

        if not self._is_rate_limited():
            client = self.resolve_market_client(symbol)
            norm_sym = self.normalize_symbol(client, symbol)
            try:
                bars = client.fetch_ohlcv(norm_sym, timeframe=timeframe, limit=limit)
            except Exception as e:
                if not self._record_rate_limit_error(e) and client is not self.public_spot:
                    try:
                        bars = self.public_spot.fetch_ohlcv(clean_sym, timeframe=timeframe, limit=limit)
                    except Exception as e2:
                        self._record_rate_limit_error(e2)

        if not bars and fallback_exchange is not None:
            try:
                if fallback_exchange.markets and clean_sym in fallback_exchange.markets:
                    bars = fallback_exchange.fetch_ohlcv(clean_sym, timeframe=timeframe, limit=limit)
            except Exception:
                pass

        if bars:
            with self._ohlcv_cache_lock:
                self._ohlcv_cache[cache_key] = (now, [list(row) for row in bars])
                if len(self._ohlcv_cache) > 120:
                    oldest_key = min(self._ohlcv_cache, key=lambda k: self._ohlcv_cache[k][0])
                    self._ohlcv_cache.pop(oldest_key, None)
            return bars

        with self._ohlcv_cache_lock:
            cached = self._ohlcv_cache.get(cache_key)
            if cached is not None:
                return [list(row) for row in cached[1]]
        return []

    @staticmethod
    def _parse_usdt_tickers(raw_tickers: Dict[str, Any]) -> Dict[str, Dict[str, Any]]:
        parsed: Dict[str, Dict[str, Any]] = {}
        for sym, t in raw_tickers.items():
            clean_sym = sym.split(":")[0]
            if not clean_sym.endswith("/USDT"):
                continue
            last_p = float(t.get("last") or 0.0)
            if last_p <= 0:
                continue
            parsed[clean_sym] = {
                "symbol": clean_sym,
                "price": last_p,
                "change_24h": round(float(t.get("percentage") or 0.0), 2),
                "high_24h": float(t.get("high") or last_p),
                "low_24h": float(t.get("low") or last_p),
                "volume_usdt": round(float(t.get("quoteVolume") or 0.0), 2),
            }
        return parsed

    def fetch_all_usdt_tickers(
        self,
        market_mode: str = "SPOT",
        cache_ttl: float = 6.0,
        fallback_exchange: Optional[ccxt.binance] = None,
    ) -> Dict[str, Dict[str, Any]]:
        now = time.time()
        with self._ticker_cache_lock:
            if (now - self._spot_tickers_ts < cache_ttl) and self._spot_tickers_cache:
                return {
                    sym: {**info, "market_type": market_mode}
                    for sym, info in self._spot_tickers_cache.items()
                }

        if not self._is_rate_limited():
            try:
                self._ensure_public_markets_loaded()
                if not self._is_rate_limited():
                    raw_spot = self.public_spot.fetch_tickers()
                    spot_parsed = self._parse_usdt_tickers(raw_spot)
                    with self._ticker_cache_lock:
                        self._spot_tickers_cache = spot_parsed
                        self._spot_tickers_ts = now
                    return {
                        sym: {**info, "market_type": market_mode}
                        for sym, info in spot_parsed.items()
                    }
            except Exception as e:
                if not self._record_rate_limit_error(e):
                    self.logger.warning(f"Lỗi tải bảng giá Spot Mainnet: {e}")

        # Nếu cache trống và có nguồn Testnet fallback riêng (khác host api.binance.com), tải từ đó
        with self._ticker_cache_lock:
            has_cache = bool(self._spot_tickers_cache)
            if has_cache:
                return {
                    sym: {**info, "market_type": market_mode}
                    for sym, info in self._spot_tickers_cache.items()
                }

        if fallback_exchange is not None:
            try:
                raw_fb = fallback_exchange.fetch_tickers()
                fb_parsed = self._parse_usdt_tickers(raw_fb)
                if fb_parsed:
                    with self._ticker_cache_lock:
                        self._spot_tickers_cache = fb_parsed
                        self._spot_tickers_ts = now
                    return {
                        sym: {**info, "market_type": market_mode}
                        for sym, info in fb_parsed.items()
                    }
            except Exception:
                pass

        return {}

    def get_all_usdt_symbols(
        self,
        priority_coins: List[str],
        fallback_markets: Optional[Dict[str, Any]] = None,
    ) -> List[str]:
        """Lấy toàn bộ danh sách các cặp giao dịch định giá bằng USDT đang hoạt động trên Binance Mainnet."""
        symbols_set = set()

        for mkt_dict in (self.public_spot.markets or {}, self.public_futures.markets or {}):
            for sym, market in mkt_dict.items():
                if ":" in sym and not sym.endswith(":USDT"):
                    continue
                clean_sym = sym.split(":")[0]
                if market.get("active", True) and clean_sym.endswith("/USDT"):
                    symbols_set.add(clean_sym)

        if not symbols_set and fallback_markets:
            for sym, market in fallback_markets.items():
                clean_sym = sym.split(":")[0]
                if market.get("active", True) and clean_sym.endswith("/USDT"):
                    symbols_set.add(clean_sym)

        priority = [f"{c}/USDT" for c in priority_coins if c != "USDT"]
        sorted_symbols = [s for s in priority if s in symbols_set]
        sorted_symbols.extend(sorted(s for s in symbols_set if s not in priority))
        return sorted_symbols

    def _find_market_info(
        self,
        symbol: str,
        market_mode: str = "SPOT",
        fallback_exchange: Optional[ccxt.binance] = None,
    ) -> Optional[Dict[str, Any]]:
        clean_sym = symbol.split(":")[0]
        fut_sym = f"{clean_sym}:USDT"

        if market_mode == "FUTURES":
            if self.public_futures.markets and fut_sym in self.public_futures.markets:
                return self.public_futures.market(fut_sym)
            if self.public_spot.markets and clean_sym in self.public_spot.markets:
                return self.public_spot.market(clean_sym)
        else:
            if self.public_spot.markets and clean_sym in self.public_spot.markets:
                return self.public_spot.market(clean_sym)
            if self.public_futures.markets and fut_sym in self.public_futures.markets:
                return self.public_futures.market(fut_sym)

        if fallback_exchange and fallback_exchange.markets and clean_sym in fallback_exchange.markets:
            return fallback_exchange.market(clean_sym)
        return None

    def get_market_limits(
        self,
        symbol: str,
        market_mode: str = "SPOT",
        fallback_exchange: Optional[ccxt.binance] = None,
    ) -> Dict[str, float]:
        market = self._find_market_info(symbol, market_mode=market_mode, fallback_exchange=fallback_exchange)
        if not market:
            return {"min_amount": 0.0001, "min_cost": 5.0, "contract_size": 1.0}

        limits = market.get("limits", {}) or {}
        min_amount = float((limits.get("amount", {}) or {}).get("min") or 0.0)
        min_cost = float((limits.get("cost", {}) or {}).get("min") or 5.0)
        return {"min_amount": min_amount, "min_cost": min_cost, "contract_size": 1.0}

    def format_amount(
        self,
        symbol: str,
        amount: float,
        market_mode: str = "SPOT",
        fallback_exchange: Optional[ccxt.binance] = None,
    ) -> float:
        clean_sym = symbol.split(":")[0]
        fut_sym = f"{clean_sym}:USDT"
        try:
            if market_mode == "FUTURES" and self.public_futures.markets and fut_sym in self.public_futures.markets:
                return float(self.public_futures.amount_to_precision(fut_sym, amount))
            if self.public_spot.markets and clean_sym in self.public_spot.markets:
                return float(self.public_spot.amount_to_precision(clean_sym, amount))
            if self.public_futures.markets and fut_sym in self.public_futures.markets:
                return float(self.public_futures.amount_to_precision(fut_sym, amount))
            if fallback_exchange and fallback_exchange.markets and clean_sym in fallback_exchange.markets:
                return float(fallback_exchange.amount_to_precision(clean_sym, amount))
        except Exception:
            pass
        return round(amount, 5)

    def format_price(
        self,
        symbol: str,
        price: float,
        fallback_exchange: Optional[ccxt.binance] = None,
    ) -> float:
        clean_sym = symbol.split(":")[0]
        fut_sym = f"{clean_sym}:USDT"
        try:
            if self.public_spot.markets and clean_sym in self.public_spot.markets:
                return float(self.public_spot.price_to_precision(clean_sym, price))
            if self.public_futures.markets and fut_sym in self.public_futures.markets:
                return float(self.public_futures.price_to_precision(fut_sym, price))
            if fallback_exchange and fallback_exchange.markets and clean_sym in fallback_exchange.markets:
                return float(fallback_exchange.price_to_precision(clean_sym, price))
        except Exception:
            pass

        abs_p = abs(price)
        if abs_p < 0.0001:
            return round(price, 8)
        if abs_p < 0.01:
            return round(price, 6)
        if abs_p < 1.0:
            return round(price, 5)
        if abs_p < 100.0:
            return round(price, 4)
        return round(price, 2)
