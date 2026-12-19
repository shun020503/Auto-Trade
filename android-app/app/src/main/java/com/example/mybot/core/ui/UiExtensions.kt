package com.example.mybot.core.ui

import android.content.Context
import android.content.DialogInterface
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.example.mybot.R
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.ChartRenderMode
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.StopLossHistoryEntry
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.databinding.DialogEditTpslBinding
import com.example.mybot.databinding.DialogSlHistoryBinding
import com.example.mybot.databinding.ItemSlHistoryEntryBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java.util.Locale
import kotlin.math.abs

/**
 * Shared pure-presentation UI utilities used across all isolated feature modules.
 * Depends strictly on `core/contracts` and `core/common` — ZERO feature imports.
 */
object UiExtensions {

    private val SAFE_TV_PARAM_REGEX = Regex("""[^A-Za-z0-9:._\-/]""")
    private val THOUSANDS_COMMA_REGEX = Regex("""^[+-]?\d{1,3}(,\d{3})+$""")

    /**
     * Locale-tolerant numeric input parser supporting US thousands separators (`1,000`, `10,000.50`),
     * Vietnamese/European decimal commas (`100,5`, `1.000,50`), and optional leading `$` or spaces.
     * Returns `null` on empty, malformed, `NaN`, or `Infinity` inputs.
     */
    fun parseDecimalAmount(rawInput: String?): Double? {
        val cleaned = rawInput?.trim()?.removePrefix("$")?.replace(" ", "").orEmpty()
        if (cleaned.isEmpty()) return null
        val normalized = when {
            cleaned.contains(",") && cleaned.contains(".") -> {
                if (cleaned.lastIndexOf(',') > cleaned.lastIndexOf('.')) {
                    cleaned.replace(".", "").replace(",", ".")
                } else {
                    cleaned.replace(",", "")
                }
            }
            cleaned.contains(",") -> {
                if (cleaned.count { it == ',' } > 1 || THOUSANDS_COMMA_REGEX.matches(cleaned)) {
                    cleaned.replace(",", "")
                } else {
                    cleaned.replace(",", ".")
                }
            }
            else -> cleaned
        }
        return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    /**
     * Compact Top App Bar badge label that never clips the trailing dropdown indicator `▾`.
     */
    fun platformPillLabel(platform: TradingPlatform, env: AccountEnv): String {
        val envShort = when {
            platform.isMt5 && env.isTestnet -> "DEMO"
            platform.isMt5 -> "LIVE"
            env.isTestnet -> "TESTNET"
            else -> "MAINNET"
        }
        return "${platform.shortBadge} • $envShort ▾"
    }

    fun applyGradeBadge(view: TextView, grade: String) {
        val ctx = view.context
        val g = grade.trim().uppercase(Locale.US)
        view.text = "Hạng $g"
        when {
            g.startsWith("A+") || g == "A" -> {
                view.setBackgroundResource(R.drawable.bg_pill_bull)
                view.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            g.startsWith("B") -> {
                view.setBackgroundResource(R.drawable.bg_pill_gold)
                view.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
            }
            else -> {
                view.setBackgroundResource(R.drawable.bg_pill_muted)
                view.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
        }
    }

    fun applySideBadge(view: TextView, side: TradeSide, prefix: String = "") {
        val ctx = view.context
        view.text = if (side == TradeSide.LONG) "${prefix}LONG" else "${prefix}SHORT"
        if (side == TradeSide.LONG) {
            view.setBackgroundResource(R.drawable.bg_pill_bull)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            view.setBackgroundResource(R.drawable.bg_pill_bear)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        }
    }

    fun applySelectablePill(view: TextView, selected: Boolean) {
        val ctx = view.context
        if (selected) {
            view.setBackgroundResource(R.drawable.bg_pill_gold)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            view.setBackgroundResource(R.drawable.bg_pill_surface)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
    }

    fun applyChartModePill(view: TextView, mode: ChartRenderMode) {
        val ctx = view.context
        view.text = mode.labelVi
        if (mode == ChartRenderMode.BOT_STRUCTURE) {
            view.setBackgroundResource(R.drawable.bg_pill_gold)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            view.setBackgroundResource(R.drawable.bg_pill_info)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
        }
    }

    fun applyExnessChartPill(view: TextView, isLiveFeed: Boolean) {
        val ctx = view.context
        if (isLiveFeed) {
            view.text = "⚡ Exness API"
            view.setBackgroundResource(R.drawable.bg_pill_gold)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        } else {
            view.text = "⚡ Exness Demo"
            view.setBackgroundResource(R.drawable.bg_pill_info)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
        }
    }

    fun timeframeStyleLabel(timeframe: String): String = when (timeframe.trim().lowercase(Locale.US)) {
        "1m" -> "Scalp 1M"
        "3m" -> "Scalp 3M"
        "5m" -> "Scalp 5M"
        "15m" -> "Intraday 15M"
        "30m" -> "Intraday 30M"
        "1h" -> "Intraday 1H"
        "4h" -> "Swing 4H"
        "1d" -> "Macro 1D"
        "1w" -> "Macro 1W"
        else -> "Swing ${timeframe.trim().uppercase(Locale.US).ifBlank { "4H" }}"
    }

    fun pnlColor(context: Context, value: Double): Int = when {
        !value.isFinite() -> ContextCompat.getColor(context, R.color.text_secondary)
        value > 0.0001 -> ContextCompat.getColor(context, R.color.bull_green)
        value < -0.0001 -> ContextCompat.getColor(context, R.color.bear_red)
        else -> ContextCompat.getColor(context, R.color.text_secondary)
    }

    fun formatSignedPct(pct: Double): String {
        if (!pct.isFinite()) return "0.00%"
        val sign = if (pct > 0.0) "+" else ""
        return String.format(Locale.US, "%s%.2f%%", sign, pct)
    }

    /**
     * Formats the compact gold quick-switch banner text summarizing open positions running
     * in non-foreground `(platform, env)` sessions.
     */
    fun formatBackgroundSessionsBannerText(sessions: List<BackgroundSessionSummary>): String {
        if (sessions.isEmpty()) return ""
        val totalCount = sessions.sumOf { it.openPositionsCount }
        val breakdown = if (sessions.size <= 2) {
            sessions.joinToString(", ") { "${it.label}: ${it.openPositionsCount}" }
        } else {
            val topTwo = sessions.take(2).joinToString(", ") { "${it.label}: ${it.openPositionsCount}" }
            "$topTwo, +${sessions.size - 2} phiên"
        }
        return "🔄 Còn $totalCount lệnh đang chạy nền ($breakdown) — Chạm để xem ▸"
    }

    /**
     * Binance-Pro dark picker dialog listing all non-foreground sessions with open positions
     * monitored in the background. Clicking any session card dismisses the dialog and switches to it.
     */
    fun showBackgroundSessionsDialog(
        context: Context,
        sessions: List<BackgroundSessionSummary>,
        onSelectSession: (TradingPlatform, AccountEnv) -> Unit
    ): AlertDialog? {
        if (sessions.isEmpty()) return null

        val density = context.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density + 0.5f).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg_surface))
            setPadding(dp(16f), dp(16f), dp(16f), dp(10f))
        }

        val tvTitle = TextView(context).apply {
            text = "🔄 Lệnh Đang Chạy Nền Ở Phiên Khác"
            setTextColor(ContextCompat.getColor(context, R.color.binance_gold))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(
            tvTitle,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val tvSubtitle = TextView(context).apply {
            text = "Các lệnh dưới đây vẫn đang được tự động cập nhật giá, theo dõi SL/TP, Auto-BE & Trailing SL chạy nền. Chạm vào phiên bất kỳ để chuyển sang xem ngay:"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.25f)
        }
        root.addView(
            tvSubtitle,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6f)
                bottomMargin = dp(6f)
            }
        )

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val rippleOut = TypedValue()
        val hasRipple = context.theme.resolveAttribute(
            android.R.attr.selectableItemBackground,
            rippleOut,
            true
        ) && rippleOut.resourceId != 0

        var dialogRef: AlertDialog? = null
        var selectionHandled = false
        val goldColor = ContextCompat.getColor(context, R.color.binance_gold)
        val primaryColor = ContextCompat.getColor(context, R.color.text_primary)
        val secondaryColor = ContextCompat.getColor(context, R.color.text_secondary)

        sessions.forEach { session ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_input_box)
                minimumHeight = dp(56f)
                setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                isClickable = true
                isFocusable = true
                if (hasRipple) {
                    foreground = ContextCompat.getDrawable(context, rippleOut.resourceId)
                }
                setOnClickListener {
                    if (selectionHandled) return@setOnClickListener
                    selectionHandled = true
                    dialogRef?.dismiss()
                    onSelectSession(session.platform, session.env)
                }
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            val line1Raw = "${session.label}  •  ${session.openPositionsCount} vị thế"
            val line1Span = SpannableString(line1Raw).apply {
                if (session.label.isNotEmpty()) {
                    setSpan(
                        ForegroundColorSpan(goldColor),
                        0,
                        session.label.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                if (session.label.length < line1Raw.length) {
                    setSpan(
                        ForegroundColorSpan(primaryColor),
                        session.label.length,
                        line1Raw.length,
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
            }
            val tvLine1 = TextView(context).apply {
                text = line1Span
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, Typeface.BOLD)
            }
            textCol.addView(
                tvLine1,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )

            val symbolsText = session.symbolsPreview.ifBlank { "Vị thế mở" }
            val safePnl = session.unrealizedPnlUsd.takeIf { it.isFinite() } ?: 0.0
            val pnlValueStr = "${PriceFormatter.formatUsdt(safePnl, signed = true)} ${session.quoteCurrency}"
            val prefixStr = "$symbolsText  •  PnL: "
            val line2Raw = "$prefixStr$pnlValueStr"
            val pnlCol = pnlColor(context, safePnl)
            val line2Span = SpannableString(line2Raw).apply {
                setSpan(
                    ForegroundColorSpan(secondaryColor),
                    0,
                    prefixStr.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    ForegroundColorSpan(pnlCol),
                    prefixStr.length,
                    line2Raw.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    StyleSpan(Typeface.BOLD),
                    prefixStr.length,
                    line2Raw.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            val tvLine2 = TextView(context).apply {
                text = line2Span
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setLineSpacing(0f, 1.15f)
            }
            textCol.addView(
                tvLine2,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(3f)
                }
            )

            row.addView(
                textCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            val tvArrow = TextView(context).apply {
                text = "▸"
                setTextColor(goldColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(typeface, Typeface.BOLD)
            }
            row.addView(
                tvArrow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8f)
                }
            )

            listContainer.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8f)
                }
            )
        }

        val scrollView = ScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                listContainer,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val dialog = MaterialAlertDialogBuilder(context, R.style.QuantAlertDialog)
            .setView(root)
            .setNegativeButton("Đóng", null)
            .create()
        dialogRef = dialog
        dialog.show()
        return dialog
    }

    fun showQuantSnackbar(
        rootView: View,
        message: String,
        isError: Boolean = false,
        anchorView: View? = null
    ) {
        val ctx = rootView.context
        val snackbar = Snackbar.make(rootView, message, Snackbar.LENGTH_SHORT)
        if (anchorView != null && anchorView.isVisible) {
            snackbar.anchorView = anchorView
        }
        val bgColor = if (isError) {
            ContextCompat.getColor(ctx, R.color.bear_red)
        } else {
            ContextCompat.getColor(ctx, R.color.bg_card_elevated)
        }
        val textColor = if (isError) {
            ContextCompat.getColor(ctx, R.color.white)
        } else {
            ContextCompat.getColor(ctx, R.color.binance_gold)
        }
        snackbar.setBackgroundTint(bgColor)
        snackbar.setTextColor(textColor)
        snackbar.show()
    }

    fun showConfirmDialog(
        context: Context,
        title: String,
        message: String,
        positiveText: String,
        negativeText: String = "Hủy",
        onConfirm: () -> Unit
    ) {
        MaterialAlertDialogBuilder(context, R.style.QuantAlertDialog)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveText) { _, _ -> onConfirm() }
            .setNegativeButton(negativeText, null)
            .show()
    }

    /**
     * Binance-Pro dark dialog allowing traders to set any custom Demo balance ($100, $500, $1,000, $10,000, etc.)
     * instead of a fixed $10k balance.
     */
    fun showCustomDemoBalanceDialog(
        context: Context,
        quoteCurrency: String = "USDT",
        currentBalance: Double = 10000.0,
        onConfirmBalance: (Double) -> Unit
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(value: Float): Int = (value * density + 0.5f).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(context, R.color.bg_card))
            setPadding(dp(16f), dp(16f), dp(16f), dp(10f))
        }

        val tvHeader = TextView(context).apply {
            text = "⚖️ Đặt Vốn Demo ($quoteCurrency)"
            setTextColor(ContextCompat.getColor(context, R.color.binance_gold))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(
            tvHeader,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val tvHint = TextView(context).apply {
            text = "Nhập số vốn Demo muốn thử nghiệm (từ \$10 trở lên, ví dụ \$100 để test chia vốn thực chiến). Sẽ đóng các vị thế Demo đang mở."
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setLineSpacing(0f, 1.25f)
        }
        root.addView(
            tvHint,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6f)
            }
        )

        val tvLabel = TextView(context).apply {
            text = "Số vốn Demo ($quoteCurrency)"
            setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(
            tvLabel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12f)
            }
        )

        val initialAmt = currentBalance.takeIf { it.isFinite() && it >= 10.0 } ?: 10000.0
        val initialText = if (abs(initialAmt - initialAmt.toLong().toDouble()) < 0.0001) {
            initialAmt.toLong().toString()
        } else {
            String.format(Locale.US, "%.2f", initialAmt)
        }

        val etAmount = EditText(context).apply {
            setBackgroundResource(R.drawable.bg_input_field)
            setTextColor(ContextCompat.getColor(context, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
            hint = "VD: 100 hoặc 10000"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true
            minHeight = dp(44f)
            setPadding(dp(12f), 0, dp(12f), 0)
            setText(initialText)
            setSelection(initialText.length)
        }
        root.addView(
            etAmount,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply {
                topMargin = dp(4f)
            }
        )

        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presets = listOf(
            100.0 to "\$100",
            500.0 to "\$500",
            1000.0 to "\$1,000",
            10000.0 to "\$10,000"
        )
        val chipViews = ArrayList<Pair<Double, TextView>>(presets.size)

        fun syncChipHighlights() {
            val entered = parseDecimalAmount(etAmount.text?.toString())
            chipViews.forEach { (presetVal, tv) ->
                applySelectablePill(tv, entered != null && abs(entered - presetVal) < 0.01)
            }
        }

        presets.forEachIndexed { idx, (presetVal, label) ->
            val chip = TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(typeface, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val str = presetVal.toLong().toString()
                    etAmount.error = null
                    etAmount.setText(str)
                    etAmount.setSelection(str.length)
                    syncChipHighlights()
                }
            }
            chipViews.add(presetVal to chip)
            chipsRow.addView(
                chip,
                LinearLayout.LayoutParams(0, dp(30f), 1f).apply {
                    if (idx < presets.lastIndex) {
                        marginEnd = dp(6f)
                    }
                }
            )
        }

        root.addView(
            chipsRow,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            }
        )

        etAmount.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                etAmount.error = null
                syncChipHighlights()
            }
        })
        syncChipHighlights()

        val dialog = MaterialAlertDialogBuilder(context, R.style.QuantAlertDialog)
            .setView(root)
            .setPositiveButton("✅ Đặt Vốn Demo", null)
            .setNegativeButton("Hủy", null)
            .create()
        dialog.show()
        dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
            val entered = parseDecimalAmount(etAmount.text?.toString())
            when {
                entered == null -> {
                    etAmount.error = "Nhập số tiền hợp lệ (VD: 100 hoặc 10000)"
                    etAmount.requestFocus()
                }
                entered < 10.0 -> {
                    etAmount.error = "Số vốn Demo tối thiểu là \$10 $quoteCurrency"
                    etAmount.requestFocus()
                }
                entered > 100_000_000.0 -> {
                    etAmount.error = "Số vốn Demo tối đa là \$100,000,000 $quoteCurrency"
                    etAmount.requestFocus()
                }
                else -> {
                    etAmount.error = null
                    dialog.dismiss()
                    onConfirmBalance(entered)
                }
            }
        }
    }

    /**
     * Shared Binance-Pro in-place Edit TP/SL dialog with live projected SL/TP PnL readout.
     * Used by both Trade inline positions and Wallet positions without cross-feature imports.
     */
    fun showEditPositionTpSlDialog(
        context: Context,
        inflater: LayoutInflater,
        pos: PositionItem,
        onSave: (newSl: Double, newTp: Double) -> Unit
    ) {
        val dlgBinding = DialogEditTpslBinding.inflate(inflater)
        val unit = if (pos.isLotUnit) "Lot" else "Coin"
        dlgBinding.tvEditHeader.text = "✏️ Sửa TP/SL • ${pos.symbol} (${pos.side.id})"
        dlgBinding.tvEditEntryInfo.text =
            "Giá Vào: ${PriceFormatter.formatSmartPrice(pos.entryPrice)} • " +
                "Mark: ${PriceFormatter.formatSmartPrice(pos.markPrice)} • " +
                "KL: ${PriceFormatter.formatAmount(pos.amount, pos.isLotUnit)} $unit"

        if (pos.stopLoss > 0.0) dlgBinding.etDialogSl.setText(PriceFormatter.formatRawPrice(pos.stopLoss))
        if (pos.takeProfit > 0.0) dlgBinding.etDialogTp.setText(PriceFormatter.formatRawPrice(pos.takeProfit))

        val vpp = if (pos.valuePerPoint > 0.0) pos.valuePerPoint else pos.contractSize.coerceAtLeast(1.0)

        fun updateLivePnlPreview() {
            val sl = dlgBinding.etDialogSl.text?.toString()?.trim()?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
            val tp = dlgBinding.etDialogTp.text?.toString()?.trim()?.replace(",", ".")?.toDoubleOrNull() ?: 0.0

            if (sl > 0.0) {
                val slDiff = if (pos.side == TradeSide.LONG) (sl - pos.entryPrice) else (pos.entryPrice - sl)
                val slPnl = slDiff * pos.amount * vpp
                dlgBinding.tvDialogSlPnl.text =
                    "Dự kiến PnL chạm SL: ${PriceFormatter.formatUsdt(slPnl, signed = true)} ${pos.quoteCurrency}"
                dlgBinding.tvDialogSlPnl.setTextColor(pnlColor(context, slPnl))
            } else {
                dlgBinding.tvDialogSlPnl.text = "Không đặt Stop-Loss"
                dlgBinding.tvDialogSlPnl.setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            }

            if (tp > 0.0) {
                val tpDiff = if (pos.side == TradeSide.LONG) (tp - pos.entryPrice) else (pos.entryPrice - tp)
                val tpPnl = tpDiff * pos.amount * vpp
                dlgBinding.tvDialogTpPnl.text =
                    "Dự kiến PnL chạm TP: ${PriceFormatter.formatUsdt(tpPnl, signed = true)} ${pos.quoteCurrency}"
                dlgBinding.tvDialogTpPnl.setTextColor(pnlColor(context, tpPnl))
            } else {
                dlgBinding.tvDialogTpPnl.text = "Không đặt Take-Profit"
                dlgBinding.tvDialogTpPnl.setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            }
        }

        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateLivePnlPreview()
        }
        dlgBinding.etDialogSl.addTextChangedListener(watcher)
        dlgBinding.etDialogTp.addTextChangedListener(watcher)
        updateLivePnlPreview()

        MaterialAlertDialogBuilder(context, R.style.QuantAlertDialog)
            .setView(dlgBinding.root)
            .setPositiveButton("💾 Lưu TP/SL") { _, _ ->
                val newSl = dlgBinding.etDialogSl.text?.toString()?.trim()?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
                val newTp = dlgBinding.etDialogTp.text?.toString()?.trim()?.replace(",", ".")?.toDoubleOrNull() ?: 0.0
                onSave(newSl, newTp)
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    /**
     * Shared Per-Position & Closed-History Stop-Loss Move History Dialog (`📜 Lịch Sử SL`).
     * Renders every SL adjustment in reverse-chronological order (`Bước #N` down to `Bước #1`).
     */
    fun showStopLossHistoryDialog(
        context: Context,
        inflater: LayoutInflater,
        symbol: String,
        side: TradeSide,
        entryPrice: Double,
        currentSl: Double,
        quoteCurrency: String,
        exchangeStopOrderId: String = "",
        history: List<StopLossHistoryEntry>
    ) {
        val dlgBinding = DialogSlHistoryBinding.inflate(inflater)
        dlgBinding.tvSlHistHeader.text = "📜 Lịch Sử Dời Stop-Loss • $symbol (${side.id})"

        val slText = if (currentSl > 0.0) PriceFormatter.formatSmartPrice(currentSl) else "Chưa đặt"
        val stopOrderTag = if (exchangeStopOrderId.isNotBlank()) {
            " • Binance STOP_MARKET #$exchangeStopOrderId"
        } else {
            ""
        }
        dlgBinding.tvSlHistMeta.text =
            "Giá Vào: ${PriceFormatter.formatSmartPrice(entryPrice)} • SL Hiện Tại: $slText$stopOrderTag"

        if (history.isEmpty()) {
            dlgBinding.tvSlHistSummary.visibility = View.GONE
            dlgBinding.scrollSlHistory.visibility = View.GONE
            dlgBinding.tvSlHistEmpty.visibility = View.VISIBLE
        } else {
            dlgBinding.tvSlHistEmpty.visibility = View.GONE
            dlgBinding.tvSlHistSummary.visibility = View.VISIBLE
            dlgBinding.scrollSlHistory.visibility = View.VISIBLE
            dlgBinding.tvSlHistSummary.text =
                "Tổng cộng ${history.size} bước dời SL (mới nhất ở trên):"

            val orderedDesc = history.withIndex()
                .sortedWith(
                    compareByDescending<IndexedValue<StopLossHistoryEntry>> { it.value.timestampMs }
                        .thenByDescending { it.index }
                )
            val total = orderedDesc.size
            dlgBinding.layoutSlHistoryContainer.removeAllViews()

            orderedDesc.forEachIndexed { displayIdx, indexedEntry ->
                val entry = indexedEntry.value
                val stepNum = total - displayIdx
                val itemBinding = ItemSlHistoryEntryBinding.inflate(
                    inflater,
                    dlgBinding.layoutSlHistoryContainer,
                    false
                )

                val timeDisplay = entry.timeText.ifBlank { "--:--:--" }
                itemBinding.tvSlStepTime.text = "Bước #$stepNum • $timeDisplay"

                val stageText = entry.stageLabel.ifBlank { "Cập nhật SL" }
                itemBinding.tvSlStageBadge.text = stageText
                when {
                    !entry.isRiskReductionOnly && entry.lockedProfitUsd > 0.0001 -> {
                        itemBinding.tvSlStageBadge.setBackgroundResource(R.drawable.bg_pill_bull)
                        itemBinding.tvSlStageBadge.setTextColor(ContextCompat.getColor(context, R.color.bull_green))
                    }
                    entry.isRiskReductionOnly -> {
                        itemBinding.tvSlStageBadge.setBackgroundResource(R.drawable.bg_pill_gold)
                        itemBinding.tvSlStageBadge.setTextColor(ContextCompat.getColor(context, R.color.binance_gold))
                    }
                    else -> {
                        itemBinding.tvSlStageBadge.setBackgroundResource(R.drawable.bg_pill_info)
                        itemBinding.tvSlStageBadge.setTextColor(ContextCompat.getColor(context, R.color.info_blue))
                    }
                }

                val oldSlStr = if (entry.oldStopLoss > 0.0) {
                    PriceFormatter.formatSmartPrice(entry.oldStopLoss)
                } else {
                    "Chưa đặt"
                }
                val newSlStr = if (entry.newStopLoss > 0.0) {
                    PriceFormatter.formatSmartPrice(entry.newStopLoss)
                } else {
                    "Xóa SL"
                }
                val trigStr = if (entry.triggerPrice > 0.0) {
                    " (Giá lúc dời: ${PriceFormatter.formatSmartPrice(entry.triggerPrice)})"
                } else {
                    ""
                }
                itemBinding.tvSlMoveLine.text = "SL: $oldSlStr → $newSlStr$trigStr"
                itemBinding.tvSlReasonLine.text = entry.reasonVi.ifBlank { "Điều chỉnh mức cắt lỗ bảo vệ vị thế" }

                when {
                    !entry.isRiskReductionOnly && entry.lockedProfitUsd > 0.0001 -> {
                        itemBinding.tvSlImpactLine.visibility = View.VISIBLE
                        itemBinding.tvSlImpactLine.text =
                            "🔒 Khóa lãi: +${PriceFormatter.formatUsdt(entry.lockedProfitUsd)} $quoteCurrency"
                        itemBinding.tvSlImpactLine.setTextColor(ContextCompat.getColor(context, R.color.bull_green))
                    }
                    entry.residualRiskUsd > 0.0001 -> {
                        itemBinding.tvSlImpactLine.visibility = View.VISIBLE
                        itemBinding.tvSlImpactLine.text =
                            "🛡️ Rủi ro còn: -${PriceFormatter.formatUsdt(entry.residualRiskUsd)} $quoteCurrency"
                        val colorRes = if (entry.isRiskReductionOnly) R.color.binance_gold else R.color.bear_red
                        itemBinding.tvSlImpactLine.setTextColor(ContextCompat.getColor(context, colorRes))
                    }
                    stageText.contains("BE", ignoreCase = true) ||
                        entry.reasonVi.contains("hòa vốn", ignoreCase = true) -> {
                        itemBinding.tvSlImpactLine.visibility = View.VISIBLE
                        itemBinding.tvSlImpactLine.text = "🛡️ Bảo vệ điểm Hòa Vốn (0.00 $quoteCurrency)"
                        itemBinding.tvSlImpactLine.setTextColor(ContextCompat.getColor(context, R.color.info_blue))
                    }
                    else -> {
                        itemBinding.tvSlImpactLine.visibility = View.GONE
                    }
                }

                dlgBinding.layoutSlHistoryContainer.addView(itemBinding.root)
            }
        }

        MaterialAlertDialogBuilder(context, R.style.QuantAlertDialog)
            .setView(dlgBinding.root)
            .setPositiveButton("Đóng", null)
            .show()
    }

    fun toTradingViewInterval(timeframe: String): String = when (timeframe.lowercase(Locale.US)) {
        "1m" -> "1"
        "5m" -> "5"
        "15m" -> "15"
        "30m" -> "30"
        "1h" -> "60"
        "4h" -> "240"
        "1d" -> "D"
        else -> "240"
    }

    /**
     * Navigation-hardened [WebViewClient] for embedded TradingView charts:
     * supports local `https://appassets.quantterminal.local` base URL for bundled Lightweight Charts,
     * blocks top-level external navigation hijacks, and permits TradingView HTTPS widget subframes.
     */
    fun createSafeTradingViewWebViewClient(
        onPageReady: ((String?) -> Unit)? = null
    ): WebViewClient = object : WebViewClient() {
        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (url != "about:blank") {
                onPageReady?.invoke(url)
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return true
            val raw = uri.toString()
            if (raw == "about:blank") return false
            val scheme = uri.scheme?.lowercase(Locale.US)
            val host = uri.host?.lowercase(Locale.US).orEmpty()
            if (scheme == "https" && host == "appassets.quantterminal.local") return false
            if (request.isForMainFrame) return true
            val allowedHost = host == "tradingview.com" || host.endsWith(".tradingview.com")
            return !(scheme == "https" && allowedHost)
        }
    }

    fun buildTradingViewEmbedHtml(
        tvSymbol: String,
        timeframe: String,
        showSideToolbar: Boolean = false
    ): String {
        val safeSymbol = tvSymbol.trim().replace(SAFE_TV_PARAM_REGEX, "")
        val safeInterval = toTradingViewInterval(timeframe).replace(SAFE_TV_PARAM_REGEX, "")
        val hideSideToolbar = !showSideToolbar
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
              <style>
                html, body { margin: 0; padding: 0; width: 100%; height: 100%; background: #0B0E11; overflow: hidden; }
                .tradingview-widget-container { width: 100%; height: 100%; background: #0B0E11; }
                .tv-offline {
                  display: flex; align-items: center; justify-content: center;
                  width: 100%; height: 100%; box-sizing: border-box; padding: 20px;
                  color: #848E9C; font-family: -apple-system, BlinkMacSystemFont, sans-serif;
                  font-size: 13px; line-height: 1.5; text-align: center;
                }
              </style>
            </head>
            <body>
              <div class="tradingview-widget-container">
                <div id="tv_chart" style="width:100%;height:100%;"></div>
              </div>
              <script src="https://s3.tradingview.com/tv.js"></script>
              <script>
                try {
                  if (typeof TradingView === 'undefined') {
                    throw new Error('TradingView script unavailable');
                  }
                  new TradingView.widget({
                    "autosize": true,
                    "symbol": "$safeSymbol",
                    "interval": "$safeInterval",
                    "timezone": "Asia/Ho_Chi_Minh",
                    "theme": "dark",
                    "style": "1",
                    "locale": "vi_VN",
                    "backgroundColor": "#0B0E11",
                    "gridColor": "#1C222B",
                    "hide_side_toolbar": $hideSideToolbar,
                    "hide_top_toolbar": false,
                    "allow_symbol_change": false,
                    "save_image": false,
                    "enable_publishing": false,
                    "studies": ["STD;EMA"],
                    "container_id": "tv_chart"
                  });
                } catch(e) {
                  document.body.innerHTML = '<div class="tv-offline">Không tải được biểu đồ TradingView Web (kiểm tra kết nối mạng hoặc chuyển sang 🤖 TV Cấu Trúc). Bot vẫn tiếp tục phân tích từ dữ liệu sàn trực tiếp.</div>';
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
