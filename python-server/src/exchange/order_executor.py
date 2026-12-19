import logging
import time
from typing import Any, Dict

from src.exchange.market_data import PublicMarketDataProvider
from src.exchange.wallet_api import BinanceWalletAPI


class OrderExecutionError(RuntimeError):
    """Lỗi khi sàn từ chối hoặc không thể thực thi lệnh giao dịch thực tế."""


class OrderExecutor:
    """
    Thực thi lệnh giao dịch Market cho cả SPOT và FUTURES:
    - Trên MAINNET (Tiền thật): TUYỆT ĐỐI không giả lập lệnh thành công khi sàn báo lỗi — ném OrderExecutionError.
    - Trên TESTNET:
      + FUTURES: Khớp theo giá Live chuẩn Mainnet và đánh dấu simulated=True để quyết toán PnL vào Ví Testnet.
      + SPOT: Gửi lệnh lên Spot Testnet; chỉ fallback mô phỏng theo giá Live Mainnet nếu cặp không hỗ trợ trên Testnet.
    """

    def __init__(
        self,
        account: BinanceWalletAPI,
        market_data: PublicMarketDataProvider,
        logger: logging.Logger,
    ):
        self.account = account
        self.market_data = market_data
        self.logger = logger

    def execute_order(
        self,
        symbol: str,
        side: str,
        amount: float,
        market_mode: str = "FUTURES",
        is_close: bool = False,
        live_price: float = 0.0,
        leverage: int = 5,
    ) -> Dict[str, Any]:
        clean_sym = symbol.split(":")[0]
        norm_side = side.strip().upper()
        if norm_side not in ("LONG", "SHORT"):
            raise OrderExecutionError(f"Chiều lệnh không hợp lệ: {side}")

        order_side = (
            "buy"
            if ((norm_side == "LONG" and not is_close) or (norm_side == "SHORT" and is_close))
            else "sell"
        )
        fallback_ex = self.account.exchange if self.account.is_testnet else None
        ref_price = (
            live_price
            if live_price > 0
            else self.market_data.get_current_price(clean_sym, fallback_exchange=fallback_ex)
        )
        formatted_amt = self.market_data.format_amount(
            clean_sym, amount, market_mode=market_mode, fallback_exchange=self.account.exchange
        )
        if formatted_amt <= 0:
            raise OrderExecutionError(f"Khối lượng lệnh sau khi làm tròn không hợp lệ ({amount} -> {formatted_amt}).")

        if market_mode == "SPOT":
            return self._execute_spot_order(clean_sym, order_side, formatted_amt, ref_price)

        if market_mode == "FUTURES" and not self.account.is_testnet:
            return self._execute_mainnet_futures_order(
                clean_sym, order_side, formatted_amt, ref_price, is_close=is_close, leverage=leverage
            )

        # TESTNET FUTURES: Khớp mô phỏng theo giá Live chuẩn Mainnet
        return {
            "id": f"FUT-{int(time.time() * 1000)}",
            "price": ref_price,
            "average": ref_price,
            "filled": formatted_amt,
            "side": order_side,
            "status": "closed",
            "live_ref_price": ref_price,
            "simulated": True,
        }

    def _execute_spot_order(
        self,
        clean_sym: str,
        order_side: str,
        amount: float,
        ref_price: float,
    ) -> Dict[str, Any]:
        try:
            if order_side == "buy":
                order = self.account.exchange.create_market_buy_order(clean_sym, amount)
            else:
                order = self.account.exchange.create_market_sell_order(clean_sym, amount)
            fill_price = float(order.get("average") or order.get("price") or ref_price)
            order["live_ref_price"] = fill_price if fill_price > 0 else ref_price
            order["simulated"] = False
            return order
        except Exception as e:
            if not self.account.is_testnet:
                raise OrderExecutionError(f"Sàn Binance Mainnet (SPOT) từ chối lệnh {order_side.upper()} {clean_sym}: {e}") from e
            self.logger.warning(f"Lệnh Spot Testnet báo lỗi ({e}), ghi nhận mô phỏng theo giá Live Mainnet.")
            return {
                "id": f"SPOT-SIM-{int(time.time() * 1000)}",
                "price": ref_price,
                "average": ref_price,
                "filled": amount,
                "side": order_side,
                "status": "closed",
                "live_ref_price": ref_price,
                "simulated": True,
            }

    def _execute_mainnet_futures_order(
        self,
        clean_sym: str,
        order_side: str,
        amount: float,
        ref_price: float,
        is_close: bool,
        leverage: int,
    ) -> Dict[str, Any]:
        fut_client = self.account.futures_account
        if fut_client is None:
            raise OrderExecutionError(
                "Chưa kết nối được Ví USDT-M Futures Mainnet (kiểm tra quyền Futures của API Key trong .env)!"
            )

        fut_markets = fut_client.markets or {}
        fut_sym = f"{clean_sym}:USDT" if f"{clean_sym}:USDT" in fut_markets else clean_sym
        try:
            if not is_close and leverage >= 1:
                try:
                    fut_client.set_leverage(int(leverage), fut_sym)
                except Exception as lev_err:
                    self.logger.warning(f"Không thể cài đòn bẩy x{leverage} cho {fut_sym}: {lev_err}")
            params = {"reduceOnly": True} if is_close else {}
            order = fut_client.create_order(fut_sym, "market", order_side, amount, None, params)
            fill_price = float(order.get("average") or order.get("price") or ref_price)
            order["live_ref_price"] = fill_price if fill_price > 0 else ref_price
            order["simulated"] = False
            return order
        except Exception as e:
            raise OrderExecutionError(
                f"Sàn Binance Mainnet (FUTURES) từ chối lệnh {order_side.upper()} {clean_sym}: {e}"
            ) from e
