package com.example.mybot.feature.wallet.presentation

import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.BackgroundSessionSummary
import com.example.mybot.core.contracts.PositionItem
import com.example.mybot.core.contracts.TradeHistoryItem
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.core.contracts.WalletAsset
import com.example.mybot.core.contracts.WalletCategory

data class WalletUiState(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val env: AccountEnv = AccountEnv.TESTNET,
    val account: AccountSummary = AccountSummary(),
    val positions: List<PositionItem> = emptyList(),
    val history: List<TradeHistoryItem> = emptyList(),
    val backgroundSessions: List<BackgroundSessionSummary> = emptyList(),
    val currentTab: Int = 0, // 0 = Positions, 1 = Assets, 2 = History
    val selectedAssetCategory: WalletCategory? = null, // null = Tất Cả
    val filteredAssets: List<WalletAsset> = emptyList()
)

sealed interface WalletUiEvent {
    data class SelectTab(val tabIndex: Int) : WalletUiEvent
    data class SelectAssetCategory(val category: WalletCategory?) : WalletUiEvent
    data object SyncWallet : WalletUiEvent
    data class ResetDemoWallet(val targetBalance: Double = 10000.0) : WalletUiEvent
    data class BreakevenPosition(val positionId: String) : WalletUiEvent
    data class UpdatePositionTpSl(
        val positionId: String,
        val newSl: Double,
        val newTp: Double
    ) : WalletUiEvent
    data class ClosePosition(val positionId: String) : WalletUiEvent
    data object CloseAllPositions : WalletUiEvent
    data class InspectPosition(val symbol: String) : WalletUiEvent
    data class InspectAsset(val tradeSymbol: String) : WalletUiEvent
    data class SwitchBackgroundSession(val platform: TradingPlatform, val env: AccountEnv) : WalletUiEvent
}

sealed interface WalletUiEffect {
    data class ShowMessage(val message: String, val isError: Boolean) : WalletUiEffect
}
