# Archived Exchanges — Bybit, OKX & Bitget

This directory preserves **100% of the source code** for `MultiCryptoExchangeStrategy.kt` (Bybit v5, OKX v5, and Bitget v2 market feeds & authenticated signing) **outside** of Gradle's `app/src/main` source set.

Because `app/build.gradle.kts` does not register `src/archived_exchanges` under `sourceSets.main`, Gradle does **not** compile these files into the APK, keeping the production binary lean and focused on **Binance (Spot & Futures)** and **MetaTrader 5 (Exness / Forex & Vàng)**.

---

## Files Preserved Here

- `java/com/example/mybot/feature/exchange/data/MultiCryptoExchangeStrategy.kt`

---

## How to Re-Enable Bybit, OKX, or Bitget in the Future

1. **Restore the strategy source file to `src/main`:**
   Move `app/src/archived_exchanges/java/com/example/mybot/feature/exchange/data/MultiCryptoExchangeStrategy.kt` back to:
   `app/src/main/java/com/example/mybot/feature/exchange/data/MultiCryptoExchangeStrategy.kt`

2. **Re-add enum values to `TradingPlatform`:**
   In `app/src/main/java/com/example/mybot/core/contracts/TradingDomainContracts.kt`, restore:
   ```kotlin
   BYBIT("BYBIT", "Bybit (Crypto)", "BYBIT", "USDT", "Coin", "BTC/USDT"),
   OKX("OKX", "OKX (Crypto)", "OKX", "USDT", "Coin", "BTC/USDT", needsPassphrase = true),
   BITGET("BITGET", "Bitget (Crypto)", "BITGET", "USDT", "Coin", "BTC/USDT", needsPassphrase = true),
   ```
   And restore their TradingView prefixes (`"BYBIT"`, `"OKX"`, `"BITGET"`) in `feature/analysis/domain/Mt5SymbolMapper.kt`.

3. **Register strategies in `AppContainer`:**
   In `app/src/main/java/com/example/mybot/core/di/AppContainer.kt`:
   - Instantiate `MultiCryptoExchangeStrategy` for `TradingPlatform.BYBIT`, `TradingPlatform.OKX`, and `TradingPlatform.BITGET`.
   - Pass them alongside `binanceStrategy` and `mt5Strategy` into `DefaultExchangeStrategyRegistry(...)`.

4. **Restore UI platform pickers & passphrase input fields:**
   - `app/src/main/res/menu/drawer_nav_menu.xml` & `app/src/main/java/com/example/mybot/MainActivity.kt` (drawer menu items & selection sync)
   - `app/src/main/res/layout/fragment_settings.xml` & `SettingsFragment.kt` (platform pills + `groupPassphrase` / `etPassphrase`)
   - `app/src/main/res/layout/fragment_onboarding_setup.xml` & `FirstLaunchSetupFragment.kt` (onboarding pills + `onbGroupPassphrase` / `onbEtPassphrase`)

> Note: `PlatformCredentials.passphrase`, `TradingPlatform.needsPassphrase`, `CredentialVault` passphrase encryption, and HTTPS-only TLS rules in `res/xml/network_security_config.xml` remain intact for seamless future re-activation.
