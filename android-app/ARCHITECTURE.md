# Quant Terminal Pro v4.0 — Kiến Trúc Clean Architecture & Package-by-Feature

Tài liệu hướng dẫn kiến trúc thực chiến cho dự án **Quant Terminal Pro (MyBot v4.0.0-clean-arch)** trên Android (Kotlin, Manual DI, Coroutines/StateFlow, Pure-Kotlin Quant & ICT Engine).

---

## 1. Sơ Đồ Clean Architecture + Package-by-Feature, SSOT & UDF

Dự án được tổ chức theo **Package-by-Feature** kết hợp **Clean Architecture** với ranh giới phụ thuộc chặt chẽ (được kiểm tra tự động trong `CleanArchitectureBoundaryTest.kt`):

- **`core/`** — Hạ tầng dùng chung & Contracts (không phụ thuộc UI của bất kỳ feature nào; chỉ `AppContainer` làm Composition Root nối dependency).
- **`feature/<name>/`** — Mỗi tính năng cô lập hoàn toàn thành 3 lớp nội bộ `data/` → `domain/` → `presentation/`. **0 cross-feature imports**: `feature/<A>` **không bao giờ** import `feature.<B>`, mà chỉ giao tiếp qua `core/contracts/*`.
- **`MainActivity.kt`** — Shell mỏng (0 import `com.example.mybot.feature.*`), chỉ làm việc với `FeatureRegistry`, `FeatureFlags`, `AppNavigationBus` và các Repository Contracts.
- **`MyBotApplication.kt`** — Điểm đăng ký duy nhất cho toàn bộ `FeatureEntry` plugin và `SettingsOnboardingEntry`.

```text
com.example.mybot
├── MyBotApplication.kt           # Composition Root duy nhất đăng ký 8 FeatureEntry + Onboarding
├── MainActivity.kt               # Shell điều hướng động (ZERO import feature.*)
├── core/
│   ├── common/                   # AppResult, AppError (7 subtypes), DispatcherProvider, PriceFormatter, CoroutineGuards
│   ├── config/                   # FeatureFlags & FeatureFlagKey (Kill Switch runtime/compile-safe)
│   ├── contracts/                # TradingDomainContracts (Pure Kotlin), RepositoryContracts, ExchangeContracts,
│   │                             # FeatureEntry / FeatureRegistry, AppNavigationBus
│   ├── di/                       # AppContainer (Manual DI + viewModelFactory, 0 reflection overhead)
│   ├── logging/                  # AppLogger & DefaultAppLogger (Logcat tag "QuantBot", tự động ẩn secrets)
│   ├── network/                  # HttpClientProvider (OkHttp pool), BinanceWebSocketManager
│   ├── storage/                  # CredentialVault (Android Keystore AES-256-GCM), BotStateStore (Atomic JSON)
│   └── ui/                       # UiExtensions (Snackbar, Badge, Pill, Dialog helpers)
└── feature/
    ├── analysis/                 # data (DefaultAnalysisEngine) + domain (Indicators, AuditedICT, Scorer, Plan, MT5Mapper)
    ├── exchange/                 # data (Binance/MT5/MultiCrypto Strategies, DefaultMarketRepository, DefaultPortfolioRepository)
    ├── markets/                  # domain (UseCases) + presentation (MarketsFeatureEntry, Fragment, ViewModel, Adapters)
    ├── trade/                    # domain (UseCases) + presentation (TradeFeatureEntry, Fragment, Zero-Alloc Chart, Lazy WebView)
    ├── advisor/                  # domain (UseCases) + presentation (AdvisorFeatureEntry, Fragment, ViewModel)
    ├── autobot/                  # data (DefaultAutoBotRepository) + domain (AutoTraderEngine, UseCases) + presentation
    ├── wallet/                   # domain (PositionManager, 7 UseCases) + presentation (WalletFeatureEntry, Fragment, Adapters)
    ├── settings/                 # data (DefaultSettingsRepository) + domain (Onboarding/API UseCases) + presentation (Settings + FirstLaunchSetup)
    ├── techdocs/                 # domain (BuildTechDocsTelemetryUseCase) + presentation (TechDocsFeatureEntry, Fragment, ViewModel)
    └── logs/                     # domain (ObserveLogsUseCase, ClearLogsUseCase) + presentation (LogsFeatureEntry, Fragment, Adapter)
```

### Luồng Dữ Liệu Một Chiều (UDF) & Nguồn Chân Lý Duy Nhất (SSOT)

```text
[ExchangeStrategy / WebSocket / BotStateStore / CredentialVault]   (DataSource)
                             │
                             ▼  AppResult<T>
[MarketRepository / PortfolioRepository / AutoBotRepository / SettingsRepository]  (SSOT StateFlow)
                             │
                             ▼  Pure-Kotlin Business Rules
                       [Feature UseCases]                          (Domain — 0 android.*)
                             │
                             ▼  UiState (StateFlow) + UiEffect (SharedFlow)
                    [Feature ViewModel]                            (Presentation)
                             │  ▲
               render(state) │  │ onEvent(UiEvent)
                             ▼  │
                   [Feature Fragment / XML]                        (UI)
```

- **SSOT**: Trạng thái phiên giao dịch, vị thế mở, số dư, cấu hình AutoBot và xác thực API chỉ nằm duy nhất trong 4 Repository tại `AppContainer`. Các màn hình (`Markets`, `Trade`, `Advisor`, `Wallet`, `AutoBot`) đọc cùng một luồng `StateFlow` → luôn đồng bộ tức thì, không bao giờ lệch dữ liệu.
- **Explicit Errors**: Mọi lỗi mạng, parse JSON, xác thực API hay validate lệnh đều trả về `AppResult.Failure(AppError.*)` tách biệt `technicalMessage` (log) và `userMessage` (tiếng Việt hiển thị cho người dùng).
- **Onboarding 1 lần duy nhất**: `FirstLaunchSetupFragment` chỉ hiển thị khi `CheckOnboardingUseCase()` trả về `true` (`!vault.isOnboardingCompleted()`). Ngay khi nhấn bỏ qua dùng Demo hoặc lưu khóa API thành công (`CompleteOnboardingUseCase` / `SaveExchangeApiUseCase`), cờ `onboarding_completed_v1` được ghi bền vững vào `CredentialVault` và không bao giờ xuất hiện lại ở các lần mở app sau.

---

## 2. Cách Tắt/Mở Hoặc Xóa 1 Tính Năng Trong Dưới 1 Phút

### Cách A — Tắt/Mở Tức Thì Qua Kill Switch (`FeatureFlags.kt`) (~10 giây)

Mở `app/src/main/java/com/example/mybot/core/config/FeatureFlags.kt` và đổi cờ tương ứng sang `false` (hoặc gọi runtime `container.featureFlags.setFlag(FeatureFlagKey.AUTOBOT_ENABLED, false)`):

```kotlin
data class FeatureFlagConfig(
    val marketsEnabled: Boolean = true,
    val tradeEnabled: Boolean = true,
    val advisorEnabled: Boolean = true,
    val autoBotEnabled: Boolean = false,           // <-- Tắt toàn bộ AutoBot!
    val walletEnabled: Boolean = true,
    val settingsEnabled: Boolean = true,
    val techDocsEnabled: Boolean = true,
    val logsEnabled: Boolean = true,
    val tradingViewWebViewEnabled: Boolean = true, // <-- false = Chế độ tiết kiệm RAM
    val onboardingEnabled: Boolean = true
)
```

**Hiệu lực tự động ngay lập tức:**
1. `FeatureRegistry.bottomTabEntries()` / `drawerEntries()` loại bỏ tab/mục menu bị tắt mà không cần sửa `MainActivity`.
2. Thanh Top Bar tự ẩn badge `AUTO` hoặc nút `⚙️ Settings` nếu cờ tương ứng tắt.
3. Với `AUTOBOT_ENABLED = false`, `DefaultAutoBotRepository` chặn hoàn toàn cả `toggleEnabled()`, `saveConfig(enable = true)` lẫn thực thi mở lệnh trong `evaluateCycle()`.

### Cách B — Xóa Hẳn 1 Tính Năng Khỏi Mã Nguồn (~45 giây)

Ví dụ muốn gỡ hoàn toàn tính năng `techdocs` (hoặc bất kỳ màn hình nào):
1. **Xóa thư mục** `app/src/main/java/com/example/mybot/feature/techdocs/`.
2. **Xóa 1 dòng đăng ký** `TechDocsFeatureEntry()` trong `MyBotApplication.kt` (và dòng khai báo `UseCase` của nó trong `AppContainer.kt` nếu có).
3. *(Tùy chọn)* Xóa layout `fragment_techdocs.xml` tương ứng.
4. **Không cần chạm vào `MainActivity.kt` hay bất kỳ feature nào khác!** Chạy `.\gradlew.bat :app:testDebugUnitTest` để xác nhận biên dịch sạch 100%.

---

## 3. Cách Thêm 1 Tính Năng Mới Đúng Chuẩn SOLID + SSOT

Giả sử thêm tính năng mới `alerts` (Cảnh báo giá):

1. **Tạo cấu trúc thư mục cô lập** dưới `feature/alerts/`:
   - `feature/alerts/domain/AlertsUseCases.kt` — Pure Kotlin (**0 import `android.*`**, chỉ phụ thuộc `core/contracts/*`).
   - `feature/alerts/presentation/AlertsUiState.kt` — `data class AlertsUiState`, `sealed interface AlertsUiEvent`, `sealed interface AlertsUiEffect`.
   - `feature/alerts/presentation/AlertsViewModel.kt` — Nhận `MarketRepository` + `AlertsUseCases` qua constructor (Manual DI), expose `StateFlow<AlertsUiState>` dùng `SharingStarted.WhileSubscribed(5_000)`.
   - `feature/alerts/presentation/AlertsFragment.kt` — Chỉ quan sát `repeatOnLifecycle(STARTED)`, không chứa logic nghiệp vụ, giải phóng `_binding = null` trong `onDestroyView()`.
   - `feature/alerts/presentation/AlertsFeatureEntry.kt` — Implement `FeatureEntry`.
2. **Thêm cờ Kill Switch** vào `FeatureFlagKey` & `FeatureFlagConfig` trong `core/config/FeatureFlags.kt` (mặc định `true`) và khai báo ID trong `res/values/ids.xml`.
3. **Khai báo `AlertsFeatureEntry`**:

```kotlin
package com.example.mybot.feature.alerts.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class AlertsFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.ALERTS_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.drawer_alerts,
        title = "🔔 Cảnh Báo Giá",
        iconRes = R.drawable.ic_logs,
        slot = FeatureSlot.DRAWER, // hoặc FeatureSlot.BOTTOM_TAB
        order = 13
    )

    override fun createFragment(): Fragment = AlertsFragment()

    companion object {
        const val ID = "alerts"
    }
}
```

4. **Đăng ký đúng 1 dòng** `AlertsFeatureEntry()` trong `MyBotApplication.kt` và khởi tạo `by lazy` UseCase trong `AppContainer.kt`.
5. **Chạy `CleanArchitectureBoundaryTest`** để đảm bảo 0 cross-feature import và 0 `android.*` trong `domain/`.

---

## 4. Cách Lọc Logcat Nhanh Theo Từng Lớp & Tính Năng

Toàn bộ log ứng dụng đi qua `AppLogger` (`DefaultAppLogger`) với Logcat tag chuẩn **`QuantBot`** và định dạng cố định:

```text
[FEATURE][LAYER] <message> | context={k=v} | cause=<redacted>
```

### Các lệnh `adb logcat` thực chiến

```powershell
# 1. Xem toàn bộ log có cấu trúc của Quant Terminal Pro
adb logcat -s QuantBot:*

# 2. Lọc riêng luồng dữ liệu màn hình Giao Dịch ([TRADE][DATA])
adb logcat -s QuantBot:* | Select-String "\[TRADE\]\[DATA\]"

# 3. Lọc riêng quyết định của bộ máy Auto Bot ([AUTOBOT][DOMAIN] / [AUTOBOT][REPO])
adb logcat -s QuantBot:* | Select-String "\[AUTOBOT\]\[(DOMAIN|REPO)\]"

# 4. Lọc riêng cài đặt, Onboarding & xác thực API ([SETTINGS][UI] / [SETTINGS][VERIFY] / [SETTINGS][VAULT])
adb logcat -s QuantBot:* | Select-String "\[SETTINGS\]\[(UI|VERIFY|VAULT|VM)\]"

# 5. Lọc riêng khớp lệnh, đồng bộ ví & quản trị rủi ro ([PORTFOLIO][TRADE] / [EXCHANGE][MT5])
adb logcat -s QuantBot:* | Select-String "\[(PORTFOLIO|EXCHANGE)\]"

# 6. Chỉ xem Cảnh báo (W) và Lỗi (E)
adb logcat -s QuantBot:W
```

### Bảo Mật Log & Tối Ưu Bản Release

- **Tự động ẩn bí mật (`****REDACTED****`)**: `DefaultAppLogger.redactText()` và `redactContext()` tự động che mọi key/giá trị nhạy cảm (`apiKey`, `apiSecret`, `passphrase`, `password`, `mt5Password`, `signature`, `token`, `X-MBX-APIKEY`, `Authorization`, `Bearer ...`) và mọi chuỗi hex/alphanumeric từ 24 ký tự trở lên — kể cả bên trong `throwable.message`.
- **Tắt hoàn toàn Debug log trên Release**: `DefaultAppLogger(isDebugBuild = BuildConfig.DEBUG)` bỏ qua ngay `logger.d(...)` khi `isDebugBuild == false`, tránh tốn CPU/I/O và tránh lộ thông tin nội bộ trên bản production.
- **Ring Buffer giới hạn bộ nhớ**: Giữ tối đa `150` dòng gần nhất trong `ArrayDeque` cho màn hình **Nhật Ký Hệ Thống** (`LogsFragment`), không bao giờ phình RAM theo thời gian chạy.

---

## 5. Tổng Quan Tối Ưu RAM & Hiệu Năng Runtime

| Kỹ thuật tối ưu | Vị trí cài đặt | Hiệu quả đạt được |
|---|---|---|
| **Single-Active-Fragment `replace()`** | `MainActivity.replaceFragment()` | Chỉ giữ đúng **1 cây View Fragment** sống trong RAM thay vì `add()/hide()` đồng thời 8 màn hình → giảm **40–60% RAM** và dừng tự động toàn bộ `repeatOnLifecycle(STARTED)` khi đổi tab. |
| **Lazy `WebView` + `TRADINGVIEW_WEBVIEW_ENABLED`** | `TradeFragment.kt`, `FullscreenChartDialog.kt`, `FeatureFlags.kt` | Chromium `WebView` (~60–120 MB RAM) **không được khởi tạo** khi mở app hay mở tab Trade; chỉ khởi tạo đúng lúc người dùng bấm chế độ TradingView và bị hủy triệt để (`stopLoading` → `loadUrl("about:blank")` → `removeAllViews` → `destroy()`) ngay khi chuyển về Quant Chart hoặc rời màn hình. Bật **Chế độ Tiết Kiệm RAM** trong Settings sẽ gán `TRADINGVIEW_WEBVIEW_ENABLED = false` để khóa hẳn WebView. |
| **Zero-Allocation `onDraw()` Canvas** | `QuantCandlestickChartView.kt` | Toàn bộ `Paint`, `Path` (`ema21Path`, `ema50Path`, `ema200Path`), `RectF` và buffer đường giá anti-overlap được cấp phát sẵn 1 lần lúc init — **0 cấp phát bộ nhớ tạm** trong `onDraw()`, giữ khung hình 60fps ổn định không bị GC stutter khi kéo/zoom nến. |
| **Manual DI + `by lazy` UseCases** | `AppContainer.kt` | Không dùng reflection runtime, khởi tạo lười các UseCase khi cần; `StateFlow` dùng `SharingStarted.WhileSubscribed(5_000)` để tạm ngừng kết hợp luồng khi app xuống nền. |
| **An toàn Cold-Start & Bắt lỗi có cấu trúc** | `BotStateStore.kt`, `CoroutineGuards.kt` | `autoTrading` luôn ép về `false` khi lưu và khởi động lại; mọi coroutine scope đều gắn `SupervisorJob` + `createSafeExceptionHandler` để không bao giờ crash ứng dụng khi mất mạng. |
