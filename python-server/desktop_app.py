import argparse
import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser
from typing import Optional, Tuple

from src.core.config import DATA_DIR
from src.engine.bot_controller import API_VERSION, DashboardBotController
from src.web.action_handler import ApiActionDispatcher
from src.web.server import DashboardRequestHandler, ReusableThreadingHTTPServer
from src.web.workers import BackgroundWorkerManager


def _is_quant_server_alive(port: int, timeout: float = 1.2) -> bool:
    endpoints = (
        f"http://127.0.0.1:{port}/api/health",
        f"http://127.0.0.1:{port}/api/action?cmd=auth_status",
    )
    for url in endpoints:
        try:
            with urllib.request.urlopen(url, timeout=timeout) as resp:
                if resp.status != 200:
                    continue
                data = json.loads(resp.read().decode("utf-8", errors="replace"))
                if isinstance(data, dict) and data.get("api_version") == API_VERSION:
                    return True
        except Exception:
            continue
    return False


def _is_port_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.settimeout(0.25)
        try:
            if probe.connect_ex(("127.0.0.1", port)) == 0:
                return False
        except OSError:
            pass

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        excl = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
        if excl is not None:
            try:
                s.setsockopt(socket.SOL_SOCKET, excl, 1)
            except OSError:
                pass
        try:
            s.bind(("127.0.0.1", port))
            return True
        except OSError:
            return False


def _terminate_stale_quant_server_on_port(port: int) -> bool:
    """
    Nếu cổng `port` đang bị chiếm bởi một tiến trình python.exe/pythonw.exe bản cũ
    (không khớp `API_VERSION`), tự động kết thúc gọn tiến trình cũ để giải phóng cổng 8080.
    """
    if _is_port_free(port) or _is_quant_server_alive(port):
        return False

    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    my_pid = os.getpid()
    stale_pids = set()

    try:
        netstat_proc = subprocess.run(
            ["netstat", "-ano", "-p", "tcp"],
            capture_output=True,
            text=True,
            timeout=4.0,
            creationflags=creation_flags,
        )
        for raw_line in (netstat_proc.stdout or "").splitlines():
            parts = raw_line.split()
            if len(parts) < 5:
                continue
            proto = parts[0].upper()
            local_addr = parts[1]
            state = parts[3].upper()
            pid_str = parts[4]
            if proto != "TCP" or state != "LISTENING" or not pid_str.isdigit():
                continue
            if ":" not in local_addr:
                continue
            host_part, port_part = local_addr.rsplit(":", 1)
            if not port_part.isdigit() or int(port_part) != int(port):
                continue
            if host_part not in ("127.0.0.1", "0.0.0.0", "[::1]", "[::]"):
                continue
            pid_val = int(pid_str)
            if pid_val > 0 and pid_val != my_pid:
                stale_pids.add(pid_val)
    except Exception:
        return False

    if not stale_pids:
        return False

    killed_any = False
    for pid in stale_pids:
        try:
            tl_proc = subprocess.run(
                ["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"],
                capture_output=True,
                text=True,
                timeout=3.0,
                creationflags=creation_flags,
            )
            tl_out = (tl_proc.stdout or "").lower()
            if '"python.exe"' in tl_out or '"pythonw.exe"' in tl_out or "python.exe" in tl_out or "pythonw.exe" in tl_out:
                subprocess.run(
                    ["taskkill", "/PID", str(pid), "/F"],
                    capture_output=True,
                    text=True,
                    timeout=3.0,
                    creationflags=creation_flags,
                )
                killed_any = True
        except Exception:
            continue

    if not killed_any:
        return False

    deadline = time.time() + 2.5
    while time.time() < deadline:
        if _is_port_free(port):
            return True
        time.sleep(0.1)
    return _is_port_free(port)


def _pick_server_port(preferred_port: int = 8080) -> int:
    if _is_port_free(preferred_port):
        return preferred_port
    for candidate in range(preferred_port + 1, preferred_port + 25):
        if _is_port_free(candidate):
            return candidate
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _find_chromium_app_browser() -> Optional[str]:
    """Ưu tiên Google Chrome (chrome.exe) làm nền tảng hiển thị App chính; chỉ fallback sang Edge nếu máy chưa cài Chrome."""
    candidates = [
        os.path.expandvars(r"%ProgramFiles%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%LocalAppData%\Google\Chrome\Application\chrome.exe"),
        os.path.expandvars(r"%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"),
        os.path.expandvars(r"%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"),
        os.path.expandvars(r"%LocalAppData%\Microsoft\Edge\Application\msedge.exe"),
    ]
    for path in candidates:
        if path and os.path.isfile(path):
            return path
    for exe_name in ("chrome", "chromium", "msedge"):
        found = shutil.which(exe_name)
        if found:
            return found
    return None


def _launch_native_app_window(url: str) -> Optional[subprocess.Popen]:
    browser_exe = _find_chromium_app_browser()
    if not browser_exe:
        webbrowser.open(url)
        return None

    profile_dir = os.path.join(DATA_DIR, "chrome_app_profile")
    os.makedirs(profile_dir, exist_ok=True)

    args = [
        browser_exe,
        f"--app={url}",
        "--window-size=1500,920",
        f"--user-data-dir={profile_dir}",
        "--no-first-run",
        "--no-default-browser-check",
        "--disable-features=Translate",
        "--class=BinanceQuantTerminal",
    ]
    creation_flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    try:
        return subprocess.Popen(
            args,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            creationflags=creation_flags,
        )
    except Exception:
        webbrowser.open(url)
        return None


def _start_backend_server(port: int) -> Tuple[ReusableThreadingHTTPServer, BackgroundWorkerManager, DashboardBotController]:
    controller = DashboardBotController()
    action_dispatcher = ApiActionDispatcher(controller)
    workers = BackgroundWorkerManager(controller)

    server = ReusableThreadingHTTPServer(
        ("127.0.0.1", port),
        DashboardRequestHandler,
        controller=controller,
        action_dispatcher=action_dispatcher,
    )

    def _initial_bootstrap() -> None:
        try:
            controller.refresh_market_data(force_ohlcv=True)
        except Exception as e:
            controller.logger.warning(f"Khởi tạo dữ liệu lần đầu: {e}")

    threading.Thread(target=_initial_bootstrap, name="desktop-initial-bootstrap", daemon=True).start()
    workers.start()
    threading.Thread(target=server.serve_forever, name="desktop-http-server", daemon=True).start()
    return server, workers, controller


def main() -> int:
    parser = argparse.ArgumentParser(description="Binance Futures & Spot Quant Desktop App")
    parser.add_argument("--port", type=int, default=8080, help="Cổng máy chủ cục bộ (mặc định: 8080)")
    parser.add_argument("--no-window", action="store_true", help="Chỉ chạy nền máy chủ, không mở cửa sổ App")
    parser.add_argument("--verify-boot", action="store_true", help="Kiểm tra khởi động Desktop App và thoát 0")
    args = parser.parse_args()

    preferred_port = int(args.port)

    if args.verify_boot:
        if _is_quant_server_alive(preferred_port):
            print("DESKTOP_APP_BOOT_OK (EXISTING_SERVER)")
            return 0
        port = _pick_server_port(preferred_port)
        server, workers, _ctrl = _start_backend_server(port)
        try:
            deadline = time.time() + 10.0
            alive = False
            while time.time() < deadline:
                if _is_quant_server_alive(port):
                    alive = True
                    break
                time.sleep(0.2)
            if not alive:
                print("DESKTOP_APP_BOOT_FAILED", file=sys.stderr)
                return 1
            print(f"DESKTOP_APP_BOOT_OK (PORT={port})")
            return 0
        finally:
            workers.stop()
            server.shutdown()
            server.server_close()

    # Nếu máy chủ Quant đã chạy sẵn trên cổng 8080 (khớp API_VERSION) thì chỉ cần mở ngay cửa sổ App
    if _is_quant_server_alive(preferred_port):
        app_url = f"http://127.0.0.1:{preferred_port}/?desktop=1"
        if not args.no_window:
            _launch_native_app_window(app_url)
        return 0

    _terminate_stale_quant_server_on_port(preferred_port)
    port = _pick_server_port(preferred_port)
    server, workers, controller = _start_backend_server(port)
    app_url = f"http://127.0.0.1:{port}/?desktop=1"
    controller.logger.info(f"[DESKTOP APP] Đã khởi động Binance Quant Desktop App tại {app_url}")

    app_proc: Optional[subprocess.Popen] = None
    launch_ts = time.time()
    if not args.no_window:
        app_proc = _launch_native_app_window(app_url)

    try:
        if app_proc is not None:
            app_proc.wait()
            # Nếu Chrome chuyển tiếp cửa sổ sang tiến trình Chrome sẵn có (thoát < 4s),
            # giữ máy chủ chạy nền để cửa sổ Chrome App không bị mất kết nối.
            if (time.time() - launch_ts) < 4.0:
                while True:
                    time.sleep(1.0)
        else:
            while True:
                time.sleep(1.0)
    except KeyboardInterrupt:
        pass
    finally:
        workers.stop()
        server.shutdown()
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
