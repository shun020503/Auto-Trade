package com.example.mybot.feature.techdocs.domain

import com.example.mybot.core.contracts.AutoBotRepository
import com.example.mybot.core.contracts.MarketRepository
import com.example.mybot.core.contracts.PortfolioRepository
import java.util.Locale

data class TechDocsTelemetry(
    val platformBadge: String,
    val envLabel: String,
    val activeSymbol: String,
    val timeframeUpper: String,
    val capTierLabel: String,
    val killzoneSummary: String,
    val autoBotSummary: String,
    val openPositionsCount: Int
) {
    fun formatSummaryText(): String =
        "• Sàn / Môi trường: $platformBadge • $envLabel\n" +
            "• Cặp phân tích: $activeSymbol ($timeframeUpper • $capTierLabel)\n" +
            "• Phiên ICT: $killzoneSummary\n" +
            "• Auto Bot: $autoBotSummary • $openPositionsCount vị thế mở"
}

/**
 * Pure-Kotlin use case building live telemetry for the Technical Architecture & Quant Spec screen.
 */
class BuildTechDocsTelemetryUseCase(
    private val marketRepository: MarketRepository,
    private val autoBotRepository: AutoBotRepository,
    private val portfolioRepository: PortfolioRepository
) {
    operator fun invoke(): TechDocsTelemetry {
        val sess = marketRepository.session.value
        val rec = marketRepository.recommendation.value
        val auto = autoBotRepository.status.value
        val posCount = portfolioRepository.positions.value.size

        val tier = rec?.capTierLabel ?: sess.platform.shortBadge
        val kz = rec?.ict?.let { "${it.nyTimeStr} • ${it.killzoneLabel}" } ?: "Đang cập nhật phiên NY"
        val autoText = if (auto.enabled) {
            "ĐANG BẬT (${auto.openPositionsCount}/${auto.config.maxPositions} lệnh)"
        } else {
            "TẮT (Đánh tay)"
        }

        return TechDocsTelemetry(
            platformBadge = sess.platform.shortBadge,
            envLabel = sess.env.labelFor(sess.platform),
            activeSymbol = sess.activeSymbol,
            timeframeUpper = sess.timeframe.uppercase(Locale.US),
            capTierLabel = tier,
            killzoneSummary = kz,
            autoBotSummary = autoText,
            openPositionsCount = posCount
        )
    }
}
