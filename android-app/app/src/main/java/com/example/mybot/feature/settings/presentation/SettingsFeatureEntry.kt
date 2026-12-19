package com.example.mybot.feature.settings.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class SettingsFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.SETTINGS_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.drawer_settings,
        title = "⚙️ Cài Đặt & Khóa API",
        iconRes = R.drawable.ic_settings,
        slot = FeatureSlot.DRAWER,
        order = 10
    )

    override fun createFragment(): Fragment = SettingsFragment()

    companion object {
        const val ID = "settings"
    }
}
