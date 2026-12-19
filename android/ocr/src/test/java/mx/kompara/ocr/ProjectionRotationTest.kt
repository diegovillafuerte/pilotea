package mx.kompara.ocr

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Looper
import kotlinx.coroutines.runBlocking
import mx.kompara.capture.HostWindowOwnership
import mx.kompara.capture.HostWindowOwnershipSource
import mx.kompara.data.service.HostForegroundObservation
import mx.kompara.data.service.ReaderMemory
import mx.kompara.data.service.ReaderMemoryStore
import mx.kompara.data.service.ReaderReadinessReducer
import mx.kompara.data.service.ReaderReadinessRepository
import mx.kompara.data.service.ScreenReaderState
import mx.kompara.parsers.model.HostRect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/**
 * A-08: the MediaProjection reader kept the size it started with. After a rotation the display's size no longer matched
 * the frames, so no frame could be owned and nothing was read until consent was renewed. The reader is now rebuilt at
 * the display's new size, and frames captured at the old size are dropped unread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProjectionRotationTest {
    private class Store : ReaderMemoryStore {
        private var memory = ReaderMemory()
        override fun load() = memory
        override fun save(memory: ReaderMemory) { this.memory = memory }
    }

    private val clock = Clock.fixed(Instant.parse("2026-11-09T18:50:45Z"), ZoneId.of("America/Mexico_City"))
    private val readiness = ReaderReadinessRepository(Store(), clock).apply {
        observeEnvironment(permission = true, batteryRestricted = false)
        disclosure(true)
        bound()
        supportedApps(ReaderReadinessReducer.apps)
    }
    private val coordinator = CaptureCoordinator(readiness)
    private val portrait = HostRect(0, 0, 108, 234)
    private val landscape = HostRect(0, 0, 234, 108)
    private var display = portrait
    /** Each read of the OS window list, the costly part of a frame's ownership. */
    private var windowReads = 0

    @Before fun probes() {
        ScreenReaderState.attachForegroundProbe(this) { HostForegroundObservation.Target(ReaderReadinessReducer.UBER) }
        HostWindowOwnershipSource.attach(this, { display }) { pkg, at -> windowReads++; HostWindowOwnership(pkg, at, display, 7, display) }
    }

    @After fun reset() {
        ScreenReaderState.detachForegroundProbe(this)
        HostWindowOwnershipSource.detach(this)
        ScreenReaderState.setRunning(false); ScreenReaderState.setSilentLaneActive(false); ScreenReaderState.setSilentLaneFailed(false)
    }

    private val recognized = mutableListOf<Bitmap>()

    /** A service mid-capture: registered, its virtual display mirroring into a reader the display's size. */
    private fun capturing(): Pair<OcrCaptureService, CapturePermit> {
        val service = Robolectric.buildService(OcrCaptureService::class.java).get().also {
            it.readiness = readiness
            it.coordinator = coordinator
            it.recognize = { bitmap -> recognized += bitmap; emptyList() }
            it.pixelsOf = { _, width, height -> Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
        }
        val session = coordinator.ownership.start(CaptureLane.PROJECTION) {}
        field("captureSession").set(service, session)
        val first = ImageReader.newInstance(1, 1, PixelFormat.RGBA_8888, 2)
        field("imageReader").set(service, first)
        field("virtualDisplay").set(service, service.getSystemService(DisplayManager::class.java)
            .createVirtualDisplay("kompara-ocr", 1, 1, 160, first.surface, 0))
        service.resizeSurface(portrait.width, portrait.height)
        return service to requireNotNull(coordinator.ownership.permit(session))
    }

    private fun field(name: String) = OcrCaptureService::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun OcrCaptureService.reader() = field("imageReader").get(this) as ImageReader
    @Suppress("DEPRECATION")
    private fun OcrCaptureService.mirror() = (field("virtualDisplay").get(this) as VirtualDisplay).display.let { it.width to it.height }
    private fun OcrCaptureService.burst() = field("burstGeneration").getLong(this)
    @Suppress("UNCHECKED_CAST")
    private fun OcrCaptureService.handedToOcr() =
        (field("frameChannel").get(this) as kotlinx.coroutines.channels.Channel<OcrCaptureService.CapturedFrame>).tryReceive().getOrNull()
    private fun frame(permit: CapturePermit, burst: Long, size: HostRect) = OcrCaptureService.CapturedFrame(permit,
        ReaderReadinessReducer.UBER, burst, Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888), null,
        readiness.captureToken(), System.currentTimeMillis(), 1f, null, null)

    /** [after] later the screen changes, as the mirror shows it: the reader's listener sees one more image. */
    private fun ImageReader.draw(after: Duration = Duration.ofSeconds(1)) {
        ShadowSystemClock.advanceBy(after)
        surface.unlockCanvasAndPost(surface.lockCanvas(null))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `after a rotation the reader takes the display's new size without new consent`() {
        val (service, _) = capturing()
        val upright = service.reader()
        assertEquals(portrait.width to portrait.height, upright.width to upright.height)
        display = landscape
        upright.draw()
        val turned = service.reader()
        assertNotSame(upright, turned)
        assertEquals(landscape.width to landscape.height, turned.width to turned.height)
        assertEquals(landscape.width to landscape.height, service.mirror())
        service.resizeSurface(landscape.width, landscape.height)
        assertSame("At the display's size the reader stays", turned, service.reader())
    }

    @Test fun `frames captured at the old size are dropped unread, the next ones are read`() = runBlocking {
        val (service, permit) = capturing()
        val queued = frame(permit, service.burst(), portrait)
        service.resizeSurface(landscape.width, landscape.height)
        service.runOcr(queued)
        assertTrue("Never read", recognized.isEmpty())
        assertTrue("Freed", queued.bitmap.isRecycled)
        val next = frame(permit, service.burst(), landscape)
        service.runOcr(next)
        assertEquals(listOf(next.bitmap), recognized)
    }

    @Test fun `the new reader's first image is read at once, not held back by the frame that found the rotation`() {
        val (service, _) = capturing()
        display = landscape
        service.reader().draw()
        val turned = service.reader()
        assertEquals(landscape.width to landscape.height, turned.width to turned.height)
        // The mirror's first image at the new size comes straight away; the screen may then stay still for long.
        turned.draw(after = Duration.ZERO)
        val frame = service.handedToOcr()
        assertNotNull("Handed to OCR", frame)
        assertEquals(landscape.width to landscape.height, frame!!.bitmap.width to frame.bitmap.height)
    }

    // Codex final review, Part 1 leftover 10: the driver rotates within 300 ms of a frame that was read. The rotated image
    // came inside the throttle, which returned before the size check: the reader was not rebuilt, and a still offer had no
    // chip until the screen changed again. The size is checked first, and the rebuilt reader's first image is read.
    @Test fun `a rotation right after a read frame still rebuilds the reader and reads its first image`() {
        val (service, _) = capturing()
        service.reader().draw()
        assertNotNull("The upright frame is read", service.handedToOcr())
        display = landscape
        service.reader().draw(after = Duration.ofMillis(100))
        val turned = service.reader()
        assertEquals(landscape.width to landscape.height, turned.width to turned.height)
        turned.draw(after = Duration.ofMillis(50))
        val frame = service.handedToOcr()
        assertNotNull("Handed to OCR", frame)
        assertEquals(landscape.width to landscape.height, frame!!.bitmap.width to frame.bitmap.height)
    }

    // Codex final review, leftover D: the size check read the whole OS window list for every image, the ones the throttle
    // then drops included. Only the display's size is read before the throttle; the window list only for a read image.
    @Test fun `an image the throttle drops reads no window list`() {
        val (service, _) = capturing()
        service.reader().draw()
        assertNotNull("The first image is read", service.handedToOcr())
        assertEquals(1, windowReads)
        service.reader().draw(after = Duration.ofMillis(100))
        assertNull("Within 300 ms: dropped", service.handedToOcr())
        assertEquals("No window list for a dropped image", 1, windowReads)
    }
}
