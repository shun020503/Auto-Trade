package com.example.mybot.feature.techdocs.presentation

data class TechDocsUiState(
    val selectedTopic: Int = 0, // 0 = All, 1..6 = sections
    val telemetrySummary: String = ""
)

sealed interface TechDocsUiEvent {
    data class SelectTopic(val topicIndex: Int) : TechDocsUiEvent
}
