/**
 * MarketDrawer - Binance-style click-to-open slide-over drawer for
 * "Cặp Trên Sàn" (Markets) and "Ví Của Tôi" (Wallet).
 *
 * Works seamlessly both in standard 2-column layout and above Chart Fullscreen (z-index 9500).
 * Exposes global API: window.MarketDrawer
 */
(function (global) {
    'use strict';

    let drawerOpen = false;
    let activeTab = 'markets'; // 'markets' | 'wallet'
    let initialized = false;
    let onTabOpenedCb = null;

    function getElements() {
        return {
            drawer: document.getElementById('markets-wallet-drawer'),
            backdrop: document.getElementById('drawer-backdrop'),
            btnPair: document.getElementById('btn-pair-selector'),
            btnMarkets: document.getElementById('btn-open-markets-drawer'),
            btnWallet: document.getElementById('btn-open-wallet-drawer'),
            btnClose: document.getElementById('btn-close-drawer'),
            tabBtnMarkets: document.getElementById('stab-btn-markets'),
            tabBtnWallet: document.getElementById('stab-btn-wallet'),
            paneMarkets: document.getElementById('side-pane-markets'),
            paneWallet: document.getElementById('side-pane-wallet'),
            marketSearch: document.getElementById('market-search-input'),
            walletSearch: document.getElementById('wallet-search-input')
        };
    }

    function syncTriggerStates() {
        const els = getElements();
        if (els.btnPair) {
            els.btnPair.classList.toggle('drawer-trigger-active', drawerOpen && activeTab === 'markets');
            els.btnPair.setAttribute('aria-expanded', drawerOpen ? 'true' : 'false');
        }
        if (els.btnMarkets) {
            els.btnMarkets.classList.toggle('drawer-trigger-active', drawerOpen && activeTab === 'markets');
            els.btnMarkets.setAttribute('aria-expanded', (drawerOpen && activeTab === 'markets') ? 'true' : 'false');
        }
        if (els.btnWallet) {
            els.btnWallet.classList.toggle('drawer-trigger-active', drawerOpen && activeTab === 'wallet');
            els.btnWallet.setAttribute('aria-expanded', (drawerOpen && activeTab === 'wallet') ? 'true' : 'false');
        }
    }

    function focusTabSearch(tabName) {
        const els = getElements();
        const targetInput = tabName === 'wallet' ? els.walletSearch : els.marketSearch;
        if (!targetInput) return;

        const applyFocus = () => {
            if (!drawerOpen || activeTab !== tabName) return;
            try {
                targetInput.focus({ preventScroll: true });
            } catch (_err) {
                targetInput.focus();
            }
        };

        // Focus immediately (visibility becomes visible synchronously on open) and re-assert after click blur/paint
        applyFocus();
        requestAnimationFrame(() => {
            applyFocus();
            setTimeout(applyFocus, 80);
        });
    }

    function switchTab(tabName, opts) {
        const normalized = tabName === 'wallet' ? 'wallet' : 'markets';
        activeTab = normalized;
        const els = getElements();

        if (els.tabBtnMarkets) els.tabBtnMarkets.classList.toggle('active', normalized === 'markets');
        if (els.tabBtnWallet) els.tabBtnWallet.classList.toggle('active', normalized === 'wallet');
        if (els.paneMarkets) els.paneMarkets.style.display = normalized === 'markets' ? 'flex' : 'none';
        if (els.paneWallet) els.paneWallet.style.display = normalized === 'wallet' ? 'flex' : 'none';

        syncTriggerStates();

        if (typeof onTabOpenedCb === 'function') {
            onTabOpenedCb(normalized);
        }

        if (opts && opts.focusInput) {
            focusTabSearch(normalized);
        }
    }

    function open(tabName) {
        const targetTab = tabName === 'wallet' ? 'wallet' : 'markets';
        const els = getElements();
        drawerOpen = true;

        if (document.body) {
            document.body.classList.add('drawer-is-open');
        }
        if (els.backdrop) {
            els.backdrop.classList.add('open');
            els.backdrop.setAttribute('aria-hidden', 'false');
        }
        if (els.drawer) {
            els.drawer.classList.add('open');
            els.drawer.setAttribute('aria-hidden', 'false');
        }

        switchTab(targetTab, { focusInput: true });
    }

    function close() {
        if (!drawerOpen) return;
        const els = getElements();
        drawerOpen = false;

        if (document.body) {
            document.body.classList.remove('drawer-is-open');
        }
        if (els.backdrop) {
            els.backdrop.classList.remove('open');
            els.backdrop.setAttribute('aria-hidden', 'true');
        }
        if (els.drawer) {
            els.drawer.classList.remove('open');
            els.drawer.setAttribute('aria-hidden', 'true');
        }
        syncTriggerStates();
    }

    function toggle(tabName) {
        const targetTab = tabName === 'wallet' ? 'wallet' : 'markets';
        if (drawerOpen && activeTab === targetTab) {
            close();
        } else {
            open(targetTab);
        }
    }

    function init(options) {
        const opts = options || {};
        if (typeof opts.onTabOpened === 'function') {
            onTabOpenedCb = opts.onTabOpened;
        }
        if (initialized) return;
        initialized = true;

        const els = getElements();
        if (els.btnPair) {
            els.btnPair.addEventListener('click', () => toggle('markets'));
        }
        if (els.btnMarkets) {
            els.btnMarkets.addEventListener('click', () => toggle('markets'));
        }
        if (els.btnWallet) {
            els.btnWallet.addEventListener('click', () => toggle('wallet'));
        }
        if (els.btnClose) {
            els.btnClose.addEventListener('click', () => close());
        }
        if (els.backdrop) {
            els.backdrop.addEventListener('click', () => close());
        }
        document.addEventListener('pointerdown', (e) => {
            if (!drawerOpen) return;
            const cur = getElements();
            const target = e.target;
            if (!target) return;
            if (cur.drawer && cur.drawer.contains(target)) return;
            if (cur.btnPair && cur.btnPair.contains(target)) return;
            if (cur.btnMarkets && cur.btnMarkets.contains(target)) return;
            if (cur.btnWallet && cur.btnWallet.contains(target)) return;
            close();
        }, true);

        syncTriggerStates();
    }

    global.MarketDrawer = {
        init,
        open,
        close,
        toggle,
        switchTab,
        isOpen: () => drawerOpen
    };
})(window);
