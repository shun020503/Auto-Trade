package com.example.mybot.feature.wallet.presentation

import androidx.fragment.app.Fragment
import com.example.mybot.R
import com.example.mybot.core.config.FeatureFlagKey
import com.example.mybot.core.contracts.FeatureEntry
import com.example.mybot.core.contracts.FeatureNavMeta
import com.example.mybot.core.contracts.FeatureSlot

class WalletFeatureEntry : FeatureEntry {
    override val id: String = ID
    override val flagKey: FeatureFlagKey = FeatureFlagKey.WALLET_ENABLED
    override val meta: FeatureNavMeta = FeatureNavMeta(
        id = ID,
        menuItemId = R.id.nav_wallet,
        title = "Ví & Lệnh",
        iconRes = R.drawable.ic_nav_wallet,
        slot = FeatureSlot.BOTTOM_TAB,
        order = 4
    )

    override fun createFragment(): Fragment = WalletFragment()

    companion object {
        const val ID = "wallet"
    }
}
