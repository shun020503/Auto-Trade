import math
import time
from typing import Any, Dict, List, Optional


MT5_DEFAULT_SYMBOLS: List[str] = [
    # Metals & Commodities
    "XAU/USD",
    "XAG/USD",
    "WTI/USD",
    # Major Forex
    "EUR/USD",
    "GBP/USD",
    "USD/JPY",
    "AUD/USD",
    "USD/CAD",
    "USD/CHF",
    "NZD/USD",
    "EUR/JPY",
    "GBP/JPY",
    # US Indices
    "US30",
    "NAS100",
    "SPX500",
    # Crypto CFDs
    "BTC/USD",
    "ETH/USD",
    "BNB/USD",
    "SOL/USD",
]

MT5_CONTRACT_SPECS: Dict[str, Dict[str, Any]] = {
    "XAU/USD": {
        "category": "METALS",
        "display_name": "Vàng Spot (Gold / USD)",
        "contract_size": 100.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.1,
        "default_price": 2918.50,
        "volatility_pct": 0.0042,
        "binance_proxy_symbol": "PAXG/USDT",
        "tv_symbol": "OANDA:XAUUSD",
        "broker_aliases": ["XAUUSD", "GOLD", "XAUUSDm", "XAUUSDc", "XAUUSD.pro", "XAUUSD.raw", "GOLDm"],
    },
    "XAG/USD": {
        "category": "METALS",
        "display_name": "Bạc Spot (Silver / USD)",
        "contract_size": 5000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 3,
        "pip_size": 0.01,
        "default_price": 32.450,
        "volatility_pct": 0.0055,
        "binance_proxy_symbol": None,
        "tv_symbol": "OANDA:XAGUSD",
        "broker_aliases": ["XAGUSD", "SILVER", "XAGUSDm", "XAGUSDc", "XAGUSD.pro", "SILVERm"],
    },
    "WTI/USD": {
        "category": "COMMODITIES",
        "display_name": "Dầu Thô Mỹ (WTI Crude Oil)",
        "contract_size": 1000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.01,
        "default_price": 69.85,
        "volatility_pct": 0.0065,
        "binance_proxy_symbol": None,
        "tv_symbol": "TVC:USOIL",
        "broker_aliases": ["WTIUSD", "USOIL", "XTIUSD", "USOILm", "USOILc", "XTIUSDm", "CL", "WTI"],
    },
    "EUR/USD": {
        "category": "FOREX",
        "display_name": "Euro / US Dollar",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 5,
        "pip_size": 0.0001,
        "default_price": 1.08420,
        "volatility_pct": 0.0018,
        "binance_proxy_symbol": "EUR/USDT",
        "tv_symbol": "FX:EURUSD",
        "broker_aliases": ["EURUSD", "EURUSDm", "EURUSDc", "EURUSD.pro", "EURUSD.raw"],
    },
    "GBP/USD": {
        "category": "FOREX",
        "display_name": "Bảng Anh / US Dollar",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 5,
        "pip_size": 0.0001,
        "default_price": 1.29350,
        "volatility_pct": 0.0021,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:GBPUSD",
        "broker_aliases": ["GBPUSD", "GBPUSDm", "GBPUSDc", "GBPUSD.pro", "GBPUSD.raw"],
    },
    "USD/JPY": {
        "category": "FOREX",
        "display_name": "US Dollar / Yên Nhật",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 3,
        "pip_size": 0.01,
        "default_price": 149.420,
        "volatility_pct": 0.0024,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:USDJPY",
        "broker_aliases": ["USDJPY", "USDJPYm", "USDJPYc", "USDJPY.pro", "USDJPY.raw"],
    },
    "AUD/USD": {
        "category": "FOREX",
        "display_name": "Đô la Úc / US Dollar",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 5,
        "pip_size": 0.0001,
        "default_price": 0.63180,
        "volatility_pct": 0.0022,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:AUDUSD",
        "broker_aliases": ["AUDUSD", "AUDUSDm", "AUDUSDc", "AUDUSD.pro"],
    },
    "USD/CAD": {
        "category": "FOREX",
        "display_name": "US Dollar / Đô la Canada",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 5,
        "pip_size": 0.0001,
        "default_price": 1.43450,
        "volatility_pct": 0.0019,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:USDCAD",
        "broker_aliases": ["USDCAD", "USDCADm", "USDCADc", "USDCAD.pro"],
    },
    "USD/CHF": {
        "category": "FOREX",
        "display_name": "US Dollar / Franc Thụy Sĩ",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 5,
        "pip_size": 0.0001,
        "default_price": 0.88190,
        "volatility_pct": 0.0018,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:USDCHF",
        "broker_aliases": ["USDCHF", "USDCHFm", "USDCHFc", "USDCHF.pro"],
    },
    "NZD/USD": {
        "category": "FOREX",
        "display_name": "Đô la New Zealand / US Dollar",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 5,
        "pip_size": 0.0001,
        "default_price": 0.57420,
        "volatility_pct": 0.0023,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:NZDUSD",
        "broker_aliases": ["NZDUSD", "NZDUSDm", "NZDUSDc", "NZDUSD.pro"],
    },
    "EUR/JPY": {
        "category": "FOREX",
        "display_name": "Euro / Yên Nhật",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 3,
        "pip_size": 0.01,
        "default_price": 162.010,
        "volatility_pct": 0.0025,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:EURJPY",
        "broker_aliases": ["EURJPY", "EURJPYm", "EURJPYc", "EURJPY.pro"],
    },
    "GBP/JPY": {
        "category": "FOREX",
        "display_name": "Bảng Anh / Yên Nhật",
        "contract_size": 100000.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 3,
        "pip_size": 0.01,
        "default_price": 193.250,
        "volatility_pct": 0.0028,
        "binance_proxy_symbol": None,
        "tv_symbol": "FX:GBPJPY",
        "broker_aliases": ["GBPJPY", "GBPJPYm", "GBPJPYc", "GBPJPY.pro"],
    },
    "US30": {
        "category": "INDICES",
        "display_name": "Chỉ số Dow Jones 30 (US30)",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 1.0,
        "default_price": 42850.00,
        "volatility_pct": 0.0040,
        "binance_proxy_symbol": None,
        "tv_symbol": "BLACKBULL:US30",
        "broker_aliases": ["US30", "US30m", "US30c", "DJ30", "WS30", "WallStreet30", "US30.cash", "US30.pro"],
    },
    "NAS100": {
        "category": "INDICES",
        "display_name": "Chỉ số Công nghệ Nasdaq 100",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 1.0,
        "default_price": 20180.00,
        "volatility_pct": 0.0052,
        "binance_proxy_symbol": None,
        "tv_symbol": "BLACKBULL:US100",
        "broker_aliases": ["NAS100", "USTEC", "USTECm", "USTECc", "NAS100m", "NDX100", "US100", "US100.cash"],
    },
    "SPX500": {
        "category": "INDICES",
        "display_name": "Chỉ số S&P 500 (US500)",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.1,
        "default_price": 5765.00,
        "volatility_pct": 0.0038,
        "binance_proxy_symbol": None,
        "tv_symbol": "BLACKBULL:SPX500",
        "broker_aliases": ["SPX500", "US500", "US500m", "US500c", "SP500", "SPX500m", "US500.cash"],
    },
    "BTC/USD": {
        "category": "CRYPTO_CFD",
        "display_name": "Bitcoin CFD (BTC / USD)",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 1.0,
        "default_price": 86500.00,
        "volatility_pct": 0.0085,
        "binance_proxy_symbol": "BTC/USDT",
        "tv_symbol": "COINBASE:BTCUSD",
        "broker_aliases": ["BTCUSD", "BTCUSDm", "BTCUSDc", "BTCUSD.pro", "BITCOIN"],
    },
    "ETH/USD": {
        "category": "CRYPTO_CFD",
        "display_name": "Ethereum CFD (ETH / USD)",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.1,
        "default_price": 2150.00,
        "volatility_pct": 0.0095,
        "binance_proxy_symbol": "ETH/USDT",
        "tv_symbol": "COINBASE:ETHUSD",
        "broker_aliases": ["ETHUSD", "ETHUSDm", "ETHUSDc", "ETHUSD.pro"],
    },
    "BNB/USD": {
        "category": "CRYPTO_CFD",
        "display_name": "BNB CFD (BNB / USD)",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.1,
        "default_price": 615.00,
        "volatility_pct": 0.0080,
        "binance_proxy_symbol": "BNB/USDT",
        "tv_symbol": "BINANCE:BNBUSDT",
        "broker_aliases": ["BNBUSD", "BNBUSDm", "BNBUSDc"],
    },
    "SOL/USD": {
        "category": "CRYPTO_CFD",
        "display_name": "Solana CFD (SOL / USD)",
        "contract_size": 1.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.01,
        "default_price": 138.50,
        "volatility_pct": 0.0110,
        "binance_proxy_symbol": "SOL/USDT",
        "tv_symbol": "COINBASE:SOLUSD",
        "broker_aliases": ["SOLUSD", "SOLUSDm", "SOLUSDc"],
    },
}

_TIMEFRAME_SECONDS: Dict[str, int] = {
    "1m": 60,
    "3m": 180,
    "5m": 300,
    "15m": 900,
    "30m": 1800,
    "1h": 3600,
    "2h": 7200,
    "4h": 14400,
    "6h": 21600,
    "8h": 28800,
    "12h": 43200,
    "1d": 86400,
    "3d": 259200,
    "1w": 604800,
}

_BROKER_SUFFIXES = (
    ".pro",
    ".raw",
    ".ecn",
    ".std",
    ".cash",
    ".spot",
    ".a",
    ".b",
    ".c",
    "_i",
    "m",
    "c",
    "#",
    "+",
)


def _strip_broker_suffix(raw_sym: str) -> str:
    s = str(raw_sym or "").strip()
    if not s:
        return ""
    s_upper = s.upper().replace("/", "")
    for sfx in _BROKER_SUFFIXES:
        sfx_up = sfx.upper()
        if len(s_upper) > len(sfx_up) + 2 and s.lower().endswith(sfx.lower()):
            return s[: -len(sfx)].upper().replace("/", "")
    return s_upper


def normalize_mt5_canonical_symbol(symbol: str) -> str:
    """
    Chuẩn hóa bất kỳ mã MT5 nào (XAUUSDm, GOLD, USTEC, US30/USDT, XAU/USD...) về mã chuẩn trong MT5_DEFAULT_SYMBOLS.
    """
    raw = str(symbol or "").strip().upper()
    if not raw:
        return "XAU/USD"
    if raw in MT5_CONTRACT_SPECS:
        return raw

    # Nếu truyền dạng US30/USDT hoặc NAS100/USD hoặc XAU/USDT
    if "/" in raw:
        base, quote = raw.split("/", 1)
        if base in ("US30", "NAS100", "SPX500"):
            return base
        if quote == "USDT" and f"{base}/USD" in MT5_CONTRACT_SPECS:
            return f"{base}/USD"

    stripped = _strip_broker_suffix(raw)
    for canonical, spec in MT5_CONTRACT_SPECS.items():
        if canonical.replace("/", "") == stripped:
            return canonical
        for alias in spec.get("broker_aliases", []):
            if alias.upper() == raw or _strip_broker_suffix(alias) == stripped:
                return canonical

    if "/" not in raw and len(raw) == 6:
        candidate = f"{raw[:3]}/{raw[3:]}"
        if candidate in MT5_CONTRACT_SPECS:
            return candidate
    return raw


def map_broker_symbol_to_canonical(broker_sym: str) -> str:
    """Ánh xạ ngược mã của sàn Broker (VD: XAUUSDm, USTECc, US500.cash) về mã chuẩn trên Giao diện."""
    return normalize_mt5_canonical_symbol(broker_sym)


def get_mt5_contract_spec(symbol: str) -> Dict[str, Any]:
    canonical = normalize_mt5_canonical_symbol(symbol)
    spec = MT5_CONTRACT_SPECS.get(canonical)
    if spec is not None:
        return dict(spec)
    return {
        "category": "FOREX",
        "display_name": canonical,
        "contract_size": 100.0,
        "min_lot": 0.01,
        "lot_step": 0.01,
        "price_decimals": 2,
        "pip_size": 0.01,
        "default_price": 100.0,
        "volatility_pct": 0.004,
        "binance_proxy_symbol": None,
        "tv_symbol": f"OANDA:{canonical.replace('/', '')}",
        "broker_aliases": [canonical.replace("/", "")],
    }


def compute_mt5_unit_economics(
    symbol: str,
    ref_price: float = 0.0,
    usdjpy_rate: float = 0.0,
) -> Dict[str, float]:
    """
    Tính toán kinh tế học hợp đồng chuẩn cho 1.0 Lot trên MetaTrader 5 (SSOT):
    - contract_size: Quy mô hợp đồng 1.0 Lot (100 oz XAU/USD, 5,000 oz XAG/USD, 1,000 bbl WTI/USD, 100,000 đơn vị Forex, 1.0 Chỉ số/CFD)
    - value_per_point: Giá trị USD trên mỗi 1.0 điểm biến động giá của 1.0 Lot
    - margin_per_unit: Giá trị danh nghĩa USD (Notional ở đòn bẩy 1x) của 1.0 Lot
    """
    canonical = normalize_mt5_canonical_symbol(symbol)
    spec = get_mt5_contract_spec(canonical)
    contract_size = float(spec.get("contract_size", 1.0) or 1.0)
    seed_price = float(spec.get("default_price", 100.0) or 100.0)
    eff_price = float(ref_price) if (ref_price is not None and float(ref_price) > 0) else seed_price
    eff_price = max(eff_price, 1e-8)

    if "/" in canonical:
        _base_ccy, quote_ccy = canonical.split("/", 1)
    else:
        quote_ccy = "USD"

    if quote_ccy == "USD":
        value_per_point = contract_size
        margin_per_unit = contract_size * eff_price
    elif canonical.startswith("USD/"):
        margin_per_unit = contract_size
        value_per_point = contract_size / eff_price
    elif quote_ccy == "JPY":
        jpy_rate = float(usdjpy_rate) if (usdjpy_rate is not None and float(usdjpy_rate) > 0) else 152.0
        value_per_point = contract_size / jpy_rate
        margin_per_unit = (contract_size * eff_price) / jpy_rate
    else:
        value_per_point = contract_size
        margin_per_unit = contract_size * eff_price

    return {
        "contract_size": contract_size,
        "value_per_point": value_per_point,
        "margin_per_unit": margin_per_unit,
    }


def resolve_market_limits_economics(
    symbol: str,
    ref_price: float,
    limits: Optional[Dict[str, Any]] = None,
) -> Dict[str, float]:
    """
    Chuẩn hóa thông số kinh tế học hợp đồng từ `get_market_limits` tại mức giá `ref_price` (SSOT cho cả Crypto & MT5).
    """
    lim = limits or {}
    eff_price = max(float(ref_price or 0.0), 0.0)
    is_lot_unit = bool(lim.get("is_lot_unit"))
    contract_size = float(lim.get("contract_size", 1.0) or 1.0)

    if is_lot_unit and eff_price > 0:
        canonical = normalize_mt5_canonical_symbol(symbol)
        if canonical in MT5_CONTRACT_SPECS:
            econ = compute_mt5_unit_economics(canonical, eff_price)
            if abs(contract_size - econ["contract_size"]) < 1e-6:
                return {
                    "contract_size": econ["contract_size"],
                    "value_per_point": econ["value_per_point"],
                    "margin_per_unit": econ["margin_per_unit"],
                    "is_lot_unit": 1.0,
                }

    value_per_point = float(lim.get("value_per_point", 0.0) or 0.0)
    if value_per_point <= 0:
        value_per_point = contract_size

    margin_per_unit = float(lim.get("margin_per_unit", 0.0) or 0.0)
    if margin_per_unit <= 0:
        margin_per_unit = contract_size * eff_price

    return {
        "contract_size": contract_size,
        "value_per_point": value_per_point,
        "margin_per_unit": margin_per_unit,
        "is_lot_unit": 1.0 if is_lot_unit else 0.0,
    }


def resolve_position_economics(
    pos: Dict[str, Any],
    ref_price: float = 0.0,
    active_platform: str = "",
) -> Dict[str, float]:
    """
    Tính toán chuẩn xác `contract_size`, `value_per_point` và `margin_per_unit` cho một vị thế đang mở/đóng
    (hỗ trợ tái tính `value_per_point` theo tỷ giá thoát lệnh đối với cặp USD/JPY, USD/CAD, USD/CHF).
    """
    raw_sym = str(pos.get("symbol", "") or "").strip().upper()
    entry_p = float(pos.get("entry_price", 0.0) or 0.0)
    eff_price = float(ref_price) if (ref_price is not None and float(ref_price) > 0) else entry_p
    stored_cs = float(pos.get("contract_size", 0.0) or 0.0)
    stored_vpp = float(pos.get("value_per_point", 0.0) or 0.0)

    is_mt5_pos = bool(
        str(active_platform or "").strip().upper() == "MT5"
        or pos.get("mt5_ticket")
        or stored_cs > 1.0
        or raw_sym in MT5_CONTRACT_SPECS
    )
    if is_mt5_pos and raw_sym:
        canonical = normalize_mt5_canonical_symbol(raw_sym)
        if canonical in MT5_CONTRACT_SPECS:
            econ = compute_mt5_unit_economics(canonical, eff_price)
            cs = stored_cs if stored_cs > 0 else econ["contract_size"]
            if canonical.startswith("USD/") and eff_price > 0:
                vpp = cs / eff_price
                mpu = cs
            else:
                vpp = stored_vpp if stored_vpp > 0 else econ["value_per_point"]
                mpu = econ["margin_per_unit"] if abs(cs - econ["contract_size"]) < 1e-6 else (cs * eff_price)
            return {
                "contract_size": cs,
                "value_per_point": vpp,
                "margin_per_unit": mpu,
            }

    cs = stored_cs if stored_cs > 0 else 1.0
    vpp = stored_vpp if stored_vpp > 0 else cs
    mpu = cs * eff_price
    return {
        "contract_size": cs,
        "value_per_point": vpp,
        "margin_per_unit": mpu,
    }


def resolve_mt5_broker_symbol(
    canonical_sym: str,
    available_mt5_symbols: Optional[List[str]] = None,
) -> str:
    """
    Khớp mã chuẩn (VD: XAU/USD, NAS100, WTI/USD) với mã thực tế của sàn MT5 đang đăng nhập
    (VD: XAUUSD, XAUUSDm, XAUUSDc, XAUUSD.pro, GOLD, USTEC, USOIL...).
    """
    norm_canonical = normalize_mt5_canonical_symbol(canonical_sym)
    spec = get_mt5_contract_spec(norm_canonical)
    aliases: List[str] = list(spec.get("broker_aliases", []))
    bare = norm_canonical.replace("/", "")
    if bare not in aliases:
        aliases.insert(0, bare)

    if not available_mt5_symbols:
        return aliases[0] if aliases else bare

    avail_exact = {s: s for s in available_mt5_symbols if s}
    avail_upper_map = {s.upper(): s for s in available_mt5_symbols if s}

    # 1. Khớp chính xác hoặc không phân biệt hoa thường với danh sách alias ưu tiên
    for cand in aliases:
        if cand in avail_exact:
            return avail_exact[cand]
        if cand.upper() in avail_upper_map:
            return avail_upper_map[cand.upper()]

    # 2. Khớp với các hậu tố phổ biến của sàn (Exness 'm'/'c', IC Markets '.a', Pepperstone '.r', v.v.)
    alias_roots = {_strip_broker_suffix(a) for a in aliases}
    alias_roots.add(bare.upper())
    for broker_sym in available_mt5_symbols:
        if not broker_sym:
            continue
        if _strip_broker_suffix(broker_sym) in alias_roots:
            return broker_sym

    # 3. Khớp prefix bắt đầu bằng bare symbol
    for broker_sym in available_mt5_symbols:
        if broker_sym and broker_sym.upper().startswith(bare.upper()):
            return broker_sym

    return aliases[0] if aliases else bare


def map_to_tradingview_symbol(symbol: str, platform: str = "BINANCE") -> str:
    """Chuyển đổi cặp giao dịch sang mã chuẩn TradingView Widget."""
    norm_plat = str(platform or "BINANCE").strip().upper()
    if norm_plat == "MT5":
        canonical = normalize_mt5_canonical_symbol(symbol)
        spec = get_mt5_contract_spec(canonical)
        return str(spec.get("tv_symbol") or f"OANDA:{canonical.replace('/', '')}")

    clean = str(symbol or "BTC/USDT").split(":")[0].replace("/", "").upper()
    prefix_map = {
        "BINANCE": "BINANCE",
        "BYBIT": "BYBIT",
        "OKX": "OKX",
        "BITGET": "BITGET",
    }
    tv_prefix = prefix_map.get(norm_plat, "BINANCE")
    return f"{tv_prefix}:{clean}"


def _symbol_phase_seed(symbol: str) -> float:
    acc = 0
    for idx, ch in enumerate(symbol):
        acc += (idx + 1) * ord(ch)
    return float(acc % 360) * (math.pi / 180.0)


def get_mt5_synthetic_live_price(symbol: str, base_price: float = 0.0) -> float:
    """
    Tạo nhịp giá Live mượt theo thời gian thực cho các mã Forex/Chỉ số/Hàng hóa MT5
    khi người dùng chưa bật phần mềm terminal64.exe (chế độ MT5 Demo Engine).
    """
    canonical = normalize_mt5_canonical_symbol(symbol)
    spec = get_mt5_contract_spec(canonical)
    anchor = base_price if base_price > 0 else float(spec.get("default_price", 100.0))
    vol = float(spec.get("volatility_pct", 0.003))
    decimals = int(spec.get("price_decimals", 2))
    phase = _symbol_phase_seed(canonical)
    now = time.time()

    wave_slow = math.sin(now / 1800.0 + phase) * (vol * 1.4)
    wave_med = math.cos(now / 300.0 + phase * 1.7) * (vol * 0.65)
    wave_fast = math.sin(now / 25.0 + phase * 2.3) * (vol * 0.18)
    micro_tick = math.sin(now * 1.7 + phase) * (vol * 0.04)

    live_p = anchor * (1.0 + wave_slow + wave_med + wave_fast + micro_tick)
    return round(max(anchor * 0.2, live_p), decimals)


def generate_mt5_synthetic_ohlcv(
    symbol: str,
    timeframe: str = "4h",
    limit: int = 200,
    anchor_price: float = 0.0,
) -> List[List[Any]]:
    """
    Tạo chuỗi nến OHLCV chuẩn định lượng cho US30, NAS100, SPX500, Forex & Hàng hóa
    khi MT5 Terminal đang ngoại tuyến để bộ phân tích 7 lớp chỉ báo & biểu đồ hoạt động 100% thời gian thực.
    """
    canonical = normalize_mt5_canonical_symbol(symbol)
    spec = get_mt5_contract_spec(canonical)
    base_p = anchor_price if anchor_price > 0 else float(spec.get("default_price", 100.0))
    vol = float(spec.get("volatility_pct", 0.0035))
    decimals = int(spec.get("price_decimals", 2))
    tf_sec = _TIMEFRAME_SECONDS.get(str(timeframe or "4h").lower(), 14400)
    count = max(60, min(500, int(limit or 200)))

    now_sec = int(time.time())
    current_bucket = (now_sec // tf_sec) * tf_sec
    phase = _symbol_phase_seed(canonical)

    # Tính chuỗi giá đóng cửa lịch sử có sóng xu hướng rõ ràng để EMA21/50/200, RSI, MACD hội tụ tự nhiên
    closes: List[float] = []
    for i in range(count):
        bar_ts = current_bucket - (count - 1 - i) * tf_sec
        t_idx = bar_ts / float(tf_sec)
        trend_wave = math.sin(t_idx * 0.045 + phase) * (vol * 5.2)
        swing_wave = math.cos(t_idx * 0.13 + phase * 1.3) * (vol * 2.1)
        impulse_wave = math.sin(t_idx * 0.37 + phase * 2.1) * (vol * 0.85)
        bar_noise = math.sin(t_idx * 1.618 + phase * 3.7) * (vol * 0.32)
        c_val = base_p * (1.0 + trend_wave + swing_wave + impulse_wave + bar_noise)
        closes.append(round(max(base_p * 0.1, c_val), decimals))

    # Neo nến cuối cùng khớp 100% với giá Live hiện tại
    live_now = get_mt5_synthetic_live_price(canonical, base_price=base_p)
    scale_ratio = live_now / closes[-1] if closes[-1] > 0 else 1.0

    bars: List[List[Any]] = []
    prev_close = round(closes[0] * scale_ratio, decimals)

    for i in range(count):
        bar_ts = current_bucket - (count - 1 - i) * tf_sec
        c_price = live_now if i == count - 1 else round(closes[i] * scale_ratio, decimals)
        o_price = prev_close if i > 0 else round(c_price * (1.0 - vol * 0.15), decimals)

        body = abs(c_price - o_price)
        wick_seed = abs(math.sin((bar_ts / float(tf_sec)) * 1.91 + phase))
        upper_wick = max(body * 0.35, c_price * vol * (0.28 + 0.45 * wick_seed))
        lower_wick = max(body * 0.35, c_price * vol * (0.25 + 0.42 * (1.0 - wick_seed)))

        h_price = round(max(o_price, c_price) + upper_wick, decimals)
        l_price = round(max(base_p * 0.05, min(o_price, c_price) - lower_wick), decimals)
        volume = round(1250.0 * (1.0 + 1.8 * (body / max(c_price * vol, 1e-8)) + 0.5 * wick_seed), 2)

        bars.append([
            int(bar_ts * 1000),
            o_price,
            h_price,
            l_price,
            c_price,
            volume,
        ])
        prev_close = c_price

    return bars
