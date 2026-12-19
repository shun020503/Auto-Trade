/**
 * UIHelpers - Shared formatting, HTML escaping, stacked toast notifications,
 * in-page confirmation modal, and safe API action wrapper for Binance Quant Terminal.
 */
(function (global) {
    'use strict';

    const HTML_ESCAPE_MAP = {
        '&': '&amp;',
        '<': '&lt;',
        '>': '&gt;',
        '"': '&quot;',
        "'": '&#39;'
    };

    function escapeHtml(value) {
        if (value === undefined || value === null) return '';
        return String(value).replace(/[&<>"']/g, (ch) => HTML_ESCAPE_MAP[ch]);
    }

    function toNum(value, fallback) {
        if (value === undefined || value === null || value === '') return fallback;
        const n = Number(value);
        return Number.isFinite(n) ? n : fallback;
    }

    function clamp(val, min, max) {
        const n = Number(val);
        if (!Number.isFinite(n)) return min;
        return Math.min(max, Math.max(min, n));
    }

    function formatSmartPrice(p) {
        if (p === undefined || p === null || p === '' || isNaN(p)) return '--';
        const num = Number(p);
        if (!Number.isFinite(num)) return '--';
        if (num === 0) return '0.00';
        const abs = Math.abs(num);
        if (abs >= 1000) {
            return num.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
        }
        if (abs >= 100) return num.toFixed(2);
        if (abs >= 1) return num.toFixed(4);
        if (abs >= 0.01) return num.toFixed(5);
        return num.toFixed(7);
    }

    function formatRawPrice(p) {
        if (p === undefined || p === null || p === '' || isNaN(p)) return '--';
        const num = Number(p);
        if (!Number.isFinite(num)) return '--';
        const abs = Math.abs(num);
        if (abs >= 100) return num.toFixed(2);
        if (abs >= 1) return num.toFixed(4);
        if (abs >= 0.01) return num.toFixed(5);
        return num.toFixed(7);
    }

    function formatCompactUsdt(val) {
        const num = Number(val || 0);
        if (!Number.isFinite(num)) return '0.00';
        const abs = Math.abs(num);
        if (abs >= 1e9) return (num / 1e9).toFixed(2) + 'B';
        if (abs >= 1e6) return (num / 1e6).toFixed(2) + 'M';
        if (abs >= 1e3) return (num / 1e3).toFixed(1) + 'K';
        return num.toFixed(2);
    }

    function formatUsdt(val, signed) {
        const num = Number(val);
        if (!Number.isFinite(num)) return '--';
        const isNeg = num < 0;
        const absFormatted = Math.abs(num).toLocaleString('en-US', {
            minimumFractionDigits: 2,
            maximumFractionDigits: 2
        });
        if (signed) {
            if (num > 0) return `+${absFormatted}`;
            if (isNeg) return `-${absFormatted}`;
            return absFormatted;
        }
        return (isNeg ? '-' : '') + absFormatted;
    }

    function formatTradeTimeRange(entryTime, closeTime) {
        const rawEntry = String(entryTime || '').trim();
        const rawClose = String(closeTime || '').trim();
        if (!rawClose && !rawEntry) return '--';

        const parseParts = (s) => {
            const parts = s.split(' ');
            if (parts.length >= 2) {
                const datePart = parts[0].length >= 10 ? parts[0].slice(5) : parts[0]; // MM-DD
                const timePart = parts[1].slice(0, 8);
                return { date: datePart, time: timePart, full: `${datePart} ${timePart}` };
            }
            return { date: '', time: s, full: s };
        };

        const c = parseParts(rawClose || '--');
        if (!rawEntry) return c.full;
        const e = parseParts(rawEntry);
        if (e.date && c.date && e.date === c.date) {
            return `${e.date} ${e.time} -> ${c.time}`;
        }
        return `${e.full} -> ${c.full}`;
    }

    // =========================================================================
    // Stacked Toast Notification System (no timer collisions, severity styles)
    // =========================================================================
    const MAX_TOASTS = 4;

    function inferToastType(msg, explicitType) {
        if (explicitType) return explicitType;
        const text = String(msg || '').toLowerCase();
        if (
            text.includes('lỗi') ||
            text.includes('không kết nối được') ||
            text.includes('quá thời gian') ||
            text.includes('không hợp lệ') ||
            text.includes('không hỗ trợ') ||
            text.includes('không thể') ||
            text.includes('vượt quá') ||
            text.includes('nhỏ hơn mức tối thiểu') ||
            text.includes('phải lớn hơn') ||
            text.includes('phải nhỏ hơn') ||
            text.includes('không khớp') ||
            text.includes('đang có vị thế mở') ||
            text.includes('thất bại')
        ) {
            return 'error';
        }
        if (
            text.includes('thành công') ||
            text.includes('đã mở') ||
            text.includes('đã đóng') ||
            text.includes('đã nạp kế hoạch') ||
            text.includes('đã chuyển sang') ||
            text.includes('đã đồng bộ') ||
            text.includes('đã phân tích') ||
            text.includes('đã dời stop-loss') ||
            text.includes('đã cân bằng')
        ) {
            return 'success';
        }
        if (text.includes('cảnh báo') || text.includes('chú ý') || text.includes('⏳')) {
            return 'warning';
        }
        return 'info';
    }

    function showToast(msg, explicitType, customDurationMs) {
        if (!msg) return;
        let container = document.getElementById('toast-container');
        if (!container) {
            container = document.createElement('div');
            container.id = 'toast-container';
            container.className = 'toast-container';
            container.setAttribute('aria-live', 'polite');
            document.body.appendChild(container);
        }

        const type = inferToastType(msg, explicitType);
        const duration = customDurationMs || (type === 'error' ? 7500 : (type === 'warning' ? 5500 : 4800));
        const icons = {
            success: '✅',
            error: '❌',
            warning: '⚠️',
            info: 'ℹ️'
        };

        while (container.children.length >= MAX_TOASTS) {
            container.removeChild(container.firstElementChild);
        }

        const item = document.createElement('div');
        item.className = `toast-item toast-${type}`;
        item.setAttribute('role', type === 'error' ? 'alert' : 'status');

        const iconSpan = document.createElement('span');
        iconSpan.className = 'toast-icon';
        iconSpan.textContent = icons[type] || 'ℹ️';

        const bodySpan = document.createElement('span');
        bodySpan.className = 'toast-msg';
        bodySpan.textContent = String(msg);

        const closeBtn = document.createElement('button');
        closeBtn.type = 'button';
        closeBtn.className = 'toast-close';
        closeBtn.setAttribute('aria-label', 'Đóng thông báo');
        closeBtn.textContent = '×';

        item.appendChild(iconSpan);
        item.appendChild(bodySpan);
        item.appendChild(closeBtn);
        container.appendChild(item);

        let timerId = null;
        let removed = false;

        const dismiss = () => {
            if (removed) return;
            removed = true;
            if (timerId) {
                clearTimeout(timerId);
                timerId = null;
            }
            item.classList.add('toast-leaving');
            setTimeout(() => {
                if (item.parentNode) item.parentNode.removeChild(item);
            }, 180);
        };

        const startTimer = (ms) => {
            if (timerId) clearTimeout(timerId);
            timerId = setTimeout(dismiss, ms);
        };

        closeBtn.addEventListener('click', dismiss);
        item.addEventListener('mouseenter', () => {
            if (timerId) {
                clearTimeout(timerId);
                timerId = null;
            }
        });
        item.addEventListener('mouseleave', () => {
            if (!removed) startTimer(2500);
        });

        startTimer(duration);
    }

    // =========================================================================
    // Custom In-Page Confirmation Modal (Promise<boolean>)
    // =========================================================================
    let activeModalResolver = null;

    function closeConfirmModal(result) {
        const backdrop = document.getElementById('confirm-modal');
        if (backdrop) {
            backdrop.style.display = 'none';
            backdrop.setAttribute('aria-hidden', 'true');
        }
        if (document.body && document.body.classList) {
            document.body.classList.remove('confirm-modal-open');
        }
        const resolver = activeModalResolver;
        activeModalResolver = null;
        if (typeof resolver === 'function') {
            resolver(Boolean(result));
        }
    }

    function ensureConfirmModalBound() {
        const backdrop = document.getElementById('confirm-modal');
        if (!backdrop || backdrop.dataset.bound === '1') return;
        backdrop.dataset.bound = '1';

        const okBtn = document.getElementById('confirm-modal-ok');
        const cancelBtn = document.getElementById('confirm-modal-cancel');
        const closeX = document.getElementById('confirm-modal-x');

        if (okBtn) okBtn.addEventListener('click', () => closeConfirmModal(true));
        if (cancelBtn) cancelBtn.addEventListener('click', () => closeConfirmModal(false));
        if (closeX) closeX.addEventListener('click', () => closeConfirmModal(false));

        backdrop.addEventListener('click', (e) => {
            if (e.target === backdrop) closeConfirmModal(false);
        });

        document.addEventListener('keydown', (e) => {
            if (e.key === 'Escape' && activeModalResolver) {
                e.preventDefault();
                e.stopImmediatePropagation();
                closeConfirmModal(false);
            }
        });
    }

    function isConfirmModalOpen() {
        return Boolean(activeModalResolver);
    }

    function confirmAction(options) {
        const opts = options || {};
        const backdrop = document.getElementById('confirm-modal');
        if (!backdrop) {
            return Promise.resolve(global.confirm(opts.message || 'Xác nhận thao tác?'));
        }
        ensureConfirmModalBound();

        if (activeModalResolver) {
            closeConfirmModal(false);
        }

        const dialog = backdrop.querySelector('.modal-dialog');
        const titleEl = document.getElementById('confirm-modal-title');
        const msgEl = document.getElementById('confirm-modal-msg');
        const detailsEl = document.getElementById('confirm-modal-details');
        const okBtn = document.getElementById('confirm-modal-ok');
        const cancelBtn = document.getElementById('confirm-modal-cancel');

        if (dialog) dialog.classList.toggle('modal-danger', Boolean(opts.danger));
        if (titleEl) titleEl.textContent = opts.title || 'Xác nhận thao tác';
        if (msgEl) msgEl.textContent = opts.message || '';

        if (detailsEl) {
            if (opts.details) {
                detailsEl.textContent = opts.details;
                detailsEl.style.display = 'block';
            } else {
                detailsEl.textContent = '';
                detailsEl.style.display = 'none';
            }
        }

        if (okBtn) {
            okBtn.textContent = opts.confirmText || 'Xác nhận';
            okBtn.className = opts.danger ? 'btn-short' : 'btn-primary';
        }
        if (cancelBtn) {
            cancelBtn.textContent = opts.cancelText || 'Hủy bỏ';
        }

        backdrop.style.display = 'flex';
        backdrop.setAttribute('aria-hidden', 'false');
        if (document.body && document.body.classList) {
            document.body.classList.add('confirm-modal-open');
        }

        // Focus cancel button by default on dangerous actions to prevent accidental Enter confirmation
        requestAnimationFrame(() => {
            if (opts.danger && cancelBtn) {
                cancelBtn.focus();
            } else if (okBtn) {
                okBtn.focus();
            }
        });

        return new Promise((resolve) => {
            activeModalResolver = resolve;
        });
    }

    // =========================================================================
    // Safe Fetch Wrapper for /api/action & JSON endpoints
    // (22s AbortController timeout + 1 automatic retry after 700ms on transient network error)
    // =========================================================================
    const API_ACTION_TIMEOUT_MS = 22000;
    const API_ACTION_RETRY_DELAY_MS = 700;
    const LOCAL_SERVER_OFFLINE_MSG =
        'Không kết nối được Máy chủ Quant cục bộ (127.0.0.1:8080 — tiến trình nền Python đang tự khởi động lại hoặc đã tắt). ' +
        'Vui lòng đợi 2–3 giây rồi bấm lại, hoặc mở lại từ biểu tượng Binance Quant Terminal!';

    function sleepMs(ms) {
        return new Promise((resolve) => setTimeout(resolve, ms));
    }

    function isTransientFetchError(err, timedOutByWrapper) {
        if (timedOutByWrapper) return false;
        if (!err) return true;
        if (err.name === 'AbortError') return false;
        const msg = String(err.message || err || '').toLowerCase();
        return (
            err instanceof TypeError ||
            msg.includes('failed to fetch') ||
            msg.includes('networkerror') ||
            msg.includes('network request failed') ||
            msg.includes('load failed') ||
            msg.includes('fetch')
        );
    }

    async function apiAction(url, fetchOpts) {
        const baseOpts = fetchOpts && typeof fetchOpts === 'object' ? { ...fetchOpts } : {};
        const callerProvidedSignal = Boolean(baseOpts.signal);

        for (let attempt = 0; attempt < 2; attempt++) {
            let timeoutCtrl = null;
            let timeoutId = null;
            let timedOutByWrapper = false;
            const reqOpts = { ...baseOpts };

            if (!callerProvidedSignal && typeof AbortController === 'function') {
                timeoutCtrl = new AbortController();
                reqOpts.signal = timeoutCtrl.signal;
                timeoutId = setTimeout(() => {
                    timedOutByWrapper = true;
                    try { timeoutCtrl.abort(); } catch (_e) {}
                }, API_ACTION_TIMEOUT_MS);
            }

            try {
                const res = await fetch(url, reqOpts);
                const rawText = await res.text();
                let parsed = null;
                try {
                    parsed = rawText ? JSON.parse(rawText) : {};
                } catch (_jsonErr) {
                    return {
                        ok: false,
                        status: res.status,
                        message: `Máy chủ trả về dữ liệu không hợp lệ (HTTP ${res.status}).`
                    };
                }
                if (!res.ok) {
                    return {
                        ok: false,
                        status: res.status,
                        message: (parsed && parsed.message) || `Yêu cầu thất bại (HTTP ${res.status}).`,
                        ...parsed
                    };
                }
                return parsed && typeof parsed === 'object' ? parsed : { ok: true };
            } catch (err) {
                if (attempt === 0 && isTransientFetchError(err, timedOutByWrapper)) {
                    await sleepMs(API_ACTION_RETRY_DELAY_MS);
                    continue;
                }
                if (timedOutByWrapper) {
                    return {
                        ok: false,
                        networkError: true,
                        timeoutError: true,
                        message: 'Quá thời gian phản hồi từ Máy chủ Quant cục bộ (22s). Tiến trình đang bận đồng bộ dữ liệu, vui lòng bấm thử lại sau vài giây!'
                    };
                }
                if (callerProvidedSignal && err && err.name === 'AbortError') {
                    return {
                        ok: false,
                        aborted: true,
                        networkError: true,
                        message: 'Yêu cầu đã được hủy trước khi hoàn tất.'
                    };
                }
                return {
                    ok: false,
                    networkError: true,
                    message: LOCAL_SERVER_OFFLINE_MSG
                };
            } finally {
                if (timeoutId) {
                    clearTimeout(timeoutId);
                }
            }
        }

        return {
            ok: false,
            networkError: true,
            message: LOCAL_SERVER_OFFLINE_MSG
        };
    }

    global.UIHelpers = {
        escapeHtml,
        toNum,
        clamp,
        formatSmartPrice,
        formatRawPrice,
        formatCompactUsdt,
        formatUsdt,
        formatTradeTimeRange,
        showToast,
        confirmAction,
        isConfirmModalOpen,
        apiAction
    };
})(window);
