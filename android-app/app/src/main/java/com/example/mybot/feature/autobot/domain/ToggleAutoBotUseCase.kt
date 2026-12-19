package com.example.mybot.feature.autobot.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.AutoBotStatus

class ToggleAutoBotUseCase(
    private val autoBotRepository: AutoBotRepository
) {
    operator fun invoke(): AppResult<AutoBotStatus> =
        autoBotRepository.toggleEnabled()
}
