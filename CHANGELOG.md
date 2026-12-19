# Changelog & Release Archive

All notable releases are preserved chronologically via Git commits, annotated tags, and archived APK builds in [`releases/apk/`](releases/apk/) so you can revert or roll back cleanly at any time.

## Releases

### `v5.5.0` — 3-Tier 24/7 Guardian/Cloud, MTF Top-Down, Hard Liquidity Filter & Exness Live API *(Latest)*
- **APK:** [`releases/apk/QuantTerminalPro-v5.5-debug.apk`](releases/apk/QuantTerminalPro-v5.5-debug.apk) (`versionCode = 56`)
- **Source:** `android-app/` (144/144 unit tests PASS, 0 Lint errors) + `python-server/` (7/7 unit tests PASS)
- **Highlights:**
  - Server-side Binance Futures `STOP_MARKET` (SL) + `TAKE_PROFIT_MARKET` (TP) sync & MT5 `TRADE_ACTION_SLTP`.
  - Android Foreground Service (`BotGuardianService`, `dataSync`) keeping WebSocket, SL/TP, Auto-BE & Trailing SL live when screen locks or app goes to background.
  - 24/7 Python Cloud/VPS Server (`server_headless.py`, Docker, `systemd`, Windows Cloudflare Tunnel, `QUANT_SERVER_TOKEN` auth) + Android Remote Cloud Client.
  - Multi-Timeframe Top-Down analyzer (`MultiTimeframeAnalyzer`) + selectable AutoBot timeframe (`1m`, `3m`, `5m`, `15m`, `30m`, `1h`, `4h`, `1d`, `FOLLOW_CHART`) + `1m`/`30m` chart chips.
  - Hard 24h Liquidity Filter (`minVolume24hUsd = $20M`, `minRvol = 0.45x`) & high-liquidity coin prioritization.
  - Real Exness MT5 Live Bridge candles (`/api/mt5/candles`), tickers (`/api/mt5/tickers`), and Exness suffix selector (`m` / `c` / Raw).
  - Multi-session background position supervision & `SHA-256(apiKey)` isolated persistence (`API A -> API B -> API A` 100% preservation) *(from v5.4.0)*.

### `v5.3.1` — Natural Swipe Direction & 120Hz Smooth Glide
- **Tag:** `v5.3.1`
- **APK:** [`releases/apk/QuantTerminalPro-v5.3.1-debug.apk`](releases/apk/QuantTerminalPro-v5.3.1-debug.apk) (`versionCode = 54`)
- **Highlights:**
  - Natural page-drag swipe direction (swipe right → left tab, swipe left → right tab).
  - 120Hz zero-allocation follow-finger glide with rubber-band edge resistance, rapid double-swipe flush, and multi-touch stream hardening.

### `v5.3.0` — Swipe Tabs, Volume/MoneyFlow/Liquidity & Allocated Bot Capital Cap
- **Tag:** `v5.3.0`
- **APK:** [`releases/apk/QuantTerminalPro-v5.3-debug.apk`](releases/apk/QuantTerminalPro-v5.3-debug.apk) (`versionCode = 53`)
- **Highlights:**
  - Horizontal swipe tab navigation across all 5 bottom tabs.
  - Real Binance Taker Buy volume decomposition, CMF(20), MFI(14), CVD slope/OBV divergence, RVOL & slippage liquidity analysis.
  - Allocated Bot Capital Cap (`$100 / $10,000`) & custom Demo wallet balance (`>= $10`).

### `v5.2.0` — TradingView Structure Chart, SL History & Binance Multi-Wallet
- **Tag:** `v5.2.0`
- **APK:** [`releases/apk/QuantTerminalPro-v5.2-debug.apk`](releases/apk/QuantTerminalPro-v5.2-debug.apk) (`versionCode = 52`)
- **Highlights:**
  - Bundled TradingView Lightweight Charts™ v4.2.1 (`Bot Structure` mode drawing EMA 21/50/200, Supertrend, ZigZag HH/HL/LH/LL, ICT OB/FVG/OTE, Entry/SL/TP).
  - Per-position & closed-history Stop-Loss timeline (`SL History`).
  - Binance MAINNET Multi-Wallet sync (Futures, Spot, Simple Earn Flexible/Locked, Funding) with category filters.

### `v1.0.0-python-server` — Python Quant Terminal, 24/7 Cloud Server & Exness MT5 Bridge
- **Tag:** `v1.0.0-python-server`
- **Source:** `python-server/`
- **Highlights:**
  - Complete Python Quant Trading Engine (Binance, MT5/Exness, Bybit, OKX, Bitget), web dashboard, desktop launcher, and 24/7 headless Cloud/VPS + Exness MT5 Bridge deployment suite.

---

## Rollback / Revert Guide

```bash
# 1. Inspect available tags & commit graph
git log --oneline --decorate
git tag -l

# 2. Switch to any archived version (read-only detached HEAD or new branch)
git checkout v5.3.1
# or create a rollback branch:
git checkout -b rollback/v5.3.1 v5.3.1

# 3. Revert the latest commit on main safely
git revert HEAD
```
