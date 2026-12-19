package com.example.mybot.feature.wallet.presentation

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.R
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.ItemTradeHistoryBinding

class TradeHistoryAdapter(
    private val onViewSlHistory: (TradeHistoryItem) -> Unit = {}
) : ListAdapter<TradeHistoryItem, TradeHistoryAdapter.VH>(DIFF) {

    class VH(val binding: ItemTradeHistoryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val holder = VH(ItemTradeHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        holder.binding.btnHistSlHistory.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onViewSlHistory(getItem(idx))
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        b.tvHistSymbol.text = item.symbol
        b.tvHistSide.text = "${item.side.id} ${item.leverage}x"
        if (item.side == TradeSide.LONG) {
            b.tvHistSide.setBackgroundResource(R.drawable.bg_pill_bull)
            b.tvHistSide.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else {
            b.tvHistSide.setBackgroundResource(R.drawable.bg_pill_bear)
            b.tvHistSide.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        }

        val pnlColor = UiExtensions.pnlColor(ctx, item.pnlUsd)
        b.tvHistPnl.text =
            "${PriceFormatter.formatUsdt(item.pnlUsd, signed = true)} ${item.quoteCurrency} (${UiExtensions.formatSignedPct(item.roePct)})"
        b.tvHistPnl.setTextColor(pnlColor)

        val unit = if (item.isLotUnit) "Lot" else "Coin"
        b.tvHistPrices.text =
            "Vào: ${PriceFormatter.formatSmartPrice(item.entryPrice)} → Đóng: ${PriceFormatter.formatSmartPrice(item.exitPrice)} • " +
                "KL: ${PriceFormatter.formatAmount(item.amount, item.isLotUnit)} $unit • Số dư: ${PriceFormatter.formatUsdt(item.balanceAfter)}"
        b.tvHistReason.text = item.reason.ifBlank { "Đóng lệnh" }
        b.tvHistTime.text = "${item.entryTime} → ${item.closeTime}"

        if (item.slHistory.isNotEmpty()) {
            b.btnHistSlHistory.visibility = View.VISIBLE
            b.btnHistSlHistory.text = "📜 Lịch Sử SL (${item.slHistory.size})"
        } else {
            b.btnHistSlHistory.visibility = View.GONE
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TradeHistoryItem>() {
            override fun areItemsTheSame(oldItem: TradeHistoryItem, newItem: TradeHistoryItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: TradeHistoryItem, newItem: TradeHistoryItem): Boolean =
                oldItem == newItem
        }
    }
}
