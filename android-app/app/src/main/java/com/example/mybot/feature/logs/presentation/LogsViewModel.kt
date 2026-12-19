package com.example.mybot.feature.logs.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mybot.core.contracts.AppLogEntry
import com.example.mybot.feature.logs.domain.ClearLogsUseCase
import com.example.mybot.feature.logs.domain.ObserveLogsUseCase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

class LogsViewModel(
    observeLogsUseCase: ObserveLogsUseCase,
    private val clearLogsUseCase: ClearLogsUseCase
) : ViewModel() {

    private val selectedFilter = MutableStateFlow(0)

    val uiState: StateFlow<LogsUiState> = combine(
        observeLogsUseCase(),
        selectedFilter
    ) { logs, filter ->
        LogsUiState(
            selectedFilter = filter,
            totalCount = logs.size,
            filteredLogs = filterLogs(logs, filter)
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = LogsUiState()
    )

    fun onEvent(event: LogsUiEvent) {
        when (event) {
            is LogsUiEvent.SelectFilter -> selectedFilter.value = event.filterIndex.coerceIn(0, 3)
            LogsUiEvent.ClearLogs -> clearLogsUseCase()
        }
    }

    private fun filterLogs(logs: List<AppLogEntry>, filter: Int): List<AppLogEntry> = when (filter) {
        1 -> logs.filter { entry ->
            matchesAnyField(entry, "TRADE", "ORDER", "POS", "LỆNH", "TRAIL_SL", "AUTO_BE", "PORTFOLIO", "SL")
        }
        2 -> logs.filter { entry ->
            matchesAnyField(entry, "AUTO", "SCAN", "BOT")
        }
        3 -> logs.filter { entry ->
            matchesLevelOrTag(entry, "ERR", "WARN", "FAIL")
        }
        else -> logs
    }

    private fun matchesAnyField(entry: AppLogEntry, vararg keywords: String): Boolean {
        for (kw in keywords) {
            if (entry.level.contains(kw, ignoreCase = true) ||
                entry.tag.contains(kw, ignoreCase = true) ||
                entry.message.contains(kw, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun matchesLevelOrTag(entry: AppLogEntry, vararg keywords: String): Boolean {
        for (kw in keywords) {
            if (entry.level.contains(kw, ignoreCase = true) ||
                entry.tag.contains(kw, ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }
}
