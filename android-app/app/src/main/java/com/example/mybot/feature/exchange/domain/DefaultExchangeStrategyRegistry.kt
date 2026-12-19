package com.example.mybot.feature.exchange.domain

import com.example.mybot.core.contracts.ExchangeStrategy
import com.example.mybot.core.contracts.ExchangeStrategyRegistry
import com.example.mybot.core.contracts.TradingPlatform

/**
 * Open/Closed registry resolving [ExchangeStrategy] implementations by [TradingPlatform].
 */
class DefaultExchangeStrategyRegistry(
    strategies: List<ExchangeStrategy>
) : ExchangeStrategyRegistry {

    private val strategyMap: Map<TradingPlatform, ExchangeStrategy> =
        strategies.associateBy { it.platform }

    override fun get(platform: TradingPlatform): ExchangeStrategy =
        strategyMap[platform]
            ?: throw IllegalStateException("No ExchangeStrategy registered for platform ${platform.id}")

    override fun allPlatforms(): List<TradingPlatform> =
        TradingPlatform.entries.filter { it in strategyMap }
}
