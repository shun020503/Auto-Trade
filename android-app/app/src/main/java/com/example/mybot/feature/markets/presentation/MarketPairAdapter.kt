package com.example.mybot.feature.markets.presentation

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mybot.R
import com.example.mybot.core.common.PriceFormatter
import com.example.mybot.core.contracts.MarketPairTicker
import com.example.mybot.core.ui.UiExtensions
import com.example.mybot.databinding.ItemMarketPairBinding

/**
 * Payload-optimized Binance-Pro Market Pair adapter:
 * - Uses partial payload rebinding on live 1-second price ticks so ONLY price/change/high-low/volume
 *   TextViews update in-place with ZERO row flicker or scroll jump.
 * - Colors the live price green on uptick and red on downtick just like Binance Markets.
 */
class MarketPairAdapter(
    private val onSelect: (MarketPairTicker) -> Unit
) : ListAdapter<MarketPairTicker, MarketPairAdapter.VH>(DIFF) {

    class VH(val binding: ItemMarketPairBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val vh = VH(ItemMarketPairBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        vh.binding.root.setOnClickListener {
            val pos = vh.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onSelect(getItem(pos))
            }
        }
        return vh
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.binding

        b.tvPairSymbol.text = item.symbol
        b.tvPairTier.text = item.capTierLabel
        bindLivePriceFields(b, item, priceDirection = 0)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val item = getItem(position)
        val dir = when (payloads.lastOrNull()) {
            PAYLOAD_PRICE_UP -> 1
            PAYLOAD_PRICE_DOWN -> -1
            else -> 0
        }
        bindLivePriceFields(holder.binding, item, priceDirection = dir)
    }

    private fun bindLivePriceFields(
        b: ItemMarketPairBinding,
        item: MarketPairTicker,
        priceDirection: Int
    ) {
        val ctx = b.root.context

        val volText = if (item.volumeUsdt > 0.0) {
            "Vol 24h: \$${PriceFormatter.formatCompactUsd(item.volumeUsdt)}"
        } else {
            "Giá trực tiếp • ${item.quoteCurrency}"
        }
        b.tvPairVolume.text = if (item.heldBalance > 0.0) {
            "$volText • Ví: ${PriceFormatter.formatAmount(item.heldBalance, false)}"
        } else {
            volText
        }

        b.tvPairPrice.text = PriceFormatter.formatSmartPrice(item.price)
        val priceColorRes = when {
            priceDirection > 0 -> R.color.bull_green
            priceDirection < 0 -> R.color.bear_red
            else -> R.color.text_primary
        }
        b.tvPairPrice.setTextColor(ContextCompat.getColor(ctx, priceColorRes))

        b.tvPairHighLow.text = if (item.high24h > 0.0 && item.low24h > 0.0) {
            "H:${PriceFormatter.formatSmartPrice(item.high24h)} L:${PriceFormatter.formatSmartPrice(item.low24h)}"
        } else {
            item.quoteCurrency
        }

        b.tvPairChange.text = UiExtensions.formatSignedPct(item.change24h)
        if (item.change24h >= 0.0) {
            b.tvPairChange.setBackgroundResource(R.drawable.bg_badge_bull_solid)
            b.tvPairChange.setTextColor(ContextCompat.getColor(ctx, R.color.text_on_gold))
        } else {
            b.tvPairChange.setBackgroundResource(R.drawable.bg_badge_bear_solid)
            b.tvPairChange.setTextColor(ContextCompat.getColor(ctx, R.color.white))
        }
    }

    companion object {
        private val PAYLOAD_PRICE_UP = Any()
        private val PAYLOAD_PRICE_DOWN = Any()
        private val PAYLOAD_PRICE_FLAT = Any()

        private val DIFF = object : DiffUtil.ItemCallback<MarketPairTicker>() {
            override fun areItemsTheSame(oldItem: MarketPairTicker, newItem: MarketPairTicker): Boolean =
                oldItem.symbol == newItem.symbol

            override fun areContentsTheSame(oldItem: MarketPairTicker, newItem: MarketPairTicker): Boolean =
                oldItem == newItem

            override fun getChangePayload(oldItem: MarketPairTicker, newItem: MarketPairTicker): Any? {
                if (oldItem.symbol != newItem.symbol || oldItem.capTierLabel != newItem.capTierLabel) {
                    return null
                }
                return when {
                    newItem.price > oldItem.price -> PAYLOAD_PRICE_UP
                    newItem.price < oldItem.price -> PAYLOAD_PRICE_DOWN
                    else -> PAYLOAD_PRICE_FLAT
                }
            }
        }
    }
}
