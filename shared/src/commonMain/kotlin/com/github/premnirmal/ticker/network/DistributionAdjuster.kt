package com.github.premnirmal.ticker.network

import com.github.premnirmal.ticker.components.AppClock
import com.github.premnirmal.ticker.components.AppLogger
import com.github.premnirmal.ticker.network.data.ChartEvents
import com.github.premnirmal.ticker.network.data.DistributionEvent
import com.github.premnirmal.ticker.network.data.Quote
import com.github.premnirmal.ticker.network.data.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs

/**
 * Resolves distribution-adjusted reference prices (accounting for cash dividends and capital gains)
 * from Yahoo Finance's daily chart endpoint and applies them to [Quote] daily change fields while
 * guarding against double-adjustment when Yahoo's quote feed has already adjusted `previousClose`.
 */
class DistributionAdjuster(
    private val chartApi: ChartApi,
    private val clock: AppClock = AppClock.AppClockImpl,
) {

    data class DailyDistributionReference(
        val rawPreviousClose: Double,
        val adjustedPreviousClose: Double,
        val lastBarTimestamp: Long,
        val lastBarClose: Double,
        val eventsAfterLastBar: List<DistributionEvent>,
        val fetchedAtMs: Long,
        /** The last trade time this reference was fetched for, if the caller knew it. */
        val requestedMarketTime: Long? = null,
    )

    private data class DailyBar(
        val timestamp: Long,
        val close: Double,
        val adjClose: Double?,
    )

    private val cacheMutex = Mutex()
    private val cache = mutableMapOf<String, DailyDistributionReference>()

    /** Per-symbol locks (guarded by [cacheMutex]) so concurrent lookups share a single request. */
    private val symbolLocks = mutableMapOf<String, Mutex>()

    /** Shared by all callers, so overlapping refreshes stay within the limit together. */
    private val requestSemaphore = Semaphore(MAX_CONCURRENT_REQUESTS)

    suspend fun fetchDailyReference(
        symbol: String,
        regularMarketTime: Long? = null,
    ): DailyDistributionReference? {
        cachedReference(symbol, regularMarketTime)?.let { return it }
        val symbolLock = cacheMutex.withLock { symbolLocks.getOrPut(symbol) { Mutex() } }
        return symbolLock.withLock {
            // Another caller may have fetched this symbol while we waited for the lock.
            cachedReference(symbol, regularMarketTime)
                ?: requestSemaphore.withPermit { requestDailyReference(symbol, regularMarketTime) }
        }
    }

    private suspend fun cachedReference(
        symbol: String,
        regularMarketTime: Long?,
    ): DailyDistributionReference? {
        val cached = cacheMutex.withLock { cache[symbol] } ?: return null
        return cached.takeIf { isCacheValid(it, clock.currentTimeMillis(), regularMarketTime) }
    }

    private suspend fun requestDailyReference(
        symbol: String,
        regularMarketTime: Long?,
    ): DailyDistributionReference? {
        return try {
            val historicalData = chartApi.fetchChartData(
                symbol = symbol,
                interval = DAILY_REFERENCE_INTERVAL,
                range = DAILY_REFERENCE_RANGE,
                events = DISTRIBUTION_EVENTS,
            )
            val result = historicalData.chart.result.firstOrNull() ?: return null
            val reference = extractDailyReference(result, clock.currentTimeMillis())
                ?.copy(requestedMarketTime = regularMarketTime)
                ?: return null
            cacheMutex.withLock { cache[symbol] = reference }
            reference
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            AppLogger.w(ex)
            null
        }
    }

    suspend fun adjustQuotes(
        quotes: List<Quote>,
        regularMarketTimes: Map<String, Long?>,
    ) {
        val eligibleQuotes = quotes.filter { canPayDistributions(it.quoteType) }
        if (eligibleQuotes.isEmpty()) return
        coroutineScope {
            eligibleQuotes.map { quote ->
                launch { adjustQuote(quote, regularMarketTimes[quote.symbol]) }
            }.joinAll()
        }
    }

    private suspend fun adjustQuote(quote: Quote, regularMarketTime: Long?) {
        if (quote.lastTradePrice <= 0f) return
        val currentPrevClose = if (quote.previousClose > 0f) {
            quote.previousClose.toDouble()
        } else {
            (quote.lastTradePrice - quote.change).toDouble()
        }
        if (currentPrevClose <= 0.0) return
        val reference = fetchDailyReference(quote.symbol, regularMarketTime) ?: return
        val adjustedPrev = resolveAdjustedPreviousClose(
            currentPreviousClose = currentPrevClose,
            regularMarketTime = regularMarketTime,
            reference = reference,
        ) ?: return
        if (adjustedPrev > 0.0) {
            quote.previousClose = adjustedPrev.toFloat()
            quote.change = quote.lastTradePrice - quote.previousClose
            quote.changeInPercent = (quote.change / quote.previousClose) * 100f
        }
    }

    /**
     * A reference expires after [CACHE_TTL_MS], or earlier when a new session has started since it was
     * fetched. The session check also accepts the trade time the reference was fetched for: when the
     * daily bars lag behind the last trade, fetching again would only return the same bars.
     */
    private fun isCacheValid(
        cached: DailyDistributionReference,
        nowMs: Long,
        regularMarketTime: Long?,
    ): Boolean {
        val withinTtl = nowMs - cached.fetchedAtMs < CACHE_TTL_MS
        val coveredUntil = maxOf(cached.lastBarTimestamp, cached.requestedMarketTime ?: 0L)
        val coversSession = regularMarketTime == null ||
            regularMarketTime - coveredUntil <= SAME_DAY_TOLERANCE_SECONDS
        return withinTtl && coversSession
    }

    companion object {
        const val DISTRIBUTION_EVENTS = "div,capitalGains"
        const val DAILY_REFERENCE_INTERVAL = "1d"
        const val DAILY_REFERENCE_RANGE = "5d"
        const val CACHE_TTL_MS = 30 * 60 * 1000L
        const val SAME_DAY_TOLERANCE_SECONDS = 43_200L
        const val RATIO_EPSILON = 1e-5
        const val PRICE_EPSILON = 1e-4
        const val MAX_CONCURRENT_REQUESTS = 5

        private val DISTRIBUTING_QUOTE_TYPES = setOf("EQUITY", "ETF", "MUTUALFUND")

        /**
         * Whether an instrument of Yahoo's [quoteType] can pay distributions. Crypto, currencies,
         * futures, indexes etc. never do, so they need no daily reference. An unknown (missing) type
         * can't be ruled out.
         */
        fun canPayDistributions(quoteType: String?): Boolean =
            quoteType.isNullOrBlank() || quoteType in DISTRIBUTING_QUOTE_TYPES

        fun allDistributionEvents(events: ChartEvents?): List<DistributionEvent> {
            val all = events?.dividends?.values.orEmpty() + events?.capitalGains?.values.orEmpty()
            return all
                .filter { it.amount != null && it.amount > 0.0 && it.date != null }
                .sortedBy { it.date!! }
        }

        fun extractDailyReference(
            result: Result,
            fetchedAtMs: Long,
        ): DailyDistributionReference? {
            val timestamps = result.timestamp ?: return null
            val closes = result.indicators?.quote?.firstOrNull()?.close ?: return null
            val adjCloses = result.indicators.adjclose?.firstOrNull()?.adjclose
            val bars = timestamps.mapIndexedNotNull { i, ts ->
                val close = closes.getOrNull(i)
                if (close != null && close > 0.0) {
                    DailyBar(timestamp = ts, close = close, adjClose = adjCloses?.getOrNull(i))
                } else {
                    null
                }
            }.sortedBy { it.timestamp }
            if (bars.isEmpty()) return null

            val allEvents = allDistributionEvents(result.events)
            val lastBar = bars.last()
            val eventsAfterLastBar = allEvents.filter {
                it.date!! > lastBar.timestamp + SAME_DAY_TOLERANCE_SECONDS
            }

            val rawPrev: Double
            val adjustedPrev: Double
            if (bars.size >= 2) {
                val prevBar = bars[bars.size - 2]
                rawPrev = prevBar.close
                adjustedPrev = computeAdjustedPrevFromPair(prevBar, lastBar, allEvents)
            } else {
                rawPrev = lastBar.close
                adjustedPrev = lastBar.close
            }

            return DailyDistributionReference(
                rawPreviousClose = rawPrev,
                adjustedPreviousClose = adjustedPrev,
                lastBarTimestamp = lastBar.timestamp,
                lastBarClose = lastBar.close,
                eventsAfterLastBar = eventsAfterLastBar,
                fetchedAtMs = fetchedAtMs,
            )
        }

        private fun computeAdjustedPrevFromPair(
            prevBar: DailyBar,
            lastBar: DailyBar,
            allEvents: List<DistributionEvent>,
        ): Double {
            val rawPrev = prevBar.close
            val prevAdj = prevBar.adjClose
            val lastAdj = lastBar.adjClose
            val stepRatio = if (prevAdj != null && lastAdj != null && prevAdj > 0.0 && lastAdj > 0.0) {
                (prevAdj / prevBar.close) / (lastAdj / lastBar.close)
            } else {
                null
            }
            if (stepRatio != null && stepRatio > 0.0 && stepRatio < 1.0 - RATIO_EPSILON) {
                return rawPrev * stepRatio
            }
            val dayDist = allEvents
                .filter { event ->
                    val date = event.date!!
                    date > prevBar.timestamp + SAME_DAY_TOLERANCE_SECONDS &&
                        abs(date - lastBar.timestamp) <= SAME_DAY_TOLERANCE_SECONDS
                }
                .sumOf { it.amount!! }
            return if (dayDist > 0.0 && dayDist < rawPrev) rawPrev - dayDist else rawPrev
        }

        fun resolveAdjustedPreviousClose(
            currentPreviousClose: Double,
            regularMarketTime: Long?,
            reference: DailyDistributionReference,
        ): Double? {
            if (regularMarketTime != null &&
                regularMarketTime - reference.lastBarTimestamp > SAME_DAY_TOLERANCE_SECONDS
            ) {
                // Only events from the last trade's own session: never an upcoming ex-date, nor one
                // from an earlier session that the daily bars haven't caught up with.
                val dayDist = reference.eventsAfterLastBar
                    .filter { regularMarketTime - it.date!! in 0..SAME_DAY_TOLERANCE_SECONDS }
                    .sumOf { it.amount!! }
                return if (dayDist > 0.0 && dayDist < reference.lastBarClose) {
                    adjustIfNotAlreadyAdjusted(
                        currentPreviousClose = currentPreviousClose,
                        rawPrev = reference.lastBarClose,
                        adjPrev = reference.lastBarClose - dayDist,
                    )
                } else {
                    null
                }
            }
            if (regularMarketTime != null &&
                reference.lastBarTimestamp - regularMarketTime > SAME_DAY_TOLERANCE_SECONDS
            ) {
                return null
            }
            return adjustIfNotAlreadyAdjusted(
                currentPreviousClose = currentPreviousClose,
                rawPrev = reference.rawPreviousClose,
                adjPrev = reference.adjustedPreviousClose,
            )
        }

        private fun adjustIfNotAlreadyAdjusted(
            currentPreviousClose: Double,
            rawPrev: Double,
            adjPrev: Double,
        ): Double? {
            if (rawPrev <= 0.0 || adjPrev <= 0.0 || abs(rawPrev - adjPrev) <= PRICE_EPSILON) {
                return null
            }
            // Guard against double adjustment when Yahoo's feed has already adjusted previousClose.
            if (abs(currentPreviousClose - adjPrev) <= abs(currentPreviousClose - rawPrev)) {
                return null
            }
            return adjPrev
        }
    }
}
