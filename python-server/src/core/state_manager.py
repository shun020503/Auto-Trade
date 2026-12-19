import json
import logging
import os
import threading
from abc import ABC, abstractmethod
from typing import Any, Dict


class BaseStateRepository(ABC):
    """Giao diện trừu tượng quản lý trạng thái vị thế (Tuân thủ DIP)."""

    @abstractmethod
    def load(self) -> Dict[str, Any]:
        pass

    @abstractmethod
    def save(self, state: Dict[str, Any]) -> None:
        pass


class JsonStateRepository(BaseStateRepository):
    """Lưu và đọc trạng thái vị thế từ file JSON cục bộ bằng ghi nguyên tử (An toàn đa luồng)."""

    def __init__(self, file_path: str, logger: logging.Logger):
        self.file_path = file_path
        self.logger = logger
        self._lock = threading.Lock()
        os.makedirs(os.path.dirname(os.path.abspath(self.file_path)), exist_ok=True)

    def load(self) -> Dict[str, Any]:
        with self._lock:
            if os.path.exists(self.file_path):
                try:
                    with open(self.file_path, "r", encoding="utf-8") as f:
                        data = json.load(f)
                        if isinstance(data, dict):
                            return data
                except Exception as e:
                    self.logger.error(f"Lỗi đọc file trạng thái {self.file_path}: {e}")
            return {
                "in_position": False,
                "open_positions_count": 0,
                "positions": [],
                "last_processed_candle_ts": None,
                "last_auto_candles": {},
                "trade_history": [],
                "realized_pnl_total": 0.0,
            }

    def save(self, state: Dict[str, Any]) -> None:
        with self._lock:
            tmp_path = f"{self.file_path}.{os.getpid()}.{threading.get_ident()}.tmp"
            try:
                with open(tmp_path, "w", encoding="utf-8") as f:
                    json.dump(state, f, indent=4, ensure_ascii=False)
                os.replace(tmp_path, self.file_path)
            except Exception as e:
                self.logger.error(f"Lỗi ghi file trạng thái {self.file_path}: {e}")
                try:
                    if os.path.exists(tmp_path):
                        os.remove(tmp_path)
                except OSError:
                    pass
