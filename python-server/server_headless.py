"""
Quant Trading Bot — 24/7 Headless Cloud / VPS & Exness MT5 Live Bridge Server.

Chạy 24/7 không mở trình duyệt (phù hợp Linux VPS / Docker / Oracle Cloud Free Tier / Windows VPS):
- Đọc cấu hình từ biến môi trường (hoặc file .env thông qua BotConfig):
    QUANT_HOST         (mặc định: 0.0.0.0)
    QUANT_PORT         (mặc định: 8080)
    QUANT_SERVER_TOKEN (khuyến nghị đặt chuỗi ngẫu nhiên mạnh khi chạy Cloud/VPS hoặc Cloudflare Tunnel)
- Hỗ trợ tắt an toàn qua SIGINT / SIGTERM: dừng toàn bộ luồng nền BackgroundWorkerManager,
  đóng HTTP server và lưu đồng bộ trạng thái vị thế (bot_state.json) trước khi thoát.
"""

import argparse
import os
import signal
import sys
import threading
from typing import Optional

from src.engine.bot_controller import API_VERSION, DashboardBotController
from src.web.action_handler import ApiActionDispatcher
from src.web.server import DashboardRequestHandler, ReusableThreadingHTTPServer
from src.web.workers import BackgroundWorkerManager


def _parse_port(raw_port: Optional[str], default: int = 8080) -> int:
    if not raw_port:
        return default
    try:
        val = int(str(raw_port).strip())
        if 1 <= val <= 65535:
            return val
    except ValueError:
        pass
    return default


def run_headless_server(host: str = "0.0.0.0", port: int = 8080) -> int:
    bind_host = str(host or "0.0.0.0").strip()
    bind_port = int(port)

    controller = DashboardBotController()
    action_dispatcher = ApiActionDispatcher(controller)
    workers = BackgroundWorkerManager(controller)

    server = ReusableThreadingHTTPServer(
        (bind_host, bind_port),
        DashboardRequestHandler,
        controller=controller,
        action_dispatcher=action_dispatcher,
    )

    stop_event = threading.Event()

    def _on_shutdown_signal(signum, _frame) -> None:
        sig_name = signal.Signals(signum).name if signum in signal.Signals._value2member_map_ else str(signum)
        controller.logger.info(f"[HEADLESS 24/7] Nhận tín hiệu {sig_name} — đang dừng máy chủ an toàn...")
        stop_event.set()

    signal.signal(signal.SIGINT, _on_shutdown_signal)
    if hasattr(signal, "SIGTERM"):
        signal.signal(signal.SIGTERM, _on_shutdown_signal)

    def _bootstrap_initial_data() -> None:
        try:
            controller.refresh_market_data(force_ohlcv=True)
        except Exception as e:
            controller.logger.warning(f"[HEADLESS 24/7] Lưu ý khi tải dữ liệu khởi tạo lần đầu: {e}")

    token_enabled = bool(os.environ.get("QUANT_SERVER_TOKEN", "").strip())

    workers.start()
    threading.Thread(
        target=_bootstrap_initial_data,
        name="headless-initial-bootstrap",
        daemon=True,
    ).start()

    http_thread = threading.Thread(
        target=server.serve_forever,
        kwargs={"poll_interval": 0.5},
        name="headless-http-server",
        daemon=True,
    )
    http_thread.start()

    controller.logger.info("=================================================================")
    controller.logger.info(
        f"QUANT BOT SERVER 24/7 (v{API_VERSION}) ĐANG CHẠY TẠI http://{bind_host}:{bind_port}"
    )
    controller.logger.info(
        f"Nền tảng đang hoạt động: {controller.active_platform} | "
        f"Môi trường: {'TESTNET/DEMO' if controller.client.is_testnet else 'MAINNET/LIVE'}"
    )
    if token_enabled:
        controller.logger.info("Bảo mật Remote API: ĐÃ BẬT (yêu cầu header X-Quant-Token hoặc Authorization: Bearer)")
    else:
        if bind_host not in ("127.0.0.1", "localhost", "::1"):
            controller.logger.warning(
                "CẢNH BÁO BẢO MẬT: QUANT_SERVER_TOKEN đang trống trong khi server lắng nghe ngoài localhost! "
                "Hãy đặt biến môi trường QUANT_SERVER_TOKEN trước khi mở cổng Internet hoặc Cloudflare Tunnel."
            )
        else:
            controller.logger.info("Bảo mật Remote API: TẮT (chỉ lắng nghe localhost nội bộ)")
    controller.logger.info("=================================================================")

    try:
        while not stop_event.is_set():
            stop_event.wait(0.5)
    except KeyboardInterrupt:
        stop_event.set()
    finally:
        controller.logger.info("[HEADLESS 24/7] Đang dừng luồng nền và đồng bộ trạng thái...")
        try:
            workers.stop()
        except Exception as e:
            controller.logger.warning(f"Lỗi khi dừng BackgroundWorkerManager: {e}")

        try:
            server.shutdown()
            server.server_close()
        except Exception as e:
            controller.logger.warning(f"Lỗi khi đóng HTTP server: {e}")

        try:
            with controller.lock:
                controller.state_repo.save(controller.state)
        except Exception as e:
            controller.logger.warning(f"Lỗi khi lưu bot_state.json lúc tắt server: {e}")

        http_thread.join(timeout=3.0)
        controller.logger.info("[HEADLESS 24/7] Đã tắt máy chủ hoàn toàn và an toàn.")

    return 0


def main() -> int:
    default_host = os.environ.get("QUANT_HOST", "0.0.0.0").strip() or "0.0.0.0"
    default_port = _parse_port(os.environ.get("QUANT_PORT"), default=8080)

    parser = argparse.ArgumentParser(
        description="Quant Trading Bot — 24/7 Headless Cloud/VPS & Exness MT5 Live Bridge Server"
    )
    parser.add_argument(
        "--host",
        type=str,
        default=default_host,
        help="Địa chỉ IP lắng nghe (mặc định đọc QUANT_HOST hoặc 0.0.0.0)",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=default_port,
        help="Cổng HTTP lắng nghe (mặc định đọc QUANT_PORT hoặc 8080)",
    )
    args = parser.parse_args()
    return run_headless_server(host=args.host, port=args.port)


if __name__ == "__main__":
    sys.exit(main())
