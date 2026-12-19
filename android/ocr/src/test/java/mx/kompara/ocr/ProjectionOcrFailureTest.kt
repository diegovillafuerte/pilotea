package mx.kompara.ocr

import android.graphics.Bitmap
import android.os.Looper
import kotlinx.coroutines.runBlocking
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * A-06: on the MediaProjection lane an OCR error was only logged. A recognizer that fails on every frame read nothing
 * while capture still counted as running; it now ends the lane like five timeouts do, and the driver gets reader-down.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProjectionOcrFailureTest {
    private class Store : ReaderMemoryStore {
        private var memory = ReaderMemory()
        override fun load() = memory
        override fun save(memory: ReaderMemory) { this.memory = memory }
    }

    private val clock = Clock.fixed(Instant.parse("2026-11-09T18:50:45Z"), ZoneId.of("America/Mexico_City"))
    private val readiness = ReaderReadinessRepository(Store(), clock).apply {
        disclosure(true)
        bound()
        supportedApps(ReaderReadinessReducer.apps)
    }
    private val coordinator = CaptureCoordinator(readiness)

    @Before @After fun reset() {
        ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false); ScreenReaderState.setSilentLaneFailed(false)
    }

    private fun service(recognize: suspend (Bitmap) -> List<OcrBlock>?) =
        Robolectric.buildService(OcrCaptureService::class.java).get().also {
            it.readiness = readiness
            it.coordinator = coordinator
            it.recognize = recognize
        }

    /** The service's own registration, as startProjection makes it. */
    private fun register(service: OcrCaptureService): CapturePermit {
        val session = coordinator.ownership.start(CaptureLane.PROJECTION) {}
        OcrCaptureService::class.java.getDeclaredField("captureSession").apply { isAccessible = true }.set(service, session)
        return requireNotNull(coordinator.ownership.permit(session))
    }

    private fun frame(permit: CapturePermit) = OcrCaptureService.CapturedFrame(permit, ReaderReadinessReducer.UBER, 0L,
        Bitmap.createBitmap(108, 234, Bitmap.Config.ARGB_8888), null, readiness.captureToken(), System.currentTimeMillis(),
        3f, null, null)

    @Test fun `OCR errors on five projection frames in a row stop the lane and reach reader-down`() = runBlocking {
        val service = service { throw IllegalArgumentException("ML Kit could not read the frame") }
        val permit = register(service)
        val frames = List(5) { frame(permit) }
        frames.take(4).forEach { service.runOcr(it) }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(readiness.state.value.incident)
        assertTrue(readiness.state.value.captureRunning)
        service.runOcr(frames.last())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ReaderIncidentCause.CAPTURE_STOPPED, readiness.state.value.incident?.cause)
        assertTrue(readiness.state.value.canShowStoppedTab)
        assertFalse(readiness.state.value.captureRunning)
        assertTrue("Errored frames are freed", frames.all { it.bitmap.isRecycled })
    }
}
