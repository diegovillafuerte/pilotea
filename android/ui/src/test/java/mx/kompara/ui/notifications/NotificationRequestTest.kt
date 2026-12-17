package mx.kompara.ui.notifications

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.foundation.clickable
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mx.kompara.data.service.*
import mx.kompara.data.settings.SettingsRepository
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivity
import org.robolectric.util.ReflectionHelpers
import java.time.Clock

/**
 * The launch notices' permission: the system's own dialog, once per install, after a first run that left the reader on,
 * opened from the driver's tap on a row that says what the notices are for (C-07). The ask is recorded from the dialog's
 * answer, never before it, and survives a configuration change in flight.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationRequestTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private class Memory : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(data.value).also { data.value = it }
    }
    private val settings = SettingsRepository(Memory())
    private val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
        override fun load() = ReaderMemory()
        override fun save(memory: ReaderMemory) = Unit
    }, Clock.systemUTC()).apply { observeEnvironment(true, false) }
    private var asked = 0
    private var visit by mutableStateOf(0)
    private fun requested() = shadowOf(compose.activity).lastRequestedPermission?.requestedPermissions?.toList()

    /**
     * Ganancias' wiring: eligibility from the stored flag (false until loaded), the row while the ask is due, and the flag
     * stored when the dialog answers. GananciasScreenTest checks the row's words.
     */
    @Composable private fun Ganancias() {
        val scope = rememberCoroutineScope()
        val eligible by remember { settings.notificationsAsked.map { NotificationAsk.eligible(true, it, reader.state.value) } }
            .collectAsState(false)
        key(visit) {
            rememberNotificationAsk(eligible) { asked++; scope.launch { settings.setNotificationsAsked() } }
                ?.let { ask -> androidx.compose.material3.Text(NotificationAsk.LABEL, androidx.compose.ui.Modifier.clickable(onClick = ask)) }
        }
    }
    private fun tap() { compose.onNodeWithText(NotificationAsk.LABEL).performClick(); compose.waitForIdle() }
    private fun show() = compose.setContent { Ganancias() }
    private fun stored() = runBlocking { settings.notificationsAsked.first() }

    /** The system dialog's answer, as Android delivers it to the activity that launched the request. */
    private fun answer(request: ShadowActivity.PermissionsRequest, granted: Boolean) = compose.runOnIdle {
        @Suppress("DEPRECATION")
        compose.activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions,
            intArrayOf(if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED))
    }

    /** C-07: Android's dialog cannot say why; it opens only from the driver's tap on a line that does. */
    @Test fun `the system dialog never opens by itself`() {
        show(); compose.waitForIdle()
        assertNull("no dialog before the driver asks for it", requested())
        assertEquals(0, asked)
    }

    /**
     * C-07: after a decline nothing inside the app could turn the notices back on. With notifications blocked the
     * Semáforo screen offers "Activar avisos" with the reason, opening the app's notification settings; on return with
     * them allowed, the row leaves.
     */
    @Test fun `with notifications blocked the Semáforo screen offers a way back`() {
        val app = compose.activity.application
        val notifications = shadowOf(app.getSystemService(android.app.NotificationManager::class.java))
        notifications.setNotificationsEnabled(false)
        val vm = mx.kompara.ui.screens.LectorViewModel(reader, mx.kompara.ui.stats.WeekClock(java.time.ZoneId.of("America/Mexico_City")), settings)
        compose.setContent { mx.kompara.ui.theme.KomparaTheme { mx.kompara.ui.screens.LectorScreen({}, {}, {}, {}, viewModel = vm) } }
        compose.onNodeWithText("Recibe un aviso si dejamos de leer tus ofertas y cuando tu semana esté lista.").assertExists()
        compose.onNodeWithText("Activar avisos").performScrollTo().performClick()
        val opened = shadowOf(compose.activity).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS, opened.action)
        assertEquals(app.packageName, opened.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
        notifications.setNotificationsEnabled(true)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText("Activar avisos").assertDoesNotExist()
    }

    /**
     * S6: Android lets the driver block one category and keep the rest. With "Se apagó el semáforo"'s category blocked the
     * notice cannot arrive, so the row shows and opens that category's settings; on return with it allowed, the row leaves.
     */
    @Test fun `with the reader's category blocked the Semáforo screen opens that category`() {
        val app = compose.activity.application
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel(NoticeChannels.READER, "Estado del lector",
            android.app.NotificationManager.IMPORTANCE_NONE))
        manager.createNotificationChannel(android.app.NotificationChannel(NoticeChannels.SUMMARIES, "Resúmenes",
            android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val vm = mx.kompara.ui.screens.LectorViewModel(reader, mx.kompara.ui.stats.WeekClock(java.time.ZoneId.of("America/Mexico_City")), settings)
        compose.setContent { mx.kompara.ui.theme.KomparaTheme { mx.kompara.ui.screens.LectorScreen({}, {}, {}, {}, viewModel = vm) } }
        compose.onNodeWithText("Activar avisos").performScrollTo().performClick()
        val opened = shadowOf(compose.activity).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS, opened.action)
        assertEquals(app.packageName, opened.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
        assertEquals(NoticeChannels.READER, opened.getStringExtra(android.provider.Settings.EXTRA_CHANNEL_ID))
        // The driver allows it in Android's settings (Robolectric hands back the stored channel).
        manager.getNotificationChannel(NoticeChannels.READER).importance = android.app.NotificationManager.IMPORTANCE_HIGH
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.waitForIdle()
        compose.onNodeWithText("Activar avisos").assertDoesNotExist()
    }

    /**
     * S6: 0.2.x's Avisos row could store a "no" to the outage notice; the launch set has no such row, and Android's switches
     * are all on. The Semáforo screen offers the same row, and its tap turns the stored choice back on.
     */
    @Test fun `a stored no to the outage notice is turned back on from the Semáforo screen`() = runBlocking {
        settings.setReaderAlertsEnabled(false)
        val vm = mx.kompara.ui.screens.LectorViewModel(reader, mx.kompara.ui.stats.WeekClock(java.time.ZoneId.of("America/Mexico_City")), settings)
        compose.setContent { mx.kompara.ui.theme.KomparaTheme { mx.kompara.ui.screens.LectorScreen({}, {}, {}, {}, viewModel = vm) } }
        compose.onNodeWithText("Activar avisos").performScrollTo().performClick()
        compose.waitForIdle()
        assertNull("Android's settings are not where this choice lives", shadowOf(compose.activity).nextStartedActivity)
        assertTrue(settings.settings.first().readerAlertsEnabled)
        compose.onNodeWithText("Activar avisos").assertDoesNotExist()
    }

    @Test fun `asks once after a first run that left the reader on, records it when answered, and not on the next visit`() {
        show(); compose.waitForIdle()
        tap()
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), requested())
        assertEquals("Nothing is recorded while the dialog is up", 0, asked)
        assertFalse(stored())
        answer(shadowOf(compose.activity).lastRequestedPermission!!, granted = false); compose.waitForIdle()
        assertEquals("A decline is an answer", 1, asked)
        assertTrue(stored())
        val first = shadowOf(compose.activity).lastRequestedPermission
        compose.onNodeWithText(NotificationAsk.LABEL).assertDoesNotExist()
        compose.runOnIdle { visit++ }; compose.waitForIdle()
        compose.onNodeWithText(NotificationAsk.LABEL).assertDoesNotExist()
        assertSame("The next visit does not ask again", first, shadowOf(compose.activity).lastRequestedPermission)
        assertEquals(1, asked)
    }

    @Test fun `a process death while the dialog is up leaves the ask unrecorded, so the next visit asks again`() {
        show(); compose.waitForIdle()
        tap()
        assertNotNull("The dialog is up", shadowOf(compose.activity).lastRequestedPermission)
        // The process dies here: no answer and no saved state survive, only the store. A fresh process reads it.
        assertFalse("Nothing was recorded before the answer", stored())
        assertEquals(0, asked)
        assertTrue("So the next visit is eligible again", NotificationAsk.eligible(true, stored(), reader.state.value))
    }

    @Test fun `a configuration change while the dialog is up launches no second request and still records the answer`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Ganancias() }
        compose.waitForIdle()
        tap()
        val first = shadowOf(compose.activity).lastRequestedPermission!!
        restoration.emulateSavedInstanceStateRestore(); compose.waitForIdle()
        assertSame("The recreated screen does not launch a second dialog", first, shadowOf(compose.activity).lastRequestedPermission)
        answer(first, granted = true); compose.waitForIdle()
        assertEquals("The answer reaches the recreated screen", 1, asked)
        assertTrue(stored())
    }
    @Test fun `does not ask when the permission is already granted`() {
        shadowOf(compose.activity.application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        show(); compose.waitForIdle()
        compose.onNodeWithText(NotificationAsk.LABEL).assertDoesNotExist()
        assertEquals(0, asked); assertNull(requested())
    }
    @Test fun `does not ask below Android 13`() {
        val sdk = Build.VERSION.SDK_INT
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 32)
        try { show(); compose.waitForIdle(); compose.onNodeWithText(NotificationAsk.LABEL).assertDoesNotExist() }
        finally { ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk) }
        assertEquals(0, asked); assertNull(requested())
    }
    @Test fun `only a finished first run with the reader on is eligible`() {
        val on = reader.state.value
        assertTrue(NotificationAsk.eligible(true, false, on))
        assertTrue(NotificationAsk.eligible(true, false, on.copy(phase = ReaderPhase.ATTENTION, batteryRestricted = true)))
        assertFalse("first run not finished", NotificationAsk.eligible(false, false, on))
        assertFalse("asked before, declined or not", NotificationAsk.eligible(true, true, on))
        assertFalse("reader off", NotificationAsk.eligible(true, false, on.copy(permission = false, phase = ReaderPhase.OFF)))
        assertFalse("reader stopped", NotificationAsk.eligible(true, false, on.copy(phase = ReaderPhase.PAUSED)))
        assertFalse("permission not known yet", NotificationAsk.eligible(true, false, on.copy(permission = null)))
    }
}
