package com.github.premnirmal.ticker.network

import com.github.premnirmal.ticker.AppPreferences
import com.github.premnirmal.ticker.BaseUnitTest
import com.github.premnirmal.ticker.mock.Mocker
import com.github.premnirmal.ticker.network.data.YahooResponse
import com.nhaarman.mockitokotlin2.any
import com.nhaarman.mockitokotlin2.doThrow
import com.nhaarman.mockitokotlin2.verify
import com.nhaarman.mockitokotlin2.whenever
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

class StocksApiTest : BaseUnitTest() {

    companion object {
        val TEST_TICKER_LIST = arrayListOf("SPY", "GOOG", "MSFT", "DIA", "AAPL")
    }

    internal lateinit var yahooFinance: YahooFinanceApi
    internal lateinit var yahooFinanceCrumb: YahooCrumbApi
    internal lateinit var yahooFinanceInitialLoad: YahooFinanceInitialLoadApi
    internal lateinit var mockPrefs: AppPreferences

    private lateinit var stocksApi: StocksApi

    @Before fun initMocks() {
        runBlocking {
            yahooFinance = Mocker.provide(YahooFinanceApi::class)
            mockPrefs = Mocker.provide(AppPreferences::class)
            yahooFinanceCrumb = Mocker.provide(YahooCrumbApi::class)
            yahooFinanceInitialLoad = Mocker.provide(YahooFinanceInitialLoadApi::class)
            val suggestionApi = Mocker.provide(SuggestionApi::class)
            stocksApi = StocksApi(
                yahooFinanceInitialLoad = yahooFinanceInitialLoad,
                yahooFinanceCrumb = yahooFinanceCrumb,
                yahooFinance = yahooFinance,
                crumbStore = mockPrefs,
                suggestionApi = suggestionApi,
                userPreferences = mockPrefs,
                distributionAdjuster = Mocker.provide(DistributionAdjuster::class)
            )
            val yahooStockList = parseJsonFile<YahooResponse>("YahooQuotes.json")
            whenever(yahooFinance.getStocks(any())).thenReturn(
                YahooQuoteResult(statusCode = 200, response = yahooStockList)
            )
        }
    }

    @After fun clear() {
        Mocker.clearMocks()
    }

    @Test fun testGetStocks() {
        runBlocking {
            val testTickerList = TEST_TICKER_LIST
            val stocks = stocksApi.getStocks(testTickerList)
            verify(yahooFinance).getStocks(any())
            assertEquals(testTickerList.size, stocks.data.size)
        }
    }

    @Test
    fun testFailure() {
        runBlocking {
            val error = RuntimeException()
            doThrow(error).whenever(yahooFinance)
                .getStocks(any())
            val testTickerList = TEST_TICKER_LIST
            val result = stocksApi.getStocks(testTickerList)
            assertFalse(result.wasSuccessful)
            assertTrue(result.hasError)
            verify(yahooFinance).getStocks(any())
        }
    }
}
