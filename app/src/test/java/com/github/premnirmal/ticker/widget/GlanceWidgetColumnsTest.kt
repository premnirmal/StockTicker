package com.github.premnirmal.ticker.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.RemoteViews
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.compose
import androidx.glance.appwidget.provideContent
import androidx.test.core.app.ApplicationProvider
import com.github.premnirmal.ticker.TestApplication
import com.github.premnirmal.ticker.network.data.Quote
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Renders the widget for the portrait and landscape sizes a launcher reports, then lets the
 * framework pick the layout for the space the widget really has.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, sdk = [33])
class GlanceWidgetColumnsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun narrowOneRowWidgetUsesOneColumnWhenNoLayoutFits() {
        assertEquals(1, columnsShown(SizeF(170f, 100f), SizeF(360f, 45f), actual = SizeF(165f, 90f)))
    }

    @Test
    fun narrowTwoRowWidgetUsesOneColumnWhenNoLayoutFits() {
        assertEquals(1, columnsShown(SizeF(170f, 200f), SizeF(360f, 100f), actual = SizeF(165f, 190f)))
    }

    @Test
    fun narrowWidgetUsesOneColumnWhenPortraitLayoutFits() {
        assertEquals(1, columnsShown(SizeF(170f, 100f), SizeF(360f, 45f), actual = SizeF(170f, 100f)))
    }

    @Test
    fun wideWidgetKeepsTwoColumns() {
        assertEquals(2, columnsShown(SizeF(360f, 100f), SizeF(700f, 45f), actual = SizeF(360f, 100f)))
    }

    @Test
    fun landscapeLayoutKeepsItsOwnColumnsWhenItIsNotTheFallback() {
        assertEquals(2, columnsShown(SizeF(170f, 200f), SizeF(360f, 100f), actual = SizeF(360f, 100f)))
    }

    @Test
    fun narrowWidgetUsesOneColumnWhenLauncherOnlyReportsMinAndMax() {
        val options = Bundle().apply {
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 170)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 360)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 45)
            putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 100)
        }
        assertEquals(1, columnsShown(options, actual = SizeF(165f, 90f)))
    }

    private fun columnsShown(portrait: SizeF, landscape: SizeF, actual: SizeF): Int {
        val options = Bundle().apply {
            putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(portrait, landscape))
        }
        return columnsShown(options, actual)
    }

    private fun columnsShown(options: Bundle, actual: SizeF): Int {
        val remoteViews = runBlocking { TestWidget().compose(context, options = options) }
        // The framework calls this from AppWidgetHostView with the size the widget was laid out at.
        val chosen = RemoteViews::class.java
            .getMethod("getRemoteViewsToApply", Context::class.java, SizeF::class.java)
            .invoke(remoteViews, context, actual) as RemoteViews
        val root = chosen.apply(context, FrameLayout(context))
        // GridView only knows its column count once it has been measured.
        val density = context.resources.displayMetrics.density
        val width = (actual.width * density).toInt()
        val height = (actual.height * density).toInt()
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, width, height)
        val list = checkNotNull(findList(root))
        return (list as? GridView)?.numColumns ?: 1
    }

    private fun findList(view: View): AbsListView? = when (view) {
        is AbsListView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findList(view.getChildAt(it)) }
        else -> null
    }

    private class TestWidget : GlanceAppWidget() {
        override val sizeMode = SizeMode.Exact

        override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent {
            GlanceWidget(
                widgetData = SerializableWidgetState(),
                quotes = listOf(Quote(symbol = "AAPL", name = "Apple", lastTradePrice = 460.21f))
            )
        }
    }
}
