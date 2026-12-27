package com.github.premnirmal.ticker.detail

import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.premnirmal.shared.resources.Res
import com.github.premnirmal.shared.resources.ic_candle_off
import com.github.premnirmal.shared.resources.ic_candle_on
import com.github.premnirmal.ticker.network.data.DataPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import kotlin.math.abs

/** Space above the plot for the candlestick button and the readout, so neither covers any prices. */
internal val ChartHeaderHeight = 44.dp

private val CandlestickButtonWidth = 48.dp
private val AxisLabelGap = 4.dp
private val TimeLabelSpacing = 8.dp
private val MinCandleSpacing = 3.dp
private val MaxCandleWidth = 20.dp
private val LineWidth = 2.dp
private val WickWidth = 1.dp
private val SelectionDotRadius = 5.dp
private val MinFlingVelocity = 50.dp

/** Fraction of the space between two candles that a candle's body fills. */
private const val CANDLE_BODY_FRACTION = 0.7f
private const val GRID_ALPHA = 0.2f
private const val AREA_ALPHA = 0.4f
private const val READOUT_ALPHA = 0.95f
private const val DOUBLE_TAP_ZOOM = 2.0

/** Double-tapping zooms in until this many times the full width, then back out. */
private const val MAX_DOUBLE_TAP_ZOOM = 4.0

/** How many points are measured to find the widest time label. */
private const val LABEL_SAMPLE_COUNT = 8
private const val TEXT_CACHE_SIZE = 32

/** The localised labels used by [PriceChartView]. */
internal data class PriceChartStrings(
    val candlestickChart: String,
    val open: String,
    val high: String,
    val low: String,
    val close: String
)

/** The colours used by [PriceChartView]. [up] and [down] are the candle colours. */
internal data class PriceChartColors(
    val line: Color,
    val up: Color,
    val down: Color
)

/** Platform-specific (locale and preference aware) formatting of chart values. */
internal class PriceChartFormatters(
    /** Formats an epoch-second timestamp for the time axis. */
    val timeAxis: (Double) -> String,
    /** Formats a price for the price axis. */
    val priceAxis: (Double) -> String,
    /** Formats the inspected point's epoch-second timestamp. */
    val markerDate: (Double) -> String,
    /** Formats the inspected point's price. */
    val markerPrice: (Double) -> String
)

/**
 * Multiplatform price chart, drawn directly on a Compose [Canvas]. It shows the closing prices as
 * an area-filled line or, when [showCandlesticks] is set, each point's open/high/low/close as a
 * candle. When there are too many points to draw one candle each, neighbouring points are merged.
 *
 * The button that switches between the two is hidden when [onShowCandlesticksChange] is null.
 *
 * Pinch or double-tap to zoom, drag sideways to pan while zoomed in, and press or tap to inspect a
 * point.
 */
@Composable
internal fun PriceChartView(
    dataPoints: List<DataPoint>,
    showCandlesticks: Boolean,
    onShowCandlesticksChange: ((Boolean) -> Unit)?,
    colors: PriceChartColors,
    formatters: PriceChartFormatters,
    strings: PriceChartStrings,
    modifier: Modifier = Modifier
) {
    if (dataPoints.isEmpty()) return
    val scope = rememberCoroutineScope()
    val interaction = remember(dataPoints) { ChartInteraction(dataPoints.size, scope) }

    BoxWithConstraints(modifier) {
        val layout = rememberPriceChartLayout(
            dataPoints = dataPoints,
            showCandlesticks = showCandlesticks,
            viewport = interaction.viewport,
            formatters = formatters,
            size = IntSize(constraints.maxWidth, constraints.maxHeight)
        )
        val currentLayout by rememberUpdatedState(layout)
        val selectedBar = interaction.selectedIndex?.let { layout.barAt(it) }

        val haptics = LocalHapticFeedback.current
        LaunchedEffect(selectedBar) {
            if (interaction.isInspecting && selectedBar != null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }

        val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = GRID_ALPHA)
        val selectionColor = MaterialTheme.colorScheme.onSurfaceVariant
        val surfaceColor = MaterialTheme.colorScheme.surface
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(interaction) {
                    detectChartGestures(interaction.gestureListener(this) { currentLayout })
                }
        ) {
            drawAxes(layout, gridColor)
            if (showCandlesticks) drawCandles(layout, colors) else drawPriceLine(layout, colors.line)
            if (selectedBar != null) {
                drawSelection(
                    layout = layout,
                    bar = selectedBar,
                    guidelineColor = selectionColor,
                    dotColor = colors.line.takeUnless { showCandlesticks },
                    dotCenterColor = surfaceColor
                )
            }
        }

        if (selectedBar != null) {
            ChartReadout(
                date = readoutDate(selectedBar, dataPoints, formatters.markerDate),
                price = readoutPrice(selectedBar, showCandlesticks, formatters.markerPrice, strings),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    // Keep clear of the button in the corner.
                    .padding(end = if (onShowCandlesticksChange != null) CandlestickButtonWidth else 0.dp)
            )
        }
        if (onShowCandlesticksChange != null) {
            CandlestickToggle(
                checked = showCandlesticks,
                onCheckedChange = onShowCandlesticksChange,
                label = strings.candlestickChart,
                modifier = Modifier.align(Alignment.TopEnd)
            )
        }
    }
}

/** Off: an outlined candle. On: a filled candle on a highlighted background. */
@Composable
private fun CandlestickToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    modifier: Modifier = Modifier
) {
    IconToggleButton(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        colors = IconButtonDefaults.iconToggleButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            checkedContainerColor = MaterialTheme.colorScheme.primary,
            checkedContentColor = MaterialTheme.colorScheme.onPrimary
        )
    ) {
        Icon(
            painter = painterResource(if (checked) Res.drawable.ic_candle_on else Res.drawable.ic_candle_off),
            contentDescription = label
        )
    }
}

/** The inspected point's date and price(s), shown above the plot. */
@Composable
private fun ChartReadout(date: String, price: String, modifier: Modifier = Modifier) {
    // No extra letter spacing, so a candle's four prices fit on one line on most phones.
    val textStyle = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(percent = 50),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = READOUT_ALPHA),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = date, style = textStyle)
            Text(
                text = price,
                style = textStyle,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
        }
    }
}

private fun readoutDate(bar: PriceBar, dataPoints: List<DataPoint>, format: (Double) -> String): String {
    val first = format(dataPoints[bar.firstIndex].xVal.toDouble())
    val last = format(dataPoints[bar.lastIndex].xVal.toDouble())
    return if (first == last) first else "$first – $last"
}

private fun readoutPrice(
    bar: PriceBar,
    showCandlesticks: Boolean,
    format: (Double) -> String,
    strings: PriceChartStrings
): String {
    if (!showCandlesticks) return format(bar.close.toDouble())
    return listOf(
        strings.open to bar.open,
        strings.high to bar.high,
        strings.low to bar.low,
        strings.close to bar.close
    ).joinToString(separator = "  ") { (label, value) -> "$label\u00A0${format(value.toDouble())}" }
}

/** Zoom, pan and selection state for one set of data. */
private class ChartInteraction(pointCount: Int, private val scope: CoroutineScope) {
    private val minSpan = ChartViewport.minSpan(pointCount)
    private var flingJob: Job? = null

    var viewport by mutableStateOf(ChartViewport())
        private set

    /** The data point being inspected. A tap keeps it selected; a press only while it lasts. */
    var selectedIndex by mutableStateOf<Int?>(null)
        private set
    var isInspecting by mutableStateOf(false)
        private set

    fun gestureListener(density: Density, layout: () -> PriceChartLayout): ChartGestureListener = object : ChartGestureListener {
        private val minFlingVelocityPx = with(density) { MinFlingVelocity.toPx() }

        override val canPan: Boolean get() = viewport.isZoomed

        override fun onTouchDown() {
            flingJob?.cancel()
        }

        override fun onTransform(centroid: Offset, panX: Float, zoom: Float) {
            val plot = layout().plot
            if (plot.width <= 0f) return
            viewport = viewport
                .zoomed(zoom.toDouble(), focusOf(centroid, plot), minSpan)
                .panned(-panX.toDouble() / plot.width)
        }

        override fun onFling(velocityX: Float) {
            val width = layout().plot.width
            if (width <= 0f || abs(velocityX) < minFlingVelocityPx) return
            flingJob = scope.launch {
                var previous = 0f
                AnimationState(initialValue = 0f, initialVelocity = velocityX).animateDecay(exponentialDecay()) {
                    val before = viewport
                    viewport = before.panned(-(value - previous).toDouble() / width)
                    val moved = value != previous
                    previous = value
                    // Stop at either end of the data.
                    if (moved && viewport == before) cancelAnimation()
                }
            }
        }

        override fun onTap(position: Offset) {
            selectedIndex = if (selectedIndex == null) layout().scale.indexAt(position.x) else null
        }

        override fun onDoubleTap(position: Offset) {
            selectedIndex = null
            val canZoomIn = viewport.span > maxOf(minSpan, 1.0 / MAX_DOUBLE_TAP_ZOOM)
            viewport = if (canZoomIn) {
                viewport.zoomed(DOUBLE_TAP_ZOOM, focusOf(position, layout().plot), minSpan)
            } else {
                ChartViewport()
            }
        }

        override fun onInspect(x: Float) {
            isInspecting = true
            selectedIndex = layout().scale.indexAt(x)
        }

        override fun onInspectEnd() {
            isInspecting = false
            selectedIndex = null
        }

        private fun focusOf(position: Offset, plot: Rect): Double =
            if (plot.width <= 0f) 0.0 else (position.x / plot.width).toDouble().coerceIn(0.0, 1.0)
    }
}

private class AxisLabel(val position: Float, val text: TextLayoutResult)

/** Everything needed to draw one frame of the chart, in pixels. */
private class PriceChartLayout(
    val plot: Rect,
    val scale: ChartXScale,
    val bars: List<PriceBar>,
    private val bucketSize: Int,
    private val priceRange: ClosedFloatingPointRange<Double>,
    val priceLabels: List<AxisLabel>,
    val timeLabels: List<AxisLabel>
) {
    val visibleBars: List<PriceBar> = bars.visibleIn(scale, bucketSize)

    fun barAt(index: Int): PriceBar? = bars.getOrNull(index / bucketSize)

    fun yFor(price: Float): Float = plot.yFor(price.toDouble(), priceRange)
}

private fun Rect.yFor(price: Double, range: ClosedFloatingPointRange<Double>): Float =
    bottom - ((price - range.start) / (range.endInclusive - range.start)).toFloat() * height

private fun List<PriceBar>.visibleIn(scale: ChartXScale, bucketSize: Int): List<PriceBar> =
    subList(scale.visibleIndices.first / bucketSize, scale.visibleIndices.last / bucketSize + 1)

@Composable
private fun rememberPriceChartLayout(
    dataPoints: List<DataPoint>,
    showCandlesticks: Boolean,
    viewport: ChartViewport,
    formatters: PriceChartFormatters,
    size: IntSize
): PriceChartLayout {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = TEXT_CACHE_SIZE)
    val labelStyle = TextStyle(
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 12.sp,
        textAlign = TextAlign.Center
    )
    // Sized from the whole series, so the plot does not change size while panning.
    val labelSizes = remember(dataPoints, formatters, labelStyle, textMeasurer) {
        measureAxisLabels(dataPoints, formatters, labelStyle, textMeasurer)
    }
    val plot = with(density) {
        Rect(
            left = 0f,
            top = ChartHeaderHeight.toPx(),
            right = (size.width - labelSizes.price.width - AxisLabelGap.toPx()).coerceAtLeast(0f),
            bottom = (size.height - labelSizes.time.height - AxisLabelGap.toPx())
                .coerceAtLeast(ChartHeaderHeight.toPx())
        )
    }
    val scale = remember(dataPoints, showCandlesticks, viewport, plot) {
        ChartXScale(
            pointCount = dataPoints.size,
            edgePadding = if (showCandlesticks) ChartXScale.HALF_POINT else 0.0,
            viewport = viewport,
            widthPx = plot.width
        )
    }
    val bucketSize = if (showCandlesticks) {
        candleBucketSize(scale.visiblePoints, plot.width, with(density) { MinCandleSpacing.toPx() })
    } else {
        1
    }
    val bars = remember(dataPoints, bucketSize) { dataPoints.toPriceBars(bucketSize) }

    return remember(scale, bars, formatters, labelStyle, labelSizes) {
        val visible = bars.visibleIn(scale, bucketSize)
        val range = paddedPriceRange(
            min = visible.minOf { if (showCandlesticks) it.low else it.close }.toDouble(),
            max = visible.maxOf { if (showCandlesticks) it.high else it.close }.toDouble()
        )
        val timeLabelWidth = labelSizes.time.width + with(density) { TimeLabelSpacing.toPx() }
        PriceChartLayout(
            plot = plot,
            scale = scale,
            bars = bars,
            bucketSize = bucketSize,
            priceRange = range,
            priceLabels = priceTicks(range).map { price ->
                AxisLabel(plot.yFor(price, range), textMeasurer.measure(formatters.priceAxis(price), labelStyle))
            },
            timeLabels = timeLabelIndices(scale, plot.width, timeLabelWidth).map { index ->
                val text = formatters.timeAxis(dataPoints[index].xVal.toDouble())
                AxisLabel(scale.xFor(index.toDouble()), textMeasurer.measure(text, labelStyle))
            }
        )
    }
}

private class AxisLabelSizes(val price: IntSize, val time: IntSize)

private fun measureAxisLabels(
    dataPoints: List<DataPoint>,
    formatters: PriceChartFormatters,
    style: TextStyle,
    textMeasurer: TextMeasurer
): AxisLabelSizes {
    fun widest(labels: List<String>): IntSize {
        val sizes = labels.distinct().map { textMeasurer.measure(it, style).size }
        return IntSize(sizes.maxOf { it.width }, sizes.maxOf { it.height })
    }

    val range = paddedPriceRange(
        min = dataPoints.minOf { it.shadowL }.toDouble(),
        max = dataPoints.maxOf { it.shadowH }.toDouble()
    )
    val prices = priceTicks(range) + range.start + range.endInclusive
    val times = dataPoints.indices
        .step((dataPoints.size / LABEL_SAMPLE_COUNT).coerceAtLeast(1))
        .map { dataPoints[it].xVal.toDouble() }
    return AxisLabelSizes(
        price = widest(prices.map(formatters.priceAxis)),
        time = widest(times.map(formatters.timeAxis))
    )
}

private fun DrawScope.drawAxes(layout: PriceChartLayout, gridColor: Color) {
    val plot = layout.plot
    layout.priceLabels.forEach { label ->
        drawLine(
            color = gridColor,
            start = Offset(plot.left, label.position),
            end = Offset(plot.right, label.position),
            strokeWidth = 1.dp.toPx()
        )
        drawText(
            label.text,
            topLeft = Offset(plot.right + AxisLabelGap.toPx(), label.position - label.text.size.height / 2f)
        )
    }
    layout.timeLabels.forEach { label ->
        drawText(
            label.text,
            topLeft = Offset(label.position - label.text.size.width / 2f, plot.bottom + AxisLabelGap.toPx())
        )
    }
}

private inline fun DrawScope.clipToPlot(plot: Rect, block: DrawScope.() -> Unit) =
    clipRect(plot.left, plot.top, plot.right, plot.bottom, block = block)

private fun DrawScope.drawPriceLine(layout: PriceChartLayout, color: Color) {
    val plot = layout.plot
    val points = layout.visibleBars.map { Offset(layout.scale.xFor(it.centerIndex), layout.yFor(it.close)) }
    if (points.size == 1) {
        drawCircle(color, radius = LineWidth.toPx(), center = points.single())
        return
    }
    val line = smoothPath(points)
    val area = smoothPath(points).apply {
        lineTo(points.last().x, plot.bottom)
        lineTo(points.first().x, plot.bottom)
        close()
    }
    clipToPlot(plot) {
        drawPath(area, color = color.copy(alpha = AREA_ALPHA))
        drawPath(line, color = color, style = Stroke(width = LineWidth.toPx(), cap = StrokeCap.Round))
    }
}

@Suppress("MagicNumber")
private fun smoothPath(points: List<Offset>): Path = Path().apply {
    val tangents = monotoneTangents(points)
    moveTo(points.first().x, points.first().y)
    for (i in 0 until points.size - 1) {
        val start = points[i]
        val end = points[i + 1]
        val third = (end.x - start.x) / 3f
        cubicTo(
            start.x + third,
            start.y + tangents[i] * third,
            end.x - third,
            end.y - tangents[i + 1] * third,
            end.x,
            end.y
        )
    }
}

private fun DrawScope.drawCandles(layout: PriceChartLayout, colors: PriceChartColors) {
    val minSize = 1.dp.toPx()
    clipToPlot(layout.plot) {
        layout.visibleBars.forEach { bar ->
            val color = if (bar.isUp) colors.up else colors.down
            val x = layout.scale.xFor(bar.centerIndex)
            drawLine(
                color = color,
                start = Offset(x, layout.yFor(bar.high)),
                end = Offset(x, layout.yFor(bar.low)),
                strokeWidth = WickWidth.toPx()
            )
            // A candle that closed where it opened still gets a visible, flat body.
            val top = layout.yFor(maxOf(bar.open, bar.close))
            val height = (layout.yFor(minOf(bar.open, bar.close)) - top).coerceAtLeast(minSize)
            val width = (layout.scale.pointWidthPx * bar.pointCount * CANDLE_BODY_FRACTION)
                .coerceIn(minSize, MaxCandleWidth.toPx())
            drawRect(color = color, topLeft = Offset(x - width / 2f, top), size = Size(width, height))
        }
    }
}

/** A line through the inspected bar and, on a line chart ([dotColor] is set), a dot on its price. */
private fun DrawScope.drawSelection(
    layout: PriceChartLayout,
    bar: PriceBar,
    guidelineColor: Color,
    dotColor: Color?,
    dotCenterColor: Color
) {
    val x = layout.scale.xFor(bar.centerIndex)
    if (x !in layout.plot.left..layout.plot.right) return
    drawLine(
        color = guidelineColor,
        start = Offset(x, layout.plot.top),
        end = Offset(x, layout.plot.bottom),
        strokeWidth = 1.dp.toPx()
    )
    if (dotColor != null) {
        val center = Offset(x, layout.yFor(bar.close))
        drawCircle(dotColor, radius = SelectionDotRadius.toPx(), center = center)
        drawCircle(dotCenterColor, radius = SelectionDotRadius.toPx() / 2f, center = center)
    }
}
