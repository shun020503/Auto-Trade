# ApexQuant — Multi-Platform Algorithmic Trading Bot (Android & 24/7 Cloud Server)

<p align="center">
  <strong>🌐 Language:</strong>
  <a href="README.md"><strong>English</strong></a> &nbsp;|&nbsp;
  <a href="README.vi.md">Tiếng Việt</a>
</p>

<p align="center">
  <strong>Native Android (Kotlin Clean Architecture) + 24/7 Python Cloud/VPS Server &amp; Exness MT5 Live Bridge</strong><br/>
  Optimized for Binance (Futures, Spot, Earn, Funding) • MetaTrader 5 / Exness (Gold, Forex, Crypto, Indices) *(Bybit/OKX/Bitget archived in `app/src/archived_exchanges/`)*
</p>

---

## Overview

**ApexQuant (`Auto-Trade`)** is an end-to-end algorithmic trading suite combining a **memory-optimized Native Android app** (`android-app/`) and a **24/7 headless Python Cloud/VPS server & Exness MT5 Live Bridge** (`python-server/`).

It integrates an **8-Layer Quantitative Confluence Engine + Audited Smart Money (ICT) Analysis**, **Top-Down Multi-Timeframe (MTF) filtering**, **Real-Time Orderflow/Volume & Hard Liquidity filtering**, **3-Stage Structural Trailing Stop-Loss**, **Multi-Session API-Hash State Isolation**, and **3-Tier 24/7 Execution Protection** so active trades keep executing SL/TP and Trailing SL even when your phone screen is locked or turned off.

---

## Key Features (v5.8.0)

### 0. MT5 Realtime Chart, MetaApi Cloud Direct, 15s Breakeven Prompt & 2-Exchange Optimization (NEW in v5.8.0)
- **MT5 Realtime Charts & Institutional Spot BBO:** Streams live 1s Gold (`XAU/USD`), Silver (`XAG/USD`), and Forex Bid/Ask quotes via **Swissquote Institutional Spot BBO** (with automatic weekend `PAXG/USDT` fallback), real-time **Binance WebSocket** for MT5 Crypto (`BTC/USD`, `ETH/USD`, `SOL/USD`, `BNB/USD`), UTC+7-aligned candle rollover, and live `● LIVE` HUD tick updates across both embedded and fullscreen charts.
- **Direct Exness MT5 Real Login via MetaApi Cloud REST:** Connect Android directly to `Exness-MT5Real7` (and other live MT5 brokers) via encrypted `MetaApi Token` + `Account ID` + `Region` without running a Windows PC, alongside the 0ms Windows/VPS Exness PC Bridge.
- **Phantom `100.00` Spike Guard & 15-Second Breakeven Confirmation Popup:** Eliminates fake fallback pricing and cross-platform price leaks via `sessionGeneration` + single-tick anomaly clamping (`[0.33x, 3.0x]`), and presents a live **15-second countdown confirmation dialog** when Auto-BE triggers (**Move SL to BE Now** vs **Keep Original SL**, auto-executing after 15s if unanswered).
- **2-Exchange Focus + Fixed Apply-Bot-Plan + Accuracy Upgrade + In-App Updates:** Compiles only **Binance & MetaTrader 5** for lean memory/DEX footprint (preserving Bybit/OKX/Bitget cleanly in `android-app/app/src/archived_exchanges/`), guarantees responsive 1-tap **"⚡ Nạp Chuẩn Bot"** auto-fill & ticket scroll via buffered `Channel` effects, hardens closed-bar anti-repaint & anti-junk micro-cap filtering, and adds the standalone **🆕 Updates & Changelog** module (`core/updates/AppUpdatesModule.kt`) right below Tech Docs & in Settings.

### 0.5. Standalone Event-Only Trade Notifications, Silent Background & Anti-Stale-Queue AutoBot (v5.7.0)
- **Standalone Notification Module (`core/notifications/TradeNotificationModule.kt`):** Completely isolated notification center & in-app configuration screen (`🔔 Thông Báo Lệnh`) with 4 dedicated Android O+ `sound × vibrate` channels. Eliminates continuous foreground notification spam (`IMPORTANCE_MIN`, `VISIBILITY_SECRET`, `FOREGROUND_SERVICE_DEFERRED`, zero 3s telemetry updates) while keeping 24/7 background supervision alive — notifying **ONLY** on **Order Opened**, **Stop-Loss Moved**, and **Order Closed**.
- **Anti-Stale-Queue Fresh Entry Guard (`EntryFreshnessGuard`):** Eliminates stale queued entries when a slot opens — enforces timeframe signal TTL (`45s/90s/120s`), directional EMA21 stretch & RSI/BB exhaustion guards, real-time pre-execution quote drift / TP1-progress / live R:R checks, and strict `!walletOnly` scan isolation.
- **Active Position Live R:R Strip & ApexQuant Branding:** Every running position card displays Target `R:R 1:X.XX`, live `+/-X.XXR`, residual Risk / Locked Profit → Target TP USD (with dynamic MT5 `USD/*` VPP), paired with the new **ApexQuant** identity and obsidian-gold-emerald adaptive + legacy launcher icons.

### 1. 3-Tier 24/7 Uninterrupted Trade Protection (Android 15/16 Hardened)
- **Tier 1 — Exchange Server-Side Orders:** Automatically places, updates, and cancels both **`STOP_MARKET` (SL)** and **`TAKE_PROFIT_MARKET` (TP)** (`closePosition=true`, `workingType=MARK_PRICE`, `priceProtect=true`) on Binance Futures, plus native `TRADE_ACTION_SLTP` on Exness MT5 live positions.
- **Tier 2 — Hardened Android Foreground Service (`BotGuardianService`, API 35/36 Ready):** Handles Android 15/16 6-hour `dataSync` quota via `onTimeout()` + private `GuardianRecoveryAlarmReceiver`, runs an independent 4-minute Heartbeat Watchdog (`WakeLock` + `WifiLock` + stale-feed auto-reconnect >45s), recovers half-open sockets on Wi-Fi ↔ 4G/5G handoffs via `ConnectivityManager.NetworkCallback`, and re-arms after reboot via `BootGuardianReceiver`.
- **Tier 3 — 24/7 Python Cloud/VPS Server (`python-server/`):** Production Docker / `systemd` / Windows Cloudflare Tunnel server with `QUANT_SERVER_TOKEN` Bearer authentication so the engine keeps running 24/7 even when the phone is powered off.

### 2. All-5-Platform Manual Timeframe Selector, MTF Top-Down & Playbook Price Action
- **Manual Order Timeframe Selector (All 5 Platforms):** Pick `1m | 5m | 15m | 30m | 1h | 4h | 1d` right inside the Order Ticket to dynamically recalculate timeframe-calibrated Entry/SL/TP (`TimeframePlanProfile`) and persist `entryTimeframe` for Trailing SL.
- **Multi-Timeframe (MTF) Top-Down & Selectable AutoBot Timeframe:** Configure AutoBot independently on `1m..1d` or `FOLLOW_CHART` with automatic HTF alignment (`STRICT_HTF_ALIGN`) and dynamic 2-minute scalp cooldowns.
- **Playbook Price Action & MT5 Conventions:** Closed-bar `PlaybookPriceActionAnalyzer` (MA 7/34/89 + MA 200 dynamic S&R on H1+, Hard vs Soft S&R, Dinosaur Volume `>= 2.0x`, Fake Break Bull/Bear Trap detection, W/M/Flag/Loa patterns, unfilled 2-candle Gaps, Sideway TR vs Breakout, M1 early-watch guard), `Mt5TimeConverter` (EET/EEST UTC+3/UTC+2 → Vietnam UTC+7), and exact **PIP** PnL/SL/TP readouts (Gold `1 price = 10 PIP`, FX majors, JPY crosses).

### 3. Pure-Crypto High-Liquidity Binance, Exness-Only MT5 Chart & Capital Discipline
- **Binance Pure-Crypto Liquidity Priority:** Excludes all stocks, TradFi equities, indices, commodities & leveraged tokens (`TSLA`, `NVDA`, `PAXG`, `XAU`, `SPX`, `BTCDOM`, `DEFI`, etc.) via static + `/fapi/v1/exchangeInfo` mode-isolated filtering, sorted by 24h volume descending with hard liquidity floor (`$20M`).
- **Exness MT5 Live API Chart:** MetaTrader 5 renders exclusively from Exness MT5 API candles & live Bid/Ask/Spread overlays (no TradingView widget on MT5), while Binance, Bybit, OKX, and Bitget keep full Dual-Mode TradingView charts (`Bot Structure` ↔ `TV Web`).
- **Trading Discipline Guard:** UTC+7 Daily/Weekly/Monthly PnL tracking, configurable Daily Profit Target & Daily Max Loss caps, automatic cooling-off pause after 3 consecutive losses (30 min) or 4 consecutive wins (15 min), live Exness spread-spike protection (`> 35% ATR`), and anti-negative-DCA / Fake Break / Loa / M1 safeguards.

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
│       ├── archived_exchanges/            # Preserved Bybit/OKX/Bitget source excluded from APK compilation
│       └── test/                          # 289 offline unit & integration tests (incl. CleanArchitectureBoundaryTest)
├── python-server/                         # 24/7 Cloud/VPS Python Server & Exness MT5 Live Bridge
│   ├── server_headless.py                 # 24/7 headless runner (SIGINT/SIGTERM safe)
│   ├── Dockerfile & docker-compose.yml    # One-command container deployment
│   ├── deploy/                            # systemd unit, Windows Cloudflare Tunnel script & full deploy guide
│   ├── src/                               # Quantitative engine, Binance/CCXT/Exness MT5 adapters, HTTP API
│   └── tests/                             # Automated Python HTTP & MT5 bridge unit tests
└── releases/
    └── apk/                               # Archived verified APKs (v5.2, v5.3, v5.3.1, v5.5, v5.6, v5.7, v5.8)
```

---

## Quick Start

### Option 1 — Install Prebuilt Android APK
Download and install the latest verified APK from [`releases/apk/ApexQuant-v5.8-debug.apk`](releases/apk/ApexQuant-v5.8-debug.apk).

Older verified builds are archived in [`releases/apk/`](releases/apk/) and tagged in Git (`v5.2.0`, `v5.3.0`, `v5.3.1`, `v5.5.0`, `v5.6.0`, `v5.7.0`, `v5.8.0`) for instant rollback. See [`CHANGELOG.md`](CHANGELOG.md).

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
