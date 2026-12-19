/**
 * OnboardingModal - Dedicated SOLID controller for Desktop App Startup Onboarding
 * & Multi-Platform DPAPI Encrypted API Key / MT5 Account Manager (#onboarding-modal).
 *
 * Supports 5 trading platforms:
 *  - BINANCE (Crypto Spot & USDT-M Futures)
 *  - MT5 (MetaTrader 5 — Forex, Gold XAU/USD, Indices, Demo Sim & Live Broker Terminal)
 *  - BYBIT (Crypto Spot & Perpetual)
 *  - OKX (Crypto Spot & Swap + Passphrase)
 *  - BITGET (Crypto Spot & Futures + Passphrase)
 *
 * Exposes global API: window.OnboardingModal
 */
(function (global) {
    'use strict';

    const SESSION_ONBOARDING_KEY = 'quant_onboarding_done_v1';
    const SUPPORTED_PLATFORMS = ['BINANCE', 'MT5', 'BYBIT', 'OKX', 'BITGET'];
    const PLATFORM_META = {
        BINANCE: { label: 'BINANCE', badge: '🟡 Binance', quote: 'USDT', isMt5: false, needsPassphrase: false },
        MT5: { label: 'METATRADER 5', badge: '📈 MetaTrader 5', quote: 'USD', isMt5: true, needsPassphrase: false },
        BYBIT: { label: 'BYBIT', badge: '⚫ Bybit', quote: 'USDT', isMt5: false, needsPassphrase: false },
        OKX: { label: 'OKX', badge: '⚪ OKX', quote: 'USDT', isMt5: false, needsPassphrase: true },
        BITGET: { label: 'BITGET', badge: '🔵 Bitget', quote: 'USDT', isMt5: false, needsPassphrase: true }
    };

    const UI = global.UIHelpers;
    const AppState = global.AppState;
    const { state } = AppState;

    let callbacks = {
        fetchStatus: null
    };

    let modalOpen = false;
    let selectedPlatform = 'BINANCE';
    let selectedEnv = 'TESTNET';
    let isBusy = false;
    let hasEvaluatedAutoOpen = false;

    let cachedAuthStatus = {
        active_platform: 'BINANCE',
        active_env: 'TESTNET',
        show_onboarding_on_startup: true,
        supported_platforms: SUPPORTED_PLATFORMS,
        testnet: { configured: false, masked_key: '', source: 'none' },
        mainnet: { configured: false, masked_key: '', source: 'none' },
        platforms: {},
        mt5_diagnostics: null
    };

    let cachedPlatformInfo = null;
    let authStatusFetchSeq = 0;

    function normalizePlatform(platName) {
        const clean = String(platName || 'BINANCE').trim().toUpperCase();
        return SUPPORTED_PLATFORMS.includes(clean) ? clean : 'BINANCE';
    }

    function syncBodyModalClass() {
        if (document && document.body && document.body.classList) {
            const otherOpen = Boolean(
                global.TradeModals &&
                typeof global.TradeModals.isAnyModalOpen === 'function' &&
                global.TradeModals.isAnyModalOpen()
            );
            document.body.classList.toggle('trade-modal-open', Boolean(modalOpen || otherOpen));
        }
    }

    function isDesktopLaunchUrl() {
        try {
            const search = (global.location && global.location.search) || '';
            const params = new URLSearchParams(search);
            return params.get('desktop') === '1' || params.get('onboarding') === '1';
        } catch (_err) {
            return false;
        }
    }

    function getSourceLabel(source) {
        if (source === 'vault') return 'Kho bảo mật App (DPAPI)';
        if (source === 'env') return 'Cấu hình mặc định (.env)';
        if (source === 'sim' || source === 'mt5_sim') return 'MT5 Demo Sim / Auto-Attach';
        if (source === 'terminal') return 'MT5 Terminal Đang Mở';
        return 'Chưa cấu hình';
    }

    function getEnvInfo(envName, platOpt) {
        const plat = normalizePlatform(platOpt || selectedPlatform);
        const key = String(envName || 'TESTNET').toUpperCase() === 'MAINNET' ? 'mainnet' : 'testnet';
        const platMap = cachedAuthStatus && cachedAuthStatus.platforms && typeof cachedAuthStatus.platforms === 'object'
            ? cachedAuthStatus.platforms[plat]
            : null;
        let info = platMap && platMap[key] ? platMap[key] : null;
        if (!info && plat === normalizePlatform(cachedAuthStatus.active_platform || state.activePlatform || 'BINANCE')) {
            info = cachedAuthStatus && cachedAuthStatus[key];
        }
        if (!info && plat === 'MT5' && key === 'testnet') {
            return {
                configured: true,
                masked_key: 'Demo • Auto/Sim',
                login: '',
                server: 'MT5-Demo',
                source: 'sim'
            };
        }
        return {
            configured: Boolean(info && info.configured),
            masked_key: (info && info.masked_key) ? String(info.masked_key) : '',
            login: (info && info.login) ? String(info.login) : '',
            server: (info && info.server) ? String(info.server) : '',
            source: (info && info.source) ? String(info.source) : 'none'
        };
    }

    function setVerifyBanner(type, htmlText) {
        const box = document.getElementById('onb-verify-box');
        if (!box) return;
        if (!htmlText) {
            box.style.display = 'none';
            box.innerHTML = '';
            box.className = 'onb-verify-box';
            return;
        }
        box.style.display = 'block';
        box.className = `onb-verify-box is-${type || 'info'}`;
        box.innerHTML = htmlText;
    }

    function clearFormInputs() {
        ['onb-api-key', 'onb-api-secret', 'onb-api-passphrase', 'onb-mt5-login', 'onb-mt5-password', 'onb-mt5-server', 'onb-mt5-path'].forEach((id) => {
            const el = document.getElementById(id);
            if (el) el.value = '';
        });
    }

    function renderMt5Diagnostics(diagOpt) {
        const diag = (diagOpt && typeof diagOpt === 'object')
            ? diagOpt
            : ((cachedPlatformInfo && cachedPlatformInfo.mt5_diagnostics) ||
               (cachedAuthStatus && cachedAuthStatus.mt5_diagnostics) ||
               (state.platformInfo && state.platformInfo.mt5_diagnostics) ||
               null);

        const terminalConnected = diag && diag.terminal_connected !== undefined
            ? Boolean(diag.terminal_connected)
            : Boolean(state.platformInfo && state.platformInfo.mt5_terminal_connected);

        const pkgInstalled = diag && diag.mt5_package_installed !== undefined
            ? Boolean(diag.mt5_package_installed)
            : (diag && diag.package_installed !== undefined ? Boolean(diag.package_installed) : true);

        const pkgVer = (diag && (diag.mt5_package_version || diag.package_version))
            ? String(diag.mt5_package_version || diag.package_version)
            : '5.0.6231 IPC';

        const discovered = (diag && Array.isArray(diag.discovered_terminals))
            ? diag.discovered_terminals
            : [];

        const rawCode = (diag && diag.last_error_code !== undefined && diag.last_error_code !== null && diag.last_error_code !== '')
            ? diag.last_error_code
            : -10003;

        const rawErrMsg = (diag && (diag.last_error_detail || diag.last_error_desc || diag.last_error_message || diag.last_error))
            ? String(diag.last_error_detail || diag.last_error_desc || diag.last_error_message || diag.last_error)
            : '';

        const connectedBroker = (diag && (diag.connected_server || diag.broker || diag.server)) ||
            (cachedPlatformInfo && cachedPlatformInfo.server) ||
            (state.platformInfo && state.platformInfo.server) ||
            '';
        const connectedLogin = (diag && (diag.connected_login || diag.login)) ||
            (cachedPlatformInfo && cachedPlatformInfo.login) ||
            (state.platformInfo && state.platformInfo.login) ||
            '';
        const connectedPath = (diag && diag.terminal_path) || (discovered.length > 0 ? discovered[0] : '');

        const badgeEl = document.getElementById('onb-mt5-diag-badge');
        if (badgeEl) {
            if (terminalConnected) {
                badgeEl.textContent = '🟢 MT5 IPC Đã Kết Nối';
                badgeEl.className = 'badge badge-green';
            } else {
                badgeEl.textContent = '🟡 Chế Độ MT5 Demo Engine';
                badgeEl.className = 'badge badge-yellow';
            }
        }

        const pkgEl = document.getElementById('onb-mt5-diag-pkg');
        if (pkgEl) {
            if (pkgInstalled) {
                pkgEl.innerHTML = `✅ Đã cài đặt sẵn sàng (v${UI.escapeHtml(pkgVer)})`;
                pkgEl.style.color = '#86efac';
            } else {
                pkgEl.innerHTML = '⚠️ Chưa cài thư viện Python <code>MetaTrader5</code> — Hệ thống vẫn chạy tốt MT5 Demo Engine ($10,000 USD)!';
                pkgEl.style.color = 'var(--yellow)';
            }
        }

        const termEl = document.getElementById('onb-mt5-diag-term');
        if (termEl) {
            if (terminalConnected) {
                const details = [
                    connectedBroker ? `Máy chủ: <strong>${UI.escapeHtml(connectedBroker)}</strong>` : '',
                    connectedLogin ? `Login ID: <strong>${UI.escapeHtml(connectedLogin)}</strong>` : ''
                ].filter(Boolean).join(' • ');
                termEl.innerHTML =
                    `🟢 Đã kết nối trực tiếp MetaTrader 5 Desktop IPC${details ? ` (${details})` : ''}` +
                    `${connectedPath ? ` <span style="opacity:0.78;">— <code>${UI.escapeHtml(connectedPath)}</code></span>` : ''}`;
                termEl.style.color = '#86efac';
            } else if (discovered.length > 0) {
                termEl.innerHTML =
                    `🟡 Đã phát hiện bộ cài tại <code>${UI.escapeHtml(discovered[0])}</code> nhưng chưa nối được IPC ` +
                    `(Mã lỗi: <code>${UI.escapeHtml(rawCode)}</code>${rawErrMsg ? ` — ${UI.escapeHtml(rawErrMsg)}` : ''}). ` +
                    `Hãy mở cửa sổ MT5, đăng nhập tài khoản &amp; bật nút <strong>Algo Trading</strong> sang màu xanh!`;
                termEl.style.color = '#fde68a';
            } else {
                termEl.innerHTML =
                    `🔴 Chưa phát hiện phần mềm MetaTrader 5 Desktop (terminal64.exe) trên máy ` +
                    `(Mã lỗi IPC: ${UI.escapeHtml(rawCode)} — MetaTrader 5 x64 not found)`;
                termEl.style.color = '#fca5a5';
            }
        }

        const modeEl = document.getElementById('onb-mt5-diag-mode');
        if (modeEl) {
            modeEl.textContent = '🟢 MT5 Demo Engine Tích Hợp Sẵn ($10,000 USD • Giá Vàng XAU/USD & Forex Live — Dùng được ngay 100% không cần cài MT5!)';
            modeEl.style.color = 'var(--green)';
        }
    }

    function renderOnboardingState() {
        const activePlat = normalizePlatform(cachedAuthStatus.active_platform || state.activePlatform || 'BINANCE');
        const activeEnv = String(cachedAuthStatus.active_env || (state.isTestnetEnv ? 'TESTNET' : 'MAINNET')).toUpperCase();
        const meta = PLATFORM_META[selectedPlatform] || PLATFORM_META.BINANCE;
        const tInfo = getEnvInfo('TESTNET', selectedPlatform);
        const mInfo = getEnvInfo('MAINNET', selectedPlatform);

        // 0. Sync 5 platform pills
        const pillIds = {
            BINANCE: 'onb-plat-binance',
            MT5: 'onb-plat-mt5',
            BYBIT: 'onb-plat-bybit',
            OKX: 'onb-plat-okx',
            BITGET: 'onb-plat-bitget'
        };
        Object.keys(pillIds).forEach((pKey) => {
            const pill = document.getElementById(pillIds[pKey]);
            if (pill) {
                pill.classList.toggle('active', pKey === selectedPlatform);
            }
        });

        const activeBadge = document.getElementById('onb-active-env-badge');
        if (activeBadge) {
            const envText = activeEnv === 'TESTNET'
                ? (activePlat === 'MT5' ? '🧪 MT5 DEMO' : `🧪 ${activePlat} TESTNET`)
                : (activePlat === 'MT5' ? '🏦 MT5 LIVE' : `🏦 ${activePlat} MAINNET`);
            activeBadge.textContent = `Đang chạy: ${envText}`;
            activeBadge.className = 'badge ' + (activeEnv === 'TESTNET' ? 'badge-blue' : 'badge-green');
        }

        // 1. Update 2 environment cards dynamically for MT5 vs Crypto
        const cardTestnet = document.getElementById('onb-card-testnet');
        const cardMainnet = document.getElementById('onb-card-mainnet');
        if (cardTestnet) cardTestnet.classList.toggle('active', selectedEnv === 'TESTNET');
        if (cardMainnet) cardMainnet.classList.toggle('active', selectedEnv === 'MAINNET');

        const tTitleEl = document.getElementById('onb-testnet-title');
        const mTitleEl = document.getElementById('onb-mainnet-title');
        const tDescEl = document.getElementById('onb-testnet-desc');
        const mDescEl = document.getElementById('onb-mainnet-desc');

        if (meta.isMt5) {
            if (tTitleEl) tTitleEl.textContent = '🧪 MT5 DEMO (Tài Khoản Thử Nghiệm / Giả Lập Giá Live)';
            if (mTitleEl) mTitleEl.textContent = '🏦 MT5 LIVE (Tài Khoản Thực Trên Sàn Exness / ICMarkets / FTMO...)';
            if (tDescEl) {
                tDescEl.textContent =
                    'Giao dịch Vàng (XAU/USD), Forex (EUR/USD, GBP/USD), Chỉ số (US30, NAS100) trên tài khoản MT5 Demo hoặc chế độ Giả lập Giá Live tự động.';
            }
            if (mDescEl) {
                mDescEl.textContent =
                    'Kết nối trực tiếp tới Terminal MetaTrader 5 trên Windows của bạn (Exness, ICMarkets, FTMO, MetaQuotes...). Khớp lệnh Lot thực tế.';
            }
        } else {
            if (tTitleEl) tTitleEl.textContent = `🧪 ${meta.label} TESTNET (Tiền Ảo Thử Nghiệm)`;
            if (mTitleEl) mTitleEl.textContent = `🏦 ${meta.label} MAINNET (Ví Gốc Sàn Chính - Tiền Thật)`;
            if (tDescEl) {
                tDescEl.textContent =
                    `Khớp lệnh bằng tiền thử nghiệm trên ${meta.label} Testnet/Demo + Giá Live thời gian thực. An toàn 100% để test chiến thuật & Auto Bot.`;
            }
            if (mDescEl) {
                mDescEl.textContent =
                    `Kết nối trực tiếp tài khoản ${meta.label} thật của bạn (Spot + USDT-M Futures). Mọi lệnh đặt sẽ dùng TIỀN THẬT.`;
            }
        }

        const tStatusEl = document.getElementById('onb-testnet-status');
        if (tStatusEl) {
            if (tInfo.configured) {
                tStatusEl.innerHTML = `🔒 Đã cấu hình: <strong>${UI.escapeHtml(tInfo.masked_key || 'Đã lưu')}</strong> <span style="opacity:0.8;">(${UI.escapeHtml(getSourceLabel(tInfo.source))})</span>`;
                tStatusEl.className = 'onb-env-status is-ready';
            } else {
                tStatusEl.textContent = meta.isMt5
                    ? 'ℹ️ Có thể chạy ngay chế độ MT5 Demo Sim hoặc nhập Login ID bên dưới'
                    : `⚠️ Chưa có API Key ${meta.label} Testnet — Hãy nhập khóa bên dưới`;
                tStatusEl.className = 'onb-env-status is-missing';
            }
        }

        const mStatusEl = document.getElementById('onb-mainnet-status');
        if (mStatusEl) {
            if (mInfo.configured) {
                mStatusEl.innerHTML = `🔒 Đã cấu hình: <strong>${UI.escapeHtml(mInfo.masked_key || 'Đã lưu')}</strong> <span style="opacity:0.8;">(${UI.escapeHtml(getSourceLabel(mInfo.source))})</span>`;
                mStatusEl.className = 'onb-env-status is-ready';
            } else {
                mStatusEl.textContent = meta.isMt5
                    ? '⚠️ Chưa cấu hình tài khoản MT5 Live — Nhập Login / Server hoặc gắn MT5 đang mở'
                    : `⚠️ Chưa có API Key ${meta.label} Ví Gốc — Hãy nhập khóa bên dưới`;
                mStatusEl.className = 'onb-env-status is-missing';
            }
        }

        const isSameActivePlat = selectedPlatform === activePlat;
        const btnQuickTest = document.getElementById('btn-onb-quick-testnet');
        if (btnQuickTest) {
            const canQuickTest = tInfo.configured || meta.isMt5;
            btnQuickTest.disabled = !canQuickTest || isBusy;
            btnQuickTest.textContent = isSameActivePlat && activeEnv === 'TESTNET' && canQuickTest
                ? (meta.isMt5 ? '✓ Đang Dùng MT5 Demo Này' : `✓ Đang Dùng ${meta.label} Testnet`)
                : (meta.isMt5 ? '⚡ Kích Hoạt Ngay MT5 Demo' : `⚡ Dùng Ngay ${meta.label} Testnet`);
        }

        const btnQuickMain = document.getElementById('btn-onb-quick-mainnet');
        if (btnQuickMain) {
            btnQuickMain.disabled = !mInfo.configured || isBusy;
            btnQuickMain.textContent = isSameActivePlat && activeEnv === 'MAINNET' && mInfo.configured
                ? (meta.isMt5 ? '✓ Đang Dùng MT5 Live Này' : `✓ Đang Dùng ${meta.label} Ví Gốc`)
                : (meta.isMt5 ? '⚡ Dùng Ngay MT5 Live Đã Lưu' : `⚡ Dùng Ngay ${meta.label} Ví Gốc`);
        }

        // 2. Toggle Form Fields between Crypto vs MT5 vs OKX/Bitget Passphrase
        const cryptoFieldsEl = document.getElementById('onb-crypto-fields');
        const mt5GuideBoxEl = document.getElementById('onb-mt5-guide-box');
        const mt5FieldsEl = document.getElementById('onb-mt5-fields');
        const passRowEl = document.getElementById('onb-passphrase-row');
        if (cryptoFieldsEl) cryptoFieldsEl.style.display = meta.isMt5 ? 'none' : 'grid';
        if (mt5GuideBoxEl) mt5GuideBoxEl.style.display = meta.isMt5 ? 'block' : 'none';
        if (mt5FieldsEl) mt5FieldsEl.style.display = meta.isMt5 ? 'grid' : 'none';
        if (passRowEl) passRowEl.style.display = (!meta.isMt5 && meta.needsPassphrase) ? 'flex' : 'none';
        if (meta.isMt5) {
            renderMt5Diagnostics();
        }

        const keyInput = document.getElementById('onb-api-key');
        const secInput = document.getElementById('onb-api-secret');
        if (keyInput) keyInput.placeholder = `Dán ${meta.label} API Key mới vào đây nếu muốn thiết lập hoặc thay đổi...`;
        if (secInput) secInput.placeholder = `Dán ${meta.label} Secret Key mới vào đây...`;

        const curInfo = getEnvInfo(selectedEnv, selectedPlatform);
        const formTitle = document.getElementById('onb-form-title');
        if (formTitle) {
            if (meta.isMt5) {
                formTitle.innerHTML = selectedEnv === 'TESTNET'
                    ? '📈 Thiết Lập Kết Nối: <span style="color:#38bdf8;">🧪 METATRADER 5 DEMO (Forex / Vàng XAUUSD)</span>'
                    : '📈 Thiết Lập Kết Nối: <span style="color:var(--green);">🏦 METATRADER 5 LIVE (Tài Khoản Thực Broker)</span>';
            } else {
                formTitle.innerHTML = selectedEnv === 'TESTNET'
                    ? `🔑 Thiết Lập Khóa API Cho: <span style="color:#38bdf8;">🧪 ${UI.escapeHtml(meta.label)} TESTNET (Tiền Ảo Thử Nghiệm)</span>`
                    : `🔑 Thiết Lập Khóa API Cho: <span style="color:var(--green);">🏦 ${UI.escapeHtml(meta.label)} MAINNET (Ví Gốc Sàn Chính - Tiền Thật)</span>`;
            }
        }

        const savedBanner = document.getElementById('onb-saved-key-banner');
        if (savedBanner) {
            if (meta.isMt5) {
                if (curInfo.configured) {
                    savedBanner.className = 'onb-saved-banner is-configured';
                    savedBanner.innerHTML =
                        `✅ Trạng thái <strong>MT5 ${selectedEnv === 'TESTNET' ? 'DEMO' : 'LIVE'}</strong>: <code>${UI.escapeHtml(curInfo.masked_key || 'Sẵn sàng')}</code> (${UI.escapeHtml(getSourceLabel(curInfo.source))}). ` +
                        `Bạn có thể bấm <strong>🚀 Lưu &amp; Bắt Đầu Giao Dịch</strong> ngay để vào chế độ MetaTrader 5 (tự gắn vào cửa sổ MT5 đang mở hoặc chạy Demo Sim), hoặc nhập Login ID / Mật khẩu / Server bên dưới.`;
                } else {
                    savedBanner.className = 'onb-saved-banner is-empty';
                    savedBanner.innerHTML =
                        `ℹ️ Nhập <strong>Số tài khoản MT5 (Login ID)</strong>, <strong>Mật khẩu</strong> và <strong>Máy chủ Broker</strong> bên dưới (hoặc để trống Login ID để tự động gắn vào cửa sổ MetaTrader 5 đang mở trên máy tính).`;
                }
            } else if (curInfo.configured) {
                savedBanner.className = 'onb-saved-banner is-configured';
                savedBanner.innerHTML =
                    `✅ Đã có khóa API đang lưu sẵn cho <strong>${UI.escapeHtml(meta.label)} ${selectedEnv}</strong> (<code>${UI.escapeHtml(curInfo.masked_key)}</code> • ${UI.escapeHtml(getSourceLabel(curInfo.source))}). ` +
                    `Bạn có thể bấm <strong>🚀 Lưu &amp; Bắt Đầu Giao Dịch</strong> bên dưới để dùng luôn, hoặc dán khóa API mới nếu muốn đổi tài khoản.`;
            } else {
                savedBanner.className = 'onb-saved-banner is-empty';
                savedBanner.innerHTML =
                    `ℹ️ Sàn <strong>${UI.escapeHtml(meta.label)} (${selectedEnv})</strong> chưa có khóa API. Vui lòng dán <strong>API Key</strong> và <strong>Secret Key</strong>${meta.needsPassphrase ? ' (cùng <strong>API Passphrase</strong>)' : ''} vào ô bên dưới rồi bấm <strong>🔌 Kiểm Tra Kết Nối</strong> hoặc <strong>🚀 Lưu &amp; Bắt Đầu</strong>.`;
            }
        }

        const clearBtn = document.getElementById('btn-onb-clear-vault');
        if (clearBtn) {
            clearBtn.style.display = curInfo.source === 'vault' ? 'inline-flex' : 'none';
            clearBtn.disabled = isBusy;
        }

        const startupCb = document.getElementById('onb-show-startup');
        if (startupCb) {
            startupCb.checked = cachedAuthStatus.show_onboarding_on_startup !== false;
        }

        const saveStartBtn = document.getElementById('btn-onb-save-start');
        if (saveStartBtn && !isBusy) {
            if (meta.isMt5) {
                saveStartBtn.textContent = selectedEnv === 'TESTNET'
                    ? '🚀 Lưu & Bắt Đầu Trên MT5 DEMO'
                    : '🚀 Lưu & Bắt Đầu Trên MT5 LIVE';
            } else {
                saveStartBtn.textContent = selectedEnv === 'TESTNET'
                    ? `🚀 Lưu & Bắt Đầu Trên ${meta.label} TESTNET`
                    : `🚀 Lưu & Bắt Đầu Trên ${meta.label} MAINNET`;
            }
        }
    }

    function selectOnboardingPlatform(platName) {
        selectedPlatform = normalizePlatform(platName);
        clearFormInputs();
        setVerifyBanner('', '');
        renderOnboardingState();
    }

    function selectOnboardingEnv(envName) {
        const clean = String(envName || 'TESTNET').toUpperCase() === 'MAINNET' ? 'MAINNET' : 'TESTNET';
        selectedEnv = clean;
        clearFormInputs();
        setVerifyBanner('', '');
        renderOnboardingState();
    }

    function toggleOnboardingSecret() {
        const secInput = document.getElementById('onb-api-secret');
        const toggleBtn = document.getElementById('btn-onb-toggle-secret');
        if (!secInput) return;
        const isHidden = secInput.type === 'password';
        secInput.type = isHidden ? 'text' : 'password';
        if (toggleBtn) {
            toggleBtn.textContent = isHidden ? '🙈 Ẩn' : '👁️ Hiện';
        }
    }

    function toggleOnboardingMt5Password() {
        const pwdInput = document.getElementById('onb-mt5-password');
        const toggleBtn = document.getElementById('btn-onb-toggle-mt5-pwd');
        if (!pwdInput) return;
        const isHidden = pwdInput.type === 'password';
        pwdInput.type = isHidden ? 'text' : 'password';
        if (toggleBtn) {
            toggleBtn.textContent = isHidden ? '🙈 Ẩn' : '👁️ Hiện';
        }
    }

    async function postAuthAction(payload) {
        return UI.apiAction('/api/action', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
    }

    function buildPlatformAuthPayload(cmdName) {
        const meta = PLATFORM_META[selectedPlatform] || PLATFORM_META.BINANCE;
        if (meta.isMt5) {
            const loginEl = document.getElementById('onb-mt5-login');
            const pwdEl = document.getElementById('onb-mt5-password');
            const srvEl = document.getElementById('onb-mt5-server');
            const pathEl = document.getElementById('onb-mt5-path');
            const login = loginEl ? String(loginEl.value || '').trim() : '';
            const password = pwdEl ? String(pwdEl.value || '').trim() : '';
            const server = srvEl ? String(srvEl.value || '').trim() : '';
            const terminalPath = pathEl ? String(pathEl.value || '').trim() : '';
            return {
                ok: true,
                payload: {
                    cmd: cmdName,
                    platform: 'MT5',
                    env: selectedEnv,
                    login,
                    password,
                    server,
                    terminal_path: terminalPath,
                    auto_attach: login ? '0' : '1'
                }
            };
        }

        const keyInput = document.getElementById('onb-api-key');
        const secInput = document.getElementById('onb-api-secret');
        const passInput = document.getElementById('onb-api-passphrase');
        const rawKey = keyInput ? String(keyInput.value || '').trim() : '';
        const rawSec = secInput ? String(secInput.value || '').trim() : '';
        const rawPass = passInput ? String(passInput.value || '').trim() : '';
        const curInfo = getEnvInfo(selectedEnv, selectedPlatform);

        if ((rawKey && !rawSec) || (!rawKey && rawSec)) {
            return {
                ok: false,
                errorHtml: '⚠️ Vui lòng nhập đầy đủ cả <strong>API Key</strong> và <strong>Secret Key</strong> (hoặc để trống cả 2 ô để dùng khóa đã lưu sẵn).'
            };
        }
        if (!rawKey && !rawSec && !curInfo.configured) {
            return {
                ok: false,
                errorHtml: `⚠️ Sàn <strong>${UI.escapeHtml(meta.label)} (${selectedEnv})</strong> chưa có khóa lưu sẵn. Vui lòng dán API Key và Secret Key vào ô bên trên!`
            };
        }

        return {
            ok: true,
            payload: {
                cmd: cmdName,
                platform: selectedPlatform,
                env: selectedEnv,
                api_key: rawKey,
                api_secret: rawSec,
                passphrase: rawPass
            }
        };
    }

    function absorbDiagnosticsFromResponse(data) {
        if (!data || typeof data !== 'object') return null;
        if (data.platform_info && typeof data.platform_info === 'object') {
            cachedPlatformInfo = Object.assign({}, cachedPlatformInfo || {}, data.platform_info);
        }
        const diag = data.mt5_diagnostics ||
            (data.platform_info && data.platform_info.mt5_diagnostics) ||
            (data.auth_status && data.auth_status.mt5_diagnostics) ||
            null;
        if (diag && typeof diag === 'object') {
            cachedAuthStatus.mt5_diagnostics = diag;
            cachedPlatformInfo = Object.assign({}, cachedPlatformInfo || {}, { mt5_diagnostics: diag });
        }
        return diag;
    }

    async function refreshAuthStatusLive() {
        const seq = ++authStatusFetchSeq;
        const data = await UI.apiAction('/api/action?cmd=auth_status');
        if (seq !== authStatusFetchSeq || !data || typeof data !== 'object') return;
        const statusObj = data.auth_status && typeof data.auth_status === 'object'
            ? data.auth_status
            : (data.platforms || data.testnet || data.mainnet ? data : null);
        if (statusObj) {
            cachedAuthStatus = Object.assign({}, cachedAuthStatus, statusObj);
        }
        const diag = absorbDiagnosticsFromResponse(data);
        if (modalOpen) {
            renderOnboardingState();
            if (selectedPlatform === 'MT5' || diag) {
                renderMt5Diagnostics(diag);
            }
        }
    }

    async function verifyOnboardingApi() {
        if (isBusy) return;
        const meta = PLATFORM_META[selectedPlatform] || PLATFORM_META.BINANCE;
        const built = buildPlatformAuthPayload('auth_verify');
        if (!built.ok) {
            setVerifyBanner('error', built.errorHtml);
            return;
        }

        isBusy = true;
        const verifyBtn = document.getElementById('btn-onb-verify');
        if (verifyBtn) {
            verifyBtn.disabled = true;
            verifyBtn.textContent = `⏳ Đang kiểm tra kết nối ${meta.label}...`;
        }
        setVerifyBanner('info', `⏳ Đang kết nối thử tới <strong>${UI.escapeHtml(meta.label)} (${selectedEnv})</strong> và kiểm tra quyền đọc số dư...`);

        try {
            const data = await postAuthAction(built.payload);
            const diag = absorbDiagnosticsFromResponse(data);
            if (diag || meta.isMt5) {
                renderMt5Diagnostics(diag);
            }

            if (!data.ok) {
                setVerifyBanner('error', `❌ <strong>Kết nối thất bại:</strong> ${UI.escapeHtml(data.message || 'Thông tin xác thực không hợp lệ hoặc không có quyền truy cập.')}`);
                UI.showToast(data.message || 'Kiểm tra kết nối thất bại!', 'error');
                return;
            }

            const quote = meta.quote || 'USDT';
            const usdtFree = data.usdt_free !== undefined ? UI.formatUsdt(data.usdt_free) : '--';
            const usdtTotal = data.usdt_total !== undefined ? UI.formatUsdt(data.usdt_total) : usdtFree;
            const assetsCount = data.assets_count !== undefined ? data.assets_count : '--';
            setVerifyBanner(
                'success',
                `✅ <strong>${UI.escapeHtml(data.message || `Kết nối ${meta.label} ${selectedEnv} thành công!`)}</strong><br>` +
                `<span style="font-size:11.5px; color:#d1fae5;">Số dư khả dụng: <strong>${usdtFree} ${quote}</strong> • Tổng vốn: <strong>${usdtTotal} ${quote}</strong> • Tài sản/Cặp khả dụng: <strong>${UI.escapeHtml(assetsCount)}</strong></span>`
            );
            UI.showToast(data.message || `Kết nối ${meta.label} ${selectedEnv} thành công!`, 'success');
        } finally {
            isBusy = false;
            if (verifyBtn) {
                verifyBtn.disabled = false;
                verifyBtn.textContent = '🔌 Kiểm Tra Kết Nối & Số Dư Thử';
            }
            renderOnboardingState();
        }
    }

    async function saveAndStartOnboarding() {
        if (isBusy) return;
        const meta = PLATFORM_META[selectedPlatform] || PLATFORM_META.BINANCE;
        const startupCb = document.getElementById('onb-show-startup');
        const showOnStartup = startupCb ? (startupCb.checked ? '1' : '0') : '1';

        const built = buildPlatformAuthPayload('auth_save');
        if (!built.ok) {
            setVerifyBanner('error', built.errorHtml);
            UI.showToast('Vui lòng nhập đầy đủ thông tin kết nối!', 'warning');
            return;
        }
        built.payload.activate = '1';
        built.payload.show_onboarding = showOnStartup;

        isBusy = true;
        const saveBtn = document.getElementById('btn-onb-save-start');
        if (saveBtn) {
            saveBtn.disabled = true;
            saveBtn.textContent = '⏳ Đang xác thực & đồng bộ sàn...';
        }
        setVerifyBanner('info', `⏳ Đang lưu bảo mật & kích hoạt sàn <strong>${UI.escapeHtml(meta.label)} (${selectedEnv})</strong>...`);

        try {
            const data = await postAuthAction(built.payload);
            const diag = absorbDiagnosticsFromResponse(data);
            if (diag || meta.isMt5) {
                renderMt5Diagnostics(diag);
            }

            if (!data.ok) {
                setVerifyBanner('error', `❌ <strong>Không thể kích hoạt:</strong> ${UI.escapeHtml(data.message || 'Thông tin kết nối không hợp lệ.')}`);
                UI.showToast(data.message || 'Không thể lưu & kích hoạt kết nối!', 'error');
                return;
            }

            if (data.auth_status && typeof data.auth_status === 'object') {
                cachedAuthStatus = Object.assign({}, cachedAuthStatus, data.auth_status);
            }

            let fallbackMsg = data.auto_fallback_to_demo ? data.message : '';
            const returnedPlat = String(data.platform || '').trim().toUpperCase();
            if (selectedPlatform !== state.activePlatform && returnedPlat !== selectedPlatform) {
                const swRes = await UI.apiAction(`/api/action?cmd=switch_platform&platform=${encodeURIComponent(selectedPlatform)}&env=${encodeURIComponent(selectedEnv)}`);
                const swDiag = absorbDiagnosticsFromResponse(swRes);
                if (swDiag) renderMt5Diagnostics(swDiag);
                if (swRes && swRes.auto_fallback_to_demo && swRes.message) {
                    fallbackMsg = swRes.message;
                }
            } else {
                state.activePlatform = selectedPlatform;
            }

            clearFormInputs();

            try {
                global.sessionStorage.setItem(SESSION_ONBOARDING_KEY, '1');
            } catch (_e) {}

            if (fallbackMsg) {
                UI.showToast(fallbackMsg, 'warning', 7500);
            } else {
                UI.showToast(data.message || `Đã kích hoạt sàn ${meta.label} (${selectedEnv}) thành công!`, 'success');
            }
            closeOnboardingModal();
            if (typeof callbacks.fetchStatus === 'function') {
                await callbacks.fetchStatus(true);
            }
        } finally {
            isBusy = false;
            if (saveBtn) saveBtn.disabled = false;
            renderOnboardingState();
        }
    }

    async function quickActivateSavedEnv(envName, evt) {
        if (evt && typeof evt.stopPropagation === 'function') {
            evt.stopPropagation();
        }
        if (isBusy) return;
        const targetEnv = String(envName || 'TESTNET').toUpperCase() === 'MAINNET' ? 'MAINNET' : 'TESTNET';
        const meta = PLATFORM_META[selectedPlatform] || PLATFORM_META.BINANCE;
        const info = getEnvInfo(targetEnv, selectedPlatform);
        if (!info.configured && !(meta.isMt5 && targetEnv === 'TESTNET')) {
            selectOnboardingEnv(targetEnv);
            UI.showToast(`Sàn ${meta.label} (${targetEnv}) chưa có khóa lưu sẵn. Vui lòng nhập thông tin bên dưới!`, 'warning');
            return;
        }

        selectedEnv = targetEnv;
        clearFormInputs();
        renderOnboardingState();
        await saveAndStartOnboarding();
    }

    async function clearOnboardingVaultKey() {
        if (isBusy) return;
        const curInfo = getEnvInfo(selectedEnv, selectedPlatform);
        if (curInfo.source !== 'vault') {
            UI.showToast('Không có khóa lưu riêng trong kho App để xóa.', 'info');
            return;
        }

        isBusy = true;
        const clearBtn = document.getElementById('btn-onb-clear-vault');
        if (clearBtn) clearBtn.disabled = true;

        try {
            const data = await postAuthAction({
                cmd: 'auth_clear',
                platform: selectedPlatform,
                env: selectedEnv
            });
            if (!data.ok) {
                UI.showToast(data.message || 'Không thể xóa khóa khỏi kho App!', 'error');
                return;
            }
            if (data.auth_status && typeof data.auth_status === 'object') {
                cachedAuthStatus = Object.assign({}, cachedAuthStatus, data.auth_status);
            }
            setVerifyBanner('info', `🗑️ ${UI.escapeHtml(data.message || `Đã xóa khóa ${selectedPlatform} ${selectedEnv} khỏi kho bảo mật App.`)}`);
            UI.showToast(data.message || `Đã xóa khóa ${selectedPlatform} ${selectedEnv} trong kho App.`, 'success');
        } finally {
            isBusy = false;
            if (clearBtn) clearBtn.disabled = false;
            renderOnboardingState();
        }
    }

    async function onOnboardingStartupToggle() {
        const startupCb = document.getElementById('onb-show-startup');
        if (!startupCb) return;
        const showVal = startupCb.checked ? '1' : '0';
        cachedAuthStatus.show_onboarding_on_startup = startupCb.checked;
        await postAuthAction({
            cmd: 'auth_pref',
            show_onboarding: showVal
        });
    }

    function openOnboardingModal(preferredEnv, preferredPlatform, initialBannerMsg, initialBannerType) {
        if (global.MenuBar && typeof global.MenuBar.closeAll === 'function') {
            global.MenuBar.closeAll();
        }
        if (global.TradeModals && typeof global.TradeModals.isAnyModalOpen === 'function' && global.TradeModals.isAnyModalOpen()) {
            global.TradeModals.closeAnyOpenModal();
        }

        const modal = document.getElementById('onboarding-modal');
        if (!modal) return;

        if (preferredPlatform) {
            selectedPlatform = normalizePlatform(preferredPlatform);
        } else {
            selectedPlatform = normalizePlatform(cachedAuthStatus.active_platform || state.activePlatform || 'BINANCE');
        }

        if (preferredEnv === 'TESTNET' || preferredEnv === 'MAINNET') {
            selectedEnv = preferredEnv;
        } else {
            selectedEnv = String(cachedAuthStatus.active_env || (state.isTestnetEnv ? 'TESTNET' : 'MAINNET')).toUpperCase();
        }

        clearFormInputs();
        const secInput = document.getElementById('onb-api-secret');
        if (secInput) secInput.type = 'password';
        const toggleBtn = document.getElementById('btn-onb-toggle-secret');
        if (toggleBtn) toggleBtn.textContent = '👁️ Hiện';
        const mt5PwdInput = document.getElementById('onb-mt5-password');
        if (mt5PwdInput) mt5PwdInput.type = 'password';
        const mt5ToggleBtn = document.getElementById('btn-onb-toggle-mt5-pwd');
        if (mt5ToggleBtn) mt5ToggleBtn.textContent = '👁️ Hiện';

        if (initialBannerMsg) {
            const bType = initialBannerType || 'error';
            const prefix = bType === 'error' ? '⚠️ <strong>Thông báo kết nối:</strong> ' : '';
            setVerifyBanner(bType, `${prefix}${initialBannerMsg}`);
        } else {
            setVerifyBanner('', '');
        }
        renderOnboardingState();

        modal.style.display = 'flex';
        modal.setAttribute('aria-hidden', 'false');
        modalOpen = true;
        syncBodyModalClass();

        refreshAuthStatusLive();
    }

    function closeOnboardingModal() {
        const modal = document.getElementById('onboarding-modal');
        if (modal) {
            modal.style.display = 'none';
            modal.setAttribute('aria-hidden', 'true');
        }
        modalOpen = false;
        syncBodyModalClass();
    }

    function syncAuthStatus(authStatus, platformInfoOpt) {
        if (platformInfoOpt && typeof platformInfoOpt === 'object') {
            cachedPlatformInfo = Object.assign({}, cachedPlatformInfo || {}, platformInfoOpt);
        }
        if (!authStatus || typeof authStatus !== 'object') return;
        cachedAuthStatus = Object.assign({}, cachedAuthStatus, authStatus);
        if (authStatus.mt5_diagnostics && typeof authStatus.mt5_diagnostics === 'object') {
            cachedPlatformInfo = Object.assign({}, cachedPlatformInfo || {}, { mt5_diagnostics: authStatus.mt5_diagnostics });
        }
        if (modalOpen) {
            renderOnboardingState();
        }

        if (!hasEvaluatedAutoOpen) {
            hasEvaluatedAutoOpen = true;
            const tConf = Boolean(cachedAuthStatus.testnet && cachedAuthStatus.testnet.configured);
            const mConf = Boolean(cachedAuthStatus.mainnet && cachedAuthStatus.mainnet.configured);
            const neitherConfigured = !tConf && !mConf;
            let alreadyShownInSession = false;
            try {
                alreadyShownInSession = global.sessionStorage.getItem(SESSION_ONBOARDING_KEY) === '1';
            } catch (_e) {}

            const shouldAutoOpen = neitherConfigured || (
                !alreadyShownInSession &&
                isDesktopLaunchUrl() &&
                cachedAuthStatus.show_onboarding_on_startup !== false
            );

            if (shouldAutoOpen) {
                try {
                    global.sessionStorage.setItem(SESSION_ONBOARDING_KEY, '1');
                } catch (_e) {}
                openOnboardingModal();
            }
        }
    }

    function isOpen() {
        return Boolean(modalOpen);
    }

    function init(cbs) {
        if (cbs && typeof cbs === 'object') {
            callbacks = Object.assign({}, callbacks, cbs);
        }
        const modal = document.getElementById('onboarding-modal');
        if (modal && modal.dataset.bound !== '1') {
            modal.dataset.bound = '1';
            modal.addEventListener('click', (e) => {
                if (e.target === modal) closeOnboardingModal();
            });
        }
    }

    global.OnboardingModal = {
        init,
        openOnboardingModal,
        closeOnboardingModal,
        selectOnboardingPlatform,
        selectOnboardingEnv,
        toggleOnboardingSecret,
        toggleOnboardingMt5Password,
        verifyOnboardingApi,
        saveAndStartOnboarding,
        quickActivateSavedEnv,
        clearOnboardingVaultKey,
        onOnboardingStartupToggle,
        renderMt5Diagnostics,
        syncAuthStatus,
        isOpen
    };

    Object.assign(global, {
        openOnboardingModal,
        closeOnboardingModal,
        selectOnboardingPlatform,
        selectOnboardingEnv,
        toggleOnboardingSecret,
        toggleOnboardingMt5Password,
        verifyOnboardingApi,
        saveAndStartOnboarding,
        quickActivateSavedEnv,
        clearOnboardingVaultKey,
        onOnboardingStartupToggle
    });
})(window);
