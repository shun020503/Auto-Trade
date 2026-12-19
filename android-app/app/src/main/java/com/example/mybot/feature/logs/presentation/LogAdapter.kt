package com.example.mybot.feature.logs.presentation

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.R
import com.example.mybot.core.contracts.AppLogEntry
import com.example.mybot.databinding.ItemLogEntryBinding

class LogAdapter : ListAdapter<AppLogEntry, LogAdapter.VH>(DIFF) {

    class VH(val binding: ItemLogEntryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemLogEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        b.tvLogTime.text = entry.timestamp
        val lvl = entry.level
        b.tvLogLevel.text = lvl
        b.tvLogTag.text = entry.tag
        b.tvLogMsg.text = entry.message

        when {
            lvl.contains("ERR", ignoreCase = true) || lvl.contains("FAIL", ignoreCase = true) -> {
                b.tvLogLevel.setBackgroundResource(R.drawable.bg_pill_bear)
                b.tvLogLevel.setTextColor(ContextCompat.getColor(ctx, R.color.bear_red))
            }
            lvl.contains("WARN", ignoreCase = true) -> {
                b.tvLogLevel.setBackgroundResource(R.drawable.bg_pill_gold)
                b.tvLogLevel.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
            }
            lvl.contains("TRADE", ignoreCase = true) ||
                lvl.contains("OK", ignoreCase = true) ||
                lvl.contains("SUCCESS", ignoreCase = true) -> {
                b.tvLogLevel.setBackgroundResource(R.drawable.bg_pill_bull)
                b.tvLogLevel.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            else -> {
                b.tvLogLevel.setBackgroundResource(R.drawable.bg_pill_info)
                b.tvLogLevel.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<AppLogEntry>() {
            override fun areItemsTheSame(oldItem: AppLogEntry, newItem: AppLogEntry): Boolean =
                oldItem.timestamp == newItem.timestamp && oldItem.tag == newItem.tag && oldItem.message == newItem.message

            override fun areContentsTheSame(oldItem: AppLogEntry, newItem: AppLogEntry): Boolean =
                oldItem == newItem
        }
    }
}
