package com.example.mybot.feature.techdocs.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class TechDocsFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.TECH_DOCS_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.drawer_techdocs,
        title = "📖 Kỹ Thuật & Mô Tả Bot",
        iconRes = R.drawable.ic_book,
        slot = FeatureSlot.DRAWER,
        order = 11
    )

    override fun createFragment(): Fragment = TechDocsFragment()

    companion object {
        const val ID = "techdocs"
    }
}
