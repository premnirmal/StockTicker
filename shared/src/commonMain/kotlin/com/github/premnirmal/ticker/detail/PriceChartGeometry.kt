package com.github.premnirmal.ticker.detail

import androidx.compose.ui.geometry.Offset
import com.github.premnirmal.ticker.network.data.DataPoint
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** The approximate number of gridlines/labels to show along the price axis. */
private const val Y_AXIS_LABEL_COUNT = 5

/** The most labels to show along the time axis, however much room there is. */
internal const val X_AXIS_LABEL_COUNT = 6

/** Fraction of the visible price span added above the highest and below the lowest price. */
private const val Y_RANGE_PADDING_FRACTION = 0.1

/** Zooming in stops once this many data points fill the chart. */
private const val MIN_VISIBLE_POINTS = 5

/** Fritsch-Carlson limit on the squared length of a segment's normalised tangents. */
private const val MONOTONE_LIMIT = 9f

/**
 * One mark on the chart: the data points [firstIndex]..[lastIndex] merged into a single
 * open/high/low/close bar. A line chart, or a candlestick chart with enough room, has one bar per
 * data point.
 */
internal data class PriceBar(
    val firstIndex: Int,
    val lastIndex: Int,
    val open: Float,
    val high: Float,
    val low: Float,
    val close: Float
) {
    val centerIndex: Double get() = (firstIndex + lastIndex) / 2.0
    val pointCount: Int get() = lastIndex - firstIndex + 1
    val isUp: Boolean get() = close >= open
}

/** Merges every [bucketSize] consecutive points into one bar. The last bar may cover fewer points. */
internal fun List<DataPoint>.toPriceBars(bucketSize: Int): List<PriceBar> {
    val bars = ArrayList<PriceBar>(size / bucketSize + 1)
    for (first in indices step bucketSize) {
        val last = minOf(first + bucketSize - 1, lastIndex)
        var high = this[first].shadowH
        var low = this[first].shadowL
        for (i in first + 1..last) {
            high = maxOf(high, this[i].shadowH)
            low = minOf(low, this[i].shadowL)
        }
        bars.add(PriceBar(first, last, this[first].openVal, high, low, this[last].closeVal))
    }
    return bars
}

/**
 * How many data points each candle has to cover so that candles are at least [minCandlePx] apart
 * when [visiblePoints] points span [widthPx]. Always a power of two, so candles do not regroup
 * continuously during a pinch.
 */
internal fun candleBucketSize(visiblePoints: Double, widthPx: Float, minCandlePx: Float): Int {
    if (widthPx <= 0f) return 1
    var bucket = 1
    while (bucket * widthPx / visiblePoints < minCandlePx && bucket < visiblePoints) bucket *= 2
    return bucket
}

/** The part of the chart's full width that is on screen, as fractions of that full width. */
internal data class ChartViewport(val start: Double = 0.0, val span: Double = 1.0) {
    val isZoomed: Boolean get() = span < 1.0

    /** Moves the viewport by [delta] viewport widths, stopping at the ends of the data. */
    fun panned(delta: Double): ChartViewport =
        copy(start = (start + delta * span).coerceIn(0.0, 1.0 - span))

    /** Zooms by [factor], keeping whatever is at [focus] (a fraction of the viewport) in place. */
    fun zoomed(factor: Double, focus: Double, minSpan: Double): ChartViewport {
        val newSpan = (span / factor).coerceIn(minSpan, 1.0)
        val newStart = start + focus * (span - newSpan)
        return ChartViewport(newStart.coerceIn(0.0, 1.0 - newSpan), newSpan)
    }

    companion object {
        fun minSpan(pointCount: Int): Double =
            if (pointCount <= MIN_VISIBLE_POINTS) 1.0 else MIN_VISIBLE_POINTS.toDouble() / pointCount
    }
}

/**
 * Maps data point indices to horizontal pixels. Points are evenly spaced rather than placed by
 * timestamp, so nights, weekends and holidays leave no gaps.
 *
 * @param edgePadding space, in points, before the first and after the last point. Candles need half
 * a point so they are not cut off; a line runs from edge to edge.
 */
internal class ChartXScale(
    private val pointCount: Int,
    edgePadding: Double,
    viewport: ChartViewport,
    private val widthPx: Float
) {
    // A single point has no extent, so give it some to centre it.
    private val padding = if (pointCount == 1) SINGLE_POINT_PADDING else edgePadding
    private val fullSpan = pointCount - 1 + 2 * padding
    private val start = viewport.start * fullSpan - padding

    /** The number of points that fit across the viewport. */
    val visiblePoints: Double = viewport.span * fullSpan

    val pointWidthPx: Float = (widthPx / visiblePoints).toFloat()

    /** The indices inside the viewport, widened by one on each side so lines reach the edges. */
    val visibleIndices: IntRange =
        floor(start).toInt().coerceIn(0, pointCount - 1)..
            ceil(start + visiblePoints).toInt().coerceIn(0, pointCount - 1)

    fun xFor(index: Double): Float = ((index - start) / visiblePoints * widthPx).toFloat()

    fun indexAt(x: Float): Int {
        val index = start + (x / widthPx).coerceIn(0f, 1f) * visiblePoints
        return floor(index + HALF_POINT).toInt().coerceIn(0, pointCount - 1)
    }

    companion object {
        const val HALF_POINT = 0.5
        private const val SINGLE_POINT_PADDING = 0.5
    }
}

/**
 * Fits the price axis to the visible prices with a little padding, rather than starting it at zero,
 * which would flatten the movement into a thin band at the top.
 */
internal fun paddedPriceRange(min: Double, max: Double): ClosedFloatingPointRange<Double> {
    val span = max - min
    val padding = when {
        span > 0.0 -> span * Y_RANGE_PADDING_FRACTION
        max != 0.0 -> abs(max) * Y_RANGE_PADDING_FRACTION
        else -> 1.0
    }
    return min - padding..max + padding
}

/** Round prices (multiples of 1, 2 or 5 times a power of ten) that fall inside [range]. */
@Suppress("MagicNumber")
internal fun priceTicks(range: ClosedFloatingPointRange<Double>): List<Double> {
    val rawStep = (range.endInclusive - range.start) / Y_AXIS_LABEL_COUNT
    if (rawStep <= 0.0) return emptyList()
    val magnitude = 10.0.pow(floor(log10(rawStep)))
    val step = magnitude * when {
        rawStep <= magnitude -> 1
        rawStep <= 2 * magnitude -> 2
        rawStep <= 5 * magnitude -> 5
        else -> 10
    }
    val first = ceil(range.start / step).toLong()
    val last = floor(range.endInclusive / step).toLong()
    return (first..last).map { it * step }
}

/**
 * The data point indices to label on the time axis. Labels are spaced so that ones up to
 * [labelWidthPx] wide do not touch, and those that would stick out of the plot are left out.
 */
internal fun timeLabelIndices(scale: ChartXScale, widthPx: Float, labelWidthPx: Float): List<Int> {
    if (labelWidthPx <= 0f || widthPx <= 0f) return emptyList()
    val maxLabels = (widthPx / labelWidthPx).coerceIn(1f, X_AXIS_LABEL_COUNT.toFloat())
    val step = ceil(scale.visiblePoints / maxLabels).toInt().coerceAtLeast(1)
    val visible = scale.visibleIndices
    val halfLabel = labelWidthPx / 2f
    // Multiples of the step, so labels move with the data instead of jumping while panning.
    return (visible.first / step * step..visible.last step step).filter { index ->
        val x = scale.xFor(index.toDouble())
        x - halfLabel >= 0f && x + halfLabel <= widthPx
    }
}

/**
 * Slopes for a monotone cubic curve through [points] (Fritsch-Carlson). Unlike a plain spline, the
 * curve never goes above or below the prices it joins, so it shows no peaks that did not happen.
 */
internal fun monotoneTangents(points: List<Offset>): FloatArray {
    val n = points.size
    val tangents = FloatArray(n)
    if (n < 2) return tangents
    val slopes = FloatArray(n - 1) { i ->
        val dx = points[i + 1].x - points[i].x
        if (dx == 0f) 0f else (points[i + 1].y - points[i].y) / dx
    }
    tangents[0] = slopes[0]
    tangents[n - 1] = slopes[n - 2]
    for (i in 1 until n - 1) {
        tangents[i] = if (slopes[i - 1] * slopes[i] <= 0f) 0f else (slopes[i - 1] + slopes[i]) / 2f
    }
    for (i in 0 until n - 1) {
        if (slopes[i] == 0f) {
            tangents[i] = 0f
            tangents[i + 1] = 0f
            continue
        }
        val a = tangents[i] / slopes[i]
        val b = tangents[i + 1] / slopes[i]
        val sum = a * a + b * b
        if (sum > MONOTONE_LIMIT) {
            val scale = sqrt(MONOTONE_LIMIT / sum)
            tangents[i] = scale * a * slopes[i]
            tangents[i + 1] = scale * b * slopes[i]
        }
    }
    return tangents
}
