package mx.kompara.ocr

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.test.TestScope
import mx.kompara.data.service.ReaderIncidentCause
import mx.kompara.data.service.ReaderMemory
import mx.kompara.data.service.ReaderMemoryStore
import mx.kompara.data.service.ReaderReadinessReducer
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.service.ScreenReaderState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * Below Android 11 the only lane is screen sharing (MediaProjection), and its grant ends with the process. After a
 * reboot or a killed app the accessibility service binds again and finds no capture: for a driver who had it running,
 * that is the outage the notice and the stopped tab exist for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProjectionLostWithProcessTest {
    private class Store(var memory: ReaderMemory = ReaderMemory()) : ReaderMemoryStore {
        override fun load() = memory
        override fun save(memory: ReaderMemory) { this.memory = memory }
    }
    class Host : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private val clock = Clock.fixed(Instant.parse("2026-11-09T18:50:45Z"), ZoneId.of("America/Mexico_City"))
    private val store = Store()
    private val service = Robolectric.buildService(Host::class.java).create().get()
    private val sdk = Build.VERSION.SDK_INT

    @Before fun android10() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", Build.VERSION_CODES.Q)
        ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false); ScreenReaderState.setSilentLaneFailed(false)
    }
    @After fun restore() {
        ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false); ScreenReaderState.setSilentLaneFailed(false)
    }

    /** One process: the service binds, then the lane starts, as KomparaAccessibilityService does. */
    private fun process(): ReaderReadinessRepository {
        val readiness = ReaderReadinessRepository(store, clock).apply { disclosure(true); supportedApps(ReaderReadinessReducer.apps) }
        val coordinator = CaptureCoordinator(readiness)
        readiness.bound()
        assertFalse(SilentScreenshotLane(readiness, coordinator) { null }.start(TestScope(), service))
        return readiness
    }

    @Test fun `a bind below Android 11 after the process took the screen sharing records the stopped capture`() {
        val first = process()
        val coordinator = CaptureCoordinator(first)
        coordinator.ownership.start(CaptureLane.PROJECTION) {} // the driver shared the screen; then a reboot
        val readiness = process()
        assertEquals(ReaderIncidentCause.CAPTURE_STOPPED, readiness.state.value.incident?.cause)
        assertTrue(readiness.state.value.canShowStoppedTab)
    }

    @Test fun `a bind below Android 11 records nothing for a driver who never shared the screen`() {
        val readiness = process()
        assertNull(readiness.state.value.incident)
        assertTrue(readiness.state.value.canRead)
    }
}
