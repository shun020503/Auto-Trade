package com.example.mybot.feature.trade.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class TradeFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.TRADE_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.nav_trade,
        title = "Giao Dịch",
        iconRes = R.drawable.ic_nav_trade,
        slot = FeatureSlot.BOTTOM_TAB,
        order = 1
    )

    override fun createFragment(): Fragment = TradeFragment()

    companion object {
        const val ID = "trade"
    }
}
