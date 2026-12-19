package com.example.mybot.feature.autobot.domain

import com.example.mybot.core.common.AppResult
import com.example.mybot.core.contracts.AutoBotConfig
import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.AutoBotStatus

class SaveAutoBotConfigUseCase(
    private val autoBotRepository: AutoBotRepository
) {
    operator fun invoke(config: AutoBotConfig, enable: Boolean? = null): AppResult<AutoBotStatus> =
        autoBotRepository.saveConfig(config, enable)
}
