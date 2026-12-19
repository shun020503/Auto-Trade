import base64
import copy
import ctypes
import getpass
import hashlib
import json
import os
import platform
import re
import threading
import time
from typing import Any, Dict, List, Optional, Tuple

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
DATA_DIR = os.path.join(ROOT_DIR, "data")
DEFAULT_VAULT_PATH = os.path.join(DATA_DIR, "credentials_vault.json")
os.makedirs(DATA_DIR, exist_ok=True)

SUPPORTED_PLATFORMS = ("BINANCE", "MT5", "BYBIT", "OKX", "BITGET")

_VAULT_LOCK = threading.RLock()
_AUTH_STATUS_CACHE: Dict[Tuple[Any, ...], Dict[str, Any]] = {}
_KEY_VAL_PATTERN = r"""['"]?([A-Za-z0-9_\-]+)['"]?"""
_CRYPTPROTECT_UI_FORBIDDEN = 0x01


if os.name == "nt":
    try:
        import ctypes.wintypes as _wintypes
    except (ImportError, ValueError, AttributeError):  # pragma: no cover
        _wintypes = None
else:
    _wintypes = None

if _wintypes is not None:
    class _DATA_BLOB(ctypes.Structure):
        _fields_ = [
            ("cbData", _wintypes.DWORD),
            ("pbData", ctypes.POINTER(ctypes.c_char)),
        ]
else:
    _DATA_BLOB = None  # type: ignore[assignment]


def normalize_platform_id(platform_name: Optional[str]) -> str:
    norm = str(platform_name or "BINANCE").strip().upper()
    if not norm:
        return "BINANCE"
    if norm not in SUPPORTED_PLATFORMS:
        raise ValueError(f"Nền tảng không hỗ trợ: {platform_name} (Hỗ trợ: {', '.join(SUPPORTED_PLATFORMS)})")
    return norm


def is_valid_api_credential(value: str) -> bool:
    v = str(value or "").strip()
    if not v or len(v) < 6:
        return False
    lower = v.lower()
    if "dan_api_key" in lower or "your_api_key" in lower or "paste_" in lower:
        return False
    return True


def mask_api_key(key: str) -> str:
    """Che dấu khóa API an toàn trước khi trả về Giao diện (ví dụ: B5dG••••8zQ1)."""
    k = str(key or "").strip()
    if not is_valid_api_credential(k):
        return ""
    if len(k) <= 8:
        return f"{k[:2]}••••{k[-2:]}"
    return f"{k[:4]}••••{k[-4:]}"


def _machine_secret_key() -> bytes:
    seed = f"AGY-QUANT-VAULT::{platform.node()}::{getpass.getuser()}::{ROOT_DIR}"
    return hashlib.sha256(seed.encode("utf-8")).digest()


def encrypt_secret(plaintext: str) -> str:
    """Mã hóa chuỗi bí mật bằng Windows DPAPI (CryptProtectData) gắn chặt với User Windows hiện tại."""
    text = str(plaintext or "").strip()
    if not text:
        return ""
    raw_bytes = text.encode("utf-8")

    if os.name == "nt" and _DATA_BLOB is not None and hasattr(ctypes, "windll"):
        try:
            buf = ctypes.create_string_buffer(raw_bytes, len(raw_bytes))
            blob_in = _DATA_BLOB(len(raw_bytes), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
            blob_out = _DATA_BLOB()
            ok = ctypes.windll.crypt32.CryptProtectData(
                ctypes.byref(blob_in),
                None,
                None,
                None,
                None,
                _CRYPTPROTECT_UI_FORBIDDEN,
                ctypes.byref(blob_out),
            )
            if ok and blob_out.pbData:
                try:
                    enc_bytes = ctypes.string_at(blob_out.pbData, blob_out.cbData)
                finally:
                    ctypes.windll.kernel32.LocalFree(blob_out.pbData)
                return "dpapi:" + base64.b64encode(enc_bytes).decode("ascii")
        except Exception:
            pass

    key = _machine_secret_key()
    xored = bytes(b ^ key[i % len(key)] for i, b in enumerate(raw_bytes))
    return "obf:" + base64.b64encode(xored).decode("ascii")


def decrypt_secret(ciphertext: str) -> str:
    """Giải mã chuỗi bí mật từ Vault (DPAPI hoặc machine-bound fallback)."""
    token = str(ciphertext or "").strip()
    if not token:
        return ""

    if token.startswith("dpapi:"):
        b64_part = token[len("dpapi:"):]
        if os.name == "nt" and _DATA_BLOB is not None and hasattr(ctypes, "windll"):
            try:
                enc_bytes = base64.b64decode(b64_part.encode("ascii"))
                buf = ctypes.create_string_buffer(enc_bytes, len(enc_bytes))
                blob_in = _DATA_BLOB(len(enc_bytes), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
                blob_out = _DATA_BLOB()
                ok = ctypes.windll.crypt32.CryptUnprotectData(
                    ctypes.byref(blob_in),
                    None,
                    None,
                    None,
                    None,
                    _CRYPTPROTECT_UI_FORBIDDEN,
                    ctypes.byref(blob_out),
                )
                if ok and blob_out.pbData:
                    try:
                        dec_bytes = ctypes.string_at(blob_out.pbData, blob_out.cbData)
                    finally:
                        ctypes.windll.kernel32.LocalFree(blob_out.pbData)
                    return dec_bytes.decode("utf-8")
            except Exception:
                return ""
        return ""

    if token.startswith("obf:"):
        b64_part = token[len("obf:"):]
        try:
            xored = base64.b64decode(b64_part.encode("ascii"))
            key = _machine_secret_key()
            raw_bytes = bytes(b ^ key[i % len(key)] for i, b in enumerate(xored))
            return raw_bytes.decode("utf-8")
        except Exception:
            return ""

    return ""


def _read_raw_vault(vault_path: Optional[str] = None) -> Dict[str, Any]:
    path = vault_path or DEFAULT_VAULT_PATH
    with _VAULT_LOCK:
        if not os.path.isfile(path):
            return {}
        try:
            with open(path, "r", encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except (OSError, json.JSONDecodeError):
            return {}


def _safe_mtime_ns(file_path: str) -> int:
    if not file_path:
        return -1
    try:
        return int(os.stat(file_path).st_mtime_ns)
    except OSError:
        return -1


def _write_raw_vault(data: Dict[str, Any], vault_path: Optional[str] = None) -> None:
    path = vault_path or DEFAULT_VAULT_PATH
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    tmp_path = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
    with _VAULT_LOCK:
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2, ensure_ascii=False)
        os.replace(tmp_path, path)
        _AUTH_STATUS_CACHE.clear()


def load_env_fallback(env_path: str) -> Dict[str, str]:
    """
    Đọc thông tin API dự phòng (Read-Only Fallback) từ file .env nếu người dùng chưa lưu khóa trong Vault.
    Tuyệt đối không sửa đổi file .env.
    """
    testnet_key = os.getenv("TESTNET_API_KEY", "").strip()
    testnet_secret = os.getenv("TESTNET_API_SECRET", "").strip()
    mainnet_key = os.getenv("MAINNET_API_KEY", "").strip()
    mainnet_secret = os.getenv("MAINNET_API_SECRET", "").strip()
    active_key = os.getenv("BINANCE_API_KEY", "").strip()
    active_secret = os.getenv("BINANCE_API_SECRET", "").strip()
    use_testnet_str = os.getenv("USE_TESTNET", "True").strip().lower()

    if env_path and os.path.exists(env_path):
        try:
            with open(env_path, "r", encoding="utf-8") as f:
                lines = f.readlines()

            current_section = "unknown"
            found_pairs: List[Dict[str, str]] = []
            pending_key: Optional[str] = None
            pending_section = "unknown"

            for raw_line in lines:
                line = raw_line.strip()
                if not line:
                    continue
                lower_line = line.lower()

                if line.startswith("#") and ("=" not in line):
                    if "testnet" in lower_line:
                        current_section = "testnet"
                    elif "real" in lower_line or "mainnet" in lower_line:
                        current_section = "mainnet"
                    continue

                m_use = re.match(rf"^USE_TESTNET\s*=\s*{_KEY_VAL_PATTERN}", line, re.IGNORECASE)
                if m_use:
                    use_testnet_str = m_use.group(1).strip().lower()
                    continue

                for pattern, target in (
                    (rf"^#?\s*TESTNET_API_KEY\s*=\s*{_KEY_VAL_PATTERN}", "tk"),
                    (rf"^#?\s*TESTNET_API_SECRET\s*=\s*{_KEY_VAL_PATTERN}", "ts"),
                    (rf"^#?\s*MAINNET_API_KEY\s*=\s*{_KEY_VAL_PATTERN}", "mk"),
                    (rf"^#?\s*MAINNET_API_SECRET\s*=\s*{_KEY_VAL_PATTERN}", "ms"),
                ):
                    m_exp = re.match(pattern, line)
                    if m_exp:
                        val = m_exp.group(1).strip()
                        if target == "tk":
                            testnet_key = val
                        elif target == "ts":
                            testnet_secret = val
                        elif target == "mk":
                            mainnet_key = val
                        else:
                            mainnet_secret = val
                        break
                else:
                    m_key = re.match(rf"^#?\s*BINANCE_API_KEY\s*=\s*{_KEY_VAL_PATTERN}", line)
                    if m_key:
                        pending_key = m_key.group(1).strip()
                        pending_section = current_section
                        continue
                    m_sec = re.match(rf"^#?\s*BINANCE_API_SECRET\s*=\s*{_KEY_VAL_PATTERN}", line)
                    if m_sec and pending_key:
                        found_pairs.append({
                            "key": pending_key,
                            "secret": m_sec.group(1).strip(),
                            "section": pending_section,
                        })
                        pending_key = None

            for pair in found_pairs:
                if pair["section"] == "testnet" and not testnet_key:
                    testnet_key, testnet_secret = pair["key"], pair["secret"]
                elif pair["section"] == "mainnet" and not mainnet_key:
                    mainnet_key, mainnet_secret = pair["key"], pair["secret"]

            if len(found_pairs) >= 2:
                if not testnet_key:
                    testnet_key, testnet_secret = found_pairs[0]["key"], found_pairs[0]["secret"]
                if not mainnet_key:
                    mainnet_key, mainnet_secret = found_pairs[1]["key"], found_pairs[1]["secret"]
            elif len(found_pairs) == 1:
                if not testnet_key:
                    testnet_key, testnet_secret = found_pairs[0]["key"], found_pairs[0]["secret"]
                if not mainnet_key:
                    mainnet_key, mainnet_secret = found_pairs[0]["key"], found_pairs[0]["secret"]
        except OSError:
            pass

    if not testnet_key:
        testnet_key, testnet_secret = active_key, active_secret
    if not mainnet_key:
        mainnet_key, mainnet_secret = active_key, active_secret

    return {
        "testnet_api_key": testnet_key,
        "testnet_api_secret": testnet_secret,
        "mainnet_api_key": mainnet_key,
        "mainnet_api_secret": mainnet_secret,
        "use_testnet": "true" if use_testnet_str in ("true", "1", "yes") else "false",
    }


def get_merged_credentials(
    env_path: str,
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """
    Hợp nhất khóa API Binance từ Credential Vault (ưu tiên số 1, mã hóa DPAPI) và file .env (dự phòng số 2).
    """
    with _VAULT_LOCK:
        env_creds = load_env_fallback(env_path)
        vault = _read_raw_vault(vault_path=vault_path)

        tk = env_creds.get("testnet_api_key", "")
        ts = env_creds.get("testnet_api_secret", "")
        testnet_source = "env" if (is_valid_api_credential(tk) and is_valid_api_credential(ts)) else "none"

        mk = env_creds.get("mainnet_api_key", "")
        ms = env_creds.get("mainnet_api_secret", "")
        mainnet_source = "env" if (is_valid_api_credential(mk) and is_valid_api_credential(ms)) else "none"

        platforms_map = vault.get("platforms", {}) if isinstance(vault.get("platforms"), dict) else {}
        bin_plat = platforms_map.get("BINANCE", {}) if isinstance(platforms_map.get("BINANCE"), dict) else {}

        v_test = vault.get("testnet") if isinstance(vault.get("testnet"), dict) else bin_plat.get("testnet")
        if isinstance(v_test, dict):
            dec_tk = decrypt_secret(str(v_test.get("api_key", "")))
            dec_ts = decrypt_secret(str(v_test.get("api_secret", "")))
            if is_valid_api_credential(dec_tk) and is_valid_api_credential(dec_ts):
                tk, ts = dec_tk, dec_ts
                testnet_source = "vault"

        v_main = vault.get("mainnet") if isinstance(vault.get("mainnet"), dict) else bin_plat.get("mainnet")
        if isinstance(v_main, dict):
            dec_mk = decrypt_secret(str(v_main.get("api_key", "")))
            dec_ms = decrypt_secret(str(v_main.get("api_secret", "")))
            if is_valid_api_credential(dec_mk) and is_valid_api_credential(dec_ms):
                mk, ms = dec_mk, dec_ms
                mainnet_source = "vault"

        last_env = str(vault.get("last_selected_env", "")).strip().upper()
        if last_env == "TESTNET":
            use_testnet_str = "true"
        elif last_env == "MAINNET":
            use_testnet_str = "false"
        else:
            use_testnet_str = env_creds.get("use_testnet", "true")

        show_onboarding = bool(vault.get("show_onboarding_on_startup", True))
        active_platform = str(vault.get("active_platform", "BINANCE") or "BINANCE").strip().upper()
        if active_platform not in SUPPORTED_PLATFORMS:
            active_platform = "BINANCE"

        return {
            "testnet_api_key": tk if testnet_source != "none" else "",
            "testnet_api_secret": ts if testnet_source != "none" else "",
            "mainnet_api_key": mk if mainnet_source != "none" else "",
            "mainnet_api_secret": ms if mainnet_source != "none" else "",
            "testnet_source": testnet_source,
            "mainnet_source": mainnet_source,
            "use_testnet": use_testnet_str,
            "active_platform": active_platform,
            "show_onboarding_on_startup": show_onboarding,
        }


def get_platform_credentials(
    platform: str,
    is_testnet: bool,
    env_path: str = "",
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """
    Lấy thông tin đăng nhập đã giải mã cho nền tảng bất kỳ (BINANCE, MT5, BYBIT, OKX, BITGET).
    """
    norm_plat = normalize_platform_id(platform)
    slot = "testnet" if is_testnet else "mainnet"
    env_code = "TESTNET" if is_testnet else "MAINNET"

    with _VAULT_LOCK:
        vault = _read_raw_vault(vault_path=vault_path)
        platforms_map = vault.get("platforms", {}) if isinstance(vault.get("platforms"), dict) else {}
        plat_dict = platforms_map.get(norm_plat, {}) if isinstance(platforms_map.get(norm_plat), dict) else {}
        entry = plat_dict.get(slot, {}) if isinstance(plat_dict.get(slot), dict) else {}

        if norm_plat == "BINANCE":
            merged = get_merged_credentials(env_path, vault_path=vault_path)
            if is_testnet:
                ak = str(merged.get("testnet_api_key", "") or "")
                asec = str(merged.get("testnet_api_secret", "") or "")
                src = str(merged.get("testnet_source", "none"))
            else:
                ak = str(merged.get("mainnet_api_key", "") or "")
                asec = str(merged.get("mainnet_api_secret", "") or "")
                src = str(merged.get("mainnet_source", "none"))
            configured = bool(is_valid_api_credential(ak) and is_valid_api_credential(asec))
            return {
                "platform": "BINANCE",
                "env": env_code,
                "is_testnet": bool(is_testnet),
                "api_key": ak if configured else "",
                "api_secret": asec if configured else "",
                "passphrase": "",
                "configured": configured,
                "masked_key": mask_api_key(ak),
                "source": src if configured else "none",
            }

        if norm_plat == "MT5":
            login = str(entry.get("login", "") or "").strip()
            password = decrypt_secret(str(entry.get("password", "") or ""))
            server = str(entry.get("server", "") or "").strip()
            terminal_path = str(entry.get("terminal_path", "") or "").strip()
            has_explicit_login = bool(login and login.upper() != "AUTO_ATTACH")
            auto_attach = bool(entry.get("auto_attach", not has_explicit_login))
            has_vault_entry = bool(entry)

            configured = bool(
                (has_explicit_login and password and server)
                or (has_vault_entry and auto_attach)
            )
            if has_explicit_login:
                masked = f"MT5#{login}@{server or 'Server'}"
            elif has_vault_entry and auto_attach:
                masked = "MT5-AUTO-ATTACH"
            else:
                masked = ""

            return {
                "platform": "MT5",
                "env": env_code,
                "is_testnet": bool(is_testnet),
                "login": login if has_explicit_login else ("AUTO_ATTACH" if auto_attach else ""),
                "password": password,
                "server": server,
                "terminal_path": terminal_path,
                "auto_attach": auto_attach,
                "configured": configured,
                "masked_key": masked,
                "source": "vault" if configured else "none",
            }

        # BYBIT, OKX, BITGET
        dec_key = decrypt_secret(str(entry.get("api_key", "") or ""))
        dec_secret = decrypt_secret(str(entry.get("api_secret", "") or ""))
        dec_pass = decrypt_secret(str(entry.get("passphrase", "") or ""))
        source = "vault"

        if not (is_valid_api_credential(dec_key) and is_valid_api_credential(dec_secret)):
            env_prefix = f"{norm_plat}_{env_code}"
            env_k = os.getenv(f"{env_prefix}_API_KEY", "").strip()
            env_s = os.getenv(f"{env_prefix}_API_SECRET", "").strip()
            env_p = os.getenv(f"{env_prefix}_PASSPHRASE", "").strip()
            if is_valid_api_credential(env_k) and is_valid_api_credential(env_s):
                dec_key, dec_secret, dec_pass = env_k, env_s, env_p
                source = "env"
            else:
                dec_key, dec_secret, dec_pass = "", "", ""
                source = "none"

        configured = bool(is_valid_api_credential(dec_key) and is_valid_api_credential(dec_secret))
        return {
            "platform": norm_plat,
            "env": env_code,
            "is_testnet": bool(is_testnet),
            "api_key": dec_key if configured else "",
            "api_secret": dec_secret if configured else "",
            "passphrase": dec_pass if configured else "",
            "configured": configured,
            "masked_key": mask_api_key(dec_key),
            "source": source if configured else "none",
        }


def save_platform_credentials(
    platform: str,
    target_env: str,
    creds: Dict[str, Any],
    set_active: bool = True,
    show_onboarding_on_startup: Optional[bool] = None,
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """
    Mã hóa DPAPI và lưu cấu hình đăng nhập cho đa nền tảng (BINANCE, MT5, BYBIT, OKX, BITGET).
    """
    norm_plat = normalize_platform_id(platform)
    norm_env = str(target_env or "TESTNET").strip().upper()
    if norm_env not in ("TESTNET", "MAINNET"):
        raise ValueError(f"Môi trường không hợp lệ: {target_env}")
    slot = "testnet" if norm_env == "TESTNET" else "mainnet"
    creds = creds or {}

    with _VAULT_LOCK:
        vault = _read_raw_vault(vault_path=vault_path)
        vault["version"] = 2
        platforms_map = vault.get("platforms")
        if not isinstance(platforms_map, dict):
            platforms_map = {}
            vault["platforms"] = platforms_map
        plat_dict = platforms_map.get(norm_plat)
        if not isinstance(plat_dict, dict):
            plat_dict = {}
            platforms_map[norm_plat] = plat_dict

        now_str = time.strftime("%Y-%m-%d %H:%M:%S")

        if norm_plat == "MT5":
            existing = plat_dict.get(slot, {}) if isinstance(plat_dict.get(slot), dict) else {}
            raw_login = str(creds.get("login", existing.get("login", "")) or "").strip()
            raw_password = str(creds.get("password", "") or "").strip()
            raw_server = str(creds.get("server", existing.get("server", "")) or "").strip()
            raw_path = str(creds.get("terminal_path", existing.get("terminal_path", "")) or "").strip()
            has_explicit_login = bool(raw_login and raw_login.upper() != "AUTO_ATTACH")
            if "auto_attach" in creds and creds.get("auto_attach") is not None:
                auto_attach = bool(creds.get("auto_attach"))
            else:
                auto_attach = not has_explicit_login

            enc_password = (
                encrypt_secret(raw_password)
                if raw_password
                else str(existing.get("password", "") or "")
            )
            plat_dict[slot] = {
                "login": raw_login if has_explicit_login else "AUTO_ATTACH",
                "password": enc_password,
                "server": raw_server,
                "terminal_path": raw_path,
                "auto_attach": auto_attach,
                "updated_at": now_str,
            }
        else:
            clean_key = str(creds.get("api_key", "") or "").strip()
            clean_secret = str(creds.get("api_secret", "") or "").strip()
            clean_pass = str(creds.get("passphrase", "") or "").strip()
            if clean_key and clean_secret:
                slot_payload = {
                    "api_key": encrypt_secret(clean_key),
                    "api_secret": encrypt_secret(clean_secret),
                    "passphrase": encrypt_secret(clean_pass) if clean_pass else "",
                    "updated_at": now_str,
                }
                plat_dict[slot] = slot_payload
                if norm_plat == "BINANCE":
                    vault[slot] = {
                        "api_key": slot_payload["api_key"],
                        "api_secret": slot_payload["api_secret"],
                        "updated_at": now_str,
                    }

        if set_active:
            vault["active_platform"] = norm_plat
            vault["last_selected_env"] = norm_env

        if show_onboarding_on_startup is not None:
            vault["show_onboarding_on_startup"] = bool(show_onboarding_on_startup)
        elif "show_onboarding_on_startup" not in vault:
            vault["show_onboarding_on_startup"] = True

        _write_raw_vault(vault, vault_path=vault_path)
        return vault


def clear_platform_credentials(
    platform: str,
    target_env: str,
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Xóa khóa API/thông tin đăng nhập đã lưu trong Vault của nền tảng & môi trường chỉ định."""
    norm_plat = normalize_platform_id(platform)
    norm_env = str(target_env or "TESTNET").strip().upper()
    if norm_env not in ("TESTNET", "MAINNET"):
        raise ValueError(f"Môi trường không hợp lệ: {target_env}")
    slot = "testnet" if norm_env == "TESTNET" else "mainnet"

    with _VAULT_LOCK:
        vault = _read_raw_vault(vault_path=vault_path)
        if norm_plat == "BINANCE":
            vault.pop(slot, None)
        platforms_map = vault.get("platforms")
        if isinstance(platforms_map, dict) and isinstance(platforms_map.get(norm_plat), dict):
            platforms_map[norm_plat].pop(slot, None)
        _write_raw_vault(vault, vault_path=vault_path)
        return vault


def save_vault_credentials(
    target_env: str,
    api_key: str = "",
    api_secret: str = "",
    set_active_env: bool = True,
    show_onboarding_on_startup: Optional[bool] = None,
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Mã hóa DPAPI và lưu cặp API Key & Secret Binance vào data/credentials_vault.json (Tương thích ngược)."""
    return save_platform_credentials(
        platform="BINANCE",
        target_env=target_env,
        creds={"api_key": api_key, "api_secret": api_secret},
        set_active=set_active_env,
        show_onboarding_on_startup=show_onboarding_on_startup,
        vault_path=vault_path,
    )


def clear_vault_credentials(
    target_env: str,
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Xóa khóa API Binance đã lưu trong Vault của môi trường chỉ định (Tương thích ngược)."""
    return clear_platform_credentials("BINANCE", target_env, vault_path=vault_path)


def set_onboarding_preference(
    show_on_startup: bool,
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """Cập nhật tùy chọn hiển thị bảng Chọn Ví & Cấu hình API khi khởi động App."""
    with _VAULT_LOCK:
        vault = _read_raw_vault(vault_path=vault_path)
        vault["version"] = max(int(vault.get("version", 1) or 1), 1)
        vault["show_onboarding_on_startup"] = bool(show_on_startup)
        _write_raw_vault(vault, vault_path=vault_path)
        return vault


def get_public_auth_status(
    env_path: str,
    active_is_testnet: Optional[bool] = None,
    active_platform: str = "BINANCE",
    vault_path: Optional[str] = None,
) -> Dict[str, Any]:
    """
    Trả về trạng thái cấu hình API đa nền tảng an toàn 100% cho Giao diện Web/Desktop:
    Tuyệt đối KHÔNG bao giờ chứa raw api_key, api_secret hoặc password.
    """
    if (
        vault_path is None
        and active_platform
        and active_platform.strip().upper() not in SUPPORTED_PLATFORMS
        and (os.sep in active_platform or "/" in active_platform or active_platform.endswith(".json"))
    ):
        vault_path = active_platform
        active_platform = "BINANCE"

    eff_vault_path = vault_path or DEFAULT_VAULT_PATH
    cache_key = (
        os.path.abspath(env_path) if env_path else "",
        os.path.abspath(eff_vault_path),
        _safe_mtime_ns(env_path),
        _safe_mtime_ns(eff_vault_path),
        active_is_testnet,
        str(active_platform or "").strip().upper(),
    )
    with _VAULT_LOCK:
        cached_payload = _AUTH_STATUS_CACHE.get(cache_key)
        if cached_payload is not None:
            return copy.deepcopy(cached_payload)

    merged = get_merged_credentials(env_path, vault_path=vault_path)
    if active_is_testnet is None:
        is_test = merged.get("use_testnet", "true") == "true"
    else:
        is_test = bool(active_is_testnet)

    raw_active_plat = str(active_platform or merged.get("active_platform", "BINANCE") or "BINANCE").strip().upper()
    norm_active_plat = raw_active_plat if raw_active_plat in SUPPORTED_PLATFORMS else "BINANCE"

    platforms_status: Dict[str, Dict[str, Any]] = {}
    for plat in SUPPORTED_PLATFORMS:
        t_cred = get_platform_credentials(plat, is_testnet=True, env_path=env_path, vault_path=vault_path)
        m_cred = get_platform_credentials(plat, is_testnet=False, env_path=env_path, vault_path=vault_path)
        if plat == "MT5":
            platforms_status[plat] = {
                "testnet": {
                    "configured": bool(t_cred.get("configured", False)),
                    "masked_key": str(t_cred.get("masked_key", "")),
                    "server": str(t_cred.get("server", "")),
                    "login": str(t_cred.get("login", "")),
                    "terminal_path": str(t_cred.get("terminal_path", "")),
                    "auto_attach": bool(t_cred.get("auto_attach", True)),
                    "source": str(t_cred.get("source", "none")),
                },
                "mainnet": {
                    "configured": bool(m_cred.get("configured", False)),
                    "masked_key": str(m_cred.get("masked_key", "")),
                    "server": str(m_cred.get("server", "")),
                    "login": str(m_cred.get("login", "")),
                    "terminal_path": str(m_cred.get("terminal_path", "")),
                    "auto_attach": bool(m_cred.get("auto_attach", True)),
                    "source": str(m_cred.get("source", "none")),
                },
            }
        else:
            platforms_status[plat] = {
                "testnet": {
                    "configured": bool(t_cred.get("configured", False)),
                    "masked_key": str(t_cred.get("masked_key", "")),
                    "has_passphrase": bool(t_cred.get("passphrase", "")),
                    "source": str(t_cred.get("source", "none")),
                },
                "mainnet": {
                    "configured": bool(m_cred.get("configured", False)),
                    "masked_key": str(m_cred.get("masked_key", "")),
                    "has_passphrase": bool(m_cred.get("passphrase", "")),
                    "source": str(m_cred.get("source", "none")),
                },
            }

    active_plat_status = platforms_status.get(norm_active_plat, platforms_status["BINANCE"])
    result = {
        "active_env": "TESTNET" if is_test else "MAINNET",
        "active_platform": norm_active_plat,
        "supported_platforms": list(SUPPORTED_PLATFORMS),
        "show_onboarding_on_startup": bool(merged.get("show_onboarding_on_startup", True)),
        "testnet": dict(active_plat_status["testnet"]),
        "mainnet": dict(active_plat_status["mainnet"]),
        "platforms": platforms_status,
    }
    with _VAULT_LOCK:
        if len(_AUTH_STATUS_CACHE) > 16:
            _AUTH_STATUS_CACHE.clear()
        _AUTH_STATUS_CACHE[cache_key] = copy.deepcopy(result)
    return result
