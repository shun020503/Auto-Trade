# Hướng Dẫn Triển Khai Quant Bot 24/7 (Cloud / VPS & Exness MT5 Live Bridge)

Tài liệu hướng dẫn triển khai máy chủ Quant Bot chạy **24/7 ổn định** (không cần bật điện thoại hay màn hình máy tính), bảo mật tuyệt đối bằng `QUANT_SERVER_TOKEN` và kết nối trực tiếp vào App Android.

---

## 0. Nguyên Tắc Bảo Mật Bắt Buộc

1. **Luôn đặt `QUANT_SERVER_TOKEN` khi đưa máy chủ ra Internet / VPS / Cloudflare Tunnel.**
   - Tạo chuỗi token ngẫu nhiên mạnh (32+ ký tự):
     - Trên Linux/macOS: `openssl rand -hex 32`
     - Trên Windows PowerShell: `[guid]::NewGuid().ToString("N") + [guid]::NewGuid().ToString("N")`
   - Khi biến môi trường `QUANT_SERVER_TOKEN` được đặt, **mọi endpoint `/api/*`** sẽ bắt buộc gửi kèm header `X-Quant-Token: <token>` hoặc `Authorization: Bearer <token>` (sai hoặc thiếu sẽ bị chặn `HTTP 401`).
2. **Không bao giờ ghi cứng API Key, mật khẩu hoặc IP mạng nội bộ vào mã nguồn.**
   - Toàn bộ khóa sàn được lưu trong `./data/credentials_vault.json` hoặc file `.env` cục bộ trên máy chủ (đã được loại trừ trong `.dockerignore`).

---

## Phương án A: Oracle Cloud Free Tier (\$0/tháng mãi mãi) hoặc Linux VPS (Binance / Bybit / OKX / Bitget 24/7)

> **Lưu ý chọn vùng máy chủ (Region):** Hãy chọn **Singapore** hoặc **Tokyo** (tránh vùng Mỹ/US để không gặp lỗi Binance Geo-Block `HTTP 451`).

### Cách 1: Chạy bằng Docker Compose (Khuyến nghị — 3 lệnh là chạy 24/7)

1. Cài Docker & Docker Compose trên Ubuntu VPS (chỉ làm 1 lần):
   ```bash
   curl -fsSL https://get.docker.com | sh
   sudo usermod -aG docker $USER
   newgrp docker
   ```

2. Tải thư mục `bot_trade` lên VPS (ví dụ `/opt/quant-bot`), tạo file `.env` chứa token bảo mật:
   ```bash
   cd /opt/quant-bot
   cat <<'EOF' > .env
   QUANT_HOST=0.0.0.0
   QUANT_PORT=8080
   QUANT_SERVER_TOKEN=THAY_BANG_CHUOI_NGU_NHIEN_64_KY_TU
   TZ=Asia/Ho_Chi_Minh
   EOF
   chmod 600 .env
   ```

3. Khởi động 24/7 (tự khởi động lại khi VPS reboot, lưu bền vững thư mục `./data`):
   ```bash
   docker compose up -d --build
   ```

4. Kiểm tra trạng thái sống:
   ```bash
   docker compose ps
   curl -H "X-Quant-Token: $QUANT_SERVER_TOKEN" http://127.0.0.1:8080/api/remote/health
   ```

5. Khuyến nghị bọc HTTPS miễn phí trước cổng `8080`:
   - Dùng **Cloudflare Tunnel (`cloudflared`)** (không cần mở cổng firewall VPS) hoặc **Caddy / Nginx + Let's Encrypt**.

---

### Cách 2: Chạy trực tiếp bằng `systemd` trên Linux VPS (không cần Docker)

```bash
cd /opt/quant-bot
python3 -m venv .venv
.venv/bin/pip install --upgrade pip
.venv/bin/pip install -r requirements.txt

# Tạo file .env chứa QUANT_SERVER_TOKEN rồi cấp quyền riêng tư
chmod 600 /opt/quant-bot/.env

# Cài dịch vụ systemd chạy 24/7
sudo cp deploy/quant-bot.service /etc/systemd/system/quant-bot.service
sudo systemctl daemon-reload
sudo systemctl enable --now quant-bot
sudo systemctl status quant-bot
```

Xem log thời gian thực:
```bash
sudo journalctl -u quant-bot -f
```

> **Ghi chú:** Trên Linux VPS, gói `MetaTrader5` tự động được bỏ qua nhờ điều kiện `sys_platform == 'win32'` trong `requirements.txt`. Máy chủ chạy mượt 100% cho Binance, Bybit, OKX, Bitget mà không lỗi thiếu thư viện MT5.

---

## Phương án B: Windows PC / Windows VPS + Cloudflare Tunnel (\$0) cho Exness MT5 Live & Nến Thật Exness

Do thư viện chính thức `MetaTrader5` của MetaQuotes chỉ kết nối IPC trực tiếp với phần mềm `terminal64.exe` trên **Windows**, để giao dịch **Exness MT5 Live** và đọc **nến thật + giá Bid/Ask/Spread thật từ Exness**, hãy chạy Bridge trên máy Windows (PC cá nhân hoặc Windows VPS):

### Bước 1: Chuẩn bị Exness MetaTrader 5 Desktop
1. Mở phần mềm **Exness MetaTrader 5 Desktop (`terminal64.exe`)** và đăng nhập tài khoản Exness (Standard / Cent / Pro / Raw).
2. Bật nút **Algo Trading** màu xanh trên thanh công cụ (`Tools -> Options -> Expert Advisors -> Allow Algorithmic Trading`).
3. Xác định đúng hậu tố mã sản phẩm (Symbol Suffix) của tài khoản Exness:
   - Tài khoản **Standard**: hậu tố `m` (VD: `XAUUSDm`, `EURUSDm`, `USTECm`, `USOILm`)
   - Tài khoản **Cent**: hậu tố `c` (VD: `XAUUSDc`)
   - Tài khoản **Pro / Raw Spread**: để trống `""` (VD: `XAUUSD`)

### Bước 2: Cài `cloudflared` (miễn phí \$0, tự cấp chứng chỉ HTTPS)
Mở PowerShell và chạy:
```powershell
winget install Cloudflare.cloudflared
```

### Bước 3: Thiết lập Token & Chạy 1-Click Bridge
1. Thêm dòng `QUANT_SERVER_TOKEN=<chuoi_bi_mat_cua_ban>` vào file `.env` trong thư mục `bot_trade` (hoặc nhập khi script hỏi).
2. Nhấp đúp chạy file **`deploy/run_windows_bridge_tunnel.bat`**.
3. Script sẽ:
   - Khởi động `server_headless.py` lắng nghe nội bộ `127.0.0.1:8080` có khóa `QUANT_SERVER_TOKEN`.
   - Mở đường hầm HTTPS miễn phí qua Cloudflare Tunnel và hiển thị đường link dạng:
     `https://<ten-ngau-nhien>.trycloudflare.com`
   - *(Mẹo chạy lâu dài 24/7 không đổi link: tạo Named Tunnel miễn phí trong Cloudflare Zero Trust trỏ về `http://127.0.0.1:8080` bằng tên miền riêng).*

### Bước 4: Kết nối vào App Android
Trên App Android:
1. Vào mục **☁️ Máy Chủ Cloud / VPS 24/7**:
   - **Server URL**: dán link HTTPS của VPS hoặc Cloudflare Tunnel (`https://...`).
   - **Server Token (`QUANT_SERVER_TOKEN`)**: dán đúng chuỗi token bí mật đã cấu hình.
   - Bấm **Kiểm tra kết nối** -> gọi `GET /api/remote/health` và đồng bộ trạng thái `GET /api/remote/state`.
2. Vào mục **MT5 PC Bridge (Exness Live)**:
   - Dán cùng **Server URL**, **Token** và chọn đúng **Hậu tố Exness** (`m` / `c` / rỗng).
   - App sẽ đọc trực tiếp nến thật Exness (`GET /api/mt5/candles`), giá Bid/Ask/Spread thật (`GET /api/mt5/tickers`), vị thế đang mở (`GET /api/positions`) và đẩy SL/TP lên thẳng máy chủ Exness (`POST /api/mt5/modify_sltp`).

---

## Bảng Tóm Tắt API Kiểm Tra Nhanh

| Endpoint | Phương thức | Mô tả |
| :--- | :--- | :--- |
| `/api/remote/health` | `GET` | Trạng thái sống 24/7, equity, PnL, số vị thế, trạng thái kết nối Exness MT5, uptime |
| `/api/remote/state` | `GET` | Ảnh chụp gọn trạng thái nền tảng, vị thế mở, Equity/PnL, cấu hình Auto Bot & lịch sử SL gần nhất |
| `/api/remote/action` | `POST` | Thực thi lệnh điều khiển từ xa (đồng nhất chuẩn JSON với `/api/action`) |
| `/api/mt5/candles` | `GET` | Đọc nến OHLCV thật từ Exness MT5 (`?symbol=XAU/USD&timeframe=15m&limit=160&suffix=m`) |
| `/api/mt5/tickers` | `GET` | Đọc giá Bid/Ask/Mid/Spread thật từ Exness MT5 (`?symbol=XAU/USD&suffix=m`) |
| `/api/positions` | `GET` | Danh sách vị thế MT5 thực đang mở (JSON Array chuẩn Android `Mt5ExchangeStrategy`) |
| `/api/mt5/modify_sltp` | `POST` | Đẩy lệnh `TRADE_ACTION_SLTP` cập nhật SL/TP trực tiếp trên máy chủ Exness MT5 |
