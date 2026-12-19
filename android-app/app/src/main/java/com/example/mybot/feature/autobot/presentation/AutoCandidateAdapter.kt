package com.example.mybot.feature.autobot.presentation

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.R
import com.example.mybot.core.contracts.AutoCandidate
import com.example.mybot.core.contracts.TradeSide
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.ItemAutoCandidateBinding
import java.util.Locale

class AutoCandidateAdapter(
    private val onInspect: (AutoCandidate) -> Unit
) : ListAdapter<AutoCandidate, AutoCandidateAdapter.VH>(DIFF) {

    class VH(val binding: ItemAutoCandidateBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(ItemAutoCandidateBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        vh.binding.root.setOnClickListener {
            val pos = vh.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onInspect(getItem(pos))
            }
        }
        return vh
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val c = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        b.tvCandSymbol.text = "${c.symbol} • ${c.capTierLabel}"
        UiExtensions.applyGradeBadge(b.tvCandGrade, c.signalGrade)
        UiExtensions.applySideBadge(b.tvCandSide, c.side, if (c.side == TradeSide.LONG) "▲ " else "▼ ")
        b.tvCandMetrics.text = String.format(
            Locale.US,
            "Điểm: %d/100 • Thắng: %d%% • Rank: %.1f",
            c.confluenceScore,
            c.winProbability,
            c.autoRankScore
        )

        val trimmedReason = c.skipReason.trim()
        if (c.eligible) {
            val label = trimmedReason.ifBlank { "Đủ điều kiện" }
            b.tvCandStatus.text = if (label.startsWith("✅")) label else "✅ $label"
            b.tvCandStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
        } else if (trimmedReason.startsWith("❌")) {
            b.tvCandStatus.text = trimmedReason
            b.tvCandStatus.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
        } else {
            val reason = trimmedReason.ifBlank { "Chưa đạt chuẩn" }
            b.tvCandStatus.text = if (reason.startsWith("⏳") || reason.startsWith("⚠")) reason else "⏳ $reason"
            b.tvCandStatus.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<AutoCandidate>() {
            override fun areItemsTheSame(oldItem: AutoCandidate, newItem: AutoCandidate): Boolean =
                oldItem.symbol == newItem.symbol

            override fun areContentsTheSame(oldItem: AutoCandidate, newItem: AutoCandidate): Boolean =
                oldItem == newItem
        }
    }
}
