package com.github.premnirmal.ticker.notifications

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.github.premnirmal.ticker.AppPreferences
import com.github.premnirmal.ticker.FakePreferenceStore
import com.github.premnirmal.ticker.TestApplication
import com.github.premnirmal.ticker.components.AppClock
import com.github.premnirmal.ticker.model.FetchState
import com.github.premnirmal.ticker.model.StocksProvider
import com.github.premnirmal.ticker.network.data.Quote
import com.nhaarman.mockitokotlin2.doReturn
import com.nhaarman.mockitokotlin2.mock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = TestApplication::class, sdk = [33])
class NotificationsHandlerTest {

    @Test
    fun alertAfterPermissionGrantedPostInitializeCreatesChannelGroup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val fetches = MutableStateFlow<FetchState>(FetchState.NotFetched)
        val provider = mock<StocksProvider> {
            on { fetchState } doReturn fetches
            on { portfolio } doReturn MutableStateFlow(listOf(Quote(symbol = "AAPL", changeInPercent = 10f)))
        }
        val preferences = AppPreferences(FakePreferenceStore()).apply {
            setNotificationAlerts(true)
            setUpdateDays((1..7).toSet())
        }
        val scope = CoroutineScope(UnconfinedTestDispatcher())
        val handler = NotificationsHandler(
            app,
            provider,
            mock(),
            mock(),
            preferences,
            AppClock.AppClockImpl,
            scope
        )

        handler.initialize()
        assertNull(manager.getNotificationChannelGroup(NotificationsHandler.CHANNEL_GROUP_ID_ALERTS))

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        fetches.value = FetchState.Success(1L)

        assertNotNull(manager.getNotificationChannelGroup(NotificationsHandler.CHANNEL_GROUP_ID_ALERTS))
        assertNotNull(manager.getNotificationChannel("${NotificationsHandler.CHANNEL_GROUP_ID_ALERTS}.AAPL"))
        scope.cancel()
    }
}
