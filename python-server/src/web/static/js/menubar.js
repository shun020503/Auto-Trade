/**
 * MenuBar - Professional Top Menu Bar dropdown controller, active tab/status sync,
 * and keyboard shortcuts for Binance Quant Terminal.
 *
 * Keyboard Shortcuts (ignored when typing inside inputs/selects/textareas):
 *  - Alt+M: Toggle Markets Drawer ("Cặp Trên Sàn")
 *  - Alt+W: Toggle Wallet Drawer ("Ví Của Tôi")
 *  - Alt+A: Open AI Quant Advisor Workspace Tab
 *  - Alt+K: Open Bot Architecture & Quantitative Techniques Tab
 *  - Alt+F: Toggle Chart Fullscreen
 *  - Alt+R: Reset Resizable Workspace Layout
 *
 * Exposes global API: window.MenuBar
 */
(function (global) {
    'use strict';

    const HOVER_CLICK_GUARD_MS = 450;

    let initialized = false;
    let activeMenu = null;
    let currentBottomTab = 'positions';
    let lastHoverOpenedMenu = null;
    let lastHoverOpenedTs = 0;

    let callbacks = {
        openAiAdvisorView: null,
        openBotTechDocsView: null,
        toggleWalletBar: null,
        resetLayout: null,
        syncWallet: null,
        resetWallet: null,
        toggleAuto: null,
        scanMarketNow: null
    };

    // =========================================================================
    // Helpers
    // =========================================================================
    function getMenubarEl() {
        return document.getElementById('app-menubar');
    }

    function isEditableTarget(target) {
        if (!target) return false;
        const tag = String(target.tagName || '').toUpperCase();
        if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return true;
        if (target.isContentEditable) return true;
        return Boolean(target.closest && target.closest('[contenteditable="true"]'));
    }

    function readText(id, fallback) {
        const el = document.getElementById(id);
        if (!el) return fallback;
        const txt = String(el.textContent || '').trim();
        return txt || fallback;
    }

    function writeText(id, text) {
        const el = document.getElementById(id);
        if (el) el.textContent = text;
    }

    // =========================================================================
    // Dropdown Open / Close Management
    // =========================================================================
    function syncDropdownDom() {
        const root = getMenubarEl();
        if (!root) return;

        const dropdowns = root.querySelectorAll('.mbar-dropdown[data-menu]');
        dropdowns.forEach((dd) => {
            const name = dd.dataset.menu;
            const isOpen = Boolean(activeMenu && name === activeMenu);
            dd.classList.toggle('open', isOpen);
            const trigger = dd.querySelector('[data-menu-trigger]');
            if (trigger) {
                trigger.classList.toggle('open', isOpen);
                trigger.setAttribute('aria-expanded', isOpen ? 'true' : 'false');
            }
        });

        if (document.body) {
            document.body.classList.toggle('menubar-open', Boolean(activeMenu));
        }
    }

    function openMenu(menuName, opts) {
        if (!menuName) {
            closeAll();
            return;
        }
        const fromHover = Boolean(opts && opts.fromHover);
        if (fromHover) {
            lastHoverOpenedMenu = menuName;
            lastHoverOpenedTs = Date.now();
        } else {
            lastHoverOpenedMenu = null;
            lastHoverOpenedTs = 0;
        }
        activeMenu = menuName;
        syncCounts();
        syncViewState();
        syncDropdownDom();
    }

    function toggleMenu(menuName) {
        if (activeMenu === menuName) {
            closeAll();
        } else {
            openMenu(menuName);
        }
    }

    function closeAll() {
        lastHoverOpenedMenu = null;
        lastHoverOpenedTs = 0;
        if (!activeMenu) return;
        activeMenu = null;
        syncDropdownDom();
    }

    function isMenuOpen() {
        return Boolean(activeMenu);
    }

    // =========================================================================
    // Live State, Counts, Active Tab & Signal Grade Synchronization
    // =========================================================================
    function syncActiveTab(tabName) {
        if (tabName) currentBottomTab = tabName;

        const advisorBtn = document.getElementById('mbar-btn-advisor');
        if (advisorBtn) {
            advisorBtn.classList.toggle('active', currentBottomTab === 'advisor');
        }

        const techDocsBtn = document.getElementById('mbar-btn-techdocs');
        if (techDocsBtn) {
            techDocsBtn.classList.toggle('active', currentBottomTab === 'techdocs');
        }

        const root = getMenubarEl();
        if (!root) return;
        const navItems = root.querySelectorAll('[data-nav-tab]');
        navItems.forEach((item) => {
            const isCurrent = item.dataset.navTab === currentBottomTab;
            item.classList.toggle('active-item', isCurrent);
            item.setAttribute('aria-current', isCurrent ? 'true' : 'false');
        });
    }

    function syncCounts() {
        const marketsCount = readText('markets-tab-count', readText('side-markets-count', '0'));
        const walletCount = readText('side-wallet-count', readText('trigger-wallet-count', '0'));
        const posCount = readText('open-pos-count', '0');
        const portCount = readText('portfolio-tab-count', '0');
        const scanCount = readText('scanner-tab-count', '0');
        const histCount = readText('history-tab-count', '0');

        writeText('mbar-count-markets', marketsCount);
        writeText('mbar-count-wallet', walletCount);
        writeText('mbar-nav-count-positions', posCount);
        writeText('mbar-nav-count-portfolio', portCount);
        writeText('mbar-nav-count-markets', marketsCount);
        writeText('mbar-nav-count-scanner', scanCount);
        writeText('mbar-nav-count-history', histCount);
    }

    function syncAdvisorBadge(rec) {
        const mbarGradeEl = document.getElementById('mbar-adv-grade');
        const navGradeEl = document.getElementById('mbar-nav-grade-advisor');
        const tabGradeEl = document.getElementById('advisor-tab-grade');

        const setPill = (el, text, cls, grade, side) => {
            if (!el) return;
            if (el.textContent !== text) el.textContent = text;
            if (el.className !== cls) el.className = cls;
            if (el.dataset.grade !== grade) el.dataset.grade = grade;
            if (el.dataset.side !== side) el.dataset.side = side;
        };

        if (!rec || !rec.symbol) {
            setPill(mbarGradeEl, '--', 'mbar-grade-pill', '', '');
            setPill(navGradeEl, '--', 'mbar-grade-pill', '', '');
            setPill(tabGradeEl, '--', 'badge badge-blue', '', '');
            return;
        }

        const grade = String(rec.signal_grade || 'B');
        const rawScore = Number(rec.confluence_score);
        const hasScore = Number.isFinite(rawScore) && rawScore > 0;
        const score = hasScore ? Math.round(rawScore) : 0;
        const side = String(rec.recommended_side || '');
        const pillText = hasScore ? `${grade} • ${score}` : grade;
        const pillTier = score >= 72 ? 'grade-high' : (score >= 58 ? 'grade-mid' : 'grade-low');
        const badgeTier = score >= 72 ? 'badge-green' : (score >= 58 ? 'badge-yellow' : 'badge-red');

        setPill(mbarGradeEl, pillText, `mbar-grade-pill ${pillTier}`, grade, side);
        setPill(navGradeEl, pillText, `mbar-grade-pill ${pillTier}`, grade, side);
        setPill(tabGradeEl, pillText, `badge ${badgeTier}`, grade, side);
    }

    function syncViewState() {
        const chartMode = (global.QuantChart && typeof global.QuantChart.getMode === 'function')
            ? global.QuantChart.getMode()
            : 'tradingview';
        const isFullscreen = Boolean(
            global.QuantChart && typeof global.QuantChart.isFullscreen === 'function' && global.QuantChart.isFullscreen()
        );
        const layoutSt = (global.LayoutManager && typeof global.LayoutManager.getState === 'function')
            ? global.LayoutManager.getState()
            : { walletBarHidden: false };

        const checkTv = document.getElementById('mbar-check-tv');
        const checkQuant = document.getElementById('mbar-check-quant');
        if (checkTv) checkTv.textContent = chartMode === 'tradingview' ? '✓' : '';
        if (checkQuant) checkQuant.textContent = chartMode === 'quant' ? '✓' : '';

        const fsStateEl = document.getElementById('mbar-fullscreen-state');
        if (fsStateEl) {
            fsStateEl.textContent = isFullscreen ? 'Đang Bật' : 'Tắt';
            fsStateEl.classList.toggle('state-on', isFullscreen);
        }

        const walletStateEl = document.getElementById('mbar-wallet-state');
        if (walletStateEl) {
            const visible = !layoutSt.walletBarHidden;
            walletStateEl.textContent = visible ? 'Đang Hiện' : 'Đang Ẩn';
            walletStateEl.classList.toggle('state-on', visible);
        }

        const autoStateEl = document.getElementById('mbar-auto-state');
        if (autoStateEl) {
            const summary = (global.AppState && typeof global.AppState.getAutoStatusSummary === 'function')
                ? global.AppState.getAutoStatusSummary()
                : { enabled: false };
            autoStateEl.textContent = summary.enabled ? 'ĐANG BẬT' : 'ĐANG TẮT';
            autoStateEl.classList.toggle('state-on', Boolean(summary.enabled));
        }

        syncActiveTab(currentBottomTab);
    }

    // =========================================================================
    // Action Dispatch
    // =========================================================================
    function jumpToBottomTab(tabName) {
        closeAll();
        if (global.MarketDrawer && global.MarketDrawer.isOpen()) {
            global.MarketDrawer.close();
        }
        if (global.QuantChart && global.QuantChart.isFullscreen()) {
            global.QuantChart.toggleFullscreen(false);
        }
        if (global.TableRenderers && typeof global.TableRenderers.switchBottomTab === 'function') {
            global.TableRenderers.switchBottomTab(tabName);
        } else if (typeof global.switchBottomTab === 'function') {
            global.switchBottomTab(tabName);
        }
        const bottomEl = document.getElementById('bottom-section');
        if (bottomEl) {
            bottomEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
        }
    }

    function handleActionClick(target) {
        const marketBtn = target.closest('[data-market-action]');
        if (marketBtn) {
            const action = marketBtn.dataset.marketAction;
            closeAll();
            if (action === 'open-markets' && global.MarketDrawer) {
                global.MarketDrawer.open('markets');
            } else if (action === 'open-wallet' && global.MarketDrawer) {
                global.MarketDrawer.open('wallet');
            } else if (action === 'scan-dynamic') {
                if (typeof callbacks.scanMarketNow === 'function') callbacks.scanMarketNow('dynamic');
                else if (typeof global.scanMarketNow === 'function') global.scanMarketNow('dynamic');
            } else if (action === 'scan-wallet') {
                if (typeof callbacks.scanMarketNow === 'function') callbacks.scanMarketNow('wallet');
                else if (typeof global.scanMarketNow === 'function') global.scanMarketNow('wallet');
            }
            return true;
        }

        const navBtn = target.closest('[data-nav-tab]');
        if (navBtn) {
            const tab = navBtn.dataset.navTab;
            if (tab === 'advisor' && typeof callbacks.openAiAdvisorView === 'function') {
                closeAll();
                callbacks.openAiAdvisorView();
            } else if (tab === 'techdocs' && typeof callbacks.openBotTechDocsView === 'function') {
                closeAll();
                callbacks.openBotTechDocsView();
            } else {
                jumpToBottomTab(tab);
            }
            return true;
        }

        const viewBtn = target.closest('[data-view-action]');
        if (viewBtn) {
            const action = viewBtn.dataset.viewAction;
            closeAll();
            if (action === 'chart-tv' && global.QuantChart) {
                global.QuantChart.switchMode('tradingview');
            } else if (action === 'chart-quant' && global.QuantChart) {
                global.QuantChart.switchMode('quant');
            } else if (action === 'chart-fullscreen' && global.QuantChart) {
                global.QuantChart.toggleFullscreen();
            } else if (action === 'toggle-wallet') {
                if (typeof callbacks.toggleWalletBar === 'function') callbacks.toggleWalletBar();
                else if (global.LayoutManager) global.LayoutManager.toggleWalletBar();
            } else if (action === 'reset-layout') {
                if (typeof callbacks.resetLayout === 'function') callbacks.resetLayout();
                else if (global.LayoutManager) global.LayoutManager.resetLayout();
            }
            syncViewState();
            return true;
        }

        const acctBtn = target.closest('[data-acct-action]');
        if (acctBtn) {
            const action = acctBtn.dataset.acctAction;
            closeAll();
            if (action === 'sync-wallet') {
                if (typeof callbacks.syncWallet === 'function') callbacks.syncWallet();
                else if (typeof global.syncTestnetWalletNow === 'function') global.syncTestnetWalletNow();
            } else if (action === 'reset-wallet') {
                if (typeof callbacks.resetWallet === 'function') callbacks.resetWallet();
                else if (typeof global.resetAccountBalance === 'function') global.resetAccountBalance();
            } else if (action === 'toggle-auto') {
                if (typeof callbacks.toggleAuto === 'function') callbacks.toggleAuto();
                else if (typeof global.toggleAuto === 'function') global.toggleAuto();
            }
            return true;
        }

        return false;
    }

    // =========================================================================
    // Keyboard Shortcuts (Alt+M / Alt+W / Alt+A / Alt+F / Alt+R)
    // =========================================================================
    function handleKeydown(e) {
        if (!e.altKey || e.ctrlKey || e.metaKey) return;
        const insideDrawer = Boolean(
            e.target && typeof e.target.closest === 'function' && e.target.closest('#markets-wallet-drawer')
        );
        if (isEditableTarget(e.target) && !insideDrawer) return;
        if (global.UIHelpers && typeof global.UIHelpers.isConfirmModalOpen === 'function' && global.UIHelpers.isConfirmModalOpen()) {
            return;
        }

        const key = String(e.key || '').toLowerCase();
        const code = String(e.code || '');

        if (key === 'm' || code === 'KeyM') {
            e.preventDefault();
            closeAll();
            if (global.MarketDrawer) {
                global.MarketDrawer.toggle('markets');
                if (!global.MarketDrawer.isOpen() && insideDrawer && e.target && typeof e.target.blur === 'function') {
                    e.target.blur();
                }
            }
        } else if (key === 'w' || code === 'KeyW') {
            e.preventDefault();
            closeAll();
            if (global.MarketDrawer) {
                global.MarketDrawer.toggle('wallet');
                if (!global.MarketDrawer.isOpen() && insideDrawer && e.target && typeof e.target.blur === 'function') {
                    e.target.blur();
                }
            }
        } else if (key === 'a' || code === 'KeyA') {
            e.preventDefault();
            closeAll();
            if (typeof callbacks.openAiAdvisorView === 'function') callbacks.openAiAdvisorView();
            else if (typeof global.openAiAdvisorView === 'function') global.openAiAdvisorView();
            else jumpToBottomTab('advisor');
        } else if (key === 'k' || code === 'KeyK') {
            e.preventDefault();
            closeAll();
            if (typeof callbacks.openBotTechDocsView === 'function') callbacks.openBotTechDocsView();
            else if (typeof global.openBotTechDocsView === 'function') global.openBotTechDocsView();
            else jumpToBottomTab('techdocs');
        } else if (key === 'f' || code === 'KeyF') {
            e.preventDefault();
            closeAll();
            if (global.QuantChart) global.QuantChart.toggleFullscreen();
            syncViewState();
        } else if (key === 'r' || code === 'KeyR') {
            e.preventDefault();
            closeAll();
            if (typeof callbacks.resetLayout === 'function') callbacks.resetLayout();
            else if (global.LayoutManager) global.LayoutManager.resetLayout();
        }
    }

    // =========================================================================
    // Initialization
    // =========================================================================
    function bindEvents() {
        const root = getMenubarEl();
        if (root) {
            root.addEventListener('click', (e) => {
                const trigger = e.target.closest('[data-menu-trigger]');
                if (trigger) {
                    e.preventDefault();
                    e.stopPropagation();
                    const menuName = trigger.dataset.menuTrigger;
                    const justHoverOpened =
                        lastHoverOpenedMenu === menuName &&
                        (Date.now() - lastHoverOpenedTs) < HOVER_CLICK_GUARD_MS;
                    lastHoverOpenedMenu = null;
                    lastHoverOpenedTs = 0;
                    if (justHoverOpened && activeMenu === menuName) {
                        return;
                    }
                    toggleMenu(menuName);
                    return;
                }
                handleActionClick(e.target);
            });

            // Smooth hover switching between menus when one dropdown is already open
            root.addEventListener('pointerenter', (e) => {
                if (!activeMenu) return;
                const trigger = e.target && e.target.closest ? e.target.closest('[data-menu-trigger]') : null;
                if (trigger && trigger.dataset.menuTrigger && trigger.dataset.menuTrigger !== activeMenu) {
                    openMenu(trigger.dataset.menuTrigger, { fromHover: true });
                }
            }, true);
        }

        // Close open dropdown on outside pointerdown
        document.addEventListener('pointerdown', (e) => {
            if (!activeMenu) return;
            const rootEl = getMenubarEl();
            if (rootEl && e.target && rootEl.contains(e.target)) {
                const insideDropdown = e.target.closest('.mbar-dropdown');
                if (insideDropdown) return;
            }
            closeAll();
        }, true);

        document.addEventListener('keydown', handleKeydown);
        global.addEventListener('blur', closeAll);
    }

    function init(cbs) {
        if (cbs && typeof cbs === 'object') {
            callbacks = Object.assign({}, callbacks, cbs);
        }
        if (!initialized) {
            initialized = true;
            bindEvents();
        }
        syncCounts();
        syncViewState();
        syncActiveTab(currentBottomTab);
    }

    global.MenuBar = {
        init,
        openMenu,
        closeAll,
        isMenuOpen,
        syncActiveTab,
        syncCounts,
        syncAdvisorBadge,
        syncViewState
    };
})(window);
