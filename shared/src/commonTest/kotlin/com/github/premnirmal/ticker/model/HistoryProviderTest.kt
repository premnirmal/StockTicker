package com.github.premnirmal.ticker.model

import com.github.premnirmal.ticker.network.DistributionAdjuster
import com.github.premnirmal.ticker.test.FakeUserPreferences
import com.github.premnirmal.ticker.test.TestProviders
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
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryProviderTest {

    private val jsonHeaders =
        headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    private fun chartJson(): String =
        """
        {"chart":{"result":[{
          "meta":{"currency":"USD","symbol":"AAPL","regularMarketPrice":12.0,"chartPreviousClose":10.0},
          "timestamp":[300,100,200],
          "indicators":{"quote":[{
            "open":[3.0,1.0,2.0],
            "high":[3.5,1.5,2.5],
            "low":[2.5,0.5,1.5],
            "close":[3.2,1.2,2.2]
          }]}
        }],"error":null}}
        """.trimIndent()

    /** A chart whose second candle has a null close so it must be filtered out. */
    private fun chartJsonWithGap(): String =
        """
        {"chart":{"result":[{
          "meta":{"currency":"USD","symbol":"AAPL","regularMarketPrice":12.0,"chartPreviousClose":10.0},
          "timestamp":[100,200],
          "indicators":{"quote":[{
            "open":[1.0,2.0],
            "high":[1.5,2.5],
            "low":[0.5,1.5],
            "close":[1.2,null]
          }]}
        }],"error":null}}
        """.trimIndent()

    private fun historyProvider(
        engine: MockEngine,
        prefs: FakeUserPreferences = FakeUserPreferences(),
    ): HistoryProvider = TestProviders.historyProvider(engine, prefs)

    @Test
    fun fetchDataByRange_mapsAndSortsDataPoints() = runTest {
        val provider = historyProvider(MockEngine { respond(chartJson(), HttpStatusCode.OK, jsonHeaders) })

        val result = provider.fetchDataByRange("AAPL", Range.ONE_DAY)

        assertTrue(result.wasSuccessful)
        val data = result.data
        assertEquals(10.0f, data.chartPreviousClose)
        assertEquals(12.0f, data.regularMarketPrice)
        assertEquals(2.0f, data.change)
        // Points are returned ordered by their timestamp regardless of input order.
        assertEquals(listOf(100f, 200f, 300f), data.dataPoints.map { it.xVal })
        assertEquals(1.2f, data.dataPoints.first().closeVal)
        assertTrue(data.isUp)
    }

    @Test
    fun fetchDataByRange_dropsPointsWithMissingValues() = runTest {
        val provider = historyProvider(MockEngine { respond(chartJsonWithGap(), HttpStatusCode.OK, jsonHeaders) })

        val result = provider.fetchDataByRange("AAPL", Range.ONE_DAY)

        assertTrue(result.wasSuccessful)
        assertEquals(listOf(100f), result.data.dataPoints.map { it.xVal })
    }

    @Test
    fun fetchDataByRange_returnsFailureOnError() = runTest {
        val provider = historyProvider(MockEngine { respondError(HttpStatusCode.InternalServerError) })

        val result = provider.fetchDataByRange("AAPL", Range.ONE_DAY)

        assertFalse(result.wasSuccessful)
    }

    @Test
    fun fetchDataByRange_settingOffIgnoresAdjCloseAndOmitsEventsParam() = runTest {
        var eventsParam: String? = "unexpected"
        val json = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"AAPL","regularMarketPrice":98.0,"chartPreviousClose":100.0},
              "timestamp":[1797345000,1797431400],
              "indicators":{
                "quote":[{"open":[100.0,98.0],"high":[101.0,99.0],"low":[99.0,97.0],"close":[100.0,98.0]}],
                "adjclose":[{"adjclose":[98.0,98.0]}]
              }
            }],"error":null}}
        """.trimIndent()
        val engine = MockEngine { request ->
            eventsParam = request.url.parameters["events"]
            respond(json, HttpStatusCode.OK, jsonHeaders)
        }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(false) }
        val result = historyProvider(engine, prefs)
            .fetchDataByRange("AAPL", Range.ONE_MONTH)

        assertTrue(result.wasSuccessful)
        assertNull(eventsParam)
        assertEquals(100.0f, result.data.chartPreviousClose)
        assertEquals(listOf(100.0f, 98.0f), result.data.dataPoints.map { it.closeVal })
    }

    @Test
    fun fetchDataByRange_settingOnAdjustsMultiDayChartWithAdjCloseAndScalesOhlc() = runTest {
        var eventsParam: String? = null
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val json = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"VTI","regularMarketPrice":98.0,"chartPreviousClose":100.0},
              "timestamp":[$t1,$t2],
              "indicators":{
                "quote":[{"open":[100.0,98.0],"high":[102.0,99.0],"low":[99.0,97.0],"close":[100.0,98.0]}],
                "adjclose":[{"adjclose":[98.0,98.0]}]
              },
              "events":{"dividends":{"$t2":{"amount":2.0,"date":$t2}}}
            }],"error":null}}
        """.trimIndent()
        val engine = MockEngine { request ->
            eventsParam = request.url.parameters["events"]
            respond(json, HttpStatusCode.OK, jsonHeaders)
        }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(true) }
        val result = historyProvider(engine, prefs)
            .fetchDataByRange("VTI", Range.ONE_MONTH)

        assertTrue(result.wasSuccessful)
        assertEquals(DistributionAdjuster.DISTRIBUTION_EVENTS, eventsParam)
        val data = result.data
        assertEquals(98.0f, data.chartPreviousClose, 0.01f)
        assertEquals(0.0f, data.change, 0.01f)
        assertEquals(listOf(98.0f, 98.0f), data.dataPoints.map { it.closeVal })
        assertEquals(102.0f * 0.98f, data.dataPoints.first().shadowH, 0.01f)
        assertEquals(99.0f * 0.98f, data.dataPoints.first().shadowL, 0.01f)
        assertEquals(100.0f * 0.98f, data.dataPoints.first().openVal, 0.01f)
    }

    @Test
    fun fetchDataByRange_settingOnAdjustsFirstBarDistributionInChartPreviousClose() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val json = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"VTI","regularMarketPrice":98.0,"chartPreviousClose":100.0},
              "timestamp":[$t1,$t2],
              "indicators":{
                "quote":[{"open":[98.0,98.0],"high":[99.0,99.0],"low":[97.0,97.0],"close":[98.0,98.0]}],
                "adjclose":[{"adjclose":[98.0,98.0]}]
              },
              "events":{"dividends":{"$t1":{"amount":2.0,"date":$t1}}}
            }],"error":null}}
        """.trimIndent()
        val engine = MockEngine { respond(json, HttpStatusCode.OK, jsonHeaders) }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(true) }
        val result = historyProvider(engine, prefs)
            .fetchDataByRange("VTI", Range.ONE_MONTH)

        assertTrue(result.wasSuccessful)
        assertEquals(98.0f, result.data.chartPreviousClose, 0.01f)
        assertEquals(0.0f, result.data.change, 0.01f)
    }

    @Test
    fun fetchDataByRange_settingOnFallsBackToEventsWhenAdjCloseMissing() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val json = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"FUND","regularMarketPrice":98.0,"chartPreviousClose":100.0},
              "timestamp":[$t1,$t2],
              "indicators":{
                "quote":[{"open":[100.0,98.0],"high":[100.0,98.0],"low":[100.0,98.0],"close":[100.0,98.0]}]
              },
              "events":{"capitalGains":{"$t2":{"amount":2.0,"date":$t2}}}
            }],"error":null}}
        """.trimIndent()
        val engine = MockEngine { respond(json, HttpStatusCode.OK, jsonHeaders) }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(true) }
        val result = historyProvider(engine, prefs)
            .fetchDataByRange("FUND", Range.ONE_MONTH)

        assertTrue(result.wasSuccessful)
        assertEquals(98.0f, result.data.chartPreviousClose, 0.01f)
        assertEquals(listOf(98.0f, 98.0f), result.data.dataPoints.map { it.closeVal })
    }

    @Test
    fun fetchDataByRange_settingOnUsesEventsWhenSomeAdjClosesAreMissing() = runTest {
        val t1 = 1_797_258_600L
        val t2 = 1_797_345_000L
        val t3 = 1_797_431_400L
        val json = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"VTI","regularMarketPrice":98.0,"chartPreviousClose":100.0},
              "timestamp":[$t1,$t2,$t3],
              "indicators":{
                "quote":[{"open":[100.0,100.0,98.0],"high":[100.0,100.0,98.0],"low":[100.0,100.0,98.0],"close":[100.0,100.0,98.0]}],
                "adjclose":[{"adjclose":[98.0,null,98.0]}]
              },
              "events":{"dividends":{"$t3":{"amount":2.0,"date":$t3}}}
            }],"error":null}}
        """.trimIndent()
        val engine = MockEngine { respond(json, HttpStatusCode.OK, jsonHeaders) }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(true) }
        val result = historyProvider(engine, prefs).fetchDataByRange("VTI", Range.ONE_MONTH)

        assertTrue(result.wasSuccessful)
        assertEquals(98.0f, result.data.chartPreviousClose, 0.01f)
        assertEquals(listOf(98.0f, 98.0f, 98.0f), result.data.dataPoints.map { it.closeVal })
    }

    @Test
    fun fetchDataByRange_settingOnOneDaySkipsDailyReferenceForCrypto() = runTest {
        val ranges = mutableListOf<String?>()
        val json = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"BTC-USD","instrumentType":"CRYPTOCURRENCY",
                      "regularMarketPrice":99.0,"chartPreviousClose":100.0,"regularMarketTime":1797431400},
              "timestamp":[1797431400],
              "indicators":{"quote":[{"open":[98.5],"high":[99.5],"low":[98.0],"close":[99.0]}]}
            }],"error":null}}
        """.trimIndent()
        val engine = MockEngine { request ->
            ranges += request.url.parameters["range"]
            respond(json, HttpStatusCode.OK, jsonHeaders)
        }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(true) }
        val result = historyProvider(engine, prefs).fetchDataByRange("BTC-USD", Range.ONE_DAY)

        assertEquals(100.0f, result.data.chartPreviousClose)
        assertEquals(listOf<String?>("1d"), ranges)
    }

    @Test
    fun fetchDataByRange_settingOnOneDayAdjustsUnadjustedAndAvoidsDoubleAdjusting() = runTest {
        val t1 = 1_797_345_000L
        val t2 = 1_797_431_400L
        val dailyRefJson = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"ETF","regularMarketPrice":99.0,"chartPreviousClose":100.0},
              "timestamp":[$t1,$t2],
              "indicators":{
                "quote":[{"open":[100.0,99.0],"high":[100.0,99.0],"low":[100.0,99.0],"close":[100.0,99.0]}],
                "adjclose":[{"adjclose":[98.0,99.0]}]
              },
              "events":{"dividends":{"$t2":{"amount":2.0,"date":$t2}}}
            }],"error":null}}
        """.trimIndent()
        val oneDayUnadjusted = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"ETF","regularMarketPrice":99.0,"chartPreviousClose":100.0,"regularMarketTime":$t2},
              "timestamp":[$t2],
              "indicators":{"quote":[{"open":[98.5],"high":[99.5],"low":[98.0],"close":[99.0]}]}
            }],"error":null}}
        """.trimIndent()
        val oneDayAlreadyAdjusted = """
            {"chart":{"result":[{
              "meta":{"currency":"USD","symbol":"ETF2","regularMarketPrice":99.0,"chartPreviousClose":98.0,"regularMarketTime":$t2},
              "timestamp":[$t2],
              "indicators":{"quote":[{"open":[98.5],"high":[99.5],"low":[98.0],"close":[99.0]}]}
            }],"error":null}}
        """.trimIndent()

        var useAlreadyAdjusted = false
        val engine = MockEngine { request ->
            val range = request.url.parameters["range"]
            val body = when {
                range == "5d" -> dailyRefJson
                useAlreadyAdjusted -> oneDayAlreadyAdjusted
                else -> oneDayUnadjusted
            }
            respond(body, HttpStatusCode.OK, jsonHeaders)
        }
        val prefs = FakeUserPreferences().apply { setAdjustForDistributions(true) }
        val provider = historyProvider(engine, prefs)

        val unadjustedResult = provider.fetchDataByRange("ETF", Range.ONE_DAY)
        assertTrue(unadjustedResult.wasSuccessful)
        assertEquals(98.0f, unadjustedResult.data.chartPreviousClose, 0.01f)
        assertEquals(1.0f, unadjustedResult.data.change, 0.01f)

        useAlreadyAdjusted = true
        val adjustedResult = provider.fetchDataByRange("ETF2", Range.ONE_DAY)
        assertTrue(adjustedResult.wasSuccessful)
        assertEquals(98.0f, adjustedResult.data.chartPreviousClose, 0.01f)
        assertEquals(1.0f, adjustedResult.data.change, 0.01f)
    }
}
