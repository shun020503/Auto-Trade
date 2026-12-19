# Quant Terminal Pro — Bot Giao Dịch Định Lượng Đa Nền Tảng (Android & Máy Chủ 24/7)

<p align="center">
  <strong>🌐 Ngôn ngữ:</strong>
  <a href="README.vi.md"><strong>Tiếng Việt</strong></a> &nbsp;|&nbsp;
  <a href="README.md">English</a>
</p>

<p align="center">
  <strong>Ứng dụng Android Native (Kotlin Clean Architecture) + Máy chủ Python Cloud/VPS 24/7 &amp; Exness MT5 Live Bridge</strong><br/>
  Binance (Futures, Spot, Earn, Funding) • MetaTrader 5 / Exness (Vàng, Forex, Chỉ số) • Bybit • OKX • Bitget
</p>

---

## Giới Thiệu

**Quant Terminal Pro (`Auto-Trade`)** là hệ thống bot giao dịch định lượng hoàn chỉnh kết hợp giữa **ứng dụng Android Native tối ưu RAM** (`android-app/`) và **máy chủ Python chạy nền 24/7 + Cầu nối dữ liệu thật Exness MT5** (`python-server/`).

Hệ thống tích hợp **Bộ chấm điểm hợp lưu 8 Lớp + Smart Money (ICT)**, **Phân tích Đa Khung (MTF Top-Down)**, **Phân tích Volume Mua/Bán – Dòng tiền – Bộ lọc thanh khoản cứng**, **Trailing SL theo cấu trúc 3 tầng**, **Quản lý đa phiên cô lập theo mã băm API Key**, và **Kiến trúc bảo vệ lệnh 24/7 3 tầng** giúp lệnh vẫn cắt SL/TP và dời SL ngay cả khi tắt màn hình hoặc tắt hẳn điện thoại.

---

## Tính Năng Nổi Bật (v5.5.0)

### 1. Kiến Trúc Bảo Vệ & Chạy Nền 24/7 (3 Tầng)
- **Tầng 1 — Lệnh bảo vệ cứng trên máy chủ sàn:** Tự động đặt, cập nhật và hủy đồng thời **cả `STOP_MARKET` (SL) và `TAKE_PROFIT_MARKET` (TP)** (`closePosition=true`, `workingType=MARK_PRICE`, `priceProtect=true`) trên Binance Futures, cùng `TRADE_ACTION_SLTP` trực tiếp lên máy chủ Exness MT5.
- **Tầng 2 — Android Foreground Service (`BotGuardianService`):** Tự động giữ WebSocket giá, cắt SL/TP, Auto-BE và Trailing SL chạy liên tục khi bạn khóa màn hình hoặc ẩn app, hiển thị thanh thông báo trạng thái trực tiếp kèm phím tắt tắt tối ưu pin trong Cài Đặt.
- **Tầng 3 — Máy Chủ Cloud / VPS 24/7 (`python-server/`):** Bộ máy chủ Python đóng gói sẵn Docker / `systemd` / Cloudflare Tunnel có xác thực `QUANT_SERVER_TOKEN` — chạy **100% 24/7 ngay cả khi tắt hẳn app hoặc tắt nguồn điện thoại**.

### 2. Phân Tích Đa Khung (MTF Top-Down) & Tự Chọn Khung Đánh Cho AutoBot
- Cho phép thiết lập khung đánh riêng cho AutoBot: **`1m`, `3m`, `5m`, `15m`, `30m`, `1h`, `4h`, `1d`** hoặc `Theo Chart` (không còn cố định ở `4h`).
- Tự động đối chiếu khung xu hướng lớn (**HTF**: `1m/3m → 15m+1h`, `5m/15m/30m → 1h+4h`, `1h → 4h+1d`, `4h → 1d`, `1d → 1w`) với bộ đệm TTL nhẹ RAM, chế độ **Đồng pha HTF** chặn vào ngược sóng lớn, tự rút ngắn cooldown còn 2 phút khi đánh Scalp (`1m/3m/5m`), và hiển thị **Ma Trận Đa Khung** ngay trong AI Advisor & Tab Giao Dịch.

### 3. Lõi Phân Tích 8 Lớp + ICT, Dòng Tiền Volume & Bộ Lọc Thanh Khoản Cứng
- **5 Trụ Cột Trực Giao (100 điểm):** EMA 21/50/200, Supertrend(10, 3.0), ADX/±DI, RSI/StochRSI, MACD, VWAP/RVOL/Bollinger %B, ATR/Swing, và Smart Money ICT (Dealing Range, Premium/Discount, OTE 62%–79%, OB/FVG chưa lấp, Quét thanh khoản EQH/EQL, MSS, Killzone giờ New York).
- **Phân tích Volume (Mua vs Bán), Dòng tiền & Thanh khoản:** Tách lực mua/bán chủ động từ dữ liệu Taker Buy thật của Binance (cả REST lẫn WebSocket live trường `"V"`), tính CMF(20), MFI(14), CVD/phân kỳ OBV, RVOL và phân tầng cảnh báo trượt giá (Slippage).
- **Bộ lọc thanh khoản cứng:** Ưu tiên quét coin thanh khoản cao và chặn cứng coin rác/mỏng (`minVolume24hUsd` mặc định **\$20M** với chip chọn nhanh `\$10M / \$20M / \$50M / \$100M / Tắt` + lọc `RVOL < 0.45x`).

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
│       └── test/                          # 144 bài unit & integration test offline (gồm CleanArchitectureBoundaryTest)
├── python-server/                         # Máy chủ Python 24/7 Cloud/VPS & Exness MT5 Live Bridge
│   ├── server_headless.py                 # Entrypoint chạy nền 24/7 không mở trình duyệt
│   ├── Dockerfile & docker-compose.yml    # Đóng gói chạy Docker 1 lệnh
│   ├── deploy/                            # systemd service, script Windows Cloudflare Tunnel & hướng dẫn chi tiết
│   ├── src/                               # Lõi phân tích định lượng, adapter Binance/CCXT/Exness MT5, HTTP API
│   └── tests/                             # Bộ unittest kiểm chứng HTTP API & Exness MT5 Bridge
└── releases/
    └── apk/                               # Kho lưu trữ APK đã xác thực các phiên bản (v5.2, v5.3, v5.3.1, v5.5)
```

---

## Hướng Dẫn Cài Đặt & Sử Dụng

### Cách 1 — Cài Trực Tiếp File APK Android
Tải và cài đặt bản mới nhất tại [`releases/apk/QuantTerminalPro-v5.5-debug.apk`](releases/apk/QuantTerminalPro-v5.5-debug.apk).

Các bản APK cũ đã kiểm chứng được lưu đầy đủ trong [`releases/apk/`](releases/apk/) kèm Git tag (`v5.2.0`, `v5.3.0`, `v5.3.1`, `v5.5.0`) để quay lui bất cứ khi nào cần (xem [`CHANGELOG.md`](CHANGELOG.md)).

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
