package com.github.premnirmal.ticker.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.github.premnirmal.ticker.AppPreferences
import com.github.premnirmal.ticker.FakePreferenceStore
import com.github.premnirmal.ticker.TestApplication
import com.github.premnirmal.ticker.model.StocksProvider
import com.github.premnirmal.ticker.network.data.Quote
import com.nhaarman.mockitokotlin2.any
import com.nhaarman.mockitokotlin2.doAnswer
import com.nhaarman.mockitokotlin2.mock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The watchlist grid is keyed by symbol, so a duplicate ticker in a widget's list crashes it. */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, sdk = [33])
class WidgetDataTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before fun setUp() {
        val stocksProvider = mock<StocksProvider> {
            on { getStock(any()) } doAnswer { Quote(symbol = it.getArgument(0)) }
        }
        startKoin {
            modules(
                module {
                    single<Context> { context }
                    single { stocksProvider }
                    single { AppPreferences(FakePreferenceStore()) }
                    single { mock<WidgetDataProvider>() }
                    single { CoroutineScope(UnconfinedTestDispatcher()) }
                }
            )
        }
    }

    @After fun tearDown() {
        stopKoin()
    }

    private fun widgetData() = WidgetData(0, AppWidgetManager.INVALID_APPWIDGET_ID)

    private fun WidgetData.symbols() = stocks.value.map { it.symbol }

    @Test fun addTickersIgnoresDuplicatesWithinTheAddedList() {
        val widgetData = widgetData()

        widgetData.addTickers(listOf("AAPL", "MSFT", "AAPL"))
        widgetData.addTickers(listOf("GOOG", "MSFT", "GOOG"))

        assertEquals(listOf("AAPL", "MSFT", "GOOG"), widgetData.symbols())
    }

    @Test fun duplicatesInSavedListAreRemovedOnLoad() {
        context.getSharedPreferences(
            "stocks_widget_${AppWidgetManager.INVALID_APPWIDGET_ID}",
            Context.MODE_PRIVATE
        ).edit().putString(AppPreferences.SORTED_STOCK_LIST, "AAPL,MSFT,AAPL").commit()

        assertEquals(listOf("AAPL", "MSFT"), widgetData().symbols())
    }
}
