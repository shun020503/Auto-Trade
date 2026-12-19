import logging
import os
import sys
from logging.handlers import RotatingFileHandler
from typing import List


def get_logger(name: str, log_file: str) -> logging.Logger:
    """Khởi tạo Logger chuẩn xuất ra cả Console và File xoay vòng (Rotating File), an toàn khi chạy ngầm --no-window / pythonw."""
    logger = logging.getLogger(name)
    logger.setLevel(logging.INFO)

    if logger.hasHandlers():
        return logger

    os.makedirs(os.path.dirname(os.path.abspath(log_file)), exist_ok=True)

    formatter = logging.Formatter(
        fmt="%(asctime)s | %(levelname)-8s | %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )

    file_handler = RotatingFileHandler(
        log_file, maxBytes=5 * 1024 * 1024, backupCount=5, encoding="utf-8"
    )
    file_handler.setFormatter(formatter)
    logger.addHandler(file_handler)

    if sys.stderr is not None and "--no-window" not in sys.argv:
        console_handler = logging.StreamHandler()
        console_handler.setFormatter(formatter)
        logger.addHandler(console_handler)

    return logger


def read_recent_log_lines(log_file: str, lines_count: int = 50, max_bytes: int = 32768) -> List[str]:
    """Đọc nhanh N dòng cuối cùng của file log bằng seek cuối file (O(1) thay vì đọc toàn bộ file 5MB)."""
    if lines_count <= 0 or not os.path.exists(log_file):
        return []
    try:
        file_size = os.path.getsize(log_file)
        with open(log_file, "rb") as f:
            if file_size > max_bytes:
                f.seek(file_size - max_bytes)
            chunk = f.read()
        text = chunk.decode("utf-8", errors="replace")
        lines = text.splitlines()
        if file_size > max_bytes and lines:
            lines = lines[1:]
        return [line.strip() for line in lines[-lines_count:]]
    except OSError:
        return []
