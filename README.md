# Quant Terminal Pro — Multi-Platform Algorithmic Trading Bot (Android & 24/7 Cloud Server)

<p align="center">
  <strong>🌐 Language:</strong>
  <a href="README.md"><strong>English</strong></a> &nbsp;|&nbsp;
  <a href="README.vi.md">Tiếng Việt</a>
</p>

<p align="center">
  <strong>Native Android (Kotlin Clean Architecture) + 24/7 Python Cloud/VPS Server &amp; Exness MT5 Live Bridge</strong><br/>
  Binance (Futures, Spot, Earn, Funding) • MetaTrader 5 / Exness (Gold, Forex, Indices) • Bybit • OKX • Bitget
</p>

---

## Overview

**Quant Terminal Pro (`Auto-Trade`)** is an end-to-end algorithmic trading suite combining a **memory-optimized Native Android app** (`android-app/`) and a **24/7 headless Python Cloud/VPS server & Exness MT5 Live Bridge** (`python-server/`).

It integrates an **8-Layer Quantitative Confluence Engine + Audited Smart Money (ICT) Analysis**, **Top-Down Multi-Timeframe (MTF) filtering**, **Real-Time Orderflow/Volume & Hard Liquidity filtering**, **3-Stage Structural Trailing Stop-Loss**, **Multi-Session API-Hash State Isolation**, and **3-Tier 24/7 Execution Protection** so active trades keep executing SL/TP and Trailing SL even when your phone screen is locked or turned off.

---

## Key Features (v5.5.0)

### 1. 3-Tier 24/7 Uninterrupted Trade Protection
- **Tier 1 — Exchange Server-Side Orders:** Automatically places, updates, and cancels both **`STOP_MARKET` (SL)** and **`TAKE_PROFIT_MARKET` (TP)** (`closePosition=true`, `workingType=MARK_PRICE`, `priceProtect=true`) on Binance Futures, plus native `TRADE_ACTION_SLTP` on Exness MT5 live positions.
- **Tier 2 — Android Foreground Service (`BotGuardianService`):** Keeps WebSocket price feeds, SL/TP checks, Auto-Breakeven, and Structural Trailing SL running continuously when the screen locks or the app is backgrounded, with a live status notification and battery-optimization whitelist shortcut.
- **Tier 3 — 24/7 Python Cloud/VPS Server (`python-server/`):** Production Docker / `systemd` / Windows Cloudflare Tunnel server with `QUANT_SERVER_TOKEN` Bearer authentication so the engine keeps running 24/7 even when the phone is powered off.

### 2. Multi-Timeframe (MTF) Top-Down & Selectable AutoBot Timeframe
- Configure AutoBot independently on **`1m`, `3m`, `5m`, `15m`, `30m`, `1h`, `4h`, `1d`**, or `FOLLOW_CHART` (no longer locked to `4h`).
- Automatic Top-Down HTF alignment (`1m/3m → 15m+1h`, `5m/15m/30m → 1h+4h`, `1h → 4h+1d`, `4h → 1d`, `1d → 1w`) with TTL-cached HTF candles, strict counter-trend blocking (`STRICT_HTF_ALIGN`), dynamic 2-minute scalp cooldowns, and a dedicated **MTF Matrix Card** in AI Advisor & Trade.

### 3. Quantitative 8-Layer + ICT Engine, Volume Flow & Hard Liquidity Filter
- **5-Pillar Orthogonal Scorer (100 pts):** EMA 21/50/200, Supertrend(10, 3.0), Wilder ADX/±DI, RSI/StochRSI, MACD, VWAP/RVOL/Bollinger %B, ATR/Swing, and Audited ICT (Dealing Range, Premium/Discount, OTE 62%–79%, unmitigated OB/FVG, EQH/EQL Liquidity Sweeps, MSS, NY Killzones).
- **Volume Dominance, Money Flow & Liquidity Analyzer:** Real Binance Taker Buy orderflow (`takerBuyVolume` on both REST klines & live WebSocket `"V"` frames) + OHLCV mirror-symmetric decomposition, CMF(20), MFI(14), CVD slope/OBV divergence, RVOL, and slippage depth tiers.
- **Hard Liquidity Filter:** Prioritizes high-liquidity pairs and blocks thin/illiquid altcoins (`minVolume24hUsd` default **\$20M** with quick chips `\$10M / \$20M / \$50M / \$100M / Off` + `minRvol = 0.45x`).

### 4. Risk Management, Multi-Session Persistence & Charting
- **Allocated Bot Capital Cap (`\$100 / \$10,000`) & Custom Demo Balance (`>= \$10`):** Cap total working capital across all open positions independently of full wallet equity, with live Dual-Cap Risk Sizing preview.
- **3-Stage Structural Trailing SL + Per-Position SL History:** Stage 0 Pre-BE risk tightening (`+0.30R..+0.80R`), Auto-BE at TP1, and Stage 1/2 Swing/OB/FVG/Supertrend profit locking, with a full timestamped timeline (`SL History`) per trade.
- **Multi-Session Background Supervision & SHA-256 API Isolation:** Switching platforms (`Binance ↔ MT5 ↔ Bybit/OKX/Bitget`) or `Testnet ↔ Mainnet` keeps open positions running live in the background with a 1-tap quick-switch banner. Swapping API keys (`API A → API B → API A`) isolates each account via 1-way `SHA-256(apiKey)` so switching back restores 100% of positions, SL history, and configs.
- **Dual-Mode TradingView Chart + Exness MT5 Live Feed:** Bundled offline TradingView Lightweight Charts™ (`Bot Structure` mode plotting EMA/Supertrend/ZigZag/OB/FVG/OTE/SL/TP) + TradingView Web mode; prioritizes live Exness MT5 OHLCV & ticks (`XAUUSDm`, `XAUUSDc`, `XAUUSD`) when connected to the MT5 Bridge.
- **Smooth 120Hz Horizontal Tab Swipe:** Natural follow-finger glide navigation across all 5 bottom tabs (swipe right → left tab, swipe left → right tab) with chart/scroll/drawer touch protection.

---

## Repository Structure

```text
Auto-Trade/
├── README.md                              # English documentation (this file)
├── README.vi.md                           # Vietnamese documentation (Tiếng Việt)
├── CHANGELOG.md                           # Full version history & rollback instructions
├── android-app/                           # Native Android Studio project (Kotlin, Clean Architecture)
│   ├── ARCHITECTURE.md                    # Clean Architecture, Feature Isolation & Debug guide
│   └── app/src/
│       ├── main/java/com/example/mybot/
│       │   ├── core/                      # Contracts, DI, Keystore Vault, BotStateStore, Foreground Service, Cloud Client
│       │   └── feature/                   # Isolated feature modules (analysis, exchange, autobot, trade, advisor, wallet, markets, settings, techdocs, logs)
│       └── test/                          # 144 offline unit & integration tests (incl. CleanArchitectureBoundaryTest)
├── python-server/                         # 24/7 Cloud/VPS Python Server & Exness MT5 Live Bridge
│   ├── server_headless.py                 # 24/7 headless runner (SIGINT/SIGTERM safe)
│   ├── Dockerfile & docker-compose.yml    # One-command container deployment
│   ├── deploy/                            # systemd unit, Windows Cloudflare Tunnel script & full deploy guide
│   ├── src/                               # Quantitative engine, Binance/CCXT/Exness MT5 adapters, HTTP API
│   └── tests/                             # Automated Python HTTP & MT5 bridge unit tests
└── releases/
    └── apk/                               # Archived verified APKs (v5.2, v5.3, v5.3.1, v5.5)
```

---

## Quick Start

### Option 1 — Install Prebuilt Android APK
Download and install the latest verified APK from [`releases/apk/QuantTerminalPro-v5.5-debug.apk`](releases/apk/QuantTerminalPro-v5.5-debug.apk).

Older verified builds are archived in [`releases/apk/`](releases/apk/) and tagged in Git (`v5.2.0`, `v5.3.0`, `v5.3.1`, `v5.5.0`) for instant rollback. See [`CHANGELOG.md`](CHANGELOG.md).

### Option 2 — Build Android App from Source (Android Studio / Gradle)
Requirements: **JDK 17+** (or Android Studio bundled JBR), **Android SDK API 36** (`minSdk = 24`).

```bash
cd android-app
./gradlew :app:testDebugUnitTest --rerun-tasks
./gradlew :app:lintDebug
./gradlew :app:assembleDebug
```

### Option 3 — Deploy 24/7 Python Cloud/VPS Server or Exness MT5 Bridge
1. Copy `python-server/.env.example` to `python-server/.env` and set a strong `QUANT_SERVER_TOKEN`.
2. **Docker (Oracle Cloud Free Tier / Linux VPS — Crypto 24/7):**
   ```bash
   cd python-server
   docker compose up -d --build
   ```
   *(Tip: Choose Singapore, Tokyo, or Frankfurt regions for Binance to avoid US `HTTP 451` geo-blocks.)*
3. **Windows PC / VPS + Exness MT5 Live + Cloudflare Tunnel:**
   - Open MetaTrader 5 logged into your Exness account (`Tools → Options → Expert Advisors → Allow Algo Trading`).
   - Run `python-server/deploy/run_windows_bridge_tunnel.bat` and paste the HTTPS URL + `QUANT_SERVER_TOKEN` into **Settings → 24/7 Cloud/VPS Server & MT5 Bridge** inside the Android app.
   - Full step-by-step instructions: [`python-server/deploy/DEPLOY_24_7_GUIDE.md`](python-server/deploy/DEPLOY_24_7_GUIDE.md).

---

## Verification & Quality Gates (v5.5.0)

| Check | Result |
|---|---|
| Android Unit & Integration Tests (`:app:testDebugUnitTest`) | **144 / 144 PASS** (`0` failures, `0` skipped) |
| Clean Architecture Static Boundary Guard (`CleanArchitectureBoundaryTest`) | **6 / 6 PASS** (`0` cross-feature imports, `0` `android.*` in domain, `0` hardcoded secrets) |
| Android Lint (`:app:lintDebug`) | **0 Fatal, 0 Errors** |
| Python Server & Exness Bridge Tests (`unittest`) | **7 / 7 PASS** |
| APK Signature & Manifest (`aapt2` + `apksigner`) | **Verified** (Scheme v2, `versionCode=56`, `minSdk=24`, `targetSdk=36`) |

---

## Version Rollback & Git Tags

Every major version is preserved via annotated Git tags and chronological commits:

```bash
# List all saved versions
git tag -l

# Inspect or switch to a previous release
git checkout v5.3.1   # or v5.3.0, v5.2.0, v1.0.0-python-server

# Safely revert the latest commit on main without rewriting history
git revert HEAD
```

---

## Security & Disclaimer

- **Zero Secrets in Repository:** All API keys, secrets, and server tokens on Android are encrypted with hardware-backed **Android Keystore (StrongBox/TEE AES-256-GCM)**; `.env` and vault files are strictly excluded via `.gitignore`.
- **Financial Risk Disclaimer:** Algorithmic trading of cryptocurrencies, gold, and forex carries substantial risk of loss. Always validate strategies on **Testnet / Demo** before enabling Mainnet or autonomous execution.
