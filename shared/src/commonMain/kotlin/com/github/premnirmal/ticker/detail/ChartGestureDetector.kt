package com.github.premnirmal.ticker.detail

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlin.math.abs
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** A finger resting this long, without moving past the touch slop, starts inspecting. */
private const val INSPECT_HOLD_MILLIS = 150L

/** What [detectChartGestures] reports. */
internal interface ChartGestureListener {
    /** Whether a sideways drag should move the chart. When false it inspects the chart instead. */
    val canPan: Boolean

    fun onTouchDown()
    fun onTransform(centroid: Offset, panX: Float, zoom: Float)
    fun onFling(velocityX: Float)
    fun onTap(position: Offset)
    fun onDoubleTap(position: Offset)
    fun onInspect(x: Float)
    fun onInspectEnd()
}

private enum class GestureMode { UNDECIDED, TRANSFORM, INSPECT, IGNORED }

/**
 * One detector for pan, pinch zoom, fling, tap, double-tap and press-and-hold inspect, because
 * separate detectors on the same touch stream interfere with each other.
 *
 * The chart sits in a vertically scrolling, pull-to-refresh screen, so a drag that starts out
 * vertical is never consumed and is left to the parent.
 */
internal suspend fun PointerInputScope.detectChartGestures(listener: ChartGestureListener) {
    var lastTapMillis: Long? = null

    awaitEachGesture {
        val down = awaitFirstDown()
        listener.onTouchDown()
        val velocityTracker = VelocityTracker().apply { addPointerInputChange(down) }
        val downMark = TimeSource.Monotonic.markNow()
        var mode = GestureMode.UNDECIDED
        var wasMultiTouch = false
        var position = down.position

        try {
            while (true) {
                val event = if (mode == GestureMode.UNDECIDED) awaitEventUntilHold(downMark) else awaitPointerEvent()
                if (event == null) {
                    // Held still long enough: the rest of this touch inspects.
                    mode = GestureMode.INSPECT
                    listener.onInspect(position.x)
                    continue
                }
                position = event.changes.first().position
                val isMultiTouch = event.changes.count { it.pressed } > 1
                if (isMultiTouch && mode != GestureMode.IGNORED) {
                    // A second finger means pinch, whatever the first one was doing.
                    if (mode == GestureMode.INSPECT) listener.onInspectEnd()
                    wasMultiTouch = true
                    mode = GestureMode.TRANSFORM
                }
                if (mode == GestureMode.UNDECIDED) {
                    mode = modeForDrag(position - down.position, viewConfiguration.touchSlop, listener.canPan)
                }

                when (mode) {
                    GestureMode.INSPECT -> listener.onInspect(position.x)
                    GestureMode.TRANSFORM -> {
                        event.changes.forEach { velocityTracker.addPointerInputChange(it) }
                        val centroid = event.calculateCentroid(useCurrent = false)
                        if (centroid != Offset.Unspecified) {
                            listener.onTransform(centroid, event.calculatePan().x, event.calculateZoom())
                        }
                    }
                    GestureMode.UNDECIDED, GestureMode.IGNORED -> Unit
                }
                if (mode == GestureMode.INSPECT || mode == GestureMode.TRANSFORM) {
                    event.changes.forEach { it.consume() }
                }
                if (event.changes.none { it.pressed }) break
            }
        } finally {
            if (mode == GestureMode.INSPECT) listener.onInspectEnd()
        }

        // Velocity is meaningless once a second finger joined, so only fling after a one-finger pan.
        if (mode == GestureMode.TRANSFORM && !wasMultiTouch) {
            listener.onFling(velocityTracker.calculateVelocity().x)
        }
        val previousTap = lastTapMillis
        lastTapMillis = null
        if (mode == GestureMode.UNDECIDED) {
            if (previousTap != null && down.uptimeMillis - previousTap <= viewConfiguration.doubleTapTimeoutMillis) {
                listener.onDoubleTap(down.position)
            } else {
                listener.onTap(down.position)
                lastTapMillis = down.uptimeMillis
            }
        }
    }
}

/** The next pointer event, or null if none arrives before the finger has rested long enough to inspect. */
private suspend fun AwaitPointerEventScope.awaitEventUntilHold(downMark: TimeMark): PointerEvent? {
    val remaining = INSPECT_HOLD_MILLIS - downMark.elapsedNow().inWholeMilliseconds
    return if (remaining <= 0) null else withTimeoutOrNull(remaining) { awaitPointerEvent() }
}

private fun modeForDrag(drag: Offset, touchSlop: Float, canPan: Boolean): GestureMode = when {
    drag.getDistance() <= touchSlop -> GestureMode.UNDECIDED
    abs(drag.y) > abs(drag.x) -> GestureMode.IGNORED
    canPan -> GestureMode.TRANSFORM
    else -> GestureMode.INSPECT
}
