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
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mybot.R
import com.example.mybot.appContainer
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.common.createSafeExceptionHandler
import com.example.mybot.core.contracts.Candle
import com.example.mybot.core.contracts.ExnessQuoteSnapshot
import com.example.mybot.core.contracts.LivePriceState
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.TradingSessionState
import com.example.mybot.core.ui.ChartStructureOverlayBuilder
import com.example.mybot.core.ui.TradingViewLightweightHtml
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.DialogFullscreenChartBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Instant Fullscreen Offline TradingView Lightweight Charts™ v4.2.1 Dialog supporting
 * all 3 platforms (Binance, Exness Direct API & MT5 Bridge) with synced ICT/EMA/Supertrend/SL/TP
 * overlays, live Bid/Ask badge, and 150ms incremental tick streaming.
 */
class FullscreenChartDialog : DialogFragment() {

    private data class FullscreenSnapshot(
        val session: TradingSessionState,
        val live: LivePriceState,
        val candles: List<Candle>,
        val recommendation: TradeRecommendation?,
        val positions: List<PositionItem>,
        val change24h: Double,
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
    private var botHtmlLoaded: Boolean = false
    private var botHtmlReady: Boolean = false
    private var lastStructureFullKey: String = ""
    private var lastStructureTickKey: String = ""

    private var latestSnapshot: FullscreenSnapshot? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, R.style.QuantFullscreenDialog)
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
                    container.portfolioRepository.positions
                ) { m, positions ->
                    val isLotBased = m.session.platform.isLotBased
                    val isExnessLive = if (isLotBased) {
                        container.resolveTradeChartSymbolUseCase.isExnessLiveFeedActive(m.session.platform)
                    } else {
                        false
                    }
                    val exnessQuote = if (isLotBased) {
                        container.resolveTradeChartSymbolUseCase.getExnessQuoteSnapshot(
                            m.session.activeSymbol,
                            m.session.platform
                        )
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

        renderLightweightChart(snap, price)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderLightweightChart(snap: FullscreenSnapshot, price: Double) {
        val ctx = requireContext()
        val platform = snap.session.platform
        val exnessQuote = if (platform.isLotBased) snap.exnessQuote else null
        val hasBidAsk = exnessQuote != null && exnessQuote.bid > 0.0 && exnessQuote.ask > 0.0
        val bidAskPart = if (hasBidAsk) {
            "Bid ${PriceFormatter.formatSmartPrice(exnessQuote!!.bid)} / Ask ${PriceFormatter.formatSmartPrice(exnessQuote.ask)}"
        } else {
            "${snap.session.activeSymbol} ${snap.session.timeframe.uppercase(Locale.US)}"
        }

        binding.tvFsChartSourceBadge.text = when (platform) {
            TradingPlatform.BINANCE -> "⚡ Binance WS • Lightweight Chart"
            TradingPlatform.EXNESS -> if (snap.isExnessLiveFeed) {
                "⚡ Exness Direct WS • $bidAskPart"
            } else {
                "📡 Exness Demo • Spot BBO $bidAskPart"
            }
            TradingPlatform.MT5 -> if (snap.isExnessLiveFeed) {
                "⚡ MT5 Bridge WS (150ms) • $bidAskPart"
            } else {
                "📡 MT5 Demo • Spot BBO $bidAskPart"
            }
        }
        if (platform == TradingPlatform.BINANCE || snap.isExnessLiveFeed) {
            binding.tvFsChartSourceBadge.setBackgroundResource(R.drawable.bg_pill_bull)
            binding.tvFsChartSourceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            binding.tvFsChartSourceBadge.setBackgroundResource(R.drawable.bg_pill_info)
            binding.tvFsChartSourceBadge.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
        }

        val web = lazyWebView ?: WebView(ctx).apply {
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
                onPageReady = { onWebViewPageReady() }
            )
            setBackgroundColor(0xFF0B0E11.toInt())
            binding.fsTradingViewContainer.removeAllViews()
            binding.fsTradingViewContainer.addView(this)
            lazyWebView = this
        }

        if (!botHtmlLoaded) {
            botHtmlLoaded = true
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
            val html = TradingViewLightweightHtml.buildHtml(ctx, initialJson)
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
    }

    private fun onWebViewPageReady() {
        val web = lazyWebView ?: return
        val snap = latestSnapshot ?: return
        if (_binding == null) return
        botHtmlReady = true
        lastStructureFullKey = ""
        lastStructureTickKey = ""
        val price = if (snap.live.price > 0.0) snap.live.price else (snap.recommendation?.currentPrice ?: 0.0)
        pushBotStructureToWebView(web, snap, price)
    }

    private fun pushBotStructureToWebView(web: WebView, snap: FullscreenSnapshot, price: Double) {
        val activeSymbol = snap.session.activeSymbol
        val timeframe = snap.session.timeframe
        val activePos = snap.positions.firstOrNull {
            it.symbol.equals(activeSymbol, ignoreCase = true)
        }
        val rec = snap.recommendation
        val lastCandle = snap.candles.lastOrNull()
        val exnessQuote = if (snap.session.platform.isLotBased) snap.exnessQuote else null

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
        botHtmlLoaded = false
        botHtmlReady = false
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
            parentFragmentManager.setFragmentResult(RESULT_DISMISSED, Bundle.EMPTY)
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

        fun newInstance(): FullscreenChartDialog = FullscreenChartDialog()
    }
}
