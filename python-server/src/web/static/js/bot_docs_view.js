/**
 * BotDocsView - Dedicated SOLID UI Module for "Mô Tả Chi Tiết & Các Kỹ Thuật Cốt Lõi Của Bot" (#bpane-techdocs).
 *
 * Renders the institutional-grade Vietnamese documentation dashboard inside #bot-techdocs-root:
 *  - Hero Banner + Live Runtime Telemetry Strip (#techdocs-live-strip)
 *  - Interactive Quick Section Filter Pills
 *  - Section 1: Kiến Trúc Hệ Thống Đa Nền Tảng Chuẩn SOLID (5-Layer Modular Architecture)
 *  - Section 2: Giải Phẫu Chi Tiết 8 Lớp Phân Tích Kỹ Thuật & Smart Money ICT (Audited ICT Library)
 *  - Section 3: Thuật Toán Chấm Điểm Hợp Lưu (0–100), Xếp Hạng A+/A/B/C & Win Probability
 *  - Section 4: Kỹ Thuật Xây Dựng Kế Hoạch Giao Dịch (Trade Plan), TP1/TP2/TP3 & Auto-Breakeven
 *  - Section 5: Cơ Chế Vận Hành Auto Bot Toàn Thị Trường & Công Thức Quản Trị Vốn Kép (Dual-Cap Risk Sizing)
 *  - Section 6: Kiến Trúc Bảo Mật Khóa API (Windows DPAPI) & Tự Phục Hồi Kết Nối (Watchdog & Hot-Switch)
 *
 * Exposes global API: window.BotDocsView
 */
(function (global) {
    'use strict';

    const UI = global.UIHelpers;
    const AppState = global.AppState;
    const { state, getAutoStatusSummary } = AppState;

    const DOC_FILTERS = Object.freeze([
        { key: 'all', label: '✨ Tất cả (6 Phần)' },
        { key: 'arch', label: '🏗️ Kiến trúc Đa Sàn' },
        { key: 'layers', label: '🔬 8 Lớp Chỉ Báo & ICT' },
        { key: 'scoring', label: '🎯 Chấm Điểm & Kế Hoạch Lệnh' },
        { key: 'autobot', label: '🤖 Auto Bot & Quản Trị Vốn' },
        { key: 'security', label: '🔐 Bảo Mật & Tự Phục Hồi' }
    ]);

    let mounted = false;
    let activeFilter = 'all';

    function computeCurrentIctSessionFallback() {
        try {
            const now = new Date();
            const utcHour = now.getUTCHours();
            const utcMin = now.getUTCMinutes();
            // Approximate US Eastern Time (UTC-4 EDT Mar..Nov, UTC-5 EST Nov..Mar)
            const month = now.getUTCMonth() + 1;
            const nyOffset = (month >= 3 && month <= 10) ? -4 : -5;
            const nyHour = (utcHour + 24 + nyOffset) % 24;
            const inMacro = utcMin >= 50 || utcMin <= 10;
            const macroSuffix = inMacro ? ' • ⚡ ICT Macro (:50–:10)' : '';

            if (nyHour === 10 || nyHour === 14) {
                return `🎯 Silver Bullet (${String(nyHour).padStart(2, '0')}:00 NY)${macroSuffix}`;
            }
            if (nyHour >= 7 && nyHour < 11) {
                return `🟢 NY AM Killzone (${String(nyHour).padStart(2, '0')}:${String(utcMin).padStart(2, '0')} NY)${macroSuffix}`;
            }
            if (nyHour >= 2 && nyHour < 5) {
                return `🟢 London Open Killzone (${String(nyHour).padStart(2, '0')}:${String(utcMin).padStart(2, '0')} NY)${macroSuffix}`;
            }
            if (nyHour >= 13 && nyHour < 16) {
                return `🟡 NY PM / London Close (${String(nyHour).padStart(2, '0')}:${String(utcMin).padStart(2, '0')} NY)${macroSuffix}`;
            }
            if (nyHour >= 19 || nyHour < 0) {
                return `🔵 Asian Range Session${macroSuffix}`;
            }
            return `⚪ Ngoài Killzone Chính (${String(nyHour).padStart(2, '0')}:${String(utcMin).padStart(2, '0')} NY)${macroSuffix}`;
        } catch (_e) {
            return 'Tự động theo giờ New York (EST/EDT)';
        }
    }

    function buildDocsMarkup() {
        const filterButtonsHtml = DOC_FILTERS.map((f) => `
            <button type="button" class="tdoc-pill ${f.key === activeFilter ? 'active' : ''}" data-doc-filter="${UI.escapeHtml(f.key)}">
                ${UI.escapeHtml(f.label)}
            </button>
        `).join('');

        return `
            <div class="tdoc-shell">
                <!-- HERO BANNER + LIVE TELEMETRY STRIP -->
                <section class="tdoc-hero" aria-label="Tổng quan kiến trúc và thông số vận hành trực tiếp của Bot">
                    <div class="tdoc-hero-top">
                        <div class="tdoc-hero-title-group">
                            <div class="tdoc-eyebrow-row">
                                <span class="tdoc-ver-badge">⚡ QUANT + ICT ENGINE v3.3</span>
                                <span class="tdoc-arch-tag">SOLID • SSOT • Multi-Platform Adapter</span>
                                <span class="tdoc-arch-tag">DPAPI Hardware Vault</span>
                            </div>
                            <h2 class="tdoc-hero-title">
                                Hồ Sơ Kiến Trúc &amp; Các Kỹ Thuật Định Lượng Cốt Lõi Của Hệ Thống Bot (v3.3 Multi-Platform Quant + Audited ICT)
                            </h2>
                            <p class="tdoc-hero-sub">
                                Tài liệu kỹ thuật chi tiết giải thích toàn bộ quy trình bên trong Bot: từ <strong>Bộ định tuyến Đa Sàn (Binance, MetaTrader 5 IPC/Demo, Bybit, OKX, Bitget)</strong>,
                                <strong>8 Lớp Phân Tích Định Lượng + Smart Money ICT đã kiểm toán</strong>, thuật toán chấm điểm hợp lưu <code>0–100</code>,
                                lộ trình chốt lời 3 tầng <code>40/40/20 + Auto-Breakeven</code>, đến <strong>Công Thức Quản Trị Vốn Kép (Dual Risk-Cap)</strong> bảo vệ tài khoản tuyệt đối.
                            </p>
                        </div>

                        <div class="tdoc-hero-actions">
                            <button type="button" class="tdoc-act-btn is-primary" onclick="openAiAdvisorView()">
                                🧠 Xem Phân Tích Cặp Hiện Tại
                            </button>
                            <button type="button" class="tdoc-act-btn" onclick="openAutoBotModal()">
                                ⚙️ Cấu Hình Auto Bot
                            </button>
                            <button type="button" class="tdoc-act-btn is-mt5" onclick="openOnboardingModal(undefined, 'MT5')">
                                📘 Hướng Dẫn Kết Nối MT5
                            </button>
                        </div>
                    </div>

                    <div class="tdoc-live-strip" id="techdocs-live-strip">
                        <div class="tdoc-live-chip">
                            <span class="tdoc-live-k">1. Sàn Đang Chạy</span>
                            <span class="tdoc-live-v" id="tdoc-live-platform">--</span>
                        </div>
                        <div class="tdoc-live-chip">
                            <span class="tdoc-live-k">2. Môi Trường Tài Khoản</span>
                            <span class="tdoc-live-v" id="tdoc-live-env">--</span>
                        </div>
                        <div class="tdoc-live-chip">
                            <span class="tdoc-live-k">3. Cặp &amp; Khung Giờ Đang Quét</span>
                            <span class="tdoc-live-v" id="tdoc-live-pair">--</span>
                        </div>
                        <div class="tdoc-live-chip">
                            <span class="tdoc-live-k">4. Trạng Thái Phiên ICT Killzone</span>
                            <span class="tdoc-live-v" id="tdoc-live-ict">--</span>
                        </div>
                        <div class="tdoc-live-chip">
                            <span class="tdoc-live-k">5. Chế Độ Auto Bot &amp; Trần Rủi Ro</span>
                            <span class="tdoc-live-v" id="tdoc-live-autobot">--</span>
                        </div>
                    </div>
                </section>

                <!-- QUICK SECTION FILTER PILLS -->
                <div class="tdoc-filter-bar" role="toolbar" aria-label="Bộ lọc nhanh các phần tài liệu kỹ thuật">
                    <div class="tdoc-filter-pills" id="tdoc-filter-pills">
                        ${filterButtonsHtml}
                    </div>
                    <span class="tdoc-filter-hint">Phím tắt mở nhanh trang này mọi lúc: <code>Alt+K</code></span>
                </div>

                <!-- PHẦN 1: KIẾN TRÚC ĐA NỀN TẢNG CHUẨN SOLID (5-LAYER MODULAR ARCHITECTURE) -->
                <section class="tdoc-section" data-doc-section="arch">
                    <div class="tdoc-sec-head">
                        <div class="tdoc-sec-title-wrap">
                            <h3 class="tdoc-sec-title">Phần 1 — Kiến Trúc Hệ Thống Đa Nền Tảng Chuẩn SOLID (5-Layer Modular Architecture)</h3>
                            <span class="tdoc-sec-sub">Thiết kế tách lớp độc lập (Single Responsibility &amp; Dependency Inversion) giúp cùng một lõi trí tuệ AI Quant + ICT vận hành mượt trên cả Crypto lẫn Forex/Vàng MT5</span>
                        </div>
                        <span class="tdoc-sec-badge">5 Tầng Xử Lý Khép Kín</span>
                    </div>

                    <div class="tdoc-pipeline-grid">
                        <article class="tdoc-pipe-stage stage-1">
                            <span class="tdoc-pipe-step">TẦNG 1 • ADAPTER ROUTER</span>
                            <div class="tdoc-pipe-title">1. Multi-Platform Adapter Router</div>
                            <p class="tdoc-pipe-desc">
                                Chuẩn hóa giao tiếp cho <strong>5 nền tảng</strong> (<code>Binance</code> • <code>MT5 IPC &amp; $10k Demo Engine</code> • <code>Bybit</code> • <code>OKX</code> • <code>Bitget</code>).
                                Tự động quy đổi đồng nhất đơn vị <code>Coin</code> ↔ <code>Lot (0.01)</code>, tiền định giá <code>USDT</code> ↔ <code>USD</code>, hợp đồng <code>Contract Size</code> và đòn bẩy.
                            </p>
                        </article>

                        <article class="tdoc-pipe-stage stage-2">
                            <span class="tdoc-pipe-step">TẦNG 2 • DATA &amp; RADAR</span>
                            <div class="tdoc-pipe-title">2. Multi-Threaded Market Data &amp; Radar Scanner</div>
                            <p class="tdoc-pipe-desc">
                                Quét đa luồng song song (<code>ThreadPoolExecutor</code>) hàng chục cặp thanh khoản cao nhất mỗi chu kỳ, kết hợp luồng <strong>WebSocket Real-Time</strong> (<code>@aggTrade</code>, <code>@kline</code>, <code>!miniTicker@arr</code>) trên Crypto và <code>IPC Tick / 1s Live Poll</code> trên MT5.
                            </p>
                        </article>

                        <article class="tdoc-pipe-stage stage-3">
                            <span class="tdoc-pipe-step">TẦNG 3 • SIGNAL ENGINE</span>
                            <div class="tdoc-pipe-title">3. 8-Layer AI Quant + Audited ICT Engine</div>
                            <p class="tdoc-pipe-desc">
                                Dữ liệu nến OHLCV đi qua <strong>7 lớp chỉ báo toán học định lượng</strong> cộng với <strong>Lớp 8 Smart Money / ICT đã kiểm toán</strong> để đo đồng thời xu hướng, xung lực, dòng tiền tổ chức, vùng mất cân bằng <code>FVG/OB</code> và bẫy thanh khoản.
                            </p>
                        </article>

                        <article class="tdoc-pipe-stage stage-4">
                            <span class="tdoc-pipe-step">TẦNG 4 • RISK &amp; SIZING</span>
                            <div class="tdoc-pipe-title">4. Trade Plan &amp; Dual-Cap Risk Position Sizer</div>
                            <p class="tdoc-pipe-desc">
                                Xây dựng kế hoạch <code>Entry Live / Pullback</code>, đặt <code>Stop-Loss</code> sau cấu trúc cản + đệm <code>ATR(14)</code>, chia 3 mốc <code>TP1/TP2/TP3</code> và áp dụng <strong>công thức khóa trần rủi ro kép</strong> trước khi phát lệnh.
                            </p>
                        </article>

                        <article class="tdoc-pipe-stage stage-5">
                            <span class="tdoc-pipe-step">TẦNG 5 • GUARDIAN</span>
                            <div class="tdoc-pipe-title">5. Execution, Live SL/TP Guardian &amp; Auto-Breakeven</div>
                            <p class="tdoc-pipe-desc">
                                Khớp lệnh thực tế, gắn trực tiếp <code>TRADE_ACTION_SLTP</code> lên máy chủ MT5 Live, đồng thời chạy bộ canh giá <strong>Tick-by-Tick Guardian</strong> tự động dời SL về hòa vốn (<code>Breakeven</code>) ngay khi chạm <code>TP1</code>.
                            </p>
                        </article>
                    </div>

                    <div class="tdoc-plat-strip">
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name">🟡 Binance (Spot &amp; USDT-M)</span>
                            <span class="tdoc-plat-meta">WebSocket 3 cổng dự phòng • Đồng bộ Spot + Futures + Simple Earn • Testnet &amp; Mainnet.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name">📈 MetaTrader 5 (Forex &amp; Vàng)</span>
                            <span class="tdoc-plat-meta">Kết nối trực tiếp <code>terminal64.exe</code> qua IPC + <strong>MT5 Demo Engine ($10,000 USD)</strong> tích hợp sẵn không cần cài MT5.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name">⚫ Bybit (Unified / Perp)</span>
                            <span class="tdoc-plat-meta">Hỗ trợ tài khoản Demo Trading &amp; Mainnet Unified • Khớp lệnh Linear USDT Perpetual &amp; Spot.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name">⚪ OKX (Spot &amp; USDT Swap)</span>
                            <span class="tdoc-plat-meta">Xác thực 3 lớp (API Key + Secret + Passphrase) • Hỗ trợ chế độ Demo Paper Trading &amp; Ví Gốc.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name">🔵 Bitget (Spot &amp; USDT-M)</span>
                            <span class="tdoc-plat-meta">Xác thực kèm API Passphrase • Quản lý vị thế hai chiều &amp; đồng bộ danh mục tự động.</span>
                        </div>
                    </div>
                </section>

                <!-- PHẦN 2: GIẢI PHẪU CHI TIẾT 8 LỚP PHÂN TÍCH KỸ THUẬT & SMART MONEY ICT -->
                <section class="tdoc-section" data-doc-section="layers">
                    <div class="tdoc-sec-head">
                        <div class="tdoc-sec-title-wrap">
                            <h3 class="tdoc-sec-title">Phần 2 — Giải Phẫu Chi Tiết 8 Lớp Phân Tích Kỹ Thuật &amp; Smart Money ICT (5 Trụ Cột Trực Giao = 100 Điểm)</h3>
                            <span class="tdoc-sec-sub">Kiến trúc ngân sách 100 điểm trực giao không trùng lặp chỉ báo (0% Overlap): Xu hướng EMA+ST (26đ) • Cường độ ADX/±DI (14đ) • Động lượng MACD+RSI/StochRSI (20đ) • Dòng tiền VWAP+RVOL (14đ) • Smart Money ICT Lớp 8 (26đ)</span>
                        </div>
                        <span class="tdoc-sec-badge">5 Trụ Cột • Tổng Chuẩn 100 Điểm</span>
                    </div>

                    <div class="tdoc-layers-grid">
                        <!-- LỚP 1 -->
                        <article class="tdoc-layer-card">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 1 • TREND STRUCTURE</span>
                                <span class="tdoc-layer-weight">Trụ cột 1 (EMA + ST: 26đ)</span>
                            </div>
                            <div class="tdoc-layer-title">Cấu Trúc Xu Hướng Đa Tầng EMA (21 / 50 / 200)</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Tham số:</strong> Tổ hợp 3 đường trung bình lũy thừa <code>EMA 21</code> (ngắn hạn), <code>EMA 50</code> (trung hạn), <code>EMA 200</code> (trục vĩ mô).</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Xác định <em>Golden Alignment</em> (<code>Giá &gt; EMA21 &gt; EMA50 &gt; EMA200</code> → ưu tiên LONG) hoặc <em>Death Alignment</em> (ưu tiên SHORT), đồng thời dùng <code>EMA21/EMA50</code> làm vùng đệm đón giá Pullback.</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> Đo độ dốc (slope) và độ mở rộng giữa các dải EMA; nếu 3 đường xoắn bện ngang nhau hoặc giá cách quá xa <code>EMA21</code> (&gt; 3×ATR), Bot cảnh báo không mua/bán đuổi.</div>
                            </div>
                        </article>

                        <!-- LỚP 2 -->
                        <article class="tdoc-layer-card">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 2 • DYNAMIC TRAILING</span>
                                <span class="tdoc-layer-weight">Trụ cột 1 (EMA + ST: 26đ)</span>
                            </div>
                            <div class="tdoc-layer-title">Hỗ Trợ / Kháng Cự Động Supertrend (ATR 10, Hệ số 3.0)</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Công thức:</strong> <code>HL2 ± 3.0 × ATR(10)</code> có khóa bậc thang không lùi ngược chiều xu hướng đang chạy.</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Đóng vai trò "đường ranh giới sinh tử" bám sát con sóng chính, xác nhận chính xác thời điểm thị trường lật pha (Flip Bullish ↔ Bearish) và làm mốc tham chiếu đặt Trailing Stop-Loss.</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> Hệ số nhân <code>3.0</code> trên biến động thực <code>ATR(10)</code> giúp đường Supertrend không bị quét lật liên tục bởi các râu nến nhiễu ngắn hạn.</div>
                            </div>
                        </article>

                        <!-- LỚP 3 -->
                        <article class="tdoc-layer-card">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 3 • REGIME FILTER</span>
                                <span class="tdoc-layer-weight">Trụ cột 2 (ADX/±DI: 14đ)</span>
                            </div>
                            <div class="tdoc-layer-title">Cường Độ Xu Hướng ADX(14) &amp; Hệ Thống +DI / -DI</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Tham số:</strong> Chỉ số định hướng trung bình <code>Wilder ADX(14)</code> kết hợp cặp véc-tơ lực Mua <code>+DI</code> và lực Bán <code>-DI</code>.</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Phân loại trạng thái thị trường thành <em>Có sóng mạnh</em> (<code>ADX ≥ 25</code>) hay <em>Đi ngang tích lũy</em> (<code>ADX &lt; 20</code>), đồng thời đo cán cân áp đảo giữa <code>+DI</code> và <code>-DI</code>.</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> Chặn đứng sai lầm phổ biến nhất của các bot EMA/MACD thông thường là vào lệnh liên tục khi <code>ADX &lt; 18</code> (vùng đi ngang cưa 2 đầu).</div>
                            </div>
                        </article>

                        <!-- LỚP 4 -->
                        <article class="tdoc-layer-card">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 4 • DUAL MOMENTUM</span>
                                <span class="tdoc-layer-weight">Trụ cột 3 (Động lượng: 20đ)</span>
                            </div>
                            <div class="tdoc-layer-title">Động Lượng Kép RSI(14) &amp; Stochastic RSI</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Tham số:</strong> <code>RSI(14)</code> chuẩn Wilder kết hợp bộ dao động nhạy <code>StochRSI (14, 14, K=3, D=3)</code>.</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Phát hiện nhịp hồi đã cạn lực bán trong xu hướng tăng (<code>RSI 42–58</code> + <code>StochRSI K cắt lên D từ vùng &lt; 25</code>) để bắt đúng chân sóng tiếp diễn sớm nhất.</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> Phạt điểm nặng nếu mở lệnh LONG khi <code>RSI &gt; 74</code> (Quá mua căng cứng) hoặc mở lệnh SHORT khi <code>RSI &lt; 26</code> (Quá bán kiệt sức dễ hồi chữ V).</div>
                            </div>
                        </article>

                        <!-- LỚP 5 -->
                        <article class="tdoc-layer-card">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 5 • IMPULSE ACCELERATION</span>
                                <span class="tdoc-layer-weight">Trụ cột 3 (Động lượng: 20đ)</span>
                            </div>
                            <div class="tdoc-layer-title">Xung Lực Dòng Tiền MACD (12, 26, 9) Histogram</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Công thức:</strong> <code>MACD = EMA(12) - EMA(26)</code>, <code>Signal = EMA(9)</code>, gia tốc <code>Histogram = MACD - Signal</code>.</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Đo độ mở rộng thực sự của xung lực giá (Histogram dương tăng dần hay đang thu hẹp phân kỳ suy yếu) để quyết định nên vào lệnh trực tiếp hay chờ nhịp hồi.</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> So sánh độ dốc 3 cột Histogram liên tiếp nhằm phát hiện sớm hiện tượng cạn xung lực (Momentum Exhaustion) trước khi giá kịp đảo chiều.</div>
                            </div>
                        </article>

                        <!-- LỚP 6 -->
                        <article class="tdoc-layer-card">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 6 • INSTITUTIONAL FLOW</span>
                                <span class="tdoc-layer-weight">Trụ cột 4 (VWAP + RVOL: 14đ)</span>
                            </div>
                            <div class="tdoc-layer-title">Thanh Khoản Tổ Chức VWAP, RVOL &amp; Bollinger Bands (20, 2σ)</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Tham số:</strong> Giá bình quân gia quyền khối lượng <code>Rolling VWAP</code>, Khối lượng tương đối <code>RVOL = Vol / SMA(Vol, 20)</code> &amp; <code>Bollinger %B (20, 2σ)</code>.</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Kiểm chứng có dòng tiền lớn tham gia đẩy giá hay không (<code>RVOL ≥ 1.5x</code>) và xác định giá đang đứng trên hay dưới giá vốn trung bình của tổ chức (<code>VWAP</code>).</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> Loại bỏ các pha "Breakout rỗng" không có thanh khoản (<code>RVOL &lt; 0.75x</code>) và nhận diện trạng thái nén cổ chai <em>BB Squeeze</em> chuẩn bị nổ sóng lớn.</div>
                            </div>
                        </article>

                        <!-- LỚP 7 -->
                        <article class="tdoc-layer-card" style="grid-column: 1 / -1;">
                            <div class="tdoc-layer-head">
                                <span class="tdoc-layer-num">LỚP 7 • STRUCTURAL VOLATILITY</span>
                                <span class="tdoc-layer-weight">Neo cản cấu trúc &amp; Định chuẩn SL/TP (0% trùng lặp điểm hướng)</span>
                            </div>
                            <div class="tdoc-layer-title">Cấu Trúc Đỉnh/Đáy Swing High/Low &amp; Biến Động Thực ATR(14)</div>
                            <div class="tdoc-spec-list">
                                <div class="tdoc-spec-row">📐 <strong>Công thức:</strong> Quét cụm đỉnh/đáy cấu trúc gần nhất (<code>Swing High / Swing Low</code>) kết hợp biên độ dao động thực trung bình <code>ATR(14) = WilderMA(TrueRange, 14)</code>.</div>
                                <div class="tdoc-spec-row">🎯 <strong>Vai trò trong Bot:</strong> Đo chính xác vị trí phần trăm của giá hiện tại trong hộp biên độ Swing và quy đổi độ rộng nến thực tế của từng tài sản (VD: Vàng <code>XAU/USD</code> khác <code>BTC/USDT</code> hay <code>EUR/USD</code>) thành khoảng cách đặt <code>SL / TP</code> khoa học.</div>
                                <div class="tdoc-spec-row">🛡️ <strong>Cách lọc nhiễu:</strong> Không bao giờ đặt SL theo <code>%</code> cố định máy móc; mọi mức Stop-Loss đều có lớp đệm <code>ATR</code> ngoài vùng râu nến để tránh bị quét nhiễu (Stop-hunt) trước khi giá chạy đúng hướng.</div>
                            </div>
                        </article>

                        <!-- LỚP 8: AUDITED ICT SHOWCASE -->
                        <article class="tdoc-ict-showcase">
                            <div class="tdoc-ict-head">
                                <div class="tdoc-ict-title-row">
                                    <span class="tdoc-ict-badge">LỚP 8 • AUDITED SMART MONEY / ICT LIBRARY</span>
                                    <strong style="font-size:13.5px; color:#f8fafc;">Trụ Cột 5 — Phương Pháp Dòng Tiền Thông Minh ICT Đã Kiểm Toán (Ngân Sách Chuẩn 26 / 100 Điểm Trực Giao)</strong>
                                </div>
                                <span class="badge badge-yellow">Trụ Cột 5: 26đ / 100đ • ICT 2022</span>
                            </div>

                            <div class="tdoc-ict-subgrid">
                                <div class="tdoc-ict-box">
                                    <div class="tdoc-ict-box-title">1. Dealing Range Neo Thân Nến (Body-Anchored EQ 50% &amp; Vùng OTE 62% – 70.5% – 79%)</div>
                                    <p class="tdoc-ict-box-p">
                                        Khác với cách kẻ Fibonacci râu nến dễ bị lệch bởi các pha giật râu ảo trên sàn, thư viện ICT của Bot neo biên độ <strong>Dealing Range theo thân nến thực (Open/Close)</strong>, xác định trục cân bằng <code>Equilibrium (EQ 50%)</code>.
                                        Bot tuân thủ kỷ luật tổ chức: ưu tiên <strong>canh MUA ở nửa dưới Discount (&lt; 50%)</strong> và <strong>canh BÁN ở nửa trên Premium (&gt; 50%)</strong>, đặc biệt cộng điểm thưởng cao khi giá hồi đúng vùng <strong>Optimal Trade Entry (OTE 62% – 70.5% – 79%)</strong>.
                                    </p>
                                </div>

                                <div class="tdoc-ict-box">
                                    <div class="tdoc-ict-box-title">2. Liquidity Sweep (Quét Thanh Khoản BSL/SSL) &amp; Market Structure Shift (MSS / BOS)</div>
                                    <p class="tdoc-ict-box-p">
                                        Tự động phát hiện các pha "Săn Stoploss đám đông": giá chọc thủng đỉnh cũ (quét <code>Buy-Side Liquidity - BSL</code>) hoặc thủng đáy cũ (quét <code>Sell-Side Liquidity - SSL</code>) nhưng rút râu đóng nến ngược trở lại, sau đó xuất hiện nến nhấn chìm mạnh (<em>Displacement</em>) phá vỡ cấu trúc ngắn hạn tạo <strong>Market Structure Shift (MSS)</strong> hoặc tiếp diễn xu hướng (<strong>BOS</strong>).
                                    </p>
                                </div>

                                <div class="tdoc-ict-box">
                                    <div class="tdoc-ict-box-title">3. Fair Value Gap (FVG 3 Nến) &amp; Order Block (OB Kèm Imbalance)</div>
                                    <p class="tdoc-ict-box-p">
                                        Quét chính xác khoảng trống mất cân bằng cung-cầu giữa râu nến 1 và nến 3 (<code>Bullish BISI / Bearish SIBI FVG</code>), tính điểm giữa <code>Consequent Encroachment (CE 50%)</code> và xác định khối <strong>Order Block (OB + Mean Threshold 50%)</strong> cuối cùng trước nhịp đẩy mạnh có kèm FVG. Bot dùng vùng hợp lưu <code>FVG + OB + OTE</code> để tinh chỉnh <strong>Pullback Entry</strong> tối ưu và đặt SL bảo vệ ngay sau khối OB.
                                    </p>
                                </div>

                                <div class="tdoc-ict-box">
                                    <div class="tdoc-ict-box-title">4. Draw on Liquidity (DOL: PDH/PDL, PWH/PWL, EQH/EQL) &amp; Bộ Lọc Giờ Vàng NY Killzones / Macro</div>
                                    <p class="tdoc-ict-box-p">
                                        Định vị các bể thanh khoản đóng vai trò "nam châm hút giá" gồm Đỉnh/Đáy ngày hôm trước (<code>PDH/PDL</code>), Đỉnh/Đáy tuần trước (<code>PWH/PWL</code>) và cụm Đỉnh/Đáy bằng nhau (<code>Equal Highs / Equal Lows</code>) làm đích chốt lời <code>TP2/TP3</code>.
                                        Kết hợp bộ lọc thời gian thực theo giờ New York: <strong>London Killzone (02:00–05:00)</strong>, <strong>NY AM Killzone (07:00–11:00)</strong>, <strong>Silver Bullet (10:00–11:00 &amp; 14:00–15:00)</strong> và cửa sổ thuật toán <strong>ICT Macro (phút :50 đến :10 mỗi giờ)</strong>.
                                    </p>
                                </div>
                            </div>
                        </article>
                    </div>
                </section>

                <!-- PHẦN 3: THUẬT TOÁN CHẤM ĐIỂM HỢP LƯU (0-100), HẠNG A+/A/B/C & WIN PROBABILITY -->
                <section class="tdoc-section" data-doc-section="scoring">
                    <div class="tdoc-sec-head">
                        <div class="tdoc-sec-title-wrap">
                            <h3 class="tdoc-sec-title">Phần 3 — Thuật Toán Chấm Điểm Hợp Lưu 5 Trụ Cột Trực Giao (Chuẩn 100 Điểm), Hạng A+/A/B/C &amp; Win Probability</h3>
                            <span class="tdoc-sec-sub">Ngân sách 100 điểm không trùng lặp chỉ báo (0% Overlap) kết hợp chốt chặn xung đột xu hướng &amp; phạt chống FOMO (Hard Safety Vetoes)</span>
                        </div>
                        <span class="tdoc-sec-badge">26 + 14 + 20 + 14 + 26 = 100đ</span>
                    </div>

                    <div class="tdoc-plat-strip">
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name" style="color:#38bdf8;">1. Xu Hướng EMA + Supertrend (26đ)</span>
                            <span class="tdoc-plat-meta">Cấu trúc <code>EMA 21/50/200</code> + độ dốc vĩ mô kết hợp pha sóng <code>Supertrend (10, 3.0)</code> — tối đa <strong>26 điểm</strong>.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name" style="color:#818cf8;">2. Cường Độ ADX / ±DI (14đ)</span>
                            <span class="tdoc-plat-meta">Độ mạnh sóng <code>Wilder ADX(14)</code> &amp; cán cân lực <code>+DI / -DI</code> lọc vùng đi ngang — tối đa <strong>14 điểm</strong>.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name" style="color:#c084fc;">3. Động Lượng MACD + RSI/StochRSI (20đ)</span>
                            <span class="tdoc-plat-meta">Gia tốc <code>MACD Histogram</code> hợp nhất cùng <code>RSI(14) &amp; StochRSI</code> không đếm trùng — tối đa <strong>20 điểm</strong>.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name" style="color:var(--green);">4. Dòng Tiền VWAP + RVOL (14đ)</span>
                            <span class="tdoc-plat-meta">Vị thế giá so với <code>VWAP</code> tổ chức &amp; thanh khoản đột biến <code>RVOL</code> — tối đa <strong>14 điểm</strong>.</span>
                        </div>
                        <div class="tdoc-plat-card">
                            <span class="tdoc-plat-name" style="color:var(--yellow);">5. Smart Money ICT Lớp 8 (26đ)</span>
                            <span class="tdoc-plat-meta">Dealing Range <code>Discount/Premium + OTE</code>, <code>FVG + OB</code>, <code>Sweep + MSS</code> &amp; <code>Killzone</code> — tối đa <strong>26 điểm</strong>.</span>
                        </div>
                    </div>

                    <div class="tdoc-grades-grid">
                        <div class="tdoc-grade-card grade-aplus">
                            <div class="tdoc-grade-head">
                                <span style="color:var(--green);">🏆 Hạng A+ (Xuất Sắc)</span>
                                <span class="badge badge-green">≥ 78 / 100 điểm</span>
                            </div>
                            <p class="tdoc-pipe-desc">
                                Đồng thuận cao trên cả 5 trụ cột trực giao: EMA + Supertrend cùng pha (<code>26đ</code>), <code>ADX ≥ 25</code> (<code>14đ</code>), động lượng &amp; dòng tiền <code>RVOL</code> mạnh, kèm cấu trúc <code>ICT Sweep/MSS/FVG/OTE</code> (<code>26đ</code>). Xác suất thắng <strong>~76% – 88%</strong>.
                            </p>
                        </div>

                        <div class="tdoc-grade-card grade-a">
                            <div class="tdoc-grade-head">
                                <span style="color:#38bdf8;">⭐ Hạng A (Tín Hiệu Mạnh)</span>
                                <span class="badge badge-blue">66 – 77 điểm</span>
                            </div>
                            <p class="tdoc-pipe-desc">
                                Xu hướng chính và xung lực rõ ràng, vị trí giá hợp lý (không chạm sát cản ngược chiều), tỷ lệ <code>R:R ≥ 1:2.0</code>. Đạt chuẩn ưu tiên cao cho cả giao dịch tay lẫn <strong>Auto Bot Toàn Sàn</strong>. Xác suất thắng ước tính <strong>~69% – 75%</strong>.
                            </p>
                        </div>

                        <div class="tdoc-grade-card grade-b">
                            <div class="tdoc-grade-head">
                                <span style="color:var(--yellow);">⚖️ Hạng B (Khá / Chờ Hồi)</span>
                                <span class="badge badge-yellow">54 – 65 điểm</span>
                            </div>
                            <p class="tdoc-pipe-desc">
                                Đã có định hướng xu hướng nhưng thiếu 1–2 yếu tố (VD: giá đang hơi xa <code>EMA21</code> cần chờ nhịp <em>Pullback Entry</em> hoặc khối lượng chưa bùng nổ). Nên giảm khối lượng hoặc đặt Limit đón nhịp hồi. Xác suất thắng <strong>~60% – 68%</strong>.
                            </p>
                        </div>

                        <div class="tdoc-grade-card grade-c">
                            <div class="tdoc-grade-head">
                                <span style="color:var(--red);">🛑 Hạng C (Nhiễu / Đứng Ngoài)</span>
                                <span class="badge badge-red">&lt; 54 điểm</span>
                            </div>
                            <p class="tdoc-pipe-desc">
                                Các trụ cột mâu thuẫn nhau, thị trường đi ngang biên độ hẹp (<code>ADX &lt; 18</code>) hoặc giá đang lao thẳng vào kháng cự/hỗ trợ cứng. <strong>Auto Bot tự động bỏ qua 100% các kèo Hạng C</strong> để bảo toàn vốn. Xác suất thắng <strong>~50% – 58%</strong>.
                            </p>
                        </div>
                    </div>

                    <div class="tdoc-two-col">
                        <div class="tdoc-card">
                            <div class="tdoc-card-title">🧮 Ngân Sách 100 Điểm Trực Giao &amp; Hiệu Chỉnh Xác Suất Thắng (0% Trùng Lặp Chỉ Báo)</div>
                            <ul class="tdoc-list">
                                <li><strong>Tổng chuẩn 100 điểm tuyệt đối không đếm trùng:</strong> <code>Cấu trúc Xu hướng EMA + Supertrend (26đ)</code> + <code>Cường độ ADX/±DI (14đ)</code> + <code>Động lượng MACD + RSI/StochRSI (20đ)</code> + <code>Dòng tiền VWAP + RVOL (14đ)</code> + <code>Smart Money ICT Kiểm Toán Lớp 8 (26đ)</code> = <strong>100 điểm chuẩn</strong>.</li>
                                <li><strong>Hàm ánh xạ Winrate có trần an toàn (45% – 88%):</strong> Không bao giờ báo xác suất ảo 99%–100%. Điểm hợp lưu 5 trụ cột được kiểm chứng chéo giữa xu hướng vĩ mô và hành vi thanh khoản tổ chức ICT trước khi quy đổi xác suất thắng.</li>
                            </ul>
                        </div>

                        <div class="tdoc-card">
                            <div class="tdoc-card-title">🛡️ Chốt Chặn Xung Đột &amp; Phạt Điểm Chống FOMO (Hard Safety Vetoes)</div>
                            <ul class="tdoc-list">
                                <li><strong>Chặn tuyệt đối SHORT trên SPOT (1x) &amp; Cảnh báo Downtrend:</strong> Khi chọn <code>SPOT</code>, hệ thống khóa hoàn toàn chiều Bán khống <code>SHORT</code> và hạ điểm cảnh báo đỏ nếu cấu trúc vĩ mô đang nằm trong sóng giảm (<code>Giá &lt; EMA50 &lt; EMA200</code>).</li>
                                <li><strong>Chốt chặn xung đột &amp; Chống FOMO kéo căng (Overextension Penalty):</strong> Trừ điểm phạt trực tiếp và yêu cầu chờ <em>Pullback Entry</em> khi <code>RSI &gt; 73 / &lt; 27</code>, <code>|Giá - EMA21| &gt; 2.4×ATR</code>, mua sát trần <em>Deep Premium</em> hoặc bán sát đáy <em>Deep Discount</em>, hay gặp bẫy quét thanh khoản ngược chiều (<em>Liquidity Sweep Trap</em>).</li>
                            </ul>
                        </div>
                    </div>
                </section>

                <!-- PHẦN 4: KỸ THUẬT XÂY DỰNG KẾ HOẠCH GIAO DỊCH (TRADE PLAN), TP1/TP2/TP3 & AUTO-BREAKEVEN -->
                <section class="tdoc-section" data-doc-section="scoring">
                    <div class="tdoc-sec-head">
                        <div class="tdoc-sec-title-wrap">
                            <h3 class="tdoc-sec-title">Phần 4 — Kỹ Thuật Xây Dựng Kế Hoạch Giao Dịch (Trade Plan), 3 Mốc Chốt Lời (TP1/TP2/TP3) &amp; Auto-Breakeven</h3>
                            <span class="tdoc-sec-sub">Mỗi khuyến nghị đều đi kèm lộ trình giá vào, cắt lỗ cấu trúc và 3 tầng mục tiêu chốt lời rõ ràng thay vì chỉ báo Mua/Bán chung chung</span>
                        </div>
                        <span class="tdoc-sec-badge">40% TP1 • 40% TP2 • 20% TP3</span>
                    </div>

                    <div class="tdoc-four-col">
                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:#38bdf8;">1. Tối Ưu Giá Entry &amp; Đón Hồi (Pullback)</div>
                            <ul class="tdoc-list">
                                <li>Cung cấp song song <strong>Giá Live thực thi ngay</strong> (khi sóng đang bứt phá mạnh) và <strong>Vùng đón hồi Pullback</strong> hội tụ tại <code>EMA21 + VWAP + FVG/OTE</code>.</li>
                                <li>Giúp nhà đầu tư đặt lệnh tối ưu vị thế, rút ngắn khoảng cách tới SL và nâng cao tỷ lệ <code>Risk:Reward</code>.</li>
                            </ul>
                        </article>

                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:var(--red);">2. Stop-Loss Cấu Trúc + Đệm ATR</div>
                            <ul class="tdoc-list">
                                <li>SL được đặt bên dưới đáy <code>Swing Low / SSL Sweep / Bullish OB</code> (cho LONG) hoặc phía trên <code>Swing High / BSL Sweep / Bearish OB</code> (cho SHORT).</li>
                                <li>Luôn cộng biên độ đệm <code>1.5× – 2.2× ATR(14)</code> để bảo vệ lệnh khỏi các pha quét râu ngắn hạn.</li>
                            </ul>
                        </article>

                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:var(--green);">3. Chốt Lời 3 Tầng (40 / 40 / 20)</div>
                            <ul class="tdoc-list">
                                <li><strong>TP1 (40% • ~1.3R–1.6R):</strong> Mốc an toàn dễ chạm nhất; vừa chạm TP1 hệ thống <strong>tự động kích hoạt Auto-Breakeven</strong>.</li>
                                <li><strong>TP2 (40% • ~2.2R–2.6R):</strong> Mục tiêu chuẩn nhắm vào bể thanh khoản <code>DOL (PDH/PDL, Swing)</code>.</li>
                                <li><strong>TP3 (20% • ~3.5R–4.2R+):</strong> Gồng trọn con sóng lớn khi dòng tiền tổ chức đẩy mạnh.</li>
                            </ul>
                        </article>

                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:var(--yellow);">4. Canh Giá Live &amp; Auto-Breakeven</div>
                            <ul class="tdoc-list">
                                <li>Trên <strong>MT5 Live</strong>, SL/TP được đẩy thẳng lên máy chủ sàn qua <code>TRADE_ACTION_SLTP</code> để sàn bảo vệ ngay cả khi tắt máy.</li>
                                <li>Bộ <strong>Tick Guardian</strong> kiểm tra từng nhịp giá live: khi giá vượt mốc <code>TP1</code>, SL tự dời về <code>Giá Entry</code> đưa rủi ro phần lệnh còn lại về <strong>0 tuyệt đối</strong>!</li>
                            </ul>
                        </article>
                    </div>
                </section>

                <!-- PHẦN 5: CƠ CHẾ VẬN HÀNH AUTO BOT TOÀN THỊ TRƯỜNG & CÔNG THỨC QUẢN TRỊ VỐN KÉP -->
                <section class="tdoc-section" data-doc-section="autobot">
                    <div class="tdoc-sec-head">
                        <div class="tdoc-sec-title-wrap">
                            <h3 class="tdoc-sec-title">Phần 5 — Cơ Chế Vận Hành Auto Bot Toàn Thị Trường &amp; Công Thức Quản Trị Vốn Kép (Dual-Cap Risk Sizing)</h3>
                            <span class="tdoc-sec-sub">Tự động quét toàn danh mục, xếp hạng ưu tiên tài sản thanh khoản lớn (Tier-1) và khống chế chính xác số tiền tối đa có thể mất trên từng lệnh</span>
                        </div>
                        <span class="tdoc-sec-badge">Dual Risk-Cap Protection</span>
                    </div>

                    <div class="tdoc-two-col">
                        <div class="tdoc-card">
                            <div class="tdoc-card-title">🤖 Quy Trình Tuyển Chọn Kèo &amp; Chống Giao Dịch Quá Đà (Anti-Overtrading)</div>
                            <ul class="tdoc-list">
                                <li><strong>Quét toàn thị trường đa luồng:</strong> Mỗi chu kỳ Auto Bot quét tối đa <code>max_coins</code> (mặc định <code>40</code> cặp thanh khoản cao nhất hoặc danh sách cặp chỉ định như <code>BTC/USDT, ETH/USDT</code> hay <code>XAU/USD, EUR/USD, US30</code>).</li>
                                <li><strong>Điểm xếp hạng tổng hợp (<code>auto_rank_score</code>):</strong> Kết hợp <em>Ưu tiên Vốn hóa Tier-1</em> (<code>BTC, ETH, BNB, SOL, XAU/USD, EUR/USD, US30</code> được cộng điểm uy tín thanh khoản) + <em>Điểm hợp lưu 8 lớp</em> (<code>≥ min_score</code>) + <em>Xác suất thắng</em> (<code>≥ min_win%</code>).</li>
                                <li><strong>4 Lớp khóa chống Overtrading:</strong> (1) Giới hạn trần vị thế mở đồng thời <code>max_positions</code>; (2) Không mở trùng 2 lệnh trên cùng 1 cặp; (3) Khóa thời gian nghỉ <code>Symbol Cooldown</code> sau khi đóng lệnh để tránh vào lại liên tiếp vùng nhiễu; (4) Tự động loại bỏ các cặp Stablecoin chéo (<code>USDC/USDT, FDUSD/USDT</code>).</li>
                            </ul>
                        </div>

                        <div class="tdoc-formula-panel">
                            <div class="tdoc-formula-title">📐 Công Thức Toán Học Quản Trị Vốn Kép (Dual-Cap Position Sizing)</div>
                            <div class="tdoc-code-block">
                                <div>1) <strong>Giới hạn 1 — Trần Vốn Ký Quỹ:</strong> Margin_Max = Số_Dư × (capital_per_trade_pct / 100)</div>
                                <div>   ⇒ Khối_Lượng_Theo_Vốn = (Margin_Max × Đòn_Bẩy) / Giá_Entry</div>
                                <div style="margin-top:4px;">2) <strong>Giới hạn 2 — Trần Lỗ Tối Đa Tại SL:</strong> Lỗ_SL_Max = Số_Dư × (risk_per_trade_pct / 100)</div>
                                <div>   ⇒ Khối_Lượng_Theo_SL  = Lỗ_SL_Max / (|Giá_Entry - Giá_SL| × Contract_Size)</div>
                                <div style="margin-top:4px; color:var(--yellow); font-weight:700;">★ Khối_Lượng_Vào_Lệnh = min(Khối_Lượng_Theo_Vốn, Khối_Lượng_Theo_SL)</div>
                            </div>
                            <div class="tdoc-live-sim-note" id="tdoc-live-sizing-example">
                                Đang tính toán ví dụ trực tiếp theo số dư và cấu hình Auto Bot hiện tại của bạn...
                            </div>
                        </div>
                    </div>
                </section>

                <!-- PHẦN 6: KIẾN TRÚC BẢO MẬT KHÓA API (WINDOWS DPAPI) & TỰ PHỤC HỒI KẾT NỐI -->
                <section class="tdoc-section" data-doc-section="security">
                    <div class="tdoc-sec-head">
                        <div class="tdoc-sec-title-wrap">
                            <h3 class="tdoc-sec-title">Phần 6 — Kiến Trúc Bảo Mật Khóa API (Windows DPAPI) &amp; Tự Phục Hồi Kết Nối (Watchdog &amp; Hot-Switch)</h3>
                            <span class="tdoc-sec-sub">Tiêu chuẩn an toàn cấp ứng dụng Desktop tài chính: mã hóa khóa gắn chặt phần cứng Windows, an toàn khởi động lạnh và tự nối lại không gián đoạn</span>
                        </div>
                        <span class="tdoc-sec-badge">CryptProtectData • Auto-Heal</span>
                    </div>

                    <div class="tdoc-three-col">
                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:#7dd3fc;">🔐 1. Kho Mã Hóa Phần Cứng Windows DPAPI</div>
                            <ul class="tdoc-list">
                                <li>Toàn bộ API Key, Secret Key, Passphrase và mật khẩu MT5 lưu trong <code>data/credentials_vault.json</code> được mã hóa trực tiếp bằng API hệ điều hành Windows <code>CryptProtectData (DPAPI)</code>.</li>
                                <li>Chỉ đúng tài khoản Windows User trên chính chiếc máy tính của bạn mới giải mã được trong bộ nhớ RAM; sao chép file sang máy khác hoàn toàn vô hiệu, giao diện luôn che khóa <code>masked_key</code>.</li>
                            </ul>
                        </article>

                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:var(--yellow);">🛡️ 2. An Toàn Khởi Động Lạnh (Cold-Start Safety)</div>
                            <ul class="tdoc-list">
                                <li>Mỗi lần khởi động lại ứng dụng hoặc chuyển nóng từ môi trường thử nghiệm sang tiền thật (<code>MAINNET</code> / <code>MT5 LIVE</code>), trạng thái <code>auto_trading</code> luôn được đặt về <code>False</code> (Chế độ Đánh Tay).</li>
                                <li>Bắt buộc xác nhận qua hộp thoại cảnh báo đỏ 2 lớp trước khi chuyển sang tài khoản thật để ngăn chặn 100% rủi ro Bot tự khớp lệnh tiền thật ngoài ý muốn.</li>
                            </ul>
                        </article>

                        <article class="tdoc-card">
                            <div class="tdoc-card-title" style="color:var(--green);">♻️ 3. Tự Phục Hồi Watchdog &amp; Fetch Auto-Retry</div>
                            <ul class="tdoc-list">
                                <li><strong>C# System Tray Watchdog:</strong> Tiến trình khay hệ thống giám sát liên tục máy chủ Python cục bộ và tự động khởi động lại ngay nếu tiến trình nền bị ngắt.</li>
                                <li><strong>Frontend Resilient Fetch &amp; Hot-Switch:</strong> Mọi thao tác trên giao diện đều có <code>AbortController (22s)</code> + <strong>tự động thử lại sau 700ms</strong> khi socket chuyển tiếp, kèm cơ chế tự dự phòng sang <code>MT5 Demo Engine</code> nếu máy chưa bật <code>terminal64.exe</code>.</li>
                            </ul>
                        </article>
                    </div>
                </section>
            </div>
        `;
    }

    function applyFilterDom() {
        const root = document.getElementById('bot-techdocs-root');
        if (!root) return;

        const pills = root.querySelectorAll('[data-doc-filter]');
        pills.forEach((btn) => {
            btn.classList.toggle('active', btn.dataset.docFilter === activeFilter);
        });

        const sections = root.querySelectorAll('[data-doc-section]');
        sections.forEach((sec) => {
            const group = sec.dataset.docSection;
            const visible = activeFilter === 'all' || group === activeFilter;
            sec.classList.toggle('is-hidden', !visible);
        });
    }

    function setFilter(filterKey) {
        const valid = DOC_FILTERS.some((f) => f.key === filterKey) ? filterKey : 'all';
        activeFilter = valid;
        applyFilterDom();
    }

    function syncLiveTelemetry() {
        if (!mounted) return;

        const isMt5 = state.activePlatform === 'MT5';
        const platLabel = (state.platformInfo && state.platformInfo.label) || state.activePlatform || 'BINANCE';
        const quoteUnit = (state.platformInfo && state.platformInfo.quote_currency) || (isMt5 ? 'USD' : 'USDT');
        const mt5Ipc = Boolean(state.platformInfo && state.platformInfo.mt5_terminal_connected);

        const platEl = document.getElementById('tdoc-live-platform');
        if (platEl) {
            if (isMt5) {
                platEl.innerHTML = mt5Ipc
                    ? '📈 <span style="color:var(--green);">METATRADER 5 (Live IPC)</span>'
                    : '📈 <span style="color:var(--yellow);">MT5 ($10k Demo Engine)</span>';
            } else {
                platEl.innerHTML = `🟡 <span style="color:var(--yellow);">${UI.escapeHtml(platLabel)}</span> <span style="color:#94a3b8; font-weight:600;">(${UI.escapeHtml(quoteUnit)})</span>`;
            }
        }

        const envEl = document.getElementById('tdoc-live-env');
        if (envEl) {
            if (isMt5) {
                envEl.innerHTML = state.isTestnetEnv
                    ? '<span style="color:#38bdf8;">🧪 MT5 DEMO (An Toàn)</span>'
                    : '<span style="color:var(--green);">🏦 MT5 LIVE (Tiền Thật)</span>';
            } else {
                envEl.innerHTML = state.isTestnetEnv
                    ? '<span style="color:#38bdf8;">🧪 TESTNET (Tiền Ảo)</span>'
                    : '<span style="color:var(--green);">🏦 MAINNET (Tiền Thật)</span>';
            }
        }

        const pairEl = document.getElementById('tdoc-live-pair');
        if (pairEl) {
            const sym = state.activeSymbol || (isMt5 ? 'XAU/USD' : 'BTC/USDT');
            const tf = String(state.activeTf || '4h').toUpperCase();
            const levTxt = state.activeMode === 'SPOT' ? 'SPOT 1x' : `FUTURES x${state.lastFuturesLeverage || 5}`;
            const rec = state.latestRec && state.latestRec.symbol === sym ? state.latestRec : null;
            const gradeTxt = rec && rec.confluence_score
                ? ` • Hạng ${UI.escapeHtml(rec.signal_grade || 'B')} (${Math.round(Number(rec.confluence_score))}/100)`
                : '';
            pairEl.innerHTML = `<span style="color:var(--yellow);">${UI.escapeHtml(sym)}</span> • ${UI.escapeHtml(tf)} <span style="color:#94a3b8; font-weight:600;">(${UI.escapeHtml(levTxt)}${gradeTxt})</span>`;
        }

        const ictEl = document.getElementById('tdoc-live-ict');
        if (ictEl) {
            const rec = state.latestRec;
            const ict = rec && typeof (rec.ict || rec.ict_analysis) === 'object' ? (rec.ict || rec.ict_analysis) : null;
            const kzLabel = (ict && (ict.killzone_label || ict.active_killzone || ict.session_label)) ||
                (rec && rec.ict_killzone) ||
                computeCurrentIctSessionFallback();
            ictEl.textContent = String(kzLabel);
            ictEl.style.color = String(kzLabel).includes('Killzone') || String(kzLabel).includes('Silver Bullet')
                ? 'var(--green)'
                : '#cbd5e1';
        }

        const summary = getAutoStatusSummary();
        const autoEl = document.getElementById('tdoc-live-autobot');
        if (autoEl) {
            if (summary.enabled) {
                autoEl.innerHTML =
                    `<span style="color:var(--green);">🟢 ĐANG BẬT (${summary.openPositionsCount}/${summary.maxPositions} lệnh)</span> • ` +
                    `Vốn ≤${UI.escapeHtml(summary.capitalPerTradePct)}% • SL ≤<span style="color:#fca5a5;">${UI.escapeHtml(summary.riskPerTradePct)}%</span>`;
            } else {
                autoEl.innerHTML =
                    `<span style="color:var(--yellow);">🟡 ĐÁNH TAY</span> • ` +
                    `<span style="color:#94a3b8; font-weight:600;">Cấu hình chờ: ≤${UI.escapeHtml(summary.capitalPerTradePct)}% vốn • SL ≤${UI.escapeHtml(summary.riskPerTradePct)}%/lệnh</span>`;
            }
        }

        const simEl = document.getElementById('tdoc-live-sizing-example');
        if (simEl) {
            const acct = state.currentAccount;
            const rawBal = acct && Number(acct.available_balance) > 0
                ? Number(acct.available_balance)
                : (acct && Number(acct.wallet_balance) > 0 ? Number(acct.wallet_balance) : 10000);
            const capAmt = rawBal * (summary.capitalPerTradePct / 100.0);
            const riskAmt = rawBal * (summary.riskPerTradePct / 100.0);
            const totRiskAmt = riskAmt * summary.maxPositions;
            const safeQuote = UI.escapeHtml(quoteUnit);
            simEl.innerHTML =
                `💡 <strong>Ví dụ thực tế ngay trên ví hiện tại của bạn (${UI.formatUsdt(rawBal)} ${safeQuote}):</strong> ` +
                `Với cấu hình trần vốn <strong>${UI.escapeHtml(summary.capitalPerTradePct)}%/lệnh</strong> và trần rủi ro SL <strong>${UI.escapeHtml(summary.riskPerTradePct)}%/lệnh</strong>, ` +
                `mỗi lệnh Bot chỉ ký quỹ tối đa <strong>${UI.formatUsdt(capAmt)} ${safeQuote}</strong> và tự co giãn khối lượng sao cho <strong>dù chạm Stop-Loss bạn cũng chỉ mất tối đa -${UI.formatUsdt(riskAmt)} ${safeQuote}/lệnh</strong> ` +
                `(tổng rủi ro tối đa cả ${summary.maxPositions} lệnh là <strong>-${UI.formatUsdt(totRiskAmt)} ${safeQuote}</strong>)!`;
        }
    }

    function render() {
        const root = document.getElementById('bot-techdocs-root');
        if (!root) return;

        if (!mounted || !root.firstElementChild) {
            root.innerHTML = buildDocsMarkup();
            mounted = true;

            const pillsWrap = document.getElementById('tdoc-filter-pills');
            if (pillsWrap && pillsWrap.dataset.bound !== '1') {
                pillsWrap.dataset.bound = '1';
                pillsWrap.addEventListener('click', (e) => {
                    const pill = e.target.closest('[data-doc-filter]');
                    if (pill && pill.dataset.docFilter) {
                        setFilter(pill.dataset.docFilter);
                    }
                });
            }
        }

        applyFilterDom();
        syncLiveTelemetry();
    }

    function init() {
        render();
    }

    global.BotDocsView = {
        init,
        render,
        setFilter,
        syncLiveTelemetry
    };
})(window);
