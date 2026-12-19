package com.example.mybot.feature.logs.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class LogsFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.LOGS_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.drawer_logs,
        title = "🖥️ Nhật Ký Hệ Thống",
        iconRes = R.drawable.ic_logs,
        slot = FeatureSlot.DRAWER,
        order = 12
    )

    override fun createFragment(): Fragment = LogsFragment()

    companion object {
        const val ID = "logs"
    }
}
