/**
 * LayoutManager - Interactive drag-resizable workspace layout & persistence
 * for Binance Quant Terminal.
 *
 * Manages:
 *  - Horizontal splitter (#splitter-main-h): --right-panel-width (310px .. min(580px, container - 460px))
 *  - Vertical splitter   (#splitter-main-v): --main-panel-height (360px .. 820px) + --chart-viewport-height
 *  - Drawer edge splitter (#splitter-drawer): --drawer-width (320px .. min(680px, innerWidth - 40px))
 *  - Wallet bar visibility toggle (.wallet-bar.is-hidden)
 *  - Iframe-safe dragging (body.is-resizing disables iframe pointer-events) & rAF QuantChart.resize()
 *  - localStorage persistence under key 'quant_layout_v1'
 *
 * Exposes global API: window.LayoutManager
 */
(function (global) {
    'use strict';

    const STORAGE_KEY = 'quant_layout_v1';
    const DESKTOP_BREAKPOINT = 1100;

    const DEFAULTS = Object.freeze({
        rightPanelWidth: 390,
        mainPanelHeight: 580,
        drawerWidth: 440,
        walletBarHidden: false
    });

    const BOUNDS = Object.freeze({
        MIN_RIGHT_PANEL: 310,
        MAX_RIGHT_PANEL: 580,
        MIN_LEFT_RESERVE: 460,
        MIN_MAIN_HEIGHT: 360,
        MAX_MAIN_HEIGHT: 820,
        MIN_DRAWER_WIDTH: 320,
        MAX_DRAWER_WIDTH: 680,
        DRAWER_VIEWPORT_MARGIN: 40,
        DEFAULT_CHART_CHROME: 185,
        MIN_CHART_VIEWPORT: 180
    });

    let layoutState = Object.assign({}, DEFAULTS);
    let initialized = false;
    let chartResizeRafId = 0;
    let windowResizeRafId = 0;
    let activeDrag = null;

    // =========================================================================
    // Storage & Bounds Helpers
    // =========================================================================
    function clampNumber(val, min, max, fallback) {
        const num = Number(val);
        if (!Number.isFinite(num)) return fallback;
        const safeMax = Math.max(min, max);
        return Math.round(Math.max(min, Math.min(safeMax, num)));
    }

    function getMainGridContainerWidth() {
        const grid = document.getElementById('main-grid') || document.querySelector('.main-grid');
        if (grid && grid.clientWidth > 0) {
            return grid.clientWidth;
        }
        const docW = (document.documentElement && document.documentElement.clientWidth) || global.innerWidth || 1280;
        return Math.max(320, docW - 20);
    }

    function getRightPanelMaxWidth() {
        const containerWidth = getMainGridContainerWidth();
        const vw = global.innerWidth || containerWidth;
        if (vw < DESKTOP_BREAKPOINT) {
            return BOUNDS.MAX_RIGHT_PANEL;
        }
        return Math.max(
            BOUNDS.MIN_RIGHT_PANEL,
            Math.min(BOUNDS.MAX_RIGHT_PANEL, containerWidth - BOUNDS.MIN_LEFT_RESERVE)
        );
    }

    function getDrawerMaxWidth() {
        const vw = global.innerWidth || 1280;
        return Math.max(
            BOUNDS.MIN_DRAWER_WIDTH,
            Math.min(BOUNDS.MAX_DRAWER_WIDTH, vw - BOUNDS.DRAWER_VIEWPORT_MARGIN)
        );
    }

    function computeChartViewportHeight(mainHeight) {
        const chartCard = document.getElementById('chart-card');
        const viewport = document.getElementById('chart-viewport');
        let overhead = BOUNDS.DEFAULT_CHART_CHROME;

        if (chartCard && viewport && !chartCard.classList.contains('chart-fullscreen')) {
            const cardH = chartCard.clientHeight;
            const vpH = viewport.clientHeight;
            if (cardH > 0 && vpH > 0 && cardH > vpH) {
                const measured = cardH - vpH;
                if (measured >= 100 && measured <= 360) {
                    overhead = measured;
                }
            }
        }
        return Math.max(BOUNDS.MIN_CHART_VIEWPORT, Math.round(mainHeight - overhead));
    }

    function loadSavedState() {
        try {
            const raw = global.localStorage.getItem(STORAGE_KEY);
            if (!raw) return Object.assign({}, DEFAULTS);
            const parsed = JSON.parse(raw);
            if (!parsed || typeof parsed !== 'object') return Object.assign({}, DEFAULTS);

            return {
                rightPanelWidth: clampNumber(
                    parsed.rightPanelWidth,
                    BOUNDS.MIN_RIGHT_PANEL,
                    BOUNDS.MAX_RIGHT_PANEL,
                    DEFAULTS.rightPanelWidth
                ),
                mainPanelHeight: clampNumber(
                    parsed.mainPanelHeight,
                    BOUNDS.MIN_MAIN_HEIGHT,
                    BOUNDS.MAX_MAIN_HEIGHT,
                    DEFAULTS.mainPanelHeight
                ),
                drawerWidth: clampNumber(
                    parsed.drawerWidth,
                    BOUNDS.MIN_DRAWER_WIDTH,
                    BOUNDS.MAX_DRAWER_WIDTH,
                    DEFAULTS.drawerWidth
                ),
                walletBarHidden: Boolean(parsed.walletBarHidden)
            };
        } catch (_err) {
            return Object.assign({}, DEFAULTS);
        }
    }

    function saveState() {
        try {
            global.localStorage.setItem(STORAGE_KEY, JSON.stringify({
                rightPanelWidth: layoutState.rightPanelWidth,
                mainPanelHeight: layoutState.mainPanelHeight,
                drawerWidth: layoutState.drawerWidth,
                walletBarHidden: Boolean(layoutState.walletBarHidden)
            }));
        } catch (_err) {}
    }

    // =========================================================================
    // Chart Resize & DOM CSS Application
    // =========================================================================
    function scheduleChartResize() {
        if (chartResizeRafId) return;
        chartResizeRafId = global.requestAnimationFrame(() => {
            chartResizeRafId = 0;
            if (global.QuantChart && typeof global.QuantChart.resize === 'function') {
                global.QuantChart.resize();
            }
        });
    }

    function flushChartResize() {
        if (chartResizeRafId) {
            global.cancelAnimationFrame(chartResizeRafId);
            chartResizeRafId = 0;
        }
        if (global.QuantChart && typeof global.QuantChart.resize === 'function') {
            global.QuantChart.resize();
            global.requestAnimationFrame(() => {
                if (global.QuantChart && typeof global.QuantChart.resize === 'function') {
                    global.QuantChart.resize();
                }
            });
        }
    }

    function applyLayout(partialState, opts) {
        const options = opts || {};
        if (partialState && typeof partialState === 'object') {
            if (partialState.rightPanelWidth !== undefined) {
                layoutState.rightPanelWidth = clampNumber(
                    partialState.rightPanelWidth,
                    BOUNDS.MIN_RIGHT_PANEL,
                    BOUNDS.MAX_RIGHT_PANEL,
                    layoutState.rightPanelWidth
                );
            }
            if (partialState.mainPanelHeight !== undefined) {
                layoutState.mainPanelHeight = clampNumber(
                    partialState.mainPanelHeight,
                    BOUNDS.MIN_MAIN_HEIGHT,
                    BOUNDS.MAX_MAIN_HEIGHT,
                    layoutState.mainPanelHeight
                );
            }
            if (partialState.drawerWidth !== undefined) {
                layoutState.drawerWidth = clampNumber(
                    partialState.drawerWidth,
                    BOUNDS.MIN_DRAWER_WIDTH,
                    BOUNDS.MAX_DRAWER_WIDTH,
                    layoutState.drawerWidth
                );
            }
            if (partialState.walletBarHidden !== undefined) {
                layoutState.walletBarHidden = Boolean(partialState.walletBarHidden);
            }
        }

        const effectiveRightW = clampNumber(
            layoutState.rightPanelWidth,
            BOUNDS.MIN_RIGHT_PANEL,
            getRightPanelMaxWidth(),
            DEFAULTS.rightPanelWidth
        );
        const effectiveMainH = clampNumber(
            layoutState.mainPanelHeight,
            BOUNDS.MIN_MAIN_HEIGHT,
            BOUNDS.MAX_MAIN_HEIGHT,
            DEFAULTS.mainPanelHeight
        );
        const effectiveDrawerW = clampNumber(
            layoutState.drawerWidth,
            BOUNDS.MIN_DRAWER_WIDTH,
            getDrawerMaxWidth(),
            DEFAULTS.drawerWidth
        );
        const viewportH = computeChartViewportHeight(effectiveMainH);

        const root = document.documentElement;
        if (root && root.style) {
            root.style.setProperty('--right-panel-width', `${effectiveRightW}px`);
            root.style.setProperty('--main-panel-height', `${effectiveMainH}px`);
            root.style.setProperty('--chart-viewport-height', `${viewportH}px`);
            root.style.setProperty('--drawer-width', `${effectiveDrawerW}px`);
        }

        const walletBar = document.getElementById('wallet-bar') || document.querySelector('.wallet-bar');
        if (walletBar) {
            walletBar.classList.toggle('is-hidden', Boolean(layoutState.walletBarHidden));
        }

        if (global.MenuBar && typeof global.MenuBar.syncViewState === 'function') {
            global.MenuBar.syncViewState();
        }

        if (options.save) {
            saveState();
        }
        if (options.immediateResize) {
            flushChartResize();
        } else if (options.resize !== false) {
            scheduleChartResize();
        }

        return getState();
    }

    // =========================================================================
    // Interactive Splitter Drag Engine (Iframe-Safe Pointer Events)
    // =========================================================================
    function finishActiveDrag() {
        if (!activeDrag) return;
        const drag = activeDrag;
        activeDrag = null;

        if (drag.el) {
            drag.el.classList.remove('dragging');
            if (drag.pointerId !== null && typeof drag.el.releasePointerCapture === 'function') {
                try {
                    if (drag.el.hasPointerCapture && drag.el.hasPointerCapture(drag.pointerId)) {
                        drag.el.releasePointerCapture(drag.pointerId);
                    }
                } catch (_err) {}
            }
        }

        if (document.body) {
            document.body.classList.remove('is-resizing', 'is-resizing-h', 'is-resizing-v');
        }

        global.removeEventListener('pointermove', onDragMove, true);
        global.removeEventListener('pointerup', onDragEnd, true);
        global.removeEventListener('pointercancel', onDragEnd, true);
        global.removeEventListener('blur', onDragEnd);

        saveState();
        flushChartResize();
    }

    function onDragMove(e) {
        if (!activeDrag) return;
        if (activeDrag.pointerId !== null && e.pointerId !== undefined && e.pointerId !== activeDrag.pointerId) {
            return;
        }
        e.preventDefault();

        const dx = e.clientX - activeDrag.startX;
        const dy = e.clientY - activeDrag.startY;

        if (activeDrag.type === 'main-h') {
            const maxRight = getRightPanelMaxWidth();
            const nextWidth = clampNumber(
                activeDrag.startVal - dx,
                BOUNDS.MIN_RIGHT_PANEL,
                maxRight,
                DEFAULTS.rightPanelWidth
            );
            layoutState.rightPanelWidth = nextWidth;
            applyLayout(null, { save: false, resize: true });
        } else if (activeDrag.type === 'main-v') {
            const nextHeight = clampNumber(
                activeDrag.startVal + dy,
                BOUNDS.MIN_MAIN_HEIGHT,
                BOUNDS.MAX_MAIN_HEIGHT,
                DEFAULTS.mainPanelHeight
            );
            layoutState.mainPanelHeight = nextHeight;
            applyLayout(null, { save: false, resize: true });
        } else if (activeDrag.type === 'drawer') {
            const maxDrawer = getDrawerMaxWidth();
            const nextDrawer = clampNumber(
                activeDrag.startVal + dx,
                BOUNDS.MIN_DRAWER_WIDTH,
                maxDrawer,
                DEFAULTS.drawerWidth
            );
            layoutState.drawerWidth = nextDrawer;
            applyLayout(null, { save: false, resize: false });
        }
    }

    function onDragEnd() {
        finishActiveDrag();
    }

    function startDrag(type, el, e) {
        if (e.button !== undefined && e.button !== 0) return;
        e.preventDefault();
        e.stopPropagation();

        if (activeDrag) finishActiveDrag();

        let startVal = DEFAULTS.rightPanelWidth;
        if (type === 'main-h') {
            const advCard = document.getElementById('advisor-card');
            const measured = advCard ? advCard.getBoundingClientRect().width : layoutState.rightPanelWidth;
            startVal = Number.isFinite(measured) && measured > 0 ? measured : layoutState.rightPanelWidth;
        } else if (type === 'main-v') {
            const grid = document.getElementById('main-grid') || document.querySelector('.main-grid');
            const measured = grid ? grid.getBoundingClientRect().height : layoutState.mainPanelHeight;
            startVal = Number.isFinite(measured) && measured > 0 ? measured : layoutState.mainPanelHeight;
        } else if (type === 'drawer') {
            const drawer = document.getElementById('markets-wallet-drawer');
            const measured = drawer ? drawer.getBoundingClientRect().width : layoutState.drawerWidth;
            startVal = Number.isFinite(measured) && measured > 0 ? measured : layoutState.drawerWidth;
        }

        activeDrag = {
            type,
            el,
            pointerId: e.pointerId !== undefined ? e.pointerId : null,
            startX: e.clientX,
            startY: e.clientY,
            startVal
        };

        el.classList.add('dragging');
        if (document.body) {
            document.body.classList.add('is-resizing', type === 'main-v' ? 'is-resizing-v' : 'is-resizing-h');
        }

        if (activeDrag.pointerId !== null && typeof el.setPointerCapture === 'function') {
            try {
                el.setPointerCapture(activeDrag.pointerId);
            } catch (_err) {}
        }

        global.addEventListener('pointermove', onDragMove, true);
        global.addEventListener('pointerup', onDragEnd, true);
        global.addEventListener('pointercancel', onDragEnd, true);
        global.addEventListener('blur', onDragEnd);
    }

    function bindSplitters() {
        const splitterH = document.getElementById('splitter-main-h');
        if (splitterH) {
            splitterH.addEventListener('pointerdown', (e) => startDrag('main-h', splitterH, e));
            splitterH.addEventListener('dblclick', (e) => {
                e.preventDefault();
                applyLayout({ rightPanelWidth: DEFAULTS.rightPanelWidth }, { save: true, immediateResize: true });
            });
            splitterH.addEventListener('keydown', (e) => {
                if (e.key === 'ArrowLeft') {
                    e.preventDefault();
                    applyLayout({ rightPanelWidth: layoutState.rightPanelWidth + 20 }, { save: true, immediateResize: true });
                } else if (e.key === 'ArrowRight') {
                    e.preventDefault();
                    applyLayout({ rightPanelWidth: layoutState.rightPanelWidth - 20 }, { save: true, immediateResize: true });
                } else if (e.key === 'Home') {
                    e.preventDefault();
                    applyLayout({ rightPanelWidth: DEFAULTS.rightPanelWidth }, { save: true, immediateResize: true });
                }
            });
        }

        const splitterV = document.getElementById('splitter-main-v');
        if (splitterV) {
            splitterV.addEventListener('pointerdown', (e) => startDrag('main-v', splitterV, e));
            splitterV.addEventListener('dblclick', (e) => {
                e.preventDefault();
                applyLayout({ mainPanelHeight: DEFAULTS.mainPanelHeight }, { save: true, immediateResize: true });
            });
            splitterV.addEventListener('keydown', (e) => {
                if (e.key === 'ArrowDown') {
                    e.preventDefault();
                    applyLayout({ mainPanelHeight: layoutState.mainPanelHeight + 24 }, { save: true, immediateResize: true });
                } else if (e.key === 'ArrowUp') {
                    e.preventDefault();
                    applyLayout({ mainPanelHeight: layoutState.mainPanelHeight - 24 }, { save: true, immediateResize: true });
                } else if (e.key === 'Home') {
                    e.preventDefault();
                    applyLayout({ mainPanelHeight: DEFAULTS.mainPanelHeight }, { save: true, immediateResize: true });
                }
            });
        }

        const splitterDrawer = document.getElementById('splitter-drawer');
        if (splitterDrawer) {
            splitterDrawer.addEventListener('pointerdown', (e) => startDrag('drawer', splitterDrawer, e));
            splitterDrawer.addEventListener('dblclick', (e) => {
                e.preventDefault();
                applyLayout({ drawerWidth: DEFAULTS.drawerWidth }, { save: true, resize: false });
            });
            splitterDrawer.addEventListener('keydown', (e) => {
                if (e.key === 'ArrowRight') {
                    e.preventDefault();
                    applyLayout({ drawerWidth: layoutState.drawerWidth + 20 }, { save: true, resize: false });
                } else if (e.key === 'ArrowLeft') {
                    e.preventDefault();
                    applyLayout({ drawerWidth: layoutState.drawerWidth - 20 }, { save: true, resize: false });
                } else if (e.key === 'Home') {
                    e.preventDefault();
                    applyLayout({ drawerWidth: DEFAULTS.drawerWidth }, { save: true, resize: false });
                }
            });
        }
    }

    function onWindowResize() {
        if (windowResizeRafId) return;
        windowResizeRafId = global.requestAnimationFrame(() => {
            windowResizeRafId = 0;
            applyLayout(null, { save: false, resize: true });
        });
    }

    // =========================================================================
    // Public API: window.LayoutManager
    // =========================================================================
    function init() {
        layoutState = loadSavedState();
        applyLayout(null, { save: false, resize: false });

        if (!initialized) {
            initialized = true;
            bindSplitters();
            global.addEventListener('resize', onWindowResize);
        }

        // Recompute exact viewport height once layout paints
        global.requestAnimationFrame(() => {
            applyLayout(null, { save: false, immediateResize: true });
        });
    }

    function resetLayout() {
        layoutState = Object.assign({}, DEFAULTS);
        applyLayout(null, { save: true, immediateResize: true });
        if (global.UIHelpers && typeof global.UIHelpers.showToast === 'function') {
            global.UIHelpers.showToast('Đã đặt lại kích thước các khung giao diện về mặc định.', 'info', 2400);
        }
        return getState();
    }

    function toggleWalletBar(force) {
        const nextHidden = typeof force === 'boolean' ? force : !layoutState.walletBarHidden;
        layoutState.walletBarHidden = nextHidden;
        applyLayout(null, { save: true, immediateResize: true });
        return layoutState.walletBarHidden;
    }

    function getState() {
        const effectiveRight = clampNumber(
            layoutState.rightPanelWidth,
            BOUNDS.MIN_RIGHT_PANEL,
            getRightPanelMaxWidth(),
            DEFAULTS.rightPanelWidth
        );
        const effectiveDrawer = clampNumber(
            layoutState.drawerWidth,
            BOUNDS.MIN_DRAWER_WIDTH,
            getDrawerMaxWidth(),
            DEFAULTS.drawerWidth
        );
        return {
            rightPanelWidth: layoutState.rightPanelWidth,
            effectiveRightPanelWidth: effectiveRight,
            mainPanelHeight: layoutState.mainPanelHeight,
            drawerWidth: layoutState.drawerWidth,
            effectiveDrawerWidth: effectiveDrawer,
            walletBarHidden: Boolean(layoutState.walletBarHidden)
        };
    }

    global.LayoutManager = {
        init,
        resetLayout,
        toggleWalletBar,
        getState,
        applyLayout
    };
})(window);
