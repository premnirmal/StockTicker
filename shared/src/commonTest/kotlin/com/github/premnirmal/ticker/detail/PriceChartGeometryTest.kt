package com.github.premnirmal.ticker.detail

import androidx.compose.ui.geometry.Offset
import com.github.premnirmal.ticker.network.data.DataPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PriceChartGeometryTest {

    private fun point(index: Int, open: Float, high: Float, low: Float, close: Float) =
        DataPoint(xVal = index.toFloat(), shadowH = high, shadowL = low, openVal = open, closeVal = close)

    private val points = listOf(
        point(0, open = 10f, high = 12f, low = 9f, close = 11f),
        point(1, open = 11f, high = 15f, low = 10f, close = 14f),
        point(2, open = 14f, high = 14f, low = 6f, close = 7f),
    )

    private fun scale(
        count: Int,
        edgePadding: Double = 0.0,
        viewport: ChartViewport = ChartViewport(),
        width: Float = 300f
    ) = ChartXScale(count, edgePadding, viewport, width)

    @Test
    fun unmergedBarsKeepEachPointsValues() {
        val bars = points.toPriceBars(1)

        assertEquals(3, bars.size)
        assertEquals(PriceBar(1, 1, open = 11f, high = 15f, low = 10f, close = 14f), bars[1])
        assertTrue(bars[1].isUp)
        assertFalse(bars[2].isUp)
    }

    @Test
    fun mergedBarsUseFirstOpenLastCloseAndTheExtremes() {
        assertEquals(
            listOf(PriceBar(0, 2, open = 10f, high = 15f, low = 6f, close = 7f)),
            points.toPriceBars(4)
        )
        assertEquals(
            listOf(
                PriceBar(0, 1, open = 10f, high = 15f, low = 9f, close = 14f),
                PriceBar(2, 2, open = 14f, high = 14f, low = 6f, close = 7f)
            ),
            points.toPriceBars(2)
        )
    }

    @Test
    fun candlesAreMergedOnlyWhenTheyWouldBeTooNarrow() {
        assertEquals(1, candleBucketSize(visiblePoints = 20.0, widthPx = 300f, minCandlePx = 3f))
        assertEquals(4, candleBucketSize(visiblePoints = 252.0, widthPx = 300f, minCandlePx = 3f))
        assertEquals(1, candleBucketSize(visiblePoints = 252.0, widthPx = 0f, minCandlePx = 3f))
    }

    @Test
    fun linesSpanTheWidthAndCandlesKeepHalfASlotAtEachEnd() {
        val line = scale(count = 4)
        assertEquals(0f, line.xFor(0.0))
        assertEquals(300f, line.xFor(3.0))

        val candles = scale(count = 4, edgePadding = 0.5, width = 400f)
        assertEquals(50f, candles.xFor(0.0))
        assertEquals(350f, candles.xFor(3.0))
    }

    @Test
    fun singlePointIsCentred() {
        val scale = scale(count = 1)
        assertEquals(150f, scale.xFor(0.0))
        assertEquals(0, scale.indexAt(299f))
        assertEquals(0..0, scale.visibleIndices)
    }

    @Test
    fun indexAtFindsTheNearestPoint() {
        val scale = scale(count = 4)
        assertEquals(0, scale.indexAt(-20f))
        assertEquals(1, scale.indexAt(110f))
        assertEquals(2, scale.indexAt(160f))
        assertEquals(3, scale.indexAt(1000f))
    }

    @Test
    fun visibleIndicesCoverTheViewportAndItsNeighbours() {
        val zoomed = scale(count = 101, viewport = ChartViewport(start = 0.405, span = 0.1))
        assertEquals(40..51, zoomed.visibleIndices)
        assertEquals(0..100, scale(count = 101).visibleIndices)
    }

    @Test
    fun zoomKeepsTheFocusedPositionInPlace() {
        val before = ChartViewport(start = 0.2, span = 0.6)
        val after = before.zoomed(factor = 2.0, focus = 0.25, minSpan = 0.01)

        assertEquals(0.3, after.span, 1e-9)
        assertEquals(before.start + 0.25 * before.span, after.start + 0.25 * after.span, 1e-9)
    }

    @Test
    fun zoomAndPanStayInsideTheData() {
        val zoomed = ChartViewport().zoomed(factor = 100.0, focus = 1.0, minSpan = 0.2)
        assertEquals(ChartViewport(start = 0.8, span = 0.2), zoomed)
        assertEquals(0.8, zoomed.panned(5.0).start, 1e-9)
        assertEquals(0.0, zoomed.panned(-50.0).start, 1e-9)
        assertEquals(ChartViewport(), zoomed.zoomed(factor = 0.01, focus = 0.5, minSpan = 0.2))
        assertEquals(1.0, ChartViewport.minSpan(pointCount = 3))
    }

    @Test
    fun priceRangeFitsTheDataInsteadOfStartingAtZero() {
        val range = paddedPriceRange(362.0, 367.0)
        assertEquals(361.5, range.start, 1e-9)
        assertEquals(367.5, range.endInclusive, 1e-9)
    }

    @Test
    fun flatPricesStillGetARange() {
        val range = paddedPriceRange(50.0, 50.0)
        assertTrue(range.start < 50.0 && range.endInclusive > 50.0)
        assertTrue(paddedPriceRange(0.0, 0.0).let { it.start < it.endInclusive })
    }

    @Test
    fun priceTicksAreRoundAndInsideTheRange() {
        assertEquals(listOf(362.0, 364.0, 366.0), priceTicks(361.5..367.5))
        for (range in listOf(0.012..0.019, 9.0..11.0, 52_000.0..53_700.0)) {
            val ticks = priceTicks(range)
            assertTrue(ticks.size in 2..6, "$range gave $ticks")
            assertTrue(ticks.all { it in range }, "$range gave $ticks")
        }
    }

    @Test
    fun timeLabelsAreCappedAndDoNotOverlapOrStickOut() {
        for (count in listOf(2, 7, 23, 252, 11_000)) {
            for (labelWidth in listOf(30f, 60f, 110f)) {
                val scale = scale(count)
                val xs = timeLabelIndices(scale, widthPx = 300f, labelWidthPx = labelWidth)
                    .map { scale.xFor(it.toDouble()) }
                assertTrue(xs.size <= X_AXIS_LABEL_COUNT + 1)
                assertTrue(xs.all { it - labelWidth / 2 >= 0f && it + labelWidth / 2 <= 300f })
                assertTrue(xs.zipWithNext().all { (left, right) -> right - left >= labelWidth - 0.01f })
            }
        }
    }

    @Test
    fun yearOfDailyDataHasTimeLabels() {
        val labels = timeLabelIndices(scale(252), widthPx = 300f, labelWidthPx = 45f)
        assertTrue(labels.size in 4..X_AXIS_LABEL_COUNT, "Got $labels")
    }

    @Test
    fun smoothedLineIsFlatAtPeaksSoItCannotOvershoot() {
        val tangents = monotoneTangents(listOf(Offset(0f, 0f), Offset(1f, 10f), Offset(2f, 0f)))
        assertEquals(0f, tangents[1])
        assertEquals(0, monotoneTangents(emptyList()).size)
    }
}
