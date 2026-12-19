from typing import Any, Dict, FrozenSet, List, Tuple


# Crypto Mega-Cap & Large-Cap gốc (dùng cho danh sách ưu tiên ví Spot/Futures Binance)
CRYPTO_MEGA_CAP_COINS: Tuple[str, ...] = ("BTC", "ETH", "BNB")
CRYPTO_LARGE_CAP_COINS: Tuple[str, ...] = (
    "SOL", "XRP", "ADA", "DOGE", "TRX", "AVAX", "LINK", "DOT",
    "LTC", "BCH", "SUI", "TON", "UNI", "NEAR", "AAVE",
)

# Tier 1: Mega-Cap — Ưu tiên cao nhất (Crypto Majors + MT5 Flagship Gold & G4 Majors)
TIER1_MEGA_CAP_BASES: Tuple[str, ...] = (
    "BTC", "ETH", "BNB",
    "XAU", "EUR", "GBP", "JPY",
)

# Tier 2: Large-Cap thanh khoản hàng đầu toàn cầu (Crypto Large-Caps + MT5 Indices/Commodities/Majors)
TIER2_LARGE_CAP_BASES: Tuple[str, ...] = (
    "SOL", "XRP", "ADA", "DOGE", "TRX", "AVAX", "LINK", "DOT",
    "LTC", "BCH", "SUI", "TON", "UNI", "NEAR", "AAVE",
    "US30", "NAS100", "SPX500", "WTI", "XAG", "AUD", "CAD", "CHF", "NZD",
)

# Backwards-compatible aliases
MEGA_CAP_COINS: Tuple[str, ...] = TIER1_MEGA_CAP_BASES
LARGE_CAP_COINS: Tuple[str, ...] = TIER2_LARGE_CAP_BASES

# Danh sách các cặp MT5 Forex / Kim loại / Chỉ số chuẩn (Không phải Stablecoin)
MT5_NON_STABLE_SYMBOLS: FrozenSet[str] = frozenset({
    "EUR/USD", "GBP/USD", "AUD/USD", "NZD/USD",
    "USD/JPY", "USD/CAD", "USD/CHF",
    "XAU/USD", "XAG/USD", "WTI/USD",
    "US30", "NAS100", "SPX500", "WTI", "XAU", "XAG",
    "EURUSD", "GBPUSD", "AUDUSD", "NZDUSD",
    "USDJPY", "USDCAD", "USDCHF",
    "XAUUSD", "XAGUSD", "WTIUSD",
})

MT5_USD_BASE_QUOTES: FrozenSet[str] = frozenset({
    "JPY", "CAD", "CHF", "CNH", "SGD", "HKD", "MXN", "ZAR", "NOK", "SEK",
})

# Ngưỡng khối lượng 24h tối thiểu để xếp vào Tier 3 (Mid-Cap thanh khoản cao)
MID_CAP_MIN_VOLUME_USDT: float = 20_000_000.0

# Danh sách Stablecoin neo USD (dùng để định giá ~1.0 USDT trong Portfolio và loại trừ khỏi Auto-Trading)
USD_STABLECOIN_BASES: FrozenSet[str] = frozenset({
    "USDT", "USDC", "FDUSD", "TUSD", "BUSD", "DAI",
    "USDS", "USDP", "USDE", "USD1", "BFUSD", "RLUSD", "XUSD",
})

# Danh sách đồng neo tiền pháp định trên Binance (loại trừ khỏi Auto-Trading khi định giá bằng USDT)
FIAT_PEGGED_BASES: FrozenSet[str] = frozenset({
    "EURI", "EUR", "AEUR", "GBP", "AUD",
})

# SSOT: Toàn bộ Stablecoin & đồng neo giá bị loại trừ khỏi Auto-Trading và Radar quét lệnh Binance
STABLECOIN_BASES: FrozenSet[str] = USD_STABLECOIN_BASES | FIAT_PEGGED_BASES

# Nhãn & điểm thưởng ưu tiên vốn hóa theo từng Tier
CAP_TIER_LABELS: Dict[int, str] = {
    1: "Tier 1 (Mega-Cap)",
    2: "Tier 2 (Large-Cap)",
    3: "Tier 3 (Mid-Cap)",
    4: "Tier 4 (Altcoin)",
}

CAP_TIER_BONUSES: Dict[int, float] = {
    1: 10.0,  # BTC / ETH / BNB / XAU / EUR / GBP / JPY — ưu tiên mạnh vượt trội
    2: 5.0,   # Large-Cap majors & MT5 Indices/Commodities
    3: 1.5,   # Mid-Cap thanh khoản cao (>= 20M USDT / 24h)
    4: 0.0,   # Altcoin còn lại
}

_SECONDARY_WATCH_COINS: Tuple[str, ...] = (
    "PAXG", "SHIB", "APT", "PEPE", "ICP", "ARB", "FET", "OP", "FIL",
    "INJ", "STX", "ATOM", "IMX", "WLD", "TIA", "RENDER", "TRUMP",
    "BONK", "WIF", "ONDO", "ENA", "PENDLE", "TAO", "ORDI", "JUP",
    "SEI", "S", "ESP", "TURTLE", "EUR", "USDC", "FDUSD",
)


def _build_priority_coins() -> List[str]:
    ordered: List[str] = []
    seen = set()
    for coin in ("USDT",) + CRYPTO_MEGA_CAP_COINS + CRYPTO_LARGE_CAP_COINS + _SECONDARY_WATCH_COINS:
        if coin not in seen:
            seen.add(coin)
            ordered.append(coin)
    return ordered


# SSOT danh sách coin ưu tiên toàn hệ thống (dùng chung cho Portfolio, Scanner, Auto-Trader)
PRIORITY_COINS: List[str] = _build_priority_coins()

_MEGA_CAP_SET: FrozenSet[str] = frozenset(TIER1_MEGA_CAP_BASES)
_LARGE_CAP_SET: FrozenSet[str] = frozenset(TIER2_LARGE_CAP_BASES)


def extract_base_coin(symbol: str) -> str:
    """
    Trích xuất mã tài sản cơ sở chuẩn hóa chữ hoa:
    - 'BTC/USDT:USDT' -> 'BTC'
    - 'EUR/USD' -> 'EUR', 'XAU/USD' -> 'XAU'
    - 'USD/JPY' -> 'JPY', 'USD/CAD' -> 'CAD', 'USD/CHF' -> 'CHF'
    """
    raw = str(symbol or "").strip().upper()
    if not raw:
        return ""
    clean = raw.split(":")[0].strip()
    if "/" in clean:
        left, right = [p.strip() for p in clean.split("/", 1)]
        if left == "USD" and right in MT5_USD_BASE_QUOTES:
            return right
        return left
    if clean.endswith("USDT") and len(clean) > 4:
        return clean[:-4].strip()
    if clean.startswith("USD") and len(clean) == 6 and clean[3:] in MT5_USD_BASE_QUOTES:
        return clean[3:]
    if clean.endswith("USD") and len(clean) == 6 and clean[:3] not in USD_STABLECOIN_BASES:
        return clean[:3]
    return clean


def is_stablecoin_symbol(symbol: str) -> bool:
    """
    Kiểm tra cặp giao dịch có phải Stablecoin/Fiat-pegged trên Binance hay không:
    - Trả về True cho: 'USDC/USDT', 'FDUSD/USDT', 'EUR/USDT', 'EURI/USDT', 'DAI/USDT', 'USDC', 'USDT', ...
    - Trả về False cho toàn bộ cặp MT5 Forex/Metals/Indices: 'EUR/USD', 'GBP/USD', 'AUD/USD',
      'USD/JPY', 'USD/CAD', 'USD/CHF', 'NZD/USD', 'XAU/USD', 'XAG/USD', 'WTI/USD', 'US30', 'NAS100', 'SPX500'.
    """
    raw = str(symbol or "").strip().upper()
    if not raw:
        return False
    clean = raw.split(":")[0].strip()
    if clean in MT5_NON_STABLE_SYMBOLS:
        return False
    if "/" in clean:
        left, right = [p.strip() for p in clean.split("/", 1)]
        # Cặp MT5 định giá bằng USD (VD: EUR/USD, GBP/USD, AUD/USD, XAU/USD) không phải Stablecoin
        if right == "USD" and left not in USD_STABLECOIN_BASES:
            return False
        # Cặp MT5 có USD đứng trước (VD: USD/JPY, USD/CAD, USD/CHF) không phải Stablecoin
        if left == "USD" and right not in USD_STABLECOIN_BASES:
            return False
        return bool(left) and left in STABLECOIN_BASES

    base = extract_base_coin(clean)
    return bool(base) and base in STABLECOIN_BASES


def get_market_cap_tier(symbol: str, volume_usdt: float = 0.0) -> Tuple[int, str]:
    """
    Phân tầng vốn hóa của một cặp giao dịch:
    - Tier 1: Mega-Cap (BTC, ETH, BNB, XAU, EUR, GBP, JPY)
    - Tier 2: Large-Cap (SOL, XRP, ADA, DOGE, ..., US30, NAS100, SPX500, WTI, XAG, AUD, CAD, CHF, NZD)
    - Tier 3: Mid-Cap (Thanh khoản 24h >= 20M USDT)
    - Tier 4: Altcoin còn lại
    """
    base = extract_base_coin(symbol)
    if base in _MEGA_CAP_SET:
        return 1, CAP_TIER_LABELS[1]
    if base in _LARGE_CAP_SET:
        return 2, CAP_TIER_LABELS[2]
    try:
        vol = float(volume_usdt or 0.0)
    except (TypeError, ValueError):
        vol = 0.0
    if vol >= MID_CAP_MIN_VOLUME_USDT:
        return 3, CAP_TIER_LABELS[3]
    return 4, CAP_TIER_LABELS[4]


def rank_auto_candidate(rec: Dict[str, Any]) -> Dict[str, Any]:
    """
    Tính điểm xếp hạng tổng hợp `auto_rank_score` cho ứng viên Auto-Trading:
    - Trục chất lượng tín hiệu: 70% Win Probability + 30% Confluence Score
    - Cộng điểm thưởng ưu tiên vốn hóa lớn:
        +10.0 cho Tier 1 (BTC / ETH / BNB / XAU / EUR / GBP / JPY)
        +5.0  cho Tier 2 (Large-Cap & MT5 Indices/Commodities)
        +1.5  cho Tier 3 (Mid-Cap >= 20M USDT)
        +0.0  cho Tier 4 (Altcoin)
    - Stablecoin luôn có `is_stablecoin=True` và `auto_rank_score=0.0` (loại trừ tuyệt đối).
    """
    symbol = str(rec.get("symbol", "")).strip().upper()
    volume_usdt = float(rec.get("volume_usdt", 0.0) or 0.0)
    win_prob = float(rec.get("win_probability", 0.0) or 0.0)
    confluence = float(rec.get("confluence_score", 0.0) or 0.0)

    if is_stablecoin_symbol(symbol):
        return {
            "tier": 4,
            "cap_tier": 4,
            "tier_label": "Stablecoin (Excluded)",
            "cap_tier_label": "Stablecoin (Excluded)",
            "tier_bonus": 0.0,
            "auto_rank_score": 0.0,
            "is_stablecoin": True,
        }

    tier, tier_label = get_market_cap_tier(symbol, volume_usdt=volume_usdt)
    tier_bonus = CAP_TIER_BONUSES.get(tier, 0.0)
    base_quality = (win_prob * 0.70) + (confluence * 0.30)
    auto_rank_score = round(base_quality + tier_bonus, 2)

    return {
        "tier": tier,
        "cap_tier": tier,
        "tier_label": tier_label,
        "cap_tier_label": tier_label,
        "tier_bonus": tier_bonus,
        "auto_rank_score": auto_rank_score,
        "is_stablecoin": False,
    }


def attach_market_cap_rank(rec: Dict[str, Any]) -> Dict[str, Any]:
    """Gắn trực tiếp `cap_tier`, `cap_tier_label`, và `auto_rank_score` vào dict kết quả phân tích/quét."""
    if not isinstance(rec, dict) or not rec.get("symbol"):
        return rec
    ranked = rank_auto_candidate(rec)
    rec["cap_tier"] = ranked["cap_tier"]
    rec["cap_tier_label"] = ranked["cap_tier_label"]
    rec["auto_rank_score"] = ranked["auto_rank_score"]
    return rec
