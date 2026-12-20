package com.example.mybot.core.ui

import android.content.Context
import android.view.View
import androidx.core.content.ContextCompat
import com.example.mybot.R
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.PositionRrMetrics
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.databinding.ItemPositionCardBinding
import java.util.Locale
import kotlin.math.abs

/**
 * Single Source of Truth (SSOT) binder for `item_position_card.xml`.
 * Shared across `TradePositionsAdapter` (Trade tab) and `PositionAdapter` (Wallet tab)
 * with zero cross-feature imports and full live R:R metrics visualization.
 */
object PositionCardBinder {

    fun bind(b: ItemPositionCardBinding, pos: PositionItem) {
        val ctx = b.root.context

        b.tvPosSymbol.text = pos.symbol
        b.tvPosSide.text = "${pos.side.id} ${pos.leverage}x"
        if (pos.side == TradeSide.LONG) {
            b.tvPosSide.setBackgroundResource(R.drawable.bg_pill_bull)
            b.tvPosSide.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            b.tvPosSide.setBackgroundResource(R.drawable.bg_pill_bear)
            b.tvPosSide.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        }

        when {
            pos.trailingActivated && pos.breakevenActivated -> {
                val tag = pos.trailingReason.ifBlank { "Khóa Lãi" }
                b.tvPosBeBadge.visibility = View.VISIBLE
                b.tvPosBeBadge.text = "🛡️ TRAIL • $tag"
                b.tvPosBeBadge.setBackgroundResource(R.drawable.bg_pill_bull)
                b.tvPosBeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            pos.trailingActivated -> {
                val tag = pos.trailingReason.ifBlank { "Giảm Rủi Ro" }
                b.tvPosBeBadge.visibility = View.VISIBLE
                b.tvPosBeBadge.text = "🛡️ $tag"
                b.tvPosBeBadge.setBackgroundResource(R.drawable.bg_pill_gold)
                b.tvPosBeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
            }
            pos.breakevenActivated -> {
                b.tvPosBeBadge.visibility = View.VISIBLE
                b.tvPosBeBadge.text = "🛡️ BE"
                b.tvPosBeBadge.setBackgroundResource(R.drawable.bg_pill_info)
                b.tvPosBeBadge.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            }
            else -> {
                b.tvPosBeBadge.visibility = View.GONE
            }
        }

        val syncTag = if (pos.syncedFromExchange) " • Đồng bộ sàn" else ""
        b.tvPosMeta.text =
            "${pos.marketMode.id}$syncTag • ${pos.entryTime.ifBlank { "--:--" }} • Ký quỹ: ${PriceFormatter.formatUsdt(pos.marginUsed)} ${pos.quoteCurrency}"

        val pnl = pos.unrealizedPnl()
        val roe = pos.roePct()
        val color = UiExtensions.pnlColor(ctx, pnl)
        b.tvPosPnl.text = "${PriceFormatter.formatUsdt(pnl, signed = true)} ${pos.quoteCurrency}"
        b.tvPosPnl.setTextColor(color)
        if (pos.isLotUnit && pos.entryPrice > 0.0 && pos.markPrice > 0.0) {
            val priceDelta = if (pos.side == TradeSide.LONG) {
                pos.markPrice - pos.entryPrice
            } else {
                pos.entryPrice - pos.markPrice
            }
            val pips = PriceFormatter.priceDeltaToPips(pos.symbol, priceDelta)
            b.tvPosRoe.text = String.format(
                Locale.US,
                "ROE %s • %s",
                UiExtensions.formatSignedPct(roe),
                PriceFormatter.formatPips(pips, signed = true)
            )
        } else {
            b.tvPosRoe.text = String.format(Locale.US, "ROE %s", UiExtensions.formatSignedPct(roe))
        }
        b.tvPosRoe.setTextColor(color)

        val unit = if (pos.isLotUnit) "Lot" else "Coin"
        b.tvPosSize.text = "${PriceFormatter.formatAmount(pos.amount, pos.isLotUnit)} $unit"
        b.tvPosEntry.text = PriceFormatter.formatSmartPrice(pos.entryPrice)
        b.tvPosMark.text = PriceFormatter.formatSmartPrice(pos.markPrice)
        b.tvPosLiq.text = if (pos.liqPrice > 0.0) PriceFormatter.formatSmartPrice(pos.liqPrice) else "--"
        b.tvPosSl.text = if (pos.stopLoss > 0.0) PriceFormatter.formatSmartPrice(pos.stopLoss) else "Chưa đặt"
        val slColorRes = when {
            pos.trailingActivated && pos.breakevenActivated -> R.color.bull_green
            pos.trailingActivated -> R.color.binance_gold
            pos.breakevenActivated -> R.color.info_blue
            else -> R.color.bear_red
        }
        b.tvPosSl.setTextColor(ContextCompat.getColor(ctx, slColorRes))
        b.tvPosTp.text = if (pos.takeProfit > 0.0) PriceFormatter.formatSmartPrice(pos.takeProfit) else "Chưa đặt"

        bindRrStrip(ctx, b, pos, pos.computeRrMetrics())

        b.btnPosSlHistory.text = if (pos.slHistory.isNotEmpty()) {
            "📜 Lịch Sử SL (${pos.slHistory.size})"
        } else {
            "📜 Lịch Sử SL"
        }
    }

    internal fun formatTargetRrPill(targetRr: Double): String {
        if (!targetRr.isFinite() || targetRr <= 0.0) return "R:R --"
        return when {
            targetRr >= 100.0 -> "R:R 1:99+"
            targetRr >= 10.0 -> String.format(Locale.US, "R:R 1:%.1f", targetRr)
            else -> String.format(Locale.US, "R:R 1:%.2f", targetRr)
        }
    }

    internal fun formatCurrentRPill(currentR: Double): String {
        if (!currentR.isFinite()) return "--R"
        val mag = abs(currentR)
        return when {
            currentR >= 100.0 -> "+99R+"
            currentR <= -100.0 -> "-99R-"
            currentR > 0.005 -> if (mag >= 10.0) {
                String.format(Locale.US, "+%.1fR", currentR)
            } else {
                String.format(Locale.US, "+%.2fR", currentR)
            }
            currentR < -0.005 -> if (mag >= 10.0) {
                String.format(Locale.US, "%.1fR", currentR)
            } else {
                String.format(Locale.US, "%.2fR", currentR)
            }
            else -> "0.00R"
        }
    }

    private fun formatLockedRBadge(lockedR: Double): String = when {
        lockedR >= 100.0 -> "+99R+"
        lockedR >= 10.0 -> String.format(Locale.US, "+%.1fR", lockedR)
        else -> String.format(Locale.US, "+%.2fR", lockedR.coerceAtLeast(0.0))
    }

    private fun bindRrStrip(
        ctx: Context,
        b: ItemPositionCardBinding,
        pos: PositionItem,
        rr: PositionRrMetrics
    ) {
        val hasValidTarget = rr.hasValidRr && rr.targetRr.isFinite() && rr.targetRr > 0.0
        if (hasValidTarget) {
            b.tvPosRrRatio.text = formatTargetRrPill(rr.targetRr)
            when {
                rr.targetRr >= 2.0 -> {
                    b.tvPosRrRatio.setBackgroundResource(R.drawable.bg_pill_bull)
                    b.tvPosRrRatio.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
                }
                rr.targetRr >= 1.5 -> {
                    b.tvPosRrRatio.setBackgroundResource(R.drawable.bg_pill_gold)
                    b.tvPosRrRatio.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
                }
                else -> {
                    b.tvPosRrRatio.setBackgroundResource(R.drawable.bg_pill_bear)
                    b.tvPosRrRatio.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
                }
            }
        } else {
            b.tvPosRrRatio.text = "R:R --"
            b.tvPosRrRatio.setBackgroundResource(R.drawable.bg_pill_muted)
            b.tvPosRrRatio.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
        }

        if (rr.hasRiskUnit && rr.currentR.isFinite()) {
            b.tvPosCurrentR.text = formatCurrentRPill(rr.currentR)
            when {
                rr.currentR > 0.005 -> {
                    b.tvPosCurrentR.setBackgroundResource(R.drawable.bg_pill_bull)
                    b.tvPosCurrentR.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
                }
                rr.currentR < -0.005 -> {
                    b.tvPosCurrentR.setBackgroundResource(R.drawable.bg_pill_bear)
                    b.tvPosCurrentR.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
                }
                else -> {
                    b.tvPosCurrentR.setBackgroundResource(R.drawable.bg_pill_muted)
                    b.tvPosCurrentR.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                }
            }
        } else {
            b.tvPosCurrentR.text = "--R"
            b.tvPosCurrentR.setBackgroundResource(R.drawable.bg_pill_muted)
            b.tvPosCurrentR.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
        }

        val quote = pos.quoteCurrency
        val safeRisk = if (rr.riskUsd.isFinite()) abs(rr.riskUsd) else 0.0
        val safeReward = if (rr.rewardUsd.isFinite()) abs(rr.rewardUsd) else 0.0
        val safeLockedUsd = if (rr.lockedProfitUsd.isFinite()) rr.lockedProfitUsd else 0.0
        val safeLockedR = if (rr.lockedR.isFinite()) rr.lockedR else 0.0

        when {
            rr.isRiskLocked && safeLockedUsd > 0.005 -> {
                val lockedUsdStr = PriceFormatter.formatUsdt(safeLockedUsd, signed = true)
                val lockLabel = if (rr.hasRiskUnit && safeLockedR > 0.005) {
                    "🛡️ Khóa ${formatLockedRBadge(safeLockedR)} ($lockedUsdStr"
                } else {
                    "🛡️ Khóa lãi ($lockedUsdStr"
                }
                b.tvPosRrDetail.text = if (safeReward > 0.005) {
                    "$lockLabel) → TP +${PriceFormatter.formatUsdt(safeReward)} $quote"
                } else {
                    "$lockLabel $quote) • Chưa đặt TP"
                }
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            rr.isRiskLocked -> {
                b.tvPosRrDetail.text = if (safeReward > 0.005) {
                    "🛡️ Hòa vốn (BE) → TP +${PriceFormatter.formatUsdt(safeReward)} $quote"
                } else {
                    "🛡️ Hòa vốn (BE) • Chưa đặt TP"
                }
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            }
            rr.hasValidRr && safeRisk > 0.005 && safeReward > 0.005 -> {
                b.tvPosRrDetail.text =
                    "Rủi ro -${PriceFormatter.formatUsdt(safeRisk)} → Mục tiêu +${PriceFormatter.formatUsdt(safeReward)} $quote"
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
            safeRisk > 0.005 -> {
                b.tvPosRrDetail.text =
                    "Rủi ro -${PriceFormatter.formatUsdt(safeRisk)} $quote • Chưa đặt TP"
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            }
            pos.stopLoss <= 0.0 && safeReward > 0.005 -> {
                b.tvPosRrDetail.text =
                    "Chưa đặt SL • Mục tiêu +${PriceFormatter.formatUsdt(safeReward)} $quote"
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            }
            safeReward > 0.005 -> {
                b.tvPosRrDetail.text =
                    "Mục tiêu +${PriceFormatter.formatUsdt(safeReward)} $quote"
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            }
            else -> {
                b.tvPosRrDetail.text = "Đặt SL & TP để tính tỷ lệ R:R tự động"
                b.tvPosRrDetail.setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            }
        }
    }
}
