package com.example.mybot.core.ui

import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.AbsSeekBar
import android.widget.EditText
import android.widget.HorizontalScrollView
import androidx.drawerlayout.widget.DrawerLayout
import com.google.android.material.slider.RangeSlider
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import kotlin.math.abs
import kotlin.math.nextDown

/**
 * Interactive Horizontal Swipe Tab Navigation helper for the decoupled application shell.
 *
 * Natural direction mapping for bottom tabs `[0, 1, 2, 3, 4]` (Tabs `1, 2, 3, 4, 5`):
 * - Swipe Right (`deltaX = upX - downX > 0`, finger moves left-to-right) -> Left tab (`currentIndex - 1`, e.g. Tab 3 -> Tab 2).
 * - Swipe Left (`deltaX = upX - downX < 0`, finger moves right-to-left) -> Right tab (`currentIndex + 1`, e.g. Tab 3 -> Tab 4).
 *
 * Supports silky follow-finger damped dragging, gentle outer-edge rubber-band feedback, and quick-flick
 * detection while protecting vertical scrolling, horizontal child controls, and the left Drawer edge.
 *
 * Pure math & gesture classification functions live in [companion object] with primitive parameters
 * so unit tests can verify all boundary, direction, physics, and scroll-lock invariants on pure JVM.
 */
class TabSwipeGestureHelper(
    private val minDistanceDp: Float = DEFAULT_MIN_DISTANCE_DP,
    private val edgeExclusionDp: Float = DEFAULT_EDGE_EXCLUSION_DP,
    private val verticalLockSlopDp: Float = DEFAULT_VERTICAL_LOCK_SLOP_DP,
    private val dominanceRatio: Float = DEFAULT_DOMINANCE_RATIO,
    private val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    private val horizontalLockSlopDp: Float = DEFAULT_HORIZONTAL_LOCK_SLOP_DP,
    private val flickMinDistanceDp: Float = DEFAULT_FLICK_MIN_DISTANCE_DP,
    private val flickMinVelocityDpPerSec: Float = DEFAULT_FLICK_MIN_VELOCITY_DP_PER_SEC
) {

    private val screenLoc = IntArray(2)
    private var downRawX: Float = 0f
    private var downRawY: Float = 0f
    private var downTimeMs: Long = 0L
    private var trackingActive: Boolean = false
    private var ignoreGesture: Boolean = false
    private var lockedVerticalScroll: Boolean = false
    private var horizontalDragLocked: Boolean = false
    private var sentCancelToChildren: Boolean = false
    private var consumeRestOfStream: Boolean = false

    fun onDispatchTouchEvent(
        rootView: View,
        ev: MotionEvent,
        excludedViews: List<View> = emptyList(),
        canNavigateNow: () -> Boolean,
        canMoveInDirection: (deltaX: Float) -> Boolean = { true },
        onDragOffset: (translationX: Float, alpha: Float) -> Unit = { _, _ -> },
        onDragCancelledOrSettled: () -> Unit = {},
        onSwipeDirection: (deltaX: Float) -> Boolean,
        superDispatch: (MotionEvent) -> Boolean
    ): Boolean {
        val action = ev.actionMasked
        if (action != MotionEvent.ACTION_DOWN && consumeRestOfStream) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                consumeRestOfStream = false
                trackingActive = false
                ignoreGesture = false
                lockedVerticalScroll = false
                horizontalDragLocked = false
                sentCancelToChildren = false
            }
            return true
        }

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (horizontalDragLocked) {
                    onDragCancelledOrSettled()
                }
                downRawX = ev.rawX
                downRawY = ev.rawY
                downTimeMs = ev.eventTime
                trackingActive = true
                lockedVerticalScroll = false
                horizontalDragLocked = false
                sentCancelToChildren = false
                ignoreGesture = false
                consumeRestOfStream = false

                val density = rootView.resources.displayMetrics.density.coerceAtLeast(1f)
                val edgeExclusionPx = edgeExclusionDp * density

                if (!canNavigateNow() || ev.pointerCount > 1) {
                    ignoreGesture = true
                } else if (isInLeftEdgeExclusion(ev.rawX, edgeExclusionPx)) {
                    ignoreGesture = true
                } else if (!isRawPointInsideView(rootView, ev.rawX, ev.rawY)) {
                    ignoreGesture = true
                } else if (isRawPointInsideAny(excludedViews, ev.rawX, ev.rawY)) {
                    ignoreGesture = true
                } else if (isTouchOnHorizontallyInteractiveChild(rootView, ev.rawX, ev.rawY)) {
                    ignoreGesture = true
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ev.pointerCount > 1) {
                    val hadSentCancel = sentCancelToChildren
                    if (horizontalDragLocked) {
                        onDragCancelledOrSettled()
                        horizontalDragLocked = false
                    }
                    ignoreGesture = true
                    if (hadSentCancel) {
                        trackingActive = false
                        sentCancelToChildren = false
                        consumeRestOfStream = true
                        return true
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (trackingActive && !ignoreGesture && !lockedVerticalScroll) {
                    if (ev.pointerCount > 1) {
                        val hadSentCancel = sentCancelToChildren
                        if (horizontalDragLocked) {
                            onDragCancelledOrSettled()
                            horizontalDragLocked = false
                        }
                        ignoreGesture = true
                        if (hadSentCancel) {
                            trackingActive = false
                            sentCancelToChildren = false
                            consumeRestOfStream = true
                            return true
                        }
                    } else {
                        val density = rootView.resources.displayMetrics.density.coerceAtLeast(1f)
                        val dx = ev.rawX - downRawX
                        val dy = ev.rawY - downRawY

                        if (!horizontalDragLocked) {
                            val verticalLockSlopPx = verticalLockSlopDp * density
                            val horizontalLockSlopPx = horizontalLockSlopDp * density
                            if (shouldLockVerticalScroll(dx, dy, verticalLockSlopPx)) {
                                lockedVerticalScroll = true
                                ignoreGesture = true
                            } else if (shouldLockHorizontalDrag(dx, dy, horizontalLockSlopPx)) {
                                horizontalDragLocked = true
                                dispatchSyntheticCancel(ev, superDispatch)
                                sentCancelToChildren = true
                            }
                        }

                        if (horizontalDragLocked) {
                            val minDistancePx = minDistanceDp * density
                            val maxDragPx = (rootView.width * 0.30f).coerceAtLeast(minDistancePx * 1.8f)
                            val edgeBounceMaxPx = DEFAULT_EDGE_BOUNCE_MAX_DP * density
                            val tx = computeDampedDragTranslation(
                                deltaX = dx,
                                canMoveInDirection = canMoveInDirection(dx),
                                maxDragPx = maxDragPx,
                                edgeBounceMaxPx = edgeBounceMaxPx
                            )
                            val alpha = computeDragAlpha(tx, maxDragPx)
                            onDragOffset(tx, alpha)
                            return true
                        }
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                val wasHorizontalLocked = horizontalDragLocked
                val wasCancelledSent = sentCancelToChildren
                val canEvaluate = trackingActive && !ignoreGesture && !lockedVerticalScroll && canNavigateNow()
                trackingActive = false
                horizontalDragLocked = false
                sentCancelToChildren = false
                consumeRestOfStream = false

                if (canEvaluate) {
                    val density = rootView.resources.displayMetrics.density.coerceAtLeast(1f)
                    val minDistancePx = minDistanceDp * density
                    val flickMinDistancePx = flickMinDistanceDp * density
                    val flickMinVelocityPxPerSec = flickMinVelocityDpPerSec * density
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    val durationMs = (ev.eventTime - downTimeMs).coerceAtLeast(0L)
                    if (isValidHorizontalSwipe(
                            deltaX = dx,
                            deltaY = dy,
                            durationMs = durationMs,
                            minDistancePx = minDistancePx,
                            dominanceRatio = dominanceRatio,
                            maxDurationMs = maxDurationMs,
                            flickMinDistancePx = flickMinDistancePx,
                            flickMinVelocityPxPerSec = flickMinVelocityPxPerSec
                        )
                    ) {
                        val switched = onSwipeDirection(dx)
                        if (switched) {
                            if (!wasCancelledSent) {
                                dispatchSyntheticCancel(ev, superDispatch)
                            }
                            return true
                        }
                    }
                }

                if (wasHorizontalLocked) {
                    onDragCancelledOrSettled()
                    return true
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                val hadSentCancel = sentCancelToChildren
                if (horizontalDragLocked) {
                    onDragCancelledOrSettled()
                }
                trackingActive = false
                ignoreGesture = true
                lockedVerticalScroll = false
                horizontalDragLocked = false
                sentCancelToChildren = false
                consumeRestOfStream = false
                if (hadSentCancel) {
                    return true
                }
            }
        }

        return superDispatch(ev)
    }

    private fun dispatchSyntheticCancel(
        sourceEvent: MotionEvent,
        superDispatch: (MotionEvent) -> Boolean
    ) {
        val cancelEvent = MotionEvent.obtain(sourceEvent)
        try {
            cancelEvent.action = MotionEvent.ACTION_CANCEL
            superDispatch(cancelEvent)
        } finally {
            cancelEvent.recycle()
        }
    }

    private fun isRawPointInsideAny(views: List<View>, rawX: Float, rawY: Float): Boolean {
        for (i in 0 until views.size) {
            if (isRawPointInsideView(views[i], rawX, rawY)) return true
        }
        return false
    }

    private fun isTouchOnHorizontallyInteractiveChild(view: View, rawX: Float, rawY: Float): Boolean {
        if (!isRawPointInsideView(view, rawX, rawY)) return false

        if (isDirectlyHorizontallyInteractive(view)) {
            return true
        }

        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i) ?: continue
                if (child.visibility != View.VISIBLE) continue
                if (isTouchOnHorizontallyInteractiveChild(child, rawX, rawY)) {
                    return true
                }
            }
        }
        return false
    }

    private fun isDirectlyHorizontallyInteractive(view: View): Boolean {
        if (view is WebView) return true
        if (view is HorizontalScrollView) return true
        if (view is TabLayout) return true
        if (view is AbsSeekBar) return true
        if (view is Slider || view is RangeSlider) return true
        if (view is EditText && view.hasFocus()) return true
        if (view !is DrawerLayout && (view.canScrollHorizontally(-1) || view.canScrollHorizontally(1))) {
            return true
        }
        return false
    }

    private fun isRawPointInsideView(view: View, rawX: Float, rawY: Float): Boolean {
        if (!view.isShown || view.width <= 0 || view.height <= 0) return false
        view.getLocationOnScreen(screenLoc)
        val left = screenLoc[0].toFloat()
        val top = screenLoc[1].toFloat()
        val right = left + view.width
        val bottom = top + view.height
        return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom
    }

    companion object {
        const val DEFAULT_MIN_DISTANCE_DP = 44f
        const val DEFAULT_FLICK_MIN_DISTANCE_DP = 24f
        const val DEFAULT_FLICK_MIN_VELOCITY_DP_PER_SEC = 280f
        const val DEFAULT_EDGE_EXCLUSION_DP = 24f
        const val DEFAULT_HORIZONTAL_LOCK_SLOP_DP = 12f
        const val DEFAULT_VERTICAL_LOCK_SLOP_DP = 14f
        const val DEFAULT_DOMINANCE_RATIO = 1.4f
        const val DEFAULT_FLICK_DOMINANCE_RATIO = 1.6f
        const val DEFAULT_HORIZONTAL_LOCK_RATIO = 1.25f
        const val DEFAULT_VERTICAL_LOCK_RATIO = 1.15f
        const val DEFAULT_EDGE_BOUNCE_MAX_DP = 22f
        const val MIN_SWIPE_DURATION_MS = 12L
        const val DEFAULT_MAX_DURATION_MS = 850L

        /**
         * Computes the adjacent target tab index for a natural horizontal swipe:
         * - `deltaX > 0f` (swipe right, finger moves left-to-right) -> `currentIndex - 1` (left tab, e.g. Tab 3 -> Tab 2).
         * - `deltaX < 0f` (swipe left, finger moves right-to-left) -> `currentIndex + 1` (right tab, e.g. Tab 3 -> Tab 4).
         * - Returns `null` at outer boundaries (Tab 1 swiping right, Tab 5 swiping left) or invalid inputs.
         */
        fun computeTargetTabIndex(currentIndex: Int, tabCount: Int, deltaX: Float): Int? {
            if (tabCount <= 1 || currentIndex < 0 || currentIndex >= tabCount) return null
            if (!deltaX.isFinite() || deltaX == 0f) return null
            return if (deltaX > 0f) {
                if (currentIndex > 0) currentIndex - 1 else null
            } else {
                if (currentIndex < tabCount - 1) currentIndex + 1 else null
            }
        }

        /**
         * Pure-JVM horizontal swipe classifier supporting both gentle distance-based drags
         * (`minDistanceDp = 44dp`) and quick flicks (`flickMinDistanceDp = 24dp`,
         * `flickMinVelocityDpPerSec = 280dp/s`) while rejecting taps, diagonal drags, and slow holds.
         */
        fun isValidHorizontalSwipe(
            deltaX: Float,
            deltaY: Float,
            durationMs: Long,
            minDistancePx: Float,
            dominanceRatio: Float = DEFAULT_DOMINANCE_RATIO,
            maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
            flickMinDistancePx: Float = minDistancePx * (DEFAULT_FLICK_MIN_DISTANCE_DP / DEFAULT_MIN_DISTANCE_DP),
            flickMinVelocityPxPerSec: Float = minDistancePx * (DEFAULT_FLICK_MIN_VELOCITY_DP_PER_SEC / DEFAULT_MIN_DISTANCE_DP)
        ): Boolean {
            if (!deltaX.isFinite() || !deltaY.isFinite() || !minDistancePx.isFinite() ||
                !dominanceRatio.isFinite() || !flickMinDistancePx.isFinite() || !flickMinVelocityPxPerSec.isFinite()
            ) {
                return false
            }
            if (minDistancePx <= 0f || dominanceRatio <= 0f) return false
            if (durationMs < MIN_SWIPE_DURATION_MS || durationMs > maxDurationMs) return false

            val absDx = abs(deltaX)
            val absDy = abs(deltaY)

            if (absDx >= minDistancePx && absDx >= absDy * dominanceRatio) {
                return true
            }

            val effFlickDominance = maxOf(dominanceRatio, DEFAULT_FLICK_DOMINANCE_RATIO)
            if (flickMinDistancePx > 0f && flickMinVelocityPxPerSec > 0f &&
                absDx >= flickMinDistancePx && absDx >= absDy * effFlickDominance
            ) {
                val velocityPxPerSec = absDx.toDouble() * 1000.0 / durationMs.toDouble()
                if (velocityPxPerSec.isFinite() && velocityPxPerSec >= flickMinVelocityPxPerSec.toDouble()) {
                    return true
                }
            }

            return false
        }

        /**
         * Returns `true` when horizontal movement dominates beyond slop so follow-finger drag locks
         * smoothly and releases child press ripples without interfering with taps or vertical scroll.
         */
        fun shouldLockHorizontalDrag(
            deltaX: Float,
            deltaY: Float,
            horizontalLockSlopPx: Float,
            lockRatio: Float = DEFAULT_HORIZONTAL_LOCK_RATIO
        ): Boolean {
            if (!deltaX.isFinite() || !deltaY.isFinite() ||
                !horizontalLockSlopPx.isFinite() || !lockRatio.isFinite()
            ) {
                return false
            }
            if (horizontalLockSlopPx < 0f || lockRatio <= 0f) return false
            val absDx = abs(deltaX)
            val absDy = abs(deltaY)
            return absDx > horizontalLockSlopPx && absDx > absDy * lockRatio
        }

        /**
         * Returns `true` when vertical movement dominates beyond slop so vertical list/page scrolls
         * lock out accidental tab switches even if the thumb curves horizontally at the end.
         */
        fun shouldLockVerticalScroll(
            deltaX: Float,
            deltaY: Float,
            verticalLockSlopPx: Float,
            verticalLockRatio: Float = DEFAULT_VERTICAL_LOCK_RATIO
        ): Boolean {
            if (!deltaX.isFinite() || !deltaY.isFinite() || !verticalLockSlopPx.isFinite() || !verticalLockRatio.isFinite()) {
                return false
            }
            if (verticalLockSlopPx < 0f || verticalLockRatio <= 0f) return false
            val absDx = abs(deltaX)
            val absDy = abs(deltaY)
            return absDy > verticalLockSlopPx && absDy > absDx * verticalLockRatio
        }

        /**
         * Computes smooth asymptotic follow-finger translation:
         * - When [canMoveInDirection] is `true`, responsive near `0` with progressive damping strictly
         *   bounded in `(-maxDragPx, +maxDragPx)`.
         * - When [canMoveInDirection] is `false` (outer tab boundary), gentle rubber-band resistance
         *   strictly bounded in `(-edgeBounceMaxPx, +edgeBounceMaxPx)`.
         */
        fun computeDampedDragTranslation(
            deltaX: Float,
            canMoveInDirection: Boolean,
            maxDragPx: Float,
            edgeBounceMaxPx: Float
        ): Float {
            if (!deltaX.isFinite() || !maxDragPx.isFinite() || !edgeBounceMaxPx.isFinite()) return 0f
            if (deltaX == 0f || maxDragPx <= 0f || edgeBounceMaxPx <= 0f) return 0f
            val limitFloat = if (canMoveInDirection) maxDragPx else edgeBounceMaxPx
            val dampingFactor = if (canMoveInDirection) 1.45 else 3.5
            val limit = limitFloat.toDouble()
            val absDx = abs(deltaX.toDouble())
            val magnitude = limit * (absDx / (absDx + limit * dampingFactor))
            val magFloat = magnitude.toFloat()
            val clampedMag = if (!magFloat.isFinite() || magFloat >= limitFloat) {
                limitFloat.nextDown().coerceAtLeast(0f)
            } else {
                magFloat.coerceAtLeast(0f)
            }
            val result = if (deltaX > 0f) clampedMag else -clampedMag
            return if (result.isFinite()) result else 0f
        }

        /**
         * Computes subtle depth fade during interactive horizontal drag, strictly clamped in `[0.86f, 1.0f]`.
         */
        fun computeDragAlpha(translationX: Float, maxDragPx: Float): Float {
            if (!translationX.isFinite() || !maxDragPx.isFinite() || maxDragPx <= 0f) return 1f
            val frac = (abs(translationX) / maxDragPx).coerceIn(0f, 1f)
            return (1f - 0.14f * frac).coerceIn(0.86f, 1f)
        }

        /**
         * Protects the left navigation drawer swipe-open edge.
         */
        fun isInLeftEdgeExclusion(rawX: Float, edgeExclusionPx: Float): Boolean {
            if (!rawX.isFinite() || !edgeExclusionPx.isFinite()) return true
            return rawX < edgeExclusionPx
        }
    }
}
