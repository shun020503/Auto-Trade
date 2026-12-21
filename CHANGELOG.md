# Changelog & Release Archive

All notable releases are preserved chronologically via Git commits, annotated tags, and archived APK builds in [`releases/apk/`](releases/apk/) so you can revert or roll back cleanly at any time.

## Releases

### `v5.9.0` — Parallel Direct Exness Trading API (Ed25519 + WS), 150ms MT5 Bridge WebSocket, Unified Offline Lightweight Charts & Deep Dead-Code Cleanup *(Latest)*
- **Tag:** `v5.9.0`
- **APK:** [`releases/apk/ApexQuant-v5.9-debug.apk`](releases/apk/ApexQuant-v5.9-debug.apk) (`versionCode = 60`)
- **Source:** `android-app/` (**301/301 unit tests PASS**, **0 Lint errors**, **0 Kotlin warnings**) + `python-server/` (**12/12 unit tests PASS**)
- **New Features (`feat:`):**
  - **Parallel Direct Exness Trading Platform (`TradingPlatform.EXNESS` — Hướng B, Zero PC Needed):** Connects directly from Android to the official **Exness Public Trader API** (`https://api.exness.com` + dynamic `/v1/trading/access-point` discovery + WebSocket `exness-ws-protocol` `/ws/ticks` 100–500ms) using pure-Kotlin RFC-8032 **Ed25519** signing (`ExnessApiSigner`, bit-for-bit verified against RFC-8032 test vectors 1–3, auto clock-offset calibration on HTTP `Date` headers, PEM/Hex/Base64/Bearer support), instrument `point_digits` price formatting, live positions/wallet snapshot, market open/close, and SL/TP order sync — running cleanly alongside `BINANCE` and `MT5`.
  - **150ms MT5 PC/VPS Bridge WebSocket (`GET /ws/mt5/ticks` & `GET /api/mt5/tick` — Hướng A):** Upgraded `python-server/` with a zero-dependency RFC-6455 WebSocket tick stream calling `mt5.symbol_info_tick()` every 150ms (with live symbol switching, idle deduplication, Ping/Pong, and `QUANT_SERVER_TOKEN` auth) paired with `Mt5BridgeWebSocketManager` on Android to stream live pip-by-pip ticks directly into Lightweight Charts alongside `/api/mt5/candles` (`mt5.copy_rates_from_pos()`).
  - **Parallel 3-Platform Login & Onboarding UI:** Added dedicated **Exness API** tab (`API Key`, masked `Secret/Private Key` with toggle, `Account ID`, `Base URL`, `WS URL` encrypted in Android Keystore) beside **Binance** and **MT5 Bridge** across Drawer, Top Switcher, Settings, and Onboarding.
- **Fixes & Refactoring (`refactor:`):**
  - **Unified Offline TradingView Lightweight Charts v4.2.1 (Removed Public `TV_WEB` & RAM Saver):** Deleted the heavy public `s3.tradingview.com/tv.js` WebView widget (`ChartRenderMode`, `TV_WEB`, `TRADINGVIEW_WEBVIEW_ENABLED`, `ramSaverEnabled`, `switchRamSaver`, `btnChartModeToggle`, `UiExtensions.buildTradingViewEmbedHtml`) so all 3 platforms render instant, zero-lag offline Lightweight Charts with live WebSocket candle/wick updates.
  - **Removed Redundant Third-Party MetaApi Cloud Plumbing:** Replaced dead MetaApi Cloud fields & code in `Mt5ExchangeStrategy`, `PlatformCredentials`, `CredentialVault`, `SettingsFragment`, and `FirstLaunchSetupFragment` with native Exness Direct API + MT5 150ms Bridge WS, and added `isKnownMt5Symbol` unknown-symbol protection to `Mt5ExchangeStrategy.executeOrder`.
  - **Deep Dead-Code & Hygiene Sweep:** Deleted 11 verified dead/unused code & resource clusters (`RefreshAdvisorAnalysisUseCase`, `AdvisorUiEffect`, `TradeUiEvent.OpenMt5Settings`, `AppNavCommand.OpenAutoBot`, `MarketsUiState.searchQuery`, duplicate `formatPriceWithDigits`, unused `fetchExnessLiveQuote`, `MT5_TIER1/2_SYMBOLS`, 7 unused XML ViewBinding IDs, and archived exchange domains from `network_security_config.xml`) — verified **0 `UnusedResources`**, **0 `UnusedIds`**, **0 `NewApi`**, and **0 `MultiCryptoExchangeStrategy` DEX classes**.

### `v5.8.0` — MT5 Realtime Spot BBO & Binance WS Proxy, MetaApi Cloud Direct (Exness Real), Anti-`100.00` Spike Guard, 15s Breakeven Prompt, 2-Exchange Optimization, Fixed Apply-Bot-Plan, Quant Accuracy & In-App Updates
- **Tag:** `v5.8.0`
- **APK:** [`releases/apk/ApexQuant-v5.8-debug.apk`](releases/apk/ApexQuant-v5.8-debug.apk) (`versionCode = 59`)
- **Source:** `android-app/` (**289/289 unit tests PASS**, **0 Lint errors**, **0 Kotlin warnings**) + `python-server/` (7/7 unit tests PASS)
- **New Features (`feat:`):**
  - **MT5 Realtime Chart Engine (Swissquote Institutional Spot BBO + Binance WS Proxy + Exness/MetaApi Priority):** Real-time 1s live Bid/Ask/Mid quotes for Gold (`XAU/USD`), Silver (`XAG/USD`), and Forex pairs via Swissquote public live BBO with automatic weekend `PAXG/USDT` fallback; real-time Binance WebSocket streaming for MT5 Crypto (`BTC/USD`, `ETH/USD`, `SOL/USD`, `BNB/USD`, `XRP/USD`, `DOGE/USD`); live OHLC tail patching, UTC+7-aligned bar rollover, and flashing `● LIVE` HUD indicator across embedded & fullscreen charts.
  - **Exness MT5 Real Direct Login via MetaApi Cloud REST:** Direct HTTPS connection from Android to real Exness MT5 servers (e.g. `Exness-MT5Real7`) using encrypted `MetaApi Token` + `Account ID` + `Region` (live quotes, candles, balance, positions, orders & SL/TP modify with zero Windows PC required), alongside the existing 0ms Exness PC/VPS Bridge and clear Exness Personal Area API guidance.
  - **15-Second Breakeven Confirmation Popup (`BreakevenPromptCoordinator` + `MainActivity`):** When Auto-BE triggers on an active foreground position, displays a live 15-second countdown confirmation dialog allowing **Kéo SL Về Hòa Ngay** or **Giữ SL Cũ** (suppressing re-prompts while keeping manual BE/SL edits unlocked); automatically moves SL to Entry, syncs exchange `STOP_MARKET`, and fires an alert if the 15s countdown expires unanswered.
  - **Standalone In-App Changelog & Updates Module (`core/updates/AppUpdatesModule.kt`):** New pluggable drawer feature (`🆕 Cập Nhật & Sửa Lỗi`, ordered immediately below `📖 Kỹ Thuật & Mô Tả Bot`, toggleable via `FeatureFlagKey.UPDATES_LOG_ENABLED`) + reactive shortcut card in Settings, featuring filterable Vietnamese release notes and category counters.
- **Fixes & Refactoring (`refactor:`):**
  - **Eliminated Phantom `100.00` Price Spike & Cross-Platform Leak:** Removed all fake `?: 100.0` price/candle fallbacks in `Mt5ExchangeStrategy.kt`, tagged `TrackedPositionRef` with `platform` + `sessionGeneration` barrier in `DefaultMarketRepository.kt`, and added a strict single-tick price-anomaly guard (`[0.33x, 3.0x]`) across `PositionManager.kt` and `DefaultPortfolioRepository.kt` (including `updatePositionTpSl` and `buildAccountSummary`).
  - **2-Exchange APK Optimization (Binance & MT5 Only):** Archived `MultiCryptoExchangeStrategy.kt` (Bybit/OKX/Bitget) intact into `android-app/app/src/archived_exchanges/` (excluded from Gradle compilation — verified `0` DEX entries in APK) with `ARCHIVE_README.md` restore instructions and graceful legacy ID fallback to `BINANCE`.
  - **Fixed "⚡ Nạp Chuẩn Bot" & Advisor/Scanner Plan Transfer:** Migrated `TradeViewModel` effects to buffered `Channel(Channel.BUFFERED)`, added `TradeUiEvent.ApplyBotPlanNow`, enforced `marketMode` freshness checks, forced focus/keyboard clear, auto-filled safe `minAmount`/SL/TP/Side, smooth-scrolled & highlighted the Order Ticket, and added crisp confirmation/error Snackbars.
  - **Bot Algorithm Accuracy & Anti-Junk Hardening:** Closed-candle indicator + ICT anti-repaint stability, replaced `WeakHashMap` side-channel with pure-Kotlin `IndicatorSnapshot` fields, added flash-wick (`>3.5x ATR`), pump-and-dump (`ATR/price > 7%/8.5%`), dead-chop (`ADX < 16 & BB < 2.2`), Tug-of-War, and minimum R:R (`1:1.35`) gates, fixed `TradePlanBuilder` crypto `0.25%` SL noise floor, and blocked obscure Testnet micro-caps (`CYS/USDT`, `BTW/USDT`).
  - **Security, Redaction & Drawer Hygiene:** Fixed `Authorization: Bearer` & JSON `"mt5ApiToken"`/`"auth-token"` redaction in `CredentialSanitizer`/`DefaultAppLogger`, prevented invalid MetaApi/Bridge creds from persisting into Keystore, validated MetaApi `accountId` & `exnessSuffix` against path traversal, fixed UTC+7 bar-rollover math & `pendingLiveTick` cross-symbol guard, bumped `LogsFeatureEntry.order = 13`, and auto-closed disabled drawer screens.

### `v5.7.0` — ApexQuant Rebrand, Standalone Event-Only Notifications, Silent Background Guardian, Live Position R:R & Anti-Stale-Queue Fresh Entry Guard
- **Tag:** `v5.7.0`
- **APK:** [`releases/apk/ApexQuant-v5.7-debug.apk`](releases/apk/ApexQuant-v5.7-debug.apk) (`versionCode = 58`)
- **Source:** `android-app/` (**212/212 unit tests PASS**, **0 Lint errors**) + `python-server/` (7/7 unit tests PASS)
- **New Features (`feat:`):**
  - **Standalone Notification Module (`core/notifications/TradeNotificationModule.kt`):** Completely isolated single-file notification subsystem (`TradeAlertEvent`, `NotificationPreferences`, `TradeNotificationPolicy`, 4-channel Android O+ `sound × vibrate` matrix, `TradeNotificationController`, programmatic Material 3 `NotificationSettingsFragment`, and `NotificationFeatureEntry` toggled via `FeatureFlagKey.NOTIFICATIONS_ENABLED`). Notifies **ONLY** on trade events (**Order Opened**, **Stop-Loss Moved**, **Order Closed**) with full in-app per-event/sound/vibration configuration, test alert button, and 1-tap OS silent-channel shortcut.
  - **Active Position Live R:R Strip (`PositionRrMetrics` + `PositionCardBinder`):** Displays prominent target `R:R 1:X.XX` (with `1:99+` overflow cap), live `+/-X.XXR` multiple, residual Risk → Target Reward USD (with dynamic `USD/*` MT5 VPP math), and post-BE / Trailing profit-locked summary (`🛡️ Khóa +X.XXR` / `🛡️ Khóa lãi` even for exchange-synced positions without `initialStopLoss`) across both Trade and Wallet position cards.
  - **ApexQuant Brand Identity & Custom Adaptive/Legacy Icons:** Renamed app to **ApexQuant**, replaced default Android bugdroid icons with a custom obsidian-gold-emerald geometric fintech adaptive icon (`ic_launcher_background.xml`, `ic_launcher_foreground.xml`, `ic_launcher_monochrome.xml`), pure-white status-bar silhouette (`ic_stat_apexquant.xml`), and 10 supersampled legacy PNG mipmaps (`mdpi`–`xxxhdpi`, square & round).
  - **AutoBot Real-Time Fresh Entry Guard (`EntryFreshnessGuard`):** Eliminates stale queued entries via 5 pure-Kotlin gates (timeframe Signal Age TTL `45s/90s/120s`, directional EMA21 stretch `<= 1.55x ATR` + `2.5%` fallback, symmetric RSI/BB exhaustion, pullback-missed guard, and pre-execution real-time quote drift / TP1 progress / live R:R verification).
- **Fixes & Refactoring (`refactor:`):**
  - **Silent Background Execution & 2.5Hz FGS Storm Fix:** Replaced continuous 3-second foreground status notification updates in `BotGuardianService` with a single silent `IMPORTANCE_MIN` / `VISIBILITY_SECRET` / `FOREGROUND_SERVICE_DEFERRED` keeper (deleting legacy noisy channels on startup), added `.distinctUntilChanged()` to lifecycle observation, made `BotGuardianService.syncWithContainer()` strictly idempotent, and gated `DefaultPortfolioRepository.onPositionsCountChanged` strictly on actual position-count changes (eliminating 2.5Hz Binder IPC churn).
  - **Zero Stale AutoBot Queue & Execution Races:** Removed cached `scannerResults` replay in `AppContainer.onEnabledTriggered`, gated `onScanCompleted` strictly on `!walletOnly` so manual `"Quét Ví"` never triggers AutoBot on dust assets, stopped `analyzeSingleSymbol` from clobbering fresher live WS prices, fetched genuine fresh quotes before each AutoBot order, re-verified AutoBot enabled/session state mid-loop, cleared stale `topCandidates` on `recordSymbolClosed` without clobbering OFF status, fixed full-slot candidate `eligible = false` reporting, and rejected `isMidRangeChop` under `enforcePlaybookGuards`.
  - **Multi-Position Alert Integrity & Lifecycle Hardening:** Added `eventId` (position ID) to `TradeAlertEvent` + monotonic unique `notificationId` sequence + bounded FIFO dedup cache (`<= 64`), deferred MAINNET auto-close push alerts until exchange confirmation, added `areNotificationsEnabled()` check across API 24–36, cleared all listeners in `NotificationSettingsFragment.onDestroyView()`, and migrated to M3 `MaterialSwitch`.
  - **DRY & Dead-Code Cleanup:** Consolidated duplicated `TradePositionsAdapter` & `PositionAdapter` binding logic into `PositionCardBinder`, removed 11+ verified zero-caller dead methods/constants/fields (`CoroutineGuards.runCatchingNonCancellation`, `FeatureRegistry.registerEntry`/`registerOnboarding`, `RemoteCloudEngineClient.fetchState`, `Mt5TimeConverter.convertMt5EpochToUtcMs`, `FeatureFlags.updateConfig`/`resetDefaults`, `BotGuardianService.CHANNEL_ID`/`ACTION_STOP_GUARDIAN`, `SettingsFragment.newInstance`, `PositionEnginePort.getCooldownMap`, `PositionManager.lastClosedBySymbol`, etc.), and deleted 10 obsolete `.webp` mipmap icons.

### `v5.6.0` — Android 15/16 Hardened Guardian, Exness-Only MT5 Chart, Binance Pure-Crypto Liquidity, All-5-Platform Manual Timeframe SL/TP & Playbook Discipline
- **Tag:** `v5.6.0`
- **APK:** [`releases/apk/QuantTerminalPro-v5.6-debug.apk`](releases/apk/QuantTerminalPro-v5.6-debug.apk) (`versionCode = 57`)
- **Source:** `android-app/` (**165/165 unit tests PASS**, **0 Lint errors**) + `python-server/` (7/7 unit tests PASS)
- **New Features (`feat:`):**
  - Inline manual-order timeframe selector (`1m | 5m | 15m | 30m | 1h | 4h | 1d`) across **all 5 platforms** (Binance, MT5, Bybit, OKX, Bitget) with timeframe-calibrated `TimeframePlanProfile` SL/TP suggestions and `entryTimeframe` persistence.
  - `Mt5TimeConverter` converting MT5 EET/EEST Open Time (Summer UTC+3 `+4h` / Winter UTC+2 `+5h`) into Vietnam `UTC+7`, plus exact **PIP** conversion & display (Gold `1 price = 10 PIP`, FX majors, JPY crosses, Silver, US Indices) on Trade & Wallet cards.
  - `PlaybookPriceActionAnalyzer` (closed-bar anti-repaint): MA 7/34/89 confirmation + MA 200 dynamic S&R anchor (H1+), Hard vs Soft S&R (`Cản cứng`), Dinosaur Volume (`>= 2.0x`), Fake Break Bull/Bear Trap detection, completed W/M/Flag/Broadening (Loa) patterns, unfilled 2-candle Gaps (auto-erased when filled), Sideway (TR) vs Breakout phase, and M1 early-watch guard.
  - `TradingDisciplineGuard` & AutoBot Discipline UI: UTC+7 Daily/Weekly/Monthly PnL tracker, configurable Daily Profit Target & Daily Max Loss caps, automatic cooling-off pause after 3 consecutive losses (30m) or 4 consecutive wins (15m), live Exness spread spike guard (`> 35% ATR`), and Fake Break / Loa / M1 / negative-DCA safeguards.
- **Fixes & Refactoring (`refactor:`):**
  - Hardened `BotGuardianService` for Android 15/16 (`targetSdk = 36`): `onTimeout()` handler (prevents `RemoteServiceException` on 6h `dataSync` quota), independent 4-minute Heartbeat Watchdog (`GuardianWatchdogPolicy`) renewing `WakeLock`/`WifiLock` and reconnecting stale feeds (`>= 45s`), `ConnectivityManager.NetworkCallback` Wi-Fi ↔ 4G/5G handoff recovery, `BootGuardianReceiver`, and non-exported `GuardianRecoveryAlarmReceiver`.
  - Removed TradingView completely from MT5 (`TradeFragment` & `FullscreenChartDialog` render exclusively from Exness MT5 API with live Bid/Ask/Spread overlays; Binance/Bybit/OKX/Bitget keep dual-mode TradingView intact).
  - Blocked all stocks, TradFi equities, indices, commodities & leveraged tokens on Binance (`MarketCapRanker.isNonCryptoStockOrIndex` + dynamic `/fapi/v1/exchangeInfo` filtering with mode-isolated `inactiveSymbolsByMode` preventing Futures→Spot bleed) and enforced 24h liquidity-descending sort.
  - Fixed stuck SL/TP values when switching timeframes on the same symbol in manual order entry, fixed 5-bar swing pivot false positives on flat bars next to spikes, and deleted 4 unused `res/anim/slide_*.xml` resources & dead field `sweptLevel`.

### `v5.5.0` — 3-Tier 24/7 Guardian/Cloud, MTF Top-Down, Hard Liquidity Filter & Exness Live API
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
