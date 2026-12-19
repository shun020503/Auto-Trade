package com.example.mybot.feature.autobot.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class AutoBotFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.AUTOBOT_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.nav_autobot,
        title = "Auto Bot",
        iconRes = R.drawable.ic_nav_autobot,
        slot = FeatureSlot.BOTTOM_TAB,
        order = 3
    )

    override fun createFragment(): Fragment = AutoBotFragment()

    companion object {
        const val ID = "autobot"
    }
}
