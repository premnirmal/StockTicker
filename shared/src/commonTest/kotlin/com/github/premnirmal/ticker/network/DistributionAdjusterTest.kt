package com.github.premnirmal.ticker.network

import com.github.premnirmal.ticker.components.AppClock
import com.github.premnirmal.ticker.network.data.Quote
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class DistributionAdjusterTest {

    private class FakeClock(var nowMillis: Long = 1_700_000_000_000L) : AppClock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(nowMillis)
        override fun currentTimeMillis(): Long = nowMillis
        override fun elapsedRealtime(): Long = nowMillis
    }

    private val jsonHeaders =
        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    private fun chartJson(
        symbol: String = "TEST",
        timestamps: List<Long>,
        closes: List<Double>,
        adjCloses: List<Double>? = null,
        dividends: Map<Long, Double> = emptyMap(),
        capitalGains: Map<Long, Double> = emptyMap(),
    ): String {
        val tsStr = timestamps.joinToString(",")
        val closeStr = closes.joinToString(",")
        val adjStr = adjCloses?.let {
            ""","adjclose":[{"adjclose":[${it.joinToString(",")}]}]"""
        }.orEmpty()
        val divJson = if (dividends.isNotEmpty()) {
            val entries = dividends.entries.joinToString(",") { (d, amt) ->
                """"$d":{"amount":$amt,"date":$d}"""
            }
            """"dividends":{$entries}"""
        } else {
            null
        }
        val cgJson = if (capitalGains.isNotEmpty()) {
            val entries = capitalGains.entries.joinToString(",") { (d, amt) ->
                """"$d":{"amount":$amt,"date":$d}"""
            }
            """"capitalGains":{$entries}"""
        } else {
            null
        }
        val eventsParts = listOfNotNull(divJson, cgJson)
        val eventsStr = if (eventsParts.isNotEmpty()) {
            ""","events":{${eventsParts.joinToString(",")}}"""
        } else {
            ""
        }
        return """
        {"chart":{"result":[{
          "meta":{"currency":"USD","symbol":"$symbol","regularMarketPrice":${closes.last()},"chartPreviousClose":${closes.first()}},
          "timestamp":[$tsStr],
          "indicators":{"quote":[{"open":[$closeStr],"high":[$closeStr],"low":[$closeStr],"close":[$closeStr]}]$adjStr}
          $eventsStr
        }],"error":null}}
        """.trimIndent()
    }

    private fun adjuster(engine: MockEngine, clock: FakeClock = FakeClock()): DistributionAdjuster {
        val client = HttpClient(engine) { installDefaults() }
        return DistributionAdjuster(
            chartApi = ChartApi(baseUrl = "https://query1.finance.yahoo.com/v8/finance/", httpClient = client),
            clock = clock,
        )
    }

    @Test
    fun adjustQuotes_adjustsUnadjustedPreviousCloseOnExDividendDate() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "VTI",
                    timestamps = listOf(t1, t2),
                    closes = listOf(100.0, 99.0),
                    adjCloses = listOf(98.0, 99.0),
                    dividends = mapOf(t2 to 2.0),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val quote = Quote(
            symbol = "VTI",
            lastTradePrice = 99f,
            change = -1f,
            changeInPercent = -1f,
        ).apply { previousClose = 100f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("VTI" to t2))

        assertEquals(98f, quote.previousClose, 0.01f)
        assertEquals(1f, quote.change, 0.01f)
        assertEquals((1f / 98f) * 100f, quote.changeInPercent, 0.05f)
    }

    @Test
    fun adjustQuotes_doesNotDoubleAdjustWhenAlreadyAdjustedByYahoo() = runTest {
        // Mirrors NYSE/NYSEArca tickers (e.g., DIS / VHT) where v7 regularMarketPreviousClose
        // is already reduced by the dividend amount.
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "DIS",
                    timestamps = listOf(t1, t2),
                    closes = listOf(129.72, 126.24),
                    adjCloses = listOf(128.72, 126.24),
                    dividends = mapOf(t2 to 1.0),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val quote = Quote(
            symbol = "DIS",
            lastTradePrice = 126.24f,
            change = -2.48f,
            changeInPercent = -1.92667f,
        ).apply { previousClose = 128.72f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("DIS" to t2))

        assertEquals(128.72f, quote.previousClose, 0.01f)
        assertEquals(-2.48f, quote.change, 0.01f)
        assertEquals(-1.92667f, quote.changeInPercent, 0.01f)
    }

    @Test
    fun adjustQuotes_adjustsForCapitalGainsDistributions() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "FCNTX",
                    timestamps = listOf(t1, t2),
                    closes = listOf(50.0, 46.0),
                    adjCloses = listOf(45.0, 46.0),
                    capitalGains = mapOf(t2 to 5.0),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val quote = Quote(
            symbol = "FCNTX",
            lastTradePrice = 46f,
            change = -4f,
            changeInPercent = -8f,
        ).apply { previousClose = 50f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("FCNTX" to t2))

        assertEquals(45f, quote.previousClose, 0.01f)
        assertEquals(1f, quote.change, 0.01f)
        assertEquals((1f / 45f) * 100f, quote.changeInPercent, 0.05f)
    }

    @Test
    fun adjustQuotes_fallsBackToEventAmountWhenAdjCloseEqualsClose() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "SCHD",
                    timestamps = listOf(t1, t2),
                    closes = listOf(100.0, 99.0),
                    adjCloses = listOf(100.0, 99.0),
                    dividends = mapOf(t2 to 1.5),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val quote = Quote(
            symbol = "SCHD",
            lastTradePrice = 99f,
            change = -1f,
            changeInPercent = -1f,
        ).apply { previousClose = 100f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("SCHD" to t2))

        assertEquals(98.5f, quote.previousClose, 0.01f)
        assertEquals(0.5f, quote.change, 0.01f)
        assertEquals((0.5f / 98.5f) * 100f, quote.changeInPercent, 0.05f)
    }

    @Test
    fun adjustQuotes_leavesNonExDividendDayAndDayAfterExDividendUntouched() = runTest {
        val t1 = 1_797_258_600L
        val t2 = 1_797_345_000L
        val t3 = 1_797_431_400L
        // Ex-div happened on t2, today is t3 (day after ex-div) -> both t2 and t3 already share adj ratio.
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "AAPL",
                    timestamps = listOf(t1, t2, t3),
                    closes = listOf(200.0, 198.0, 199.0),
                    adjCloses = listOf(198.0, 198.0, 199.0),
                    dividends = mapOf(t2 to 2.0),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val quote = Quote(
            symbol = "AAPL",
            lastTradePrice = 199f,
            change = 1f,
            changeInPercent = 0.50505f,
        ).apply { previousClose = 198f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("AAPL" to t3))

        assertEquals(198f, quote.previousClose, 0.001f)
        assertEquals(1f, quote.change, 0.001f)
        assertEquals(0.50505f, quote.changeInPercent, 0.001f)
    }

    @Test
    fun adjustQuotes_ignoresStaleQuoteOlderThanLastBar() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "OLD",
                    timestamps = listOf(t1, t2),
                    closes = listOf(100.0, 99.0),
                    adjCloses = listOf(98.0, 99.0),
                    dividends = mapOf(t2 to 2.0),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        // Quote is still from session t1 before ex-div t2.
        val quote = Quote(
            symbol = "OLD",
            lastTradePrice = 100f,
            change = 0.5f,
            changeInPercent = 0.5f,
        ).apply { previousClose = 99.5f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("OLD" to t1))

        assertEquals(99.5f, quote.previousClose, 0.001f)
        assertEquals(0.5f, quote.change, 0.001f)
    }

    @Test
    fun adjustQuotes_adjustsNewerSessionUsingEventsAfterLastBar() = runTest {
        val t1 = 1_797_258_600L
        val t2 = 1_797_345_000L
        val t3 = 1_797_431_400L // Today's session, before daily bar t3 is populated in chart.
        val engine = MockEngine {
            respond(
                chartJson(
                    symbol = "NEW",
                    timestamps = listOf(t1, t2),
                    closes = listOf(101.0, 100.0),
                    adjCloses = listOf(101.0, 100.0),
                    dividends = mapOf(t3 to 2.5),
                ),
                HttpStatusCode.OK,
                jsonHeaders,
            )
        }
        val quote = Quote(
            symbol = "NEW",
            lastTradePrice = 98.0f,
            change = -2.0f,
            changeInPercent = -2.0f,
        ).apply { previousClose = 100f }

        adjuster(engine).adjustQuotes(listOf(quote), mapOf("NEW" to t3))

        assertEquals(97.5f, quote.previousClose, 0.01f)
        assertEquals(0.5f, quote.change, 0.01f)
        assertEquals((0.5f / 97.5f) * 100f, quote.changeInPercent, 0.05f)
    }

    @Test
    fun fetchDailyReference_usesCacheWithinTtlAndPartialFailureDoesNotBreakOtherQuotes() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        var chartCalls = 0
        val engine = MockEngine { request ->
            chartCalls++
            val url = request.url.encodedPath
            if (url.contains("BAD")) {
                respondError(HttpStatusCode.InternalServerError)
            } else {
                respond(
                    chartJson(
                        symbol = "GOOD",
                        timestamps = listOf(t1, t2),
                        closes = listOf(100.0, 99.0),
                        adjCloses = listOf(98.0, 99.0),
                        dividends = mapOf(t2 to 2.0),
                    ),
                    HttpStatusCode.OK,
                    jsonHeaders,
                )
            }
        }
        val clock = FakeClock(nowMillis = 1_700_000_000_000L)
        val adj = adjuster(engine, clock)

        val good1 = Quote(symbol = "GOOD", lastTradePrice = 99f, change = -1f, changeInPercent = -1f)
            .apply { previousClose = 100f }
        val bad = Quote(symbol = "BAD", lastTradePrice = 50f, change = -1f, changeInPercent = -1.96f)
            .apply { previousClose = 51f }

        adj.adjustQuotes(listOf(good1, bad), mapOf("GOOD" to t2, "BAD" to t2))

        assertEquals(98f, good1.previousClose, 0.01f)
        assertEquals(51f, bad.previousClose, 0.01f)
        assertEquals(2, chartCalls)

        // Within TTL, GOOD should hit cache and not trigger another ChartApi call.
        clock.nowMillis += 60_000L
        val good2 = Quote(symbol = "GOOD", lastTradePrice = 99f, change = -1f, changeInPercent = -1f)
            .apply { previousClose = 100f }
        adj.adjustQuotes(listOf(good2), mapOf("GOOD" to t2))

        assertEquals(98f, good2.previousClose, 0.01f)
        assertEquals(2, chartCalls)
    }
}
