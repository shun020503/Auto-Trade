package com.example.mybot.feature.autobot.presentation

import com.example.mybot.core.contracts.AccountEnv
import com.example.mybot.core.contracts.AccountSummary
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.AutoBotStatus
import com.example.mybot.core.contracts.MarketMode
import com.example.mybot.core.contracts.TradingPlatform
import com.example.mybot.feature.autobot.domain.DisciplineSnapshot

data class AutoBotUiState(
    val platform: TradingPlatform = TradingPlatform.BINANCE,
    val env: AccountEnv = AccountEnv.TESTNET,
    val marketMode: MarketMode = MarketMode.FUTURES,
    val status: AutoBotStatus = AutoBotStatus(),
    val account: AccountSummary = AccountSummary(),
    val discipline: DisciplineSnapshot = DisciplineSnapshot(),
    val isScanning: Boolean = false
)

sealed interface AutoBotUiEvent {
    data object ToggleMaster : AutoBotUiEvent
    data object ScanNow : AutoBotUiEvent
    data class SaveConfig(val config: AutoBotConfig, val enable: Boolean? = null) : AutoBotUiEvent
    data class InspectCandidate(val symbol: String) : AutoBotUiEvent
}

sealed interface AutoBotUiEffect {
    data class ShowMessage(val message: String, val isError: Boolean) : AutoBotUiEffect
}
