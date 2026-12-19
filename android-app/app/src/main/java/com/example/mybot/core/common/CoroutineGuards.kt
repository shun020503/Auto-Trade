package com.example.mybot.core.common

import com.example.mybot.core.logging.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Creates a structured [CoroutineExceptionHandler] that ALWAYS logs unhandled coroutine exceptions
 * through [AppLogger] and never silently swallows failures.
 */
fun createSafeExceptionHandler(
    logger: AppLogger,
    feature: String,
    layer: String,
    onUnhandled: ((Throwable) -> Unit)? = null
): CoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
    if (throwable is CancellationException) return@CoroutineExceptionHandler
    logger.e(
        feature = feature,
        layer = layer,
        message = "Unhandled coroutine exception: ${throwable.message ?: throwable.javaClass.simpleName}",
        context = mapOf("exceptionType" to throwable.javaClass.simpleName),
        throwable = throwable
    )
    onUnhandled?.invoke(throwable)
}

/**
 * Executes [block] while rethrowing [CancellationException] so structured concurrency is never broken.
 */
inline fun <T> runCatchingNonCancellation(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (ce: CancellationException) {
    throw ce
} catch (t: Throwable) {
    Result.failure(t)
}
