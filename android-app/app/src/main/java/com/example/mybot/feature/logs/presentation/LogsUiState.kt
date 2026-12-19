package com.example.mybot.feature.logs.presentation

import com.example.mybot.core.contracts.AppLogEntry

data class LogsUiState(
    val selectedFilter: Int = 0, // 0 = All, 1 = Trade, 2 = AutoBot, 3 = Error
    val totalCount: Int = 0,
    val filteredLogs: List<AppLogEntry> = emptyList()
)

sealed interface LogsUiEvent {
    data class SelectFilter(val filterIndex: Int) : LogsUiEvent
    data object ClearLogs : LogsUiEvent
}
