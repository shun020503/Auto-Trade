"""
Entry-point khởi chạy Giao diện Web Trading Terminal (Chuẩn Binance Live & Testnet Portfolio).
Chạy bằng lệnh:
    ./run.bat dashboard.py
hoặc:
    python dashboard.py
"""
from src.web.server import run_dashboard


if __name__ == "__main__":
    run_dashboard(port=8080)
