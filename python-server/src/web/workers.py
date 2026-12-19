import threading
from typing import List

from src.engine.account_manager import ensure_positions_list
from src.engine.bot_controller import DashboardBotController


class BackgroundWorkerManager:
    """
    Quản lý 4 luồng nền đồng bộ dữ liệu & giao dịch tự động với tần suất an toàn giới hạn Binance API:
    1. Fast Tick Worker (1.5s): Giá live, nến, chỉ báo & kiểm tra SL/TP mọi vị thế đang mở.
    2. All Markets & Portfolio Worker (8.0s): Toàn bộ cặp trên sàn, ví & vị thế thực.
    3. Market Scanner Worker (60.0s + exponential backoff khi lỗi): Quét xếp hạng hợp lưu 7 lớp toàn thị trường
       và kích hoạt Auto-Trading ngay sau khi có kết quả quét mới.
    4. Auto-Trading Worker (15.0s): Kiểm tra nhẹ định kỳ khi Auto Bot đang BẬT và còn slot trống (< max_auto_positions)
       để tự động bổ sung vị thế tốt nhất ngay sau khi 1 lệnh chạm SL/TP.
    """

    def __init__(self, controller: DashboardBotController):
        self.controller = controller
        self._stop_event = threading.Event()
        self._threads: List[threading.Thread] = []

    def start(self) -> None:
        if self._threads:
            return
        specs = [
            ("fast-tick-worker", self._fast_tick_loop),
            ("all-markets-worker", self._all_markets_loop),
            ("market-scanner-worker", self._scanner_loop),
            ("auto-trading-worker", self._auto_trading_loop),
        ]
        for name, target in specs:
            thread = threading.Thread(target=target, name=name, daemon=True)
            thread.start()
            self._threads.append(thread)

    def stop(self) -> None:
        self._stop_event.set()

    def _fast_tick_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                self.controller.refresh_fast_tick(force_ohlcv=False)
            except Exception as e:
                self.controller.logger.error(f"Lỗi cập nhật nhịp giá nhanh: {e}")
            self._stop_event.wait(1.5)

    def _all_markets_loop(self) -> None:
        while not self._stop_event.is_set():
            try:
                self.controller.refresh_all_markets_and_portfolio()
            except Exception as e:
                self.controller.logger.error(f"Lỗi cập nhật bảng giá toàn sàn: {e}")
            self._stop_event.wait(8.0)

    def _scanner_loop(self) -> None:
        base_interval = 60.0
        backoff = base_interval
        while not self._stop_event.is_set():
            try:
                results = self.controller.run_market_scan()
                if results and self.controller.auto_trading:
                    self.controller.run_auto_trading_cycle(scanner_results=results)
                backoff = base_interval if results else min(240.0, backoff * 2.0)
            except Exception as e:
                self.controller.logger.warning(f"Lỗi quét radar tín hiệu định kỳ: {e}")
                backoff = min(240.0, backoff * 2.0)
            self._stop_event.wait(backoff)

    def _auto_trading_loop(self) -> None:
        interval = max(3.0, float(self.controller.config.auto_eval_interval_seconds))
        while not self._stop_event.is_set():
            self._stop_event.wait(interval)
            if self._stop_event.is_set():
                break
            try:
                if not self.controller.auto_trading:
                    continue
                with self.controller.lock:
                    open_count = len(ensure_positions_list(self.controller.state))
                    has_scan = bool(self.controller.scanner_results)
                if open_count >= int(self.controller.config.max_auto_positions):
                    continue
                if not has_scan:
                    self.controller.run_market_scan()
                if self.controller.auto_trading:
                    self.controller.run_auto_trading_cycle()
            except Exception as e:
                self.controller.logger.warning(f"Lỗi chu kỳ Auto-Trading định kỳ: {e}")
