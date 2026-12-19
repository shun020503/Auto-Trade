package com.example.mybot.feature.trade.presentation

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.R
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.ItemPositionCardBinding
import java.util.Locale

/**
 * Inline Active Positions adapter rendered directly inside [TradeFragment] right below the Order Ticket.
 */
class TradePositionsAdapter(
    private val onBreakeven: (PositionItem) -> Unit,
    private val onEditTpSl: (PositionItem) -> Unit,
    private val onViewSlHistory: (PositionItem) -> Unit,
    private val onClose: (PositionItem) -> Unit,
    private val onInspectSymbol: (PositionItem) -> Unit
) : ListAdapter<PositionItem, TradePositionsAdapter.VH>(DIFF) {

    class VH(val binding: ItemPositionCardBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val holder = VH(ItemPositionCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        val b = holder.binding
        b.btnPosBreakeven.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onBreakeven(getItem(idx))
        }
        b.btnPosEditTpSl.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onEditTpSl(getItem(idx))
        }
        b.btnPosSlHistory.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onViewSlHistory(getItem(idx))
        }
        b.btnPosClose.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onClose(getItem(idx))
        }
        b.tvPosSymbol.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onInspectSymbol(getItem(idx))
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val pos = getItem(position)
        val b = holder.binding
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
        b.btnPosSlHistory.text = if (pos.slHistory.isNotEmpty()) {
            "📜 Lịch Sử SL (${pos.slHistory.size})"
        } else {
            "📜 Lịch Sử SL"
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<PositionItem>() {
            override fun areItemsTheSame(oldItem: PositionItem, newItem: PositionItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: PositionItem, newItem: PositionItem): Boolean =
                oldItem == newItem
        }
    }
}
