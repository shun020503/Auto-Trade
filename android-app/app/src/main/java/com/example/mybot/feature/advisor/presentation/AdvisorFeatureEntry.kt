package com.example.mybot.feature.advisor.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class AdvisorFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.ADVISOR_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.nav_advisor,
        title = "AI Advisor",
        iconRes = R.drawable.ic_nav_advisor,
        slot = FeatureSlot.BOTTOM_TAB,
        order = 2
    )

    override fun createFragment(): Fragment = AdvisorFragment()

    companion object {
        const val ID = "advisor"
    }
}
