package com.example.mybot.feature.trade.presentation

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.ui.PositionCardBinder
import com.example.mybot.databinding.ItemPositionCardBinding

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
        PositionCardBinder.bind(holder.binding, getItem(position))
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
