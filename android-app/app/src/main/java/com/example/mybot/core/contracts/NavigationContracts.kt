package com.example.mybot.core.contracts

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Decoupled cross-feature navigation & global notification commands observed by the MainActivity shell.
 */
sealed interface AppNavCommand {
    data class OpenTrade(
        val symbol: String,
        val tpTier: Int = 2,
        val autoFillPlan: Boolean = true
    ) : AppNavCommand

    data object OpenAdvisor : AppNavCommand
    data object OpenWallet : AppNavCommand
    data object OpenAutoBot : AppNavCommand
    data object OpenNotifications : AppNavCommand
    data object OpenUpdates : AppNavCommand

    data class OpenSettings(
        val focusPlatform: TradingPlatform? = null
    ) : AppNavCommand

    data class ShowSnackbar(
        val message: String,
        val isError: Boolean = false
    ) : AppNavCommand
}

interface AppNavigationBus {
    val commands: SharedFlow<AppNavCommand>
    val pendingTradePlan: StateFlow<AppNavCommand.OpenTrade?>

    fun emit(command: AppNavCommand)
    fun consumePendingTradePlan()
}

class DefaultAppNavigationBus : AppNavigationBus {
    private val _commands = MutableSharedFlow<AppNavCommand>(extraBufferCapacity = 16)
    override val commands: SharedFlow<AppNavCommand> = _commands.asSharedFlow()

    private val _pendingTradePlan = MutableStateFlow<AppNavCommand.OpenTrade?>(null)
    override val pendingTradePlan: StateFlow<AppNavCommand.OpenTrade?> = _pendingTradePlan.asStateFlow()

    override fun emit(command: AppNavCommand) {
        if (command is AppNavCommand.OpenTrade) {
            _pendingTradePlan.value = command
        }
        _commands.tryEmit(command)
    }

    override fun consumePendingTradePlan() {
        _pendingTradePlan.value = null
    }
}
