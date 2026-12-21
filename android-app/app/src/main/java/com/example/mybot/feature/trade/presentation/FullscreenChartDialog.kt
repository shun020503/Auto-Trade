package com.example.mybot.feature.trade.presentation

import android.annotation.SuppressLint
import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.DialogFullscreenChartBinding
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Fullscreen Dual-Mode TradingView Chart Dialog (`🤖 TV Cấu Trúc` ↔ `🌐 TV Web`) with lazy
 * RAM-safe [WebView] instantiation, synced structure/pullback overlays, and zero-RAM fallback.
 */
class FullscreenChartDialog : DialogFragment() {

    private data class FullscreenSnapshot(
        val session: TradingSessionState,
        val live: LivePriceState,
        val candles: List<Candle>,
        val recommendation: TradeRecommendation?,
        val positions: List<PositionItem>,
        val change24h: Double,
        val tvAllowed: Boolean,
        val chartMode: ChartRenderMode,
        val exnessQuote: ExnessQuoteSnapshot? = null,
        val isExnessLiveFeed: Boolean = false
    )

    private data class MarketCore(
        val session: TradingSessionState,
        val live: LivePriceState,
        val candles: List<Candle>,
        val recommendation: TradeRecommendation?,
        val change24h: Double
    )

    private var _binding: DialogFullscreenChartBinding? = null
    private val binding get() = _binding!!

    private var lazyWebView: WebView? = null
    private var loadedMode: ChartRenderMode? = null
    private var botHtmlReady: Boolean = false
    private var lastTvKey: String = ""
    private var lastStructureFullKey: String = ""
    private var lastStructureTickKey: String = ""

    private val modeFlow = MutableStateFlow(ChartRenderMode.BOT_STRUCTURE)
    private var latestSnapshot: FullscreenSnapshot? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.QuantFullscreenDialog)
        val initialRaw = savedInstanceState?.getString(ARG_CHART_MODE)
            ?: arguments?.getString(ARG_CHART_MODE)
        modeFlow.value = ChartRenderMode.fromId(initialRaw)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(ARG_CHART_MODE, modeFlow.value.id)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogFullscreenChartBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val container = requireContext().appContainer
        val exceptionHandler = createSafeExceptionHandler(container.logger, "TRADE", "FULLSCREEN")

        binding.btnFsClose.setOnClickListener { dismiss() }
        binding.btnFsEnableTv.setOnClickListener {
            container.featureFlags.setFlag(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED, true)
        }
        binding.btnFsChartModeToggle.setOnClickListener {
            if (latestSnapshot?.session?.platform?.isMt5 == true) {
                UiExtensions.showQuantSnackbar(
                    binding.root,
                    "⚡ MetaTrader 5 sử dụng biểu đồ nến trực tiếp từ Exness MT5 API (không dùng TradingView).",
                    false
                )
                return@setOnClickListener
            }
            modeFlow.value = if (modeFlow.value == ChartRenderMode.BOT_STRUCTURE) {
                ChartRenderMode.TV_WEB
            } else {
                ChartRenderMode.BOT_STRUCTURE
            }
        }

        val tfMap = mapOf(
            "5m" to binding.chipFs5m,
            "15m" to binding.chipFs15m,
            "1h" to binding.chipFs1h,
            "4h" to binding.chipFs4h,
            "1d" to binding.chipFs1d
        )
        tfMap.forEach { (tf, chip) ->
            chip.setOnClickListener {
                viewLifecycleOwner.lifecycleScope.launch(exceptionHandler) {
                    container.selectTradingSettingsUseCase(timeframe = tf)
                }
            }
        }

        val marketFlow = combine(
            container.marketRepository.session,
            container.marketRepository.livePrice,
            container.marketRepository.candles,
            container.marketRepository.recommendation,
            container.marketRepository.tickers
        ) { sess, live, candles, rec, tickers ->
            val matchedRec = rec?.takeIf {
                it.symbol.equals(sess.activeSymbol, ignoreCase = true) &&
                    it.timeframe.equals(sess.timeframe, ignoreCase = true)
            }
            val pct = tickers.firstOrNull { it.symbol.equals(sess.activeSymbol, ignoreCase = true) }?.change24h
                ?: matchedRec?.change24h ?: 0.0
            MarketCore(sess, live, candles, matchedRec, pct)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    marketFlow,
                    container.portfolioRepository.positions,
                    container.featureFlags.config,
                    modeFlow
                ) { m, positions, flags, mode ->
                    val isMt5 = m.session.platform.isMt5
                    val effectiveMode = if (isMt5) ChartRenderMode.BOT_STRUCTURE else mode
                    val isExnessLive = if (isMt5) {
                        container.resolveTradeChartSymbolUseCase.isExnessLiveFeedActive()
                    } else {
                        false
                    }
                    val exnessQuote = if (isMt5) {
                        container.resolveTradeChartSymbolUseCase.getExnessQuoteSnapshot(m.session.activeSymbol)
                    } else {
                        null
                    }
                    FullscreenSnapshot(
                        session = m.session,
                        live = m.live,
                        candles = m.candles,
                        recommendation = m.recommendation,
                        positions = positions,
                        change24h = m.change24h,
                        tvAllowed = flags.isEnabled(FeatureFlagKey.TRADINGVIEW_WEBVIEW_ENABLED),
                        chartMode = effectiveMode,
                        exnessQuote = exnessQuote,
                        isExnessLiveFeed = isExnessLive
                    )
                }.collect { snap ->
                    latestSnapshot = snap
                    render(snap, tfMap)
                }
            }
        }
    }

    private fun render(snap: FullscreenSnapshot, tfMap: Map<String, TextView>) {
        val sess = snap.session
        binding.tvFsSymbol.text = "${sess.activeSymbol} • ${sess.timeframe.uppercase(Locale.US)} • ${sess.marketMode.id}"
        val price = if (snap.live.price > 0.0) snap.live.price else (snap.recommendation?.currentPrice ?: 0.0)
        binding.tvFsPrice.text = "${PriceFormatter.formatSmartPrice(price)} (${UiExtensions.formatSignedPct(snap.change24h)})"
        binding.tvFsPrice.setTextColor(UiExtensions.pnlColor(requireContext(), snap.change24h))

        tfMap.forEach { (tf, chip) ->
            UiExtensions.applySelectablePill(chip, sess.timeframe.equals(tf, ignoreCase = true))
        }
        if (sess.platform.isMt5) {
            UiExtensions.applyExnessChartPill(binding.btnFsChartModeToggle, snap.isExnessLiveFeed)
        } else {
            UiExtensions.applyChartModePill(binding.btnFsChartModeToggle, snap.chartMode)
        }

        renderTradingView(snap, price)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderTradingView(snap: FullscreenSnapshot, price: Double) {
        val isMt5 = snap.session.platform.isMt5
        val effectiveMode = if (isMt5) ChartRenderMode.BOT_STRUCTURE else snap.chartMode
        val exnessQuote = if (isMt5) snap.exnessQuote else null
        val tvSymbol = requireContext().appContainer.resolveTradeChartSymbolUseCase
            .toTradingViewSymbol(
                symbol = snap.session.activeSymbol,
                platform = snap.session.platform,
                marketMode = snap.session.marketMode
            )
        if (isMt5) {
            val tfUpper = snap.session.timeframe.uppercase(Locale.US)
            binding.tvFsChartSourceBadge.text = when {
                snap.isExnessLiveFeed && exnessQuote != null &&
                    exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0 ->
                    "⚡ Exness MT5 • ${snap.session.activeSymbol} $tfUpper • Bid ${PriceFormatter.formatSmartPrice(exnessQuote.bid)} / Ask ${PriceFormatter.formatSmartPrice(exnessQuote.ask)}"
                snap.isExnessLiveFeed ->
                    "⚡ Exness MT5 • ${snap.session.activeSymbol} $tfUpper"
                exnessQuote != null && exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0 ->
                    "📡 Spot BBO • ${snap.session.activeSymbol} $tfUpper • Bid ${PriceFormatter.formatSmartPrice(exnessQuote.bid)} / Ask ${PriceFormatter.formatSmartPrice(exnessQuote.ask)}"
                else ->
                    "⚡ MT5 Realtime • ${snap.session.activeSymbol} $tfUpper"
            }
        } else {
            binding.tvFsChartSourceBadge.text = "📊 $tvSymbol"
        }

        if (!snap.tvAllowed) {
            binding.fsTradingViewContainer.visibility = View.GONE
            binding.layoutFsRamSaverChart.visibility = View.VISIBLE
            binding.tvFsRamSaverTitle.text = if (isMt5) {
                "⚡ Chế Độ Tiết Kiệm RAM (Biểu Đồ Exness MT5 Tạm Tắt)"
            } else {
                "⚡ Chế Độ Tiết Kiệm RAM (TradingView Tạm Tắt)"
            }
            binding.btnFsEnableTv.text = if (isMt5) {
                "⚡ Bật Lại Biểu Đồ Exness MT5"
            } else {
                "📈 Bật Lại Biểu Đồ TradingView"
            }
            destroyLazyWebView()

            val lastCandle = snap.candles.lastOrNull()
            val rec = snap.recommendation
            val e21 = rec?.ema21?.takeIf { it > 0.0 } ?: lastCandle?.ema21?.takeIf { it.isFinite() } ?: 0.0
            val e50 = rec?.ema50?.takeIf { it > 0.0 } ?: lastCandle?.ema50?.takeIf { it.isFinite() } ?: 0.0
            val e200 = rec?.ema200?.takeIf { it > 0.0 } ?: lastCandle?.ema200?.takeIf { it.isFinite() } ?: 0.0
            val activePos = snap.positions.firstOrNull {
                it.symbol.equals(snap.session.activeSymbol, ignoreCase = true)
            }
            val levelsLine = when {
                activePos != null -> {
                    val slTag = if (activePos.trailingActivated) "Trail SL" else "SL"
                    "Vị thế ${activePos.side.id}: Entry ${PriceFormatter.formatSmartPrice(activePos.entryPrice)} • " +
                        "$slTag ${PriceFormatter.formatSmartPrice(activePos.stopLoss)} • " +
                        "TP ${PriceFormatter.formatSmartPrice(activePos.takeProfit)}"
                }
                rec != null -> {
                    "Bot ${rec.recommendedSide.id}: Entry ${PriceFormatter.formatSmartPrice(rec.recommendedEntry)} • " +
                        "SL ${PriceFormatter.formatSmartPrice(rec.stopLoss)} • " +
                        "TP2 ${PriceFormatter.formatSmartPrice(rec.tp2Price)}"
                }
                else -> "Đang tải tín hiệu 8 Lớp & ICT..."
            }
            binding.tvFsRamSaverSummary.text =
                "Giá: ${PriceFormatter.formatSmartPrice(price)}\n" +
                    "E21: ${PriceFormatter.formatSmartPrice(e21)} • E50: ${PriceFormatter.formatSmartPrice(e50)} • E200: ${PriceFormatter.formatSmartPrice(e200)}\n" +
                    levelsLine
            return
        }

        binding.layoutFsRamSaverChart.visibility = View.GONE
        binding.fsTradingViewContainer.visibility = View.VISIBLE

        val web = lazyWebView ?: WebView(requireContext()).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webViewClient = UiExtensions.createSafeTradingViewWebViewClient(
                onPageReady = { url -> onWebViewPageReady(url) }
            )
            setBackgroundColor(0xFF0B0E11.toInt())
            binding.fsTradingViewContainer.removeAllViews()
            binding.fsTradingViewContainer.addView(this)
            lazyWebView = this
        }

        if (effectiveMode == ChartRenderMode.BOT_STRUCTURE) {
            lastTvKey = ""
            if (loadedMode != ChartRenderMode.BOT_STRUCTURE) {
                loadedMode = ChartRenderMode.BOT_STRUCTURE
                botHtmlReady = false
                lastStructureFullKey = ""
                lastStructureTickKey = ""
                val activePos = snap.positions.firstOrNull {
                    it.symbol.equals(snap.session.activeSymbol, ignoreCase = true)
                }
                val initialJson = ChartStructureOverlayBuilder.buildPayloadJson(
                    symbol = snap.session.activeSymbol,
                    timeframe = snap.session.timeframe,
                    candles = snap.candles,
                    livePrice = price,
                    recommendation = snap.recommendation,
                    activePosition = activePos,
                    exnessQuote = exnessQuote
                )
                val html = TradingViewLightweightHtml.buildHtml(requireContext(), initialJson)
                web.loadDataWithBaseURL(
                    TradingViewLightweightHtml.BASE_URL,
                    html,
                    "text/html",
                    "UTF-8",
                    null
                )
            } else if (botHtmlReady) {
                pushBotStructureToWebView(web, snap, price)
            }
        } else {
            // Binance platform (Spot & Futures)
            botHtmlReady = false
            lastStructureFullKey = ""
            lastStructureTickKey = ""
            val tvKey = "TV_WEB|$tvSymbol|${snap.session.timeframe}"
            if (loadedMode != ChartRenderMode.TV_WEB || tvKey != lastTvKey) {
                loadedMode = ChartRenderMode.TV_WEB
                lastTvKey = tvKey
                val html = UiExtensions.buildTradingViewEmbedHtml(
                    tvSymbol = tvSymbol,
                    timeframe = snap.session.timeframe,
                    showSideToolbar = true
                )
                web.loadDataWithBaseURL("https://s3.tradingview.com", html, "text/html", "UTF-8", null)
            }
        }
    }

    private fun onWebViewPageReady(url: String?) {
        val web = lazyWebView ?: return
        val snap = latestSnapshot ?: return
        if (_binding == null || !snap.tvAllowed) return
        if (loadedMode == ChartRenderMode.BOT_STRUCTURE) {
            if (url != null && url.contains("tradingview.com", ignoreCase = true)) return
            botHtmlReady = true
            lastStructureFullKey = ""
            lastStructureTickKey = ""
            val price = if (snap.live.price > 0.0) snap.live.price else (snap.recommendation?.currentPrice ?: 0.0)
            pushBotStructureToWebView(web, snap, price)
        }
    }

    private fun pushBotStructureToWebView(web: WebView, snap: FullscreenSnapshot, price: Double) {
        val activeSymbol = snap.session.activeSymbol
        val timeframe = snap.session.timeframe
        val activePos = snap.positions.firstOrNull {
            it.symbol.equals(activeSymbol, ignoreCase = true)
        }
        val rec = snap.recommendation
        val lastCandle = snap.candles.lastOrNull()
        val exnessQuote = if (snap.session.platform.isMt5) snap.exnessQuote else null

        val recKey = if (rec == null) {
            "none"
        } else {
            "${rec.symbol}|${rec.timeframe}|${rec.recommendedSide.id}|${rec.recommendedEntry}|" +
                "${rec.pullbackEntry}|${rec.stopLoss}|${rec.tp2Price}|${rec.trendStatus}|" +
                "${rec.ict.bullObLow}|${rec.ict.bullObHigh}|${rec.ict.bearObLow}|${rec.ict.bearObHigh}|" +
                "${rec.ict.bullFvgLow}|${rec.ict.bullFvgHigh}|${rec.ict.bearFvgLow}|${rec.ict.bearFvgHigh}|" +
                "${rec.ict.bullOte62}|${rec.ict.bullOte79}|${rec.ict.bearOte62}|${rec.ict.bearOte79}"
        }
        val posKey = if (activePos == null) {
            "none"
        } else {
            "${activePos.id}|${activePos.side.id}|${activePos.entryPrice}|${activePos.takeProfit}"
        }
        val fullKey = "${snap.session.platform.id}|${snap.isExnessLiveFeed}|$activeSymbol|$timeframe|${snap.candles.size}|${lastCandle?.timestampMs ?: 0L}|$recKey|$posKey"
        val exnessKey = if (exnessQuote != null && exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0) {
            "${exnessQuote.isLiveExness}|${PriceFormatter.formatRawPrice(exnessQuote.bid)}|${PriceFormatter.formatRawPrice(exnessQuote.ask)}"
        } else {
            "none"
        }
        val tickKey = "${PriceFormatter.formatRawPrice(price)}|" +
            "${PriceFormatter.formatRawPrice(activePos?.stopLoss ?: 0.0)}|" +
            "${activePos?.breakevenActivated ?: false}|${activePos?.trailingActivated ?: false}|" +
            "${activePos?.trailingReason.orEmpty()}|$exnessKey"

        if (fullKey != lastStructureFullKey) {
            lastStructureFullKey = fullKey
            lastStructureTickKey = tickKey
            val json = ChartStructureOverlayBuilder.buildPayloadJson(
                symbol = activeSymbol,
                timeframe = timeframe,
                candles = snap.candles,
                livePrice = price,
                recommendation = rec,
                activePosition = activePos,
                exnessQuote = exnessQuote
            )
            val safeJson = TradingViewLightweightHtml.sanitizeJsonForJs(json)
            web.evaluateJavascript("window.quantSetFullData && window.quantSetFullData($safeJson);", null)
        } else if (tickKey != lastStructureTickKey) {
            lastStructureTickKey = tickKey
            val tickJson = ChartStructureOverlayBuilder.buildLiveTickJson(
                candles = snap.candles,
                livePrice = price,
                recommendation = rec,
                activePosition = activePos,
                exnessQuote = exnessQuote,
                timeframe = timeframe,
                chartKey = ChartStructureOverlayBuilder.buildChartKey(activeSymbol, timeframe)
            )
            val safeTickJson = TradingViewLightweightHtml.sanitizeJsonForJs(tickJson)
            web.evaluateJavascript("window.quantUpdateLiveTick && window.quantUpdateLiveTick($safeTickJson);", null)
        }
    }

    private fun destroyLazyWebView() {
        val web = lazyWebView
        lazyWebView = null
        loadedMode = null
        botHtmlReady = false
        lastTvKey = ""
        lastStructureFullKey = ""
        lastStructureTickKey = ""
        if (web == null) return
        web.stopLoading()
        web.loadUrl("about:blank")
        web.clearHistory()
        web.clearCache(false)
        web.removeAllViews()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        _binding?.fsTradingViewContainer?.removeAllViews()
    }

    override fun onResume() {
        super.onResume()
        lazyWebView?.onResume()
    }

    override fun onPause() {
        lazyWebView?.onPause()
        super.onPause()
    }

    override fun onDismiss(dialog: DialogInterface) {
        destroyLazyWebView()
        if (isAdded) {
            val resultMode = if (latestSnapshot?.session?.platform?.isMt5 == true) {
                ChartRenderMode.BOT_STRUCTURE
            } else {
                modeFlow.value
            }
            val result = Bundle().apply {
                putString(EXTRA_CHART_MODE, resultMode.id)
            }
            parentFragmentManager.setFragmentResult(RESULT_DISMISSED, result)
        }
        super.onDismiss(dialog)
    }

    override fun onDestroyView() {
        destroyLazyWebView()
        _binding = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "FullscreenChartDialog"
        const val RESULT_DISMISSED = "fullscreen_chart_dismissed"
        const val EXTRA_CHART_MODE = "extra_chart_mode"
        private const val ARG_CHART_MODE = "arg_chart_mode"

        fun newInstance(chartMode: ChartRenderMode = ChartRenderMode.BOT_STRUCTURE): FullscreenChartDialog =
            FullscreenChartDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_CHART_MODE, chartMode.id)
                }
            }
    }
}
