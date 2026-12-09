package com.github.premnirmal.ticker.widget

import android.content.Context
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.glance.state.GlanceStateDefinition
import com.github.premnirmal.ticker.createTimeString
import com.github.premnirmal.ticker.model.FetchState
import com.github.premnirmal.ticker.network.data.Quote
import com.github.premnirmal.ticker.portfolio.PortfolioSummary
import com.github.premnirmal.ticker.portfolio.StockPerformance
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Glance state that holds both widget configuration and stock quotes.
 */
@Serializable
data class WidgetGlanceState(
    val widgetState: SerializableWidgetState,
    val quotes: List<Quote> = emptyList(),
    val portfolioSummary: List<PortfolioSummary> = emptyList(),
    val stockPerformance: List<StockPerformance> = emptyList(),
) {
    companion object {
        val Default = WidgetGlanceState(
            widgetState = SerializableWidgetState(),
            quotes = emptyList()
        )
    }
}

/**
 * Serializable version of [WidgetData.Data] that can be stored in Glance state.
 */
@Serializable
data class SerializableWidgetState(
    val boldText: Boolean = false,
    val changeType: SerializableChangeType = SerializableChangeType.Percent,
    val layoutType: SerializableLayoutType = SerializableLayoutType.Animated,
    @Deprecated("will be removed in future version")
    val fontSize: Float = 12f,
    val showCurrency: Boolean = false,
    val isDarkMode: Boolean = false,
    val sizePref: Int = 0,
    val hideWidgetHeader: Boolean = false,
    @param:DrawableRes
    @get:DrawableRes
    val backgroundResource: Int = 0,
    @param:ColorRes
    @get:ColorRes
    val positiveTextColor: Int = 0,
    @param:ColorRes
    @get:ColorRes
    val negativeTextColor: Int = 0,
    @param:ColorRes
    @get:ColorRes
    val textColor: Int = 0,
    val isRefreshing: Boolean = false,
    val showRefreshButton: Boolean = false,
    val showPortfolioSummary: Boolean = false,
    val stockTableExpanded: Boolean = false,
    val fetchState: SerializableFetchState = SerializableFetchState.NotFetched,
) {
    fun getChangeColor(change: Float, changeInPercent: Float): Int {
        return if (change < 0f || changeInPercent < 0f) {
            negativeTextColor
        } else {
            positiveTextColor
        }
    }

    companion object {
        /**
         * Convert from WidgetData.State
         */
        fun from(
            state: WidgetData.Data,
            fetchState: FetchState = FetchState.NotFetched,
            isRefreshing: Boolean = false,
        ): SerializableWidgetState {
            return SerializableWidgetState(
                boldText = state.boldText,
                changeType = SerializableChangeType.from(state.changeType),
                layoutType = SerializableLayoutType.from(state.layoutType),
                fontSize = state.fontSize,
                showCurrency = state.showCurrency,
                isDarkMode = state.isDarkMode,
                sizePref = state.sizePref,
                hideWidgetHeader = state.hideWidgetHeader,
                backgroundResource = state.backgroundResource,
                positiveTextColor = state.positiveTextColor,
                negativeTextColor = state.negativeTextColor,
                textColor = state.textColor,
                showRefreshButton = state.showRefreshButton,
                showPortfolioSummary = state.showPortfolioSummary,
                stockTableExpanded = state.stockTableExpanded,
                isRefreshing = isRefreshing,
                fetchState = SerializableFetchState.from(fetchState),
            )
        }
    }
}

@Serializable
enum class SerializableChangeType {
    Value,
    Percent;

    companion object {
        fun from(changeType: IWidgetData.ChangeType): SerializableChangeType {
            return when (changeType) {
                IWidgetData.ChangeType.Value -> Value
                IWidgetData.ChangeType.Percent -> Percent
            }
        }
    }
}

@Serializable
enum class SerializableLayoutType {
    Animated,
    Tabs,
    Fixed,
    MyPortfolio;

    companion object {
        fun from(layoutType: IWidgetData.LayoutType): SerializableLayoutType {
            return when (layoutType) {
                IWidgetData.LayoutType.Animated -> Animated
                IWidgetData.LayoutType.Tabs -> Tabs
                IWidgetData.LayoutType.Fixed -> Fixed
                IWidgetData.LayoutType.MyPortfolio -> MyPortfolio
            }
        }
    }
}

@Serializable
sealed class SerializableFetchState {
    abstract val displayString: String

    @Serializable
    object NotFetched : SerializableFetchState() {
        override val displayString: String = "--"
    }

    @Serializable
    data class Success(val fetchTime: Long) : SerializableFetchState() {

        override val displayString: String by lazy {
            val instant = Instant.ofEpochMilli(fetchTime)
            val time = ZonedDateTime.ofInstant(instant, ZoneId.systemDefault())
            time.createTimeString()
        }
    }

    @Serializable
    data class Failure(val errorMessage: String) : SerializableFetchState() {

        override val displayString = errorMessage
    }

    companion object {
        fun from(fetchState: FetchState): SerializableFetchState {
            return when (fetchState) {
                is FetchState.NotFetched -> NotFetched
                is FetchState.Success -> Success(fetchState.fetchTime)
                is FetchState.Failure -> Failure(fetchState.exception.message.orEmpty())
            }
        }
    }
}

/**
 * Serializer for WidgetGlanceState using JSON
 */
object WidgetGlanceStateSerializer : Serializer<WidgetGlanceState> {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override val defaultValue: WidgetGlanceState
        get() = WidgetGlanceState.Default

    override suspend fun readFrom(input: InputStream): WidgetGlanceState {
        return try {
            json.decodeFromString(
                WidgetGlanceState.serializer(),
                input.readBytes().decodeToString()
            )
        } catch (e: SerializationException) {
            throw CorruptionException("Cannot read widget state", e)
        }
    }

    override suspend fun writeTo(t: WidgetGlanceState, output: OutputStream) {
        output.write(
            json.encodeToString(WidgetGlanceState.serializer(), t).encodeToByteArray()
        )
    }
}

/**
 * [GlanceStateDefinition] for [WidgetGlanceState].
 */
object WidgetGlanceStateDefinition : GlanceStateDefinition<WidgetGlanceState> {
    private const val WIDGET_STATE_FILE = "widget_glance_state"

    override suspend fun getDataStore(
        context: Context,
        fileKey: String
    ): DataStore<WidgetGlanceState> {
        return androidx.datastore.core.DataStoreFactory.create(
            serializer = WidgetGlanceStateSerializer,
            corruptionHandler = ReplaceFileCorruptionHandler { exception ->
                Timber.w(exception, "Resetting corrupt Glance widget state")
                WidgetGlanceState.Default
            },
            produceFile = {
                File(context.filesDir, "${WIDGET_STATE_FILE}_$fileKey")
            }
        )
    }

    override fun getLocation(context: Context, fileKey: String): File {
        return File(context.filesDir, "${WIDGET_STATE_FILE}_$fileKey")
    }
}
