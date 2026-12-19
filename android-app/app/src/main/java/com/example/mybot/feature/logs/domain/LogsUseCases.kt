package com.example.mybot.feature.logs.domain

import com.example.mybot.core.contracts.AppLogEntry
import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.flow.StateFlow

/**
 * Single-purpose domain use cases for the System Logs feature.
 * Depends strictly on `core/logging` and `core/contracts`.
 */

class ObserveLogsUseCase(
    private val logger: AppLogger
) {
    operator fun invoke(): StateFlow<List<AppLogEntry>> = logger.logs
}

class ClearLogsUseCase(
    private val logger: AppLogger
) {
    operator fun invoke() = logger.clear()
}
