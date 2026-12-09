package com.github.premnirmal.ticker.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Parcelable
import android.util.TypedValue
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.Keep
import androidx.core.content.edit
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import com.github.premnirmal.ticker.AppPreferences
import com.github.premnirmal.ticker.AppPreferences.Companion.toCommaSeparatedString
import com.github.premnirmal.ticker.NightMode
import com.github.premnirmal.ticker.model.AlarmScheduler
import com.github.premnirmal.ticker.model.StocksProvider
import com.github.premnirmal.ticker.network.data.Quote
import com.github.premnirmal.ticker.portfolio.PortfolioSummary
import com.github.premnirmal.ticker.portfolio.PortfolioSummaryCalculator
import com.github.premnirmal.ticker.portfolio.StockPerformance
import com.github.premnirmal.ticker.ui.AppMessaging
import com.github.premnirmal.ticker.widget.IWidgetData.LayoutType
import com.github.premnirmal.tickerwidget.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

class WidgetData : IWidgetData, KoinComponent {

    companion object {
        private const val SORTED_STOCK_LIST = AppPreferences.SORTED_STOCK_LIST
        private const val PREFS_NAME_PREFIX = "stocks_widget_"
        private const val WIDGET_NAME = "WIDGET_NAME"
        private const val LAYOUT_TYPE = AppPreferences.LAYOUT_TYPE
        private const val WIDGET_SIZE = AppPreferences.WIDGET_SIZE

        @Deprecated("will be removed in future version")
        private const val FONT_SIZE = AppPreferences.FONT_SIZE
        private const val BOLD_CHANGE = AppPreferences.BOLD_CHANGE
        private const val SHOW_CURRENCY = AppPreferences.SHOW_CURRENCY
        private const val SHOW_REFRESH = AppPreferences.SHOW_REFRESH
        private const val PERCENT = AppPreferences.PERCENT
        private const val AUTOSORT = AppPreferences.SETTING_AUTOSORT
        private const val HIDE_HEADER = AppPreferences.SETTING_HIDE_HEADER
        private const val WIDGET_BG = AppPreferences.WIDGET_BG
        private const val TEXT_COLOR = AppPreferences.TEXT_COLOR
        private const val TRANSPARENT = AppPreferences.TRANSPARENT
        private const val TRANSLUCENT = AppPreferences.TRANSLUCENT
        private const val SYSTEM = AppPreferences.SYSTEM
        private const val DARK = AppPreferences.DARK
        private const val LIGHT = AppPreferences.LIGHT
    }

    private val stocksProvider: StocksProvider by inject()

    private val context: Context by inject()

    private val widgetDataProvider: WidgetDataProvider by inject()

    private val appPreferences: AppPreferences by inject()

    private val coroutineScope: CoroutineScope by inject()

    private val appMessaging: AppMessaging by inject()

    private val alarmScheduler: AlarmScheduler by inject()

    private val monthBaselineProvider: MonthBaselineProvider by inject()

    private val _portfolioSummary = MutableStateFlow<List<PortfolioSummary>>(emptyList())
    val portfolioSummary: StateFlow<List<PortfolioSummary>> = _portfolioSummary.asStateFlow()
    private val _stockPerformance = MutableStateFlow<List<StockPerformance>>(emptyList())
    val stockPerformance: StateFlow<List<StockPerformance>> = _stockPerformance.asStateFlow()

    private val position: Int
    override val widgetId: Int
    private val tickerList: MutableList<String>
    val tickers: StateFlow<List<String>>
        get() = _tickerList
    private val _tickerList = MutableStateFlow<List<String>>(emptyList())
    private val _stocks = MutableStateFlow<List<Quote>>(emptyList())
    override val stocks: StateFlow<List<Quote>> = _stocks.asStateFlow()
    private val preferences: SharedPreferences
    private val _autoSortEnabled = MutableStateFlow(false)
    val prefsFlow: StateFlow<Prefs>
        get() = _prefsFlow
    private val _prefsFlow by lazy { MutableStateFlow(toPrefs()) }

    override val data: StateFlow<Data>
        get() = _data
    private val _data by lazy { MutableStateFlow(toState()) }

    constructor(
        position: Int,
        widgetId: Int
    ) {
        this.position = position
        this.widgetId = widgetId
        val prefsName = "$PREFS_NAME_PREFIX$widgetId"
        preferences = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val tickerListVars = preferences.getString(SORTED_STOCK_LIST, "")
        tickerList = if (tickerListVars.isNullOrEmpty()) {
            ArrayList()
        } else {
            ArrayList(
                listOf(
                    *tickerListVars.split(",".toRegex())
                        .dropLastWhile(String::isEmpty)
                        .toTypedArray()
                )
            )
        }
        save()
        _autoSortEnabled.value = autoSortEnabled()
    }

    constructor(
        position: Int,
        widgetId: Int,
        isFirstWidget: Boolean
    ) : this(position, widgetId) {
        if (isFirstWidget && tickerList.isEmpty()) {
            addAllFromStocksProvider()
        }
    }

    private val nightMode: Boolean
        get() = appPreferences.nightMode == NightMode.DARK

    @get:ColorRes
    val positiveTextColor: Int
        get() {
            return when (textColorPref()) {
                SYSTEM -> {
                    if (nightMode) {
                        R.color.text_widget_positive_light
                    } else {
                        R.color.text_widget_positive
                    }
                }

                DARK -> {
                    R.color.text_widget_positive_dark
                }

                LIGHT -> {
                    R.color.text_widget_positive_light
                }

                else -> {
                    R.color.text_widget_positive
                }
            }
        }

    @get:ColorRes
    val negativeTextColor: Int
        get() {
            return R.color.text_widget_negative
        }

    override val widgetName: String
        get() {
            var name = preferences.getString(WIDGET_NAME, "")!!
            if (name.isEmpty()) {
                name = "Widget #$position"
                setWidgetName(name)
            }
            return name
        }

    fun widgetName(): String = widgetName

    fun setWidgetName(value: String) {
        preferences.edit {
            putString(WIDGET_NAME, value)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
        runBlocking { widgetDataProvider.refreshWidgetDataList() }
    }

    override val changeType: IWidgetData.ChangeType
        get() = changeType()

    fun changeType(): IWidgetData.ChangeType {
        val state = preferences.getBoolean(PERCENT, false)
        return if (state) IWidgetData.ChangeType.Percent else IWidgetData.ChangeType.Value
    }

    fun setChange(percent: Boolean) {
        preferences.edit {
            putBoolean(PERCENT, percent)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun widgetSizePref(): Int = preferences.getInt(WIDGET_SIZE, 0)

    fun setWidgetSizePref(value: Int) {
        preferences.edit {
            putInt(WIDGET_SIZE, value)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    @Deprecated("will be removed in future version")
    fun fontSizePref(): Int = preferences.getInt(FONT_SIZE, 3)

    @Deprecated("will be removed in future version")
    fun readFontSize(): Float {
        val size = fontSizePref()
        val resId = when (size) {
            0 -> R.dimen.text_size_nano
            1 -> R.dimen.text_size_mini
            2 -> R.dimen.text_size_small
            3 -> R.dimen.text_size_medium
            4 -> R.dimen.text_size_large
            5 -> R.dimen.text_size_huge
            6 -> R.dimen.text_size_giant
            else -> R.dimen.text_size_medium
        }
        val typedValue = TypedValue()
        context.resources.getValue(resId, typedValue, true)
        return typedValue.float
    }

    @Deprecated("will be removed in future version")
    fun setFontSize(value: Int) {
        appMessaging.sendSnackbar("Font size is a deprecated setting, FYI this will be removed in a future version!")
        val validValue = value.coerceIn(0, 6)
        preferences.edit {
            putInt(FONT_SIZE, validValue)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun layoutPref(): Int = preferences.getInt(LAYOUT_TYPE, 0)

    fun setLayoutPref(value: Int) {
        preferences.edit {
            putInt(LAYOUT_TYPE, value)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    @ColorRes fun textColorRes(): Int {
        val pref = textColorPref()
        return if (pref == SYSTEM) {
            if (nightMode) {
                R.color.dark_widget_text
            } else {
                R.color.widget_text
            }
        } else if (pref == DARK) {
            R.color.widget_text_black
        } else if (pref == LIGHT) {
            R.color.widget_text_white
        } else {
            R.color.widget_text
        }
    }

    override val layoutType: LayoutType
        get() = LayoutType.fromInt(layoutPref())

    @DrawableRes
    fun backgroundResource(): Int {
        return when {
            bgPref() == TRANSPARENT -> {
                R.drawable.transparent_widget_bg
            }
            bgPref() == TRANSLUCENT -> {
                if (nightMode) {
                    R.drawable.translucent_widget_bg_dark
                } else {
                    R.drawable.translucent_widget_bg
                }
            }
            nightMode -> {
                R.drawable.app_widget_background_dark
            }
            else -> {
                R.drawable.app_widget_background
            }
        }
    }

    fun textColorPref(): Int = preferences.getInt(TEXT_COLOR, SYSTEM)

    fun setTextColorPref(pref: Int) {
        preferences.edit {
            putInt(TEXT_COLOR, pref)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun bgPref(): Int {
        var pref = preferences.getInt(WIDGET_BG, SYSTEM)
        if (pref > TRANSLUCENT) {
            pref = SYSTEM
            setBgPref(pref)
        }
        return pref
    }

    fun bgType(): IWidgetData.BackgroundType {
        val pref = bgPref()
        return when (pref) {
            TRANSPARENT -> IWidgetData.BackgroundType.Transparent
            TRANSLUCENT -> IWidgetData.BackgroundType.Translucent
            SYSTEM -> IWidgetData.BackgroundType.System
            else -> IWidgetData.BackgroundType.System
        }
    }

    fun textColorType(): IWidgetData.TextColorType {
        val pref = textColorPref()
        return when (pref) {
            SYSTEM -> IWidgetData.TextColorType.System
            LIGHT -> IWidgetData.TextColorType.Light
            DARK -> IWidgetData.TextColorType.Dark
            else -> IWidgetData.TextColorType.System
        }
    }

    fun setBgPref(value: Int) {
        preferences.edit {
            putInt(WIDGET_BG, value)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun autoSortEnabled(): Boolean = preferences.getBoolean(AUTOSORT, false)

    fun setAutoSort(autoSort: Boolean) {
        preferences.edit {
            putBoolean(AUTOSORT, autoSort)
        }
        _autoSortEnabled.value = autoSort
        save()
    }

    fun readHideHeader(): Boolean = preferences.getBoolean(HIDE_HEADER, false)

    fun setHideHeader(hide: Boolean) {
        preferences.edit {
            putBoolean(HIDE_HEADER, hide)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun readIsBoldEnabled(): Boolean = preferences.getBoolean(BOLD_CHANGE, false)

    fun setBoldEnabled(value: Boolean) {
        preferences.edit {
            putBoolean(BOLD_CHANGE, value)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun readIsCurrencyEnabled(): Boolean = preferences.getBoolean(SHOW_CURRENCY, false)

    fun setCurrencyEnabled(value: Boolean) {
        preferences.edit {
            putBoolean(SHOW_CURRENCY, value)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun getTickers(): List<String> = tickerList

    fun hasTicker(symbol: String): Boolean {
        synchronized(tickerList) {
            var found = false
            val toRemove: MutableList<String> = ArrayList()
            for (ticker in tickerList) {
                if (!stocksProvider.hasTicker(ticker)) {
                    toRemove.add(ticker)
                } else {
                    if (ticker == symbol) {
                        found = true
                    }
                }
            }
            tickerList.removeAll(toRemove)
            return found
        }
    }

    fun rearrange(tickers: List<String>) {
        synchronized(tickerList) {
            tickerList.clear()
            tickerList.addAll(tickers)
        }
        save()
    }

    fun addTicker(ticker: String) {
        synchronized(tickerList) {
            if (!tickerList.contains(ticker)) {
                tickerList.add(ticker)
            }
            stocksProvider.addStock(ticker)
        }
        save()
    }

    fun addTickers(tickers: List<String>) {
        synchronized(tickerList) {
            val filtered = tickers.filter { !tickerList.contains(it) }
            tickerList.addAll(filtered)
            stocksProvider.addStocks(filtered.filter { !stocksProvider.hasTicker(it) })
        }
        save()
    }

    fun removeStock(ticker: String) {
        synchronized(tickerList) {
            tickerList.remove(ticker)
        }
        save()
        alarmScheduler.enqueueCleanup()
    }

    fun addAllFromStocksProvider() {
        addTickers(stocksProvider.tickers.value)
    }

    fun showRefreshButton(): Boolean = preferences.getBoolean(SHOW_REFRESH, false)

    fun showPortfolioSummary(): Boolean = preferences.getBoolean("SHOW_PORTFOLIO_SUMMARY", false)

    fun stockTableExpanded(): Boolean = preferences.getBoolean("STOCK_TABLE_EXPANDED", false)

    fun setStockTableExpanded(expanded: Boolean) {
        preferences.edit { putBoolean("STOCK_TABLE_EXPANDED", expanded) }
        _data.value = toState()
        emitWidgetChanges(refreshSummary = false)
    }

    fun setShowPortfolioSummary(show: Boolean) {
        preferences.edit { putBoolean("SHOW_PORTFOLIO_SUMMARY", show) }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun updatePortfolioSummary() {
        val quotes = stocks.value
        if (showPortfolioSummary()) {
            val prices = monthBaselineProvider.prices(quotes)
            _portfolioSummary.value = PortfolioSummaryCalculator.calculate(quotes, prices)
            _stockPerformance.value = PortfolioSummaryCalculator.calculateStocks(quotes, prices)
        } else {
            _portfolioSummary.value = emptyList()
            _stockPerformance.value = emptyList()
        }
    }

    fun setShowRefreshButton(show: Boolean) {
        preferences.edit {
            putBoolean(SHOW_REFRESH, show)
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        emitWidgetChanges()
    }

    fun toPrefs(): Prefs {
        return Prefs(
            id = widgetId,
            name = widgetName(),
            autoSort = autoSortEnabled(),
            boldText = readIsBoldEnabled(),
            hideWidgetHeader = readHideHeader(),
            showCurrency = readIsCurrencyEnabled(),
            isDarkMode = nightMode,
            typePref = layoutPref(),
            sizePref = widgetSizePref(),
            backgroundPref = bgPref(),
            textColourPref = textColorPref(),
            changeType = changeType(),
            layoutType = layoutType,
            fontSizePref = fontSizePref(),
            fontSize = readFontSize(),
            backgroundResource = backgroundResource(),
            positiveTextColor = positiveTextColor,
            negativeTextColor = negativeTextColor,
            textColor = textColorRes(),
            showRefreshButton = showRefreshButton(),
            showPortfolioSummary = showPortfolioSummary(),
        )
    }

    fun toState(): Data {
        return Data(
            id = widgetId,
            name = widgetName,
            boldText = readIsBoldEnabled(),
            changeType = changeType(),
            layoutType = layoutType,
            fontSizePref = fontSizePref(),
            fontSize = readFontSize(),
            showCurrency = readIsCurrencyEnabled(),
            isDarkMode = nightMode,
            sizePref = widgetSizePref(),
            hideWidgetHeader = readHideHeader(),
            backgroundResource = backgroundResource(),
            bgPref = bgType(),
            textColorPref = textColorType(),
            positiveTextColor = positiveTextColor,
            negativeTextColor = negativeTextColor,
            textColor = textColorRes(),
            showRefreshButton = showRefreshButton(),
            showPortfolioSummary = showPortfolioSummary(),
            stockTableExpanded = stockTableExpanded(),
        )
    }

    private fun save() {
        synchronized(tickerList) {
            preferences.edit { putString(SORTED_STOCK_LIST, tickerList.toCommaSeparatedString()) }
        }
        _prefsFlow.value = toPrefs()
        _data.value = toState()
        _tickerList.value = tickerList
        _stocks.value = tickerList.mapNotNull {
            stocksProvider.getStock(it)
        }.let { quotes ->
            if (autoSortEnabled()) {
                quotes.toMutableList().sortedByDescending { it.changeInPercent }
            } else {
                quotes
            }
        }
        emitWidgetChanges()
    }

    fun emitWidgetChanges(refreshSummary: Boolean = true) {
        updatePortfolioSummary()
        if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            coroutineScope.launch {
                val glanceId = GlanceAppWidgetManager(context).getGlanceIdIfPresent(widgetId)
                    ?: return@launch
                updateAppWidgetState(
                    context = context,
                    definition = WidgetGlanceStateDefinition,
                    glanceId = glanceId,
                ) { state ->
                    val currentQuotes = stocks.value
                    val currentState = data.value
                    val currentFetchState = stocksProvider.fetchState.value
                    val currentIsRefreshing = appPreferences.isRefreshing.value
                    state.copy(
                        widgetState = SerializableWidgetState.from(
                            state = currentState,
                            fetchState = currentFetchState,
                            isRefreshing = currentIsRefreshing
                        ),
                        quotes = currentQuotes,
                        portfolioSummary = portfolioSummary.value,
                        stockPerformance = stockPerformance.value,
                    )
                }
                GlanceStocksWidget().update(context, glanceId)
            }
        }
        if (refreshSummary && showPortfolioSummary()) widgetDataProvider.refreshPortfolioSummaries()
    }

    fun refreshStocksList() {
        _tickerList.value = tickerList
        val quotes = tickerList.map {
            stocksProvider.getStock(it) ?: Quote(symbol = it)
        }.let { quotes ->
            return@let if (autoSortEnabled()) {
                quotes.toMutableList().sortedByDescending { it.changeInPercent }
            } else {
                quotes
            }
        }
        _stocks.update {
            quotes
        }
        updatePortfolioSummary()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WidgetData) return false

        if (toPrefs() != other.toPrefs()) return false
        if (toState() != other.toState()) return false
        if (tickerList != other.tickerList) return false
        if (_stocks.value != other._stocks.value) return false
        return true
    }

    override fun hashCode(): Int {
        return toPrefs().hashCode() * 31 + toState().hashCode() * 31 + tickerList.hashCode() * 31 + _stocks.value.hashCode()
    }

    @Parcelize
    @Serializable
    @Keep
    data class Data(
        val id: Int,
        val name: String,
        val boldText: Boolean,
        val changeType: IWidgetData.ChangeType,
        val layoutType: LayoutType,
        @Deprecated("will be removed in future version")
        val fontSizePref: Int,
        @Deprecated("will be removed in future version")
        val fontSize: Float,
        val showCurrency: Boolean,
        val isDarkMode: Boolean,
        val sizePref: Int,
        val hideWidgetHeader: Boolean,
        @param:DrawableRes
        @get:DrawableRes
        val backgroundResource: Int,
        val bgPref: IWidgetData.BackgroundType,
        val textColorPref: IWidgetData.TextColorType,
        @param:ColorRes
        @get:ColorRes
        val positiveTextColor: Int,
        @param:ColorRes
        @get:ColorRes
        val negativeTextColor: Int,
        @param:ColorRes
        @get:ColorRes
        val textColor: Int,
        val showRefreshButton: Boolean,
        val showPortfolioSummary: Boolean = false,
        val stockTableExpanded: Boolean = false,
    ) : Parcelable

    @Parcelize
    data class Prefs(
        val id: Int,
        val name: String,
        val autoSort: Boolean,
        val boldText: Boolean,
        val hideWidgetHeader: Boolean,
        val showCurrency: Boolean,
        val isDarkMode: Boolean,
        val typePref: Int,
        val sizePref: Int,
        val backgroundPref: Int,
        val textColourPref: Int,
        val changeType: IWidgetData.ChangeType,
        val layoutType: LayoutType,
        @Deprecated("will be removed in future version")
        val fontSizePref: Int,
        @Deprecated("will be removed in future version")
        val fontSize: Float,
        @param:DrawableRes
        @get:DrawableRes
        val backgroundResource: Int,
        @param:ColorRes
        @get:ColorRes
        val positiveTextColor: Int,
        @param:ColorRes
        @get:ColorRes
        val negativeTextColor: Int,
        @param:ColorRes
        @get:ColorRes
        val textColor: Int,
        val showRefreshButton: Boolean,
        val showPortfolioSummary: Boolean = false,
    ) : Parcelable
}
