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
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.WalletCategory
import com.example.mybot.databinding.ItemWalletAssetBinding

class WalletAssetAdapter(
    private val onTapAsset: (WalletAsset) -> Unit
) : ListAdapter<WalletAsset, WalletAssetAdapter.VH>(DIFF) {

    class VH(val binding: ItemWalletAssetBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val holder = VH(ItemWalletAssetBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        holder.binding.root.setOnClickListener {
            val idx = holder.bindingAdapterPosition
            if (idx != RecyclerView.NO_POSITION) onTapAsset(getItem(idx))
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val asset = getItem(position)
        val b = holder.binding
        val ctx = b.root.context

        b.tvAssetCode.text = asset.asset
        b.tvAssetCategoryBadge.text = asset.category.id
        when (asset.category) {
            WalletCategory.FUTURES -> {
                b.tvAssetCategoryBadge.setBackgroundResource(R.drawable.bg_pill_gold)
                b.tvAssetCategoryBadge.setTextColor(ContextCompat.getColor(ctx, R.color.binance_gold))
            }
            WalletCategory.SPOT -> {
                b.tvAssetCategoryBadge.setBackgroundResource(R.drawable.bg_pill_info)
                b.tvAssetCategoryBadge.setTextColor(ContextCompat.getColor(ctx, R.color.info_blue))
            }
            WalletCategory.EARN -> {
                b.tvAssetCategoryBadge.setBackgroundResource(R.drawable.bg_pill_bull)
                b.tvAssetCategoryBadge.setTextColor(ContextCompat.getColor(ctx, R.color.bull_green))
            }
            WalletCategory.FUNDING -> {
                b.tvAssetCategoryBadge.setBackgroundResource(R.drawable.bg_pill_muted)
                b.tvAssetCategoryBadge.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            }
        }

        b.tvAssetFreeLocked.text =
            "Khả dụng: ${PriceFormatter.formatAmount(asset.free, false)} • Khóa: ${PriceFormatter.formatAmount(asset.locked, false)}"

        if (asset.detailNote.isNotBlank()) {
            b.tvAssetDetailNote.visibility = View.VISIBLE
            b.tvAssetDetailNote.text = asset.detailNote
            val noteColor = when (asset.category) {
                WalletCategory.EARN -> R.color.bull_green
                WalletCategory.SPOT -> R.color.info_blue
                else -> R.color.text_secondary
            }
            b.tvAssetDetailNote.setTextColor(ContextCompat.getColor(ctx, noteColor))
        } else {
            b.tvAssetDetailNote.visibility = View.GONE
        }

        b.tvAssetTotal.text = PriceFormatter.formatAmount(asset.total, false)
        b.tvAssetUsdValue.text = "≈ $${PriceFormatter.formatUsdt(asset.usdValue)}"
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<WalletAsset>() {
            override fun areItemsTheSame(oldItem: WalletAsset, newItem: WalletAsset): Boolean =
                oldItem.asset == newItem.asset &&
                    oldItem.category == newItem.category &&
                    oldItem.detailNote == newItem.detailNote

            override fun areContentsTheSame(oldItem: WalletAsset, newItem: WalletAsset): Boolean =
                oldItem == newItem
        }
    }
}
