package com.github.premnirmal.ticker.model

import com.github.premnirmal.ticker.UserPreferences
import com.github.premnirmal.ticker.components.AppLogger
import com.github.premnirmal.ticker.components.ioDispatcher
import com.github.premnirmal.ticker.network.ChartApi
import com.github.premnirmal.ticker.network.DistributionAdjuster
import com.github.premnirmal.ticker.network.data.ChartEvents
import com.github.premnirmal.ticker.network.data.DataPoint
import com.github.premnirmal.ticker.network.data.DistributionEvent
import com.github.premnirmal.ticker.network.data.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Fetches a symbol's chart history for a [Range] and maps it into the shared [ChartData] model.
 * Moved from the Android-only `:app` module into `commonMain`: it no longer depends on `Timber`
 * (now [AppLogger]), `Dispatchers.IO` (now [ioDispatcher]) or Hilt/`javax.inject` (it is now plain
 * and constructed by the platform DI layer, e.g. `:app`'s `NetworkModule`). The public contract
 * (`suspend fun fetchDataByRange(symbol, range): FetchResult<ChartData>`) is unchanged so existing
 * `:app` callers do not need to change.
 */
class HistoryProvider(
    private val chartApi: ChartApi,
    private val userPreferences: UserPreferences? = null,
    private val distributionAdjuster: DistributionAdjuster? = null,
) {

    private data class RawCandle(
        val stamp: Long,
        val high: Double,
        val low: Double,
        val open: Double,
        val close: Double,
        val adjClose: Double?,
    )

    suspend fun fetchDataByRange(
        symbol: String,
        range: Range
    ): FetchResult<ChartData> = withContext(ioDispatcher) {
        val adjust = userPreferences?.adjustForDistributions() == true
        val chartData = try {
            val historicalData =
                chartApi.fetchChartData(
                    symbol = symbol,
                    interval = range.intervalParam(),
                    range = range.rangeParam(),
                    events = if (adjust) DistributionAdjuster.DISTRIBUTION_EVENTS else null,
                )
            val result = historicalData.chart.result.first()
            buildChartData(symbol = symbol, range = range, result = result, adjust = adjust)
        } catch (ex: Exception) {
            if (ex is CancellationException) throw ex
            AppLogger.w(ex)
            return@withContext FetchResult.failure(
                FetchException("Error fetching datapoints", ex)
            )
        }
        return@withContext FetchResult.success(chartData)
    }

    private suspend fun buildChartData(
        symbol: String,
        range: Range,
        result: Result,
        adjust: Boolean,
    ): ChartData {
        val meta = result.meta
        val candles = parseCandles(result)
        val regularMarketPrice = meta.regularMarketPrice.toFloat()

        if (!adjust) {
            return ChartData(
                chartPreviousClose = meta.chartPreviousClose.toFloat(),
                regularMarketPrice = regularMarketPrice,
                dataPoints = candles.map { it.toDataPoint() },
                firstTradeDate = meta.firstTradeDate,
            )
        }

        if (range == Range.ONE_DAY) {
            val adjustedPrev = resolveOneDayPreviousClose(symbol, meta.chartPreviousClose, meta.regularMarketTime)
            return ChartData(
                chartPreviousClose = adjustedPrev.toFloat(),
                regularMarketPrice = regularMarketPrice,
                dataPoints = candles.map { it.toDataPoint() },
                firstTradeDate = meta.firstTradeDate,
            )
        }

        return buildAdjustedMultiDayChartData(
            candles = candles,
            rawChartPreviousClose = meta.chartPreviousClose,
            regularMarketPrice = regularMarketPrice,
            firstTradeDate = meta.firstTradeDate,
            events = result.events,
        )
    }

    private suspend fun resolveOneDayPreviousClose(
        symbol: String,
        rawPreviousClose: Double,
        regularMarketTime: Long?,
    ): Double {
        val reference = distributionAdjuster?.fetchDailyReference(symbol, regularMarketTime)
            ?: return rawPreviousClose
        return DistributionAdjuster.resolveAdjustedPreviousClose(
            currentPreviousClose = rawPreviousClose,
            regularMarketTime = regularMarketTime,
            reference = reference,
        ) ?: rawPreviousClose
    }

    private fun buildAdjustedMultiDayChartData(
        candles: List<RawCandle>,
        rawChartPreviousClose: Double,
        regularMarketPrice: Float,
        firstTradeDate: Long?,
        events: ChartEvents?,
    ): ChartData {
        val hasAdjClose = candles.any { val a = it.adjClose; a != null && a > 0.0 }
        if (hasAdjClose) {
            return adjustWithAdjClose(
                candles = candles,
                rawChartPreviousClose = rawChartPreviousClose,
                regularMarketPrice = regularMarketPrice,
                firstTradeDate = firstTradeDate,
                allEvents = DistributionAdjuster.allDistributionEvents(events),
            )
        }
        val allEvents = DistributionAdjuster.allDistributionEvents(events)
        if (allEvents.isNotEmpty() && candles.isNotEmpty()) {
            return adjustWithEvents(
                candles = candles,
                rawChartPreviousClose = rawChartPreviousClose,
                regularMarketPrice = regularMarketPrice,
                firstTradeDate = firstTradeDate,
                allEvents = allEvents,
            )
        }
        return ChartData(
            chartPreviousClose = rawChartPreviousClose.toFloat(),
            regularMarketPrice = regularMarketPrice,
            dataPoints = candles.map { it.toDataPoint() },
            firstTradeDate = firstTradeDate,
        )
    }

    private fun adjustWithAdjClose(
        candles: List<RawCandle>,
        rawChartPreviousClose: Double,
        regularMarketPrice: Float,
        firstTradeDate: Long?,
        allEvents: List<DistributionEvent>,
    ): ChartData {
        val dataPoints = candles.map { candle ->
            val adj = candle.adjClose
            if (adj != null && adj > 0.0 && candle.close > 0.0) {
                val ratio = adj / candle.close
                DataPoint(
                    candle.stamp.toFloat(),
                    (candle.high * ratio).toFloat(),
                    (candle.low * ratio).toFloat(),
                    (candle.open * ratio).toFloat(),
                    adj.toFloat(),
                )
            } else {
                candle.toDataPoint()
            }
        }
        val firstValid = candles.firstOrNull {
            val a = it.adjClose
            a != null && a > 0.0 && it.close > 0.0
        }
        val adjustedPrevClose = if (firstValid != null) {
            val firstRatio = firstValid.adjClose!! / firstValid.close
            val firstDayDist = allEvents
                .filter { abs(it.date!! - firstValid.stamp) <= DistributionAdjuster.SAME_DAY_TOLERANCE_SECONDS }
                .sumOf { it.amount!! }
            val basePrev = if (firstDayDist > 0.0 && firstDayDist < rawChartPreviousClose) {
                rawChartPreviousClose - firstDayDist
            } else {
                rawChartPreviousClose
            }
            basePrev * firstRatio
        } else {
            rawChartPreviousClose
        }
        return ChartData(
            chartPreviousClose = adjustedPrevClose.toFloat(),
            regularMarketPrice = regularMarketPrice,
            dataPoints = dataPoints,
            firstTradeDate = firstTradeDate,
        )
    }

    private fun adjustWithEvents(
        candles: List<RawCandle>,
        rawChartPreviousClose: Double,
        regularMarketPrice: Float,
        firstTradeDate: Long?,
        allEvents: List<DistributionEvent>,
    ): ChartData {
        val adjustedPoints = arrayOfNulls<DataPoint>(candles.size)
        var factor = 1.0
        for (i in candles.lastIndex downTo 0) {
            val candle = candles[i]
            adjustedPoints[i] = DataPoint(
                candle.stamp.toFloat(),
                (candle.high * factor).toFloat(),
                (candle.low * factor).toFloat(),
                (candle.open * factor).toFloat(),
                (candle.close * factor).toFloat(),
            )
            val dayDist = allEvents
                .filter { abs(it.date!! - candle.stamp) <= DistributionAdjuster.SAME_DAY_TOLERANCE_SECONDS }
                .sumOf { it.amount!! }
            val priorClose = if (i > 0) candles[i - 1].close else rawChartPreviousClose
            if (dayDist > 0.0 && priorClose > 0.0 && dayDist < priorClose) {
                factor *= (priorClose - dayDist) / priorClose
            }
        }
        return ChartData(
            chartPreviousClose = (rawChartPreviousClose * factor).toFloat(),
            regularMarketPrice = regularMarketPrice,
            dataPoints = adjustedPoints.filterNotNull(),
            firstTradeDate = firstTradeDate,
        )
    }

    private fun parseCandles(result: Result): List<RawCandle> {
        val timestamp = result.timestamp ?: return emptyList()
        val dataQuote = result.indicators?.quote?.firstOrNull() ?: return emptyList()
        val highs = dataQuote.high ?: return emptyList()
        val lows = dataQuote.low ?: return emptyList()
        val opens = dataQuote.open ?: return emptyList()
        val closes = dataQuote.close ?: return emptyList()
        val adjCloses = result.indicators.adjclose?.firstOrNull()?.adjclose
        return timestamp.mapIndexedNotNull { i, stamp ->
            val high = highs.getOrNull(i)
            val low = lows.getOrNull(i)
            val open = opens.getOrNull(i)
            val close = closes.getOrNull(i)
            if (high == null || low == null || open == null || close == null) {
                null
            } else {
                RawCandle(
                    stamp = stamp,
                    high = high,
                    low = low,
                    open = open,
                    close = close,
                    adjClose = adjCloses?.getOrNull(i),
                )
            }
        }.sortedBy { it.stamp }
    }

    private fun RawCandle.toDataPoint(): DataPoint = DataPoint(
        stamp.toFloat(),
        high.toFloat(),
        low.toFloat(),
        open.toFloat(),
        close.toFloat(),
    )
}
