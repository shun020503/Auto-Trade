# ApexQuant — Bot Giao Dịch Định Lượng Đa Nền Tảng (Android & Máy Chủ 24/7)

<p align="center">
  <strong>🌐 Ngôn ngữ:</strong>
  <a href="README.vi.md"><strong>Tiếng Việt</strong></a> &nbsp;|&nbsp;
  <a href="README.md">English</a>
</p>

<p align="center">
  <strong>Ứng dụng Android Native (Kotlin Clean Architecture) + Máy chủ Python Cloud/VPS 24/7 &amp; Exness MT5 Live Bridge</strong><br/>
  Tinh gọn 3 nền tảng chủ lực: Binance (Futures, Spot, Earn, Funding) • Exness Direct API (Ed25519 REST + WS) • MetaTrader 5 PC/VPS Bridge (150ms WS) *(Mã nguồn Bybit/OKX/Bitget lưu trữ tại `app/src/archived_exchanges/`)*
</p>

---

## Giới Thiệu

**ApexQuant (`Auto-Trade`)** là hệ thống bot giao dịch định lượng hoàn chỉnh kết hợp giữa **ứng dụng Android Native tối ưu RAM** (`android-app/`) và **máy chủ Python chạy nền 24/7 + Cầu nối dữ liệu thật Exness MT5** (`python-server/`).

Hệ thống tích hợp **Bộ chấm điểm hợp lưu 8 Lớp + Smart Money (ICT)**, **Phân tích Đa Khung (MTF Top-Down)**, **Phân tích Volume Mua/Bán – Dòng tiền – Bộ lọc thanh khoản cứng**, **Trailing SL theo cấu trúc 3 tầng**, **Quản lý đa phiên cô lập theo mã băm API Key**, và **Kiến trúc bảo vệ lệnh 24/7 3 tầng** giúp lệnh vẫn cắt SL/TP và dời SL ngay cả khi tắt màn hình hoặc tắt hẳn điện thoại.

---

## Tính Năng Nổi Bật (v5.9.0)

### 0. Đăng Nhập Trực Tiếp Exness Trading API (Song Song MT5), WebSocket Bridge 150ms & Thống Nhất Lightweight Charts (Mới v5.9.0)
- **Nền Tảng Exness API Trực Tiếp (`TradingPlatform.EXNESS` — Hướng B, Không Cần PC):** Đăng nhập và giao dịch thẳng bằng **API Key + Secret/Private Key + Account ID** từ *Quản lý API* trên Exness Personal Area thông qua **Exness Public Trader API** (bộ ký thuần Kotlin RFC-8032 **Ed25519**, tự đồng bộ lệch đồng hồ máy chủ, tự phát hiện Access Point, WebSocket `exness-ws-protocol` 100–500ms, chuẩn hóa giá `point_digits`), chạy song song hoàn toàn với `MT5` và `BINANCE`.
- **WebSocket 150ms Trên MT5 PC/VPS Bridge (`/ws/mt5/ticks` & `/api/mt5/candles` — Hướng A):** Nâng cấp `python-server/` thêm luồng WebSocket chuẩn RFC-6455 (không cần cài thêm thư viện ngoài) gọi `mt5.symbol_info_tick()` mỗi 150ms kết hợp REST `mt5.copy_rates_from_pos()`, đẩy tick trực tiếp qua `Mt5BridgeWebSocketManager` giúp giá và râu nến trên điện thoại nhảy từng pip khớp bảng Market Watch MT5 Windows.
- **Thay Thế Hoàn Toàn TradingView WebView Công Khai Bằng Lightweight Charts v4.2.1 & Dọn Sạch Code Thừa:** Xóa bỏ hoàn toàn widget `s3.tradingview.com/tv.js` nặng RAM, công tắc RAM Saver vô dụng và phần MetaApi bên thứ 3 thừa; thống nhất 1 động cơ biểu đồ nhẹ mở tức thì cho cả 3 sàn và dọn sạch 11 nhóm hàm/ID thừa (**301/301 Android test PASS**, **12/12 Python test PASS**, **0 lỗi Lint**).

### 0.2. Chống Độn Giá `100.00`, Popup Kéo SL Hòa 15s, Sửa Nút Nạp Chuẩn Bot & Mục Cập Nhật (v5.8.0)
- **Biểu Đồ MT5 Chạy Real-Time Liên Tục (Swissquote Spot BBO + Binance WS Proxy + Exness/MetaApi):** Báo giá Spot BBO chuẩn tổ chức cập nhật từng giây cho Vàng (`XAU/USD`), Bạc (`XAG/USD`) và Forex (tự chuyển mượt sang `PAXG/USDT` cuối tuần), stream Binance WebSocket tức thời cho Crypto trên MT5 (`BTC/USD`, `ETH/USD`, `SOL/USD`, `BNB/USD`), căn chỉnh mở/đóng nến chuẩn giờ VN `UTC+7` và đèn báo `● LIVE` đồng bộ cả chart nhúng lẫn toàn màn hình.
- **Đăng Nhập Exness MT5 Real Qua MetaApi Cloud Direct:** Kết nối trực tiếp từ Android tới máy chủ thật `Exness-MT5Real7` bằng `MetaApi Token` + `Account ID` + `Region` (mã hóa Android Keystore, không cần mở PC Windows), chạy song song với tùy chọn Exness PC/VPS Bridge 0ms.
- **Chặn Độn Giá Ảo `100.00` & Hộp Thoại Đếm Ngược 15 Giây Kéo SL Về Hòa:** Xóa bỏ hoàn toàn giá fallback `100.00`, cô lập tuyệt đối phiên giữa Binance và MT5 kèm lá chắn chống nhảy giá đơn tick (`[0.33x, 3.0x]`), và bật hộp thoại đếm ngược **15 giây** khi kích hoạt Auto-BE (**Kéo SL Về Hòa Ngay** hoặc **Giữ SL Cũ**, hết 15 giây không chọn sẽ tự động kéo về hòa và đồng bộ sàn).
- **Tối Ưu 2 Sàn Chủ Lực + Sửa Nút "⚡ Nạp Chuẩn Bot" + Nâng Độ Chính Xác Bot + Mục Cập Nhật:** Chỉ biên dịch **Binance & MT5** vào APK (lưu giữ nguyên vẹn code Bybit/OKX/Bitget trong `android-app/app/src/archived_exchanges/`), sửa triệt để nút **"⚡ Nạp Chuẩn Bot"** (dùng `Channel` chống rớt lệnh, tự cuộn tới phiếu đặt lệnh và báo xác nhận), nâng cấp lọc chống repaint nến đóng + chặn coin micro-cap bơm xả (`CYS/USDT`, `BTW/USDT`), và thêm mục **🆕 Cập Nhật & Sửa Lỗi** ngay dưới Kỹ Thuật Bot & trong Cài Đặt.

### 0.5. Thông Báo Sự Kiện Độc Lập, Chạy Ngầm Im Lặng, R:R Trực Quan & Chống Hàng Chờ Trễ Vị Thế (v5.7.0)
- **Module Thông Báo Độc Lập (`core/notifications/TradeNotificationModule.kt`):** Tách riêng hoàn toàn thành 1 file độc lập với ma trận 4 kênh Android 8+ (`âm thanh × rung`) và màn hình cấu hình ngay trong app (`🔔 Thông Báo Lệnh`). Loại bỏ hoàn toàn thông báo cập nhật liên tục (`IMPORTANCE_MIN`, `VISIBILITY_SECRET`, `FOREGROUND_SERVICE_DEFERRED`) nhưng vẫn giữ chạy ngầm 24/7 — **CHỈ** thông báo khi **Vào lệnh**, **Dời Stop-Loss**, và **Cắt/Đóng lệnh**.
- **Chống Hàng Chờ & Quá Hạn Vị Thế (`EntryFreshnessGuard`):** Không lưu hàng chờ kèo cũ; khi trống slot chỉ quét kèo tươi mới với 5 lớp kiểm duyệt (TTL theo khung `45s/90s/120s`, chặn đu đỉnh/đáy xa EMA21, chặn sóng căng RSI/BB, kiểm tra giá live thật ngay trước lúc vào lệnh, chặn giá chạy quá 45% tới TP1 hoặc tụt R:R, và cô lập `"Quét Ví"` khỏi AutoBot).
- **Hiển Thị R:R Lệnh Đang Chạy & Nhận Diện ApexQuant:** Mỗi thẻ lệnh đang chạy hiển thị rõ mục tiêu `R:R 1:X.XX`, tiến độ `+/-X.XXR`, Rủi ro / Lãi đã khóa → Mục tiêu TP (tính chuẩn cả VPP động cặp `USD/*` MT5 và lệnh đồng bộ sàn), kèm tên app mới **ApexQuant** và bộ icon Fintech vàng–ngọc lục bảo (Adaptive + Monochrome + 5 mật độ PNG).

### 1. Kiến Trúc Bảo Vệ & Chạy Nền 24/7 Chuẩn Android 15/16 (3 Tầng)
- **Tầng 1 — Lệnh bảo vệ cứng trên máy chủ sàn:** Tự động đặt, cập nhật và hủy đồng thời **cả `STOP_MARKET` (SL) và `TAKE_PROFIT_MARKET` (TP)** (`closePosition=true`, `workingType=MARK_PRICE`, `priceProtect=true`) trên Binance Futures, cùng `TRADE_ACTION_SLTP` trực tiếp lên máy chủ Exness MT5.
- **Tầng 2 — Android Foreground Service Gia Cố API 35/36 (`BotGuardianService`):** Override `onTimeout()` xử lý mượt giới hạn 6 giờ `dataSync` không crash kèm `GuardianRecoveryAlarmReceiver` nội bộ, chạy Heartbeat Watchdog 4 phút tự gia hạn `WakeLock`/`WifiLock` & tự nối lại WebSocket đóng băng (`>45s`), phục hồi mạng tức thì qua `ConnectivityManager.NetworkCallback` (Wi-Fi ↔ 4G/5G) và tự kích hoạt lại sau khởi động máy qua `BootGuardianReceiver`.
- **Tầng 3 — Máy Chủ Cloud / VPS 24/7 (`python-server/`):** Bộ máy chủ Python đóng gói sẵn Docker / `systemd` / Cloudflare Tunnel có xác thực `QUANT_SERVER_TOKEN` — chạy **100% 24/7 ngay cả khi tắt hẳn app hoặc tắt nguồn điện thoại**.

### 2. Đặt Lệnh Tay Chọn Khung SL/TP (5 Sàn), Đa Khung MTF & Chiến Lược Playbook
- **Chọn Khung Thời Gian Trong Phiếu Đặt Lệnh Tay (Cả 5 Sàn):** Chọn trực tiếp `1m | 5m | 15m | 30m | 1h | 4h | 1d` ngay trong Phiếu Đặt Lệnh Nhanh để bot tự tính & điền tức thì Entry/SL/TP chuẩn theo từng khung (`TimeframePlanProfile`) và lưu `entryTimeframe` cho Trailing SL.
- **Phân Tích Price Action Playbook & Quy Ước MT5:** Tích hợp `PlaybookPriceActionAnalyzer` đóng nến chống repaint (MA 7/34/89 + cản động MA 200 từ H1+, Cản cứng/mềm, Volume khủng long `>= 2.0x`, Bẫy Fake Break Bull/Bear Trap, Mẫu hình W/M/Cờ/Loa, Gap 2 nến chưa lấp, Sideway TR vs Breakout, cảnh báo khung M1 chỉ xem dấu hiệu sớm), `Mt5TimeConverter` quy đổi Open Time MT5 (UTC+3 mùa hè `+4h` / UTC+2 mùa đông `+5h` → giờ VN UTC+7) và hiển thị **PIP** chuẩn Vàng (1 giá = 10 PIP), Forex, JPY, Chỉ số.

### 3. Binance Thuần Crypto Thanh Khoản Lớn, Biểu Đồ Exness Cho MT5 & Kỷ Luật Vốn
- **Binance Thuần Crypto & Ưu Tiên Thanh Khoản 24h:** Chặn sạch mã chứng khoán, cổ phiếu TradFi, chỉ số, hàng hóa & leveraged token (`TSLA`, `NVDA`, `PAXG`, `XAU`, `SPX`, `BTCDOM`, `DEFI`...) bằng bộ lọc 2 lớp tĩnh + động `/fapi/v1/exchangeInfo` tách riêng theo Futures/Spot, mặc định xếp theo Volume 24h giảm dần kèm sàn thanh khoản `\$20M`.
- **Biểu Đồ MT5 Dùng Riêng API Exness:** Loại bỏ TradingView trên MT5 để vẽ trực tiếp từ nến & Bid/Ask/Spread thực của Exness MT5 Bridge; giữ nguyên biểu đồ TradingView chế độ kép cho Binance, Bybit, OKX, Bitget.
- **Kỷ Luật Vốn & Tâm Lý (`TradingDisciplineGuard`):** Thống kê PnL Ngày/Tuần/Tháng theo giờ VN (`UTC+7`), tùy chọn Target lãi ngày % & Giới hạn lỗ ngày %, tự tạm nghỉ 30 phút sau chuỗi 3 lệnh thua / 15 phút sau chuỗi 4 lệnh thắng, chặn Spread Exness giãn rộng (`>35% ATR`), chặn DCA âm & bẫy Fake Break/Loa/M1.

### 4. Quản Trị Vốn, Giữ Lệnh Đa Phiên & Biểu Đồ Chế Độ Kép
- **Cấp Hạn Mức Vốn Cho Bot (`\$100 / \$10,000`) & Đặt Vốn Demo Tùy Chỉnh (`>= \$10`):** Giới hạn tổng vốn bot được phép chia lệnh và quản trị rủi ro Dual-Cap độc lập với tổng số dư ví.
- **Tự Động Dời SL Theo Cấu Trúc (Stage 0/1/2) & Lịch Sử SL:** Thu hẹp rủi ro trước hòa vốn (`+0.30R..+0.80R`), Auto-BE tại TP1, khóa lãi theo Swing/OB/FVG/Supertrend và lưu toàn bộ nhật ký dời SL cho từng vị thế.
- **Giữ Lệnh Đa Phiên & Cô Lập Theo Mã Băm API Key:** Đổi sàn (`Binance ↔ MT5 ↔ Bybit/OKX/Bitget`) hoặc `Testnet ↔ Mainnet` vẫn giữ nguyên và chạy nền giám sát SL/TP/Trailing SL kèm banner chuyển nhanh 1 chạm. Đổi qua lại API Key (`API A → API B → API A`) được tách kho bằng mã băm 1 chiều `SHA-256(apiKey)` — dán lại API cũ khôi phục nguyên vẹn 100%.
- **Biểu Đồ TradingView Chế Độ Kép + Nến Thực Exness MT5:** Tích hợp sẵn TradingView Lightweight Charts™ (`🤖 TV Cấu Trúc` vẽ tự động EMA/Supertrend/ZigZag/OB/FVG/OTE/Entry/SL/TP) & `🌐 TV Web`; ưu tiên lấy nến + giá thực từ Exness MT5 Bridge (`XAUUSDm`, `XAUUSDc`, `XAUUSD`).
- **Vuốt Ngang Chuyển Tab Mượt 120Hz:** Kéo bám ngón tay mượt mà (vuốt phải → sang tab trái, vuốt trái → sang tab phải), tự động tránh xung đột khi kéo biểu đồ hoặc cuộn dọc.

---

## Cấu Trúc Mã Nguồn

```text
Auto-Trade/
├── README.vi.md                           # Tài liệu Tiếng Việt (file này)
├── README.md                              # Tài liệu Tiếng Anh (English)
├── CHANGELOG.md                           # Lịch sử phiên bản & hướng dẫn revert
├── android-app/                           # Project Android Studio Native (Kotlin Clean Architecture)
│   ├── ARCHITECTURE.md                    # Tài liệu kiến trúc Clean Architecture, Feature Flags & Debug
│   └── app/src/
│       ├── main/java/com/example/mybot/
│       │   ├── core/                      # Contracts, DI, Keystore Vault, BotStateStore, Foreground Service, Cloud Client
│       │   └── feature/                   # Các tính năng cô lập hoàn toàn (analysis, exchange, autobot, trade, advisor, wallet, markets, settings, techdocs, logs)
│       ├── archived_exchanges/            # Mã nguồn Bybit/OKX/Bitget được bảo toàn ngoài tiến trình biên dịch APK
│       └── test/                          # 301 bài unit & integration test offline (gồm RFC-8032 Ed25519 & CleanArchitectureBoundaryTest)
├── python-server/                         # Máy chủ Python 24/7 Cloud/VPS & Exness MT5 Live Bridge (REST + 150ms WS)
│   ├── server_headless.py                 # Entrypoint chạy nền 24/7 không mở trình duyệt
│   ├── Dockerfile & docker-compose.yml    # Đóng gói chạy Docker 1 lệnh
│   ├── deploy/                            # systemd service, script Windows Cloudflare Tunnel & hướng dẫn chi tiết
│   ├── src/                               # Lõi phân tích định lượng, adapter Binance/CCXT/Exness MT5, HTTP + RFC-6455 WS API
│   └── tests/                             # 12 bài unittest kiểm chứng HTTP API & WebSocket 150ms Exness MT5 Bridge
└── releases/
    └── apk/                               # Kho lưu trữ APK đã xác thực các phiên bản (v5.2, v5.3, v5.3.1, v5.5, v5.6, v5.7, v5.8, v5.9)
```

---

## Hướng Dẫn Cài Đặt & Sử Dụng

### Cách 1 — Cài Trực Tiếp File APK Android
Tải và cài đặt bản mới nhất tại [`releases/apk/ApexQuant-v5.9-debug.apk`](releases/apk/ApexQuant-v5.9-debug.apk).

Các bản APK cũ đã kiểm chứng được lưu đầy đủ trong [`releases/apk/`](releases/apk/) kèm Git tag (`v5.2.0`, `v5.3.0`, `v5.3.1`, `v5.5.0`, `v5.6.0`, `v5.7.0`, `v5.8.0`, `v5.9.0`) để quay lui bất cứ khi nào cần (xem [`CHANGELOG.md`](CHANGELOG.md)).

### Cách 2 — Tự Build App Android Từ Mã Nguồn
Yêu cầu: **JDK 17+** (hoặc JBR đi kèm Android Studio), **Android SDK API 36** (`minSdk = 24`).

```bash
cd android-app
./gradlew :app:testDebugUnitTest --rerun-tasks
./gradlew :app:lintDebug
./gradlew :app:assembleDebug
```

### Cách 3 — Chạy Máy Chủ 24/7 (Cloud/VPS) Hoặc Exness MT5 Bridge
1. Sao chép `python-server/.env.example` thành `python-server/.env` và đặt mã bảo mật mạnh cho `QUANT_SERVER_TOKEN`.
2. **Docker trên Oracle Cloud Free Tier / Linux VPS (Chạy Crypto 24/7):**
   ```bash
   cd python-server
   docker compose up -d --build
   ```
   *(Lưu ý: Chọn vùng **Singapore / Tokyo / Frankfurt** để tránh Binance chặn IP Mỹ `HTTP 451`.)*
3. **Máy tính Windows / VPS Windows + Exness MT5 Live + Cloudflare Tunnel:**
   - Mở MetaTrader 5 đã đăng nhập tài khoản Exness (`Tools → Options → Expert Advisors → Allow Algo Trading`).
   - Chạy `python-server/deploy/run_windows_bridge_tunnel.bat`, sau đó dán đường dẫn HTTPS + `QUANT_SERVER_TOKEN` vào mục **Cài Đặt → Máy Chủ Cloud / VPS 24/7 & MT5 Bridge** trên app Android.
   - Xem hướng dẫn từng bước chi tiết tại: [`python-server/deploy/DEPLOY_24_7_GUIDE.md`](python-server/deploy/DEPLOY_24_7_GUIDE.md).

---

## Kiểm Chứng Chất Lượng (v5.5.0)

| Hạng mục kiểm tra | Kết quả |
|---|---|
| Android Unit & Integration Tests (`:app:testDebugUnitTest`) | **144 / 144 PASS** (`0` lỗi, `0` skipped) |
| Kiểm tra ranh giới Clean Architecture (`CleanArchitectureBoundaryTest`) | **6 / 6 PASS** (`0` import chéo feature, `0` `android.*` trong domain, `0` khóa cứng) |
| Android Lint (`:app:lintDebug`) | **0 Fatal, 0 Errors** |
| Python Server & Exness Bridge Tests (`unittest`) | **7 / 7 PASS** |
| Chữ ký & cấu trúc APK (`aapt2` + `apksigner`) | **Hợp lệ** (Scheme v2, `versionCode=56`, `minSdk=24`, `targetSdk=36`) |

---

## Quay Lui Phiên Bản (Rollback / Revert)

Mỗi phiên bản đều có commit & Git tag riêng theo đúng trình tự thời gian:

```bash
# Xem danh sách các phiên bản đã lưu
git tag -l

# Chuyển về xem hoặc build lại bản cũ
git checkout v5.3.1   # hoặc v5.3.0, v5.2.0, v1.0.0-python-server

# Hoàn tác an toàn commit mới nhất trên nhánh main
git revert HEAD
```

---

## Bảo Mật & Miễn Trừ Trách Nhiệm

- **Không chứa dữ liệu nhạy cảm trong mã nguồn:** Toàn bộ API Key, Secret và Token trên Android được mã hóa phần cứng bằng **Android Keystore (StrongBox/TEE AES-256-GCM)**; các file `.env`, `credentials_vault.json`, `bot_state*.json` và `local.properties` đều được chặn tuyệt đối bởi `.gitignore`.
- **Cảnh báo rủi ro:** Giao dịch tự động tiền mã hóa, vàng và ngoại hối có rủi ro mất vốn cao. Luôn kiểm thử kỹ trên **Testnet / Demo** trước khi sử dụng trên tài khoản tiền thật (**Mainnet**).
