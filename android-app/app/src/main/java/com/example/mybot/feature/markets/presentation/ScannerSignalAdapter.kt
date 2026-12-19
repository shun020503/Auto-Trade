package com.example.mybot.feature.markets.presentation

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.TradeRecommendation
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.ItemScannerSignalBinding
import java.util.Locale

class ScannerSignalAdapter(
    private val onLoadPlan: (TradeRecommendation) -> Unit
) : ListAdapter<TradeRecommendation, ScannerSignalAdapter.VH>(DIFF) {

    class VH(val binding: ItemScannerSignalBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(ItemScannerSignalBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        val clickAction = {
            val pos = vh.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onLoadPlan(getItem(pos))
            }
        }
        vh.binding.btnLoadPlan.setOnClickListener { clickAction() }
        vh.binding.root.setOnClickListener { clickAction() }
        return vh
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val rec = getItem(position)
        val b = holder.binding

        b.tvScanSymbol.text = rec.symbol
        b.tvScanTier.text = rec.capTierLabel
        UiExtensions.applyGradeBadge(b.tvScanGrade, rec.signalGrade)
        val prefix = if (rec.recommendedSide == TradeSide.LONG) "▲ " else "▼ "
        UiExtensions.applySideBadge(b.tvScanSide, rec.recommendedSide, prefix)

        b.tvScanScore.text = "${rec.confluenceScore}/100 điểm • Thắng ${rec.winProbability}%"
        b.tvScanRr.text = String.format(Locale.US, "R:R 1:%.2f", rec.rrRatio)
        b.tvScanEntry.text = PriceFormatter.formatSmartPrice(rec.recommendedEntry)
        b.tvScanSl.text = PriceFormatter.formatSmartPrice(rec.stopLoss)
        b.tvScanTp2.text = PriceFormatter.formatSmartPrice(rec.tp2Price)
        b.tvScanVerdict.text = "${rec.actionVerdict} • ${rec.trendStatus}"
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TradeRecommendation>() {
            override fun areItemsTheSame(oldItem: TradeRecommendation, newItem: TradeRecommendation): Boolean =
                oldItem.symbol == newItem.symbol && oldItem.timeframe == newItem.timeframe

            override fun areContentsTheSame(oldItem: TradeRecommendation, newItem: TradeRecommendation): Boolean =
                oldItem == newItem
        }
    }
}
