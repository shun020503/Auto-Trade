package com.example.mybot.feature.markets.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class MarketsFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.MARKETS_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.nav_markets,
        title = "Thị Trường",
        iconRes = R.drawable.ic_nav_markets,
        slot = FeatureSlot.BOTTOM_TAB,
        order = 0
    )

    override fun createFragment(): Fragment = MarketsFragment()

    companion object {
        const val ID = "markets"
    }
}
