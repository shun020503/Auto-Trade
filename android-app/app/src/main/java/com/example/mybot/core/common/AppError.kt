package com.example.mybot.core.common

/**
 * Structured, typed error hierarchy across all layers of the Quant Terminal.
 * Separates developer-oriented [technicalMessage] from localized user-safe [userMessage].
 */
sealed interface AppError {
    val errorCode: String
    val technicalMessage: String
    val userMessage: String
    val cause: Throwable?

    data class NetworkError(
        override val errorCode: String = "NET_ERROR",
        override val technicalMessage: String,
        override val userMessage: String = "Lỗi kết nối mạng tới sàn giao dịch. Vui lòng thử lại.",
        override val cause: Throwable? = null,
        val httpCode: Int? = null
    ) : AppError

    data class SerializationError(
        override val errorCode: String = "SERIALIZATION_ERROR",
        override val technicalMessage: String,
        override val userMessage: String = "Dữ liệu phản hồi từ sàn không hợp lệ.",
        override val cause: Throwable? = null
    ) : AppError

    data class AuthError(
        override val errorCode: String = "AUTH_ERROR",
        override val technicalMessage: String,
        override val userMessage: String = "Xác thực API thất bại. Vui lòng kiểm tra khóa kết nối.",
        override val cause: Throwable? = null,
        val autoFallbackToDemo: Boolean = false
    ) : AppError

    data class BotExecutionError(
        override val errorCode: String = "EXECUTION_ERROR",
        override val technicalMessage: String,
        override val userMessage: String = "Không thể thực thi lệnh giao dịch.",
        override val cause: Throwable? = null,
        val autoFallbackToDemo: Boolean = false,
        val survivingStopOrderId: String? = null,
        val survivingTakeProfitOrderId: String? = null
    ) : AppError

    data class ValidationError(
        override val errorCode: String = "VALIDATION_ERROR",
        override val technicalMessage: String,
        override val userMessage: String,
        override val cause: Throwable? = null
    ) : AppError

    data class StorageError(
        override val errorCode: String = "STORAGE_ERROR",
        override val technicalMessage: String,
        override val userMessage: String = "Lỗi đọc/ghi bộ nhớ cục bộ an toàn.",
        override val cause: Throwable? = null
    ) : AppError

    data class UnknownError(
        override val errorCode: String = "UNKNOWN_ERROR",
        override val technicalMessage: String,
        override val userMessage: String = "Đã xảy ra lỗi không xác định.",
        override val cause: Throwable? = null
    ) : AppError
}
