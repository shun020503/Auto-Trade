package com.example.mybot.core.common

import com.example.mybot.core.contracts.PendingBreakevenRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Pure-Kotlin, thread-safe coordinator managing 15-second Auto-Breakeven confirmation prompts.
 *
 * Guarantees:
 * - Single active prompt at a time backed by a deduplicated FIFO [ArrayDeque] queue.
 * - Deterministic auto-execution when the countdown window expires without a user choice.
 * - Atomic token-guarded race resolution between user confirm/decline and timeout expiry
 *   (strictly at-most-once execution, zero double-moves).
 * - Immediate prompt dismissal when the underlying position closes or resets.
 * - Strictly ZERO `android.*` imports so it runs on pure JVM and virtual-time coroutine tests.
 */
class BreakevenPromptCoordinator(
    private val scope: CoroutineScope,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val onAutoExecute: (PendingBreakevenRequest) -> Unit,
    private val dispatcher: CoroutineDispatcher? = null,
    private val nowMsProvider: () -> Long = { System.currentTimeMillis() },
    private val onError: ((Throwable) -> Unit)? = null
) {

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 15_000L
    }

    private val lock = Any()
    private val pendingQueue = ArrayDeque<PendingBreakevenRequest>()
    private val _activePrompt = MutableStateFlow<PendingBreakevenRequest?>(null)
    val activePrompt: StateFlow<PendingBreakevenRequest?> = _activePrompt.asStateFlow()

    private var activeRequest: PendingBreakevenRequest? = null
    private var activeTimerJob: Job? = null
    private var activeToken: Long = 0L

    /**
     * Enqueues a breakeven prompt for [request]. Deduplicated by [PendingBreakevenRequest.positionId].
     * Returns `true` if newly activated or queued, `false` if blank or already pending.
     */
    fun enqueue(request: PendingBreakevenRequest): Boolean {
        if (request.positionId.isBlank()) return false
        var jobToStart: Job? = null
        val added = synchronized(lock) {
            if (activeRequest?.positionId == request.positionId ||
                pendingQueue.any { it.positionId == request.positionId }
            ) {
                false
            } else {
                if (activeRequest == null) {
                    jobToStart = activateLocked(request, fromQueue = false)
                } else {
                    pendingQueue.addLast(request)
                }
                true
            }
        }
        jobToStart?.start()
        return added
    }

    /**
     * User explicitly confirmed moving SL to breakeven.
     * Cancels the countdown timer, promotes the next queued prompt, and returns the matched
     * [PendingBreakevenRequest] (or `null` if already expired/handled — idempotent).
     */
    fun confirm(positionId: String): PendingBreakevenRequest? = removeAndPromote(positionId)

    /**
     * User explicitly declined moving SL to breakeven.
     * Cancels the countdown timer, promotes the next queued prompt, and returns the matched
     * [PendingBreakevenRequest] (or `null` if already expired/handled — idempotent).
     */
    fun decline(positionId: String): PendingBreakevenRequest? = removeAndPromote(positionId)

    /**
     * Cancels any active or queued prompt for [positionId] (e.g., position closed or SL manually edited).
     * Returns `true` if a matching prompt was removed.
     */
    fun cancelForPosition(positionId: String): Boolean = removeAndPromote(positionId) != null

    /**
     * Cancels the active countdown and clears all queued prompts (e.g., session switch or account reset).
     */
    fun clearAll() {
        synchronized(lock) {
            activeToken++
            activeTimerJob?.cancel()
            activeTimerJob = null
            activeRequest = null
            pendingQueue.clear()
            _activePrompt.value = null
        }
    }

    fun isPending(positionId: String): Boolean = synchronized(lock) {
        activeRequest?.positionId == positionId || pendingQueue.any { it.positionId == positionId }
    }

    fun pendingCount(): Int = synchronized(lock) {
        (if (activeRequest != null) 1 else 0) + pendingQueue.size
    }

    private fun removeAndPromote(positionId: String): PendingBreakevenRequest? {
        if (positionId.isBlank()) return null
        var nextJobToStart: Job? = null
        val matched = synchronized(lock) {
            val current = activeRequest
            if (current != null && current.positionId == positionId) {
                activeToken++
                activeTimerJob?.cancel()
                activeTimerJob = null
                activeRequest = null
                nextJobToStart = promoteNextOrClearLocked()
                current
            } else {
                val idx = pendingQueue.indexOfFirst { it.positionId == positionId }
                if (idx >= 0) pendingQueue.removeAt(idx) else null
            }
        }
        nextJobToStart?.start()
        return matched
    }

    private fun promoteNextOrClearLocked(): Job? {
        val next = pendingQueue.removeFirstOrNull()
        return if (next != null) {
            activateLocked(next, fromQueue = true)
        } else {
            activeRequest = null
            activeTimerJob = null
            _activePrompt.value = null
            null
        }
    }

    private fun activateLocked(request: PendingBreakevenRequest, fromQueue: Boolean): Job {
        activeTimerJob?.cancel()
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(0L)
        val timeoutSec = ((effectiveTimeoutMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        val activated = if (fromQueue || request.expiresAtMs <= request.createdAtMs) {
            val now = nowMsProvider()
            request.copy(
                createdAtMs = now,
                expiresAtMs = now + effectiveTimeoutMs,
                timeoutSeconds = timeoutSec
            )
        } else {
            request
        }

        val token = ++activeToken
        activeRequest = activated
        _activePrompt.value = activated

        val launchBlock: suspend CoroutineScope.() -> Unit = {
            try {
                if (effectiveTimeoutMs > 0L) {
                    delay(effectiveTimeoutMs)
                }
                var nextJobToStart: Job? = null
                val expiredRequest = synchronized(lock) {
                    if (activeToken == token && activeRequest?.positionId == activated.positionId) {
                        val matched = activeRequest
                        activeToken++
                        activeRequest = null
                        activeTimerJob = null
                        nextJobToStart = promoteNextOrClearLocked()
                        matched
                    } else {
                        null
                    }
                }
                nextJobToStart?.start()
                if (expiredRequest != null) {
                    try {
                        onAutoExecute(expiredRequest)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        onError?.invoke(t)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }

        val job = if (dispatcher != null) {
            scope.launch(context = dispatcher, start = CoroutineStart.LAZY, block = launchBlock)
        } else {
            scope.launch(start = CoroutineStart.LAZY, block = launchBlock)
        }
        activeTimerJob = job
        return job
    }
}
