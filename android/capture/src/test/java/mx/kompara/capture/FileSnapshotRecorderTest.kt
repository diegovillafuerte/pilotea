package mx.kompara.capture

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import mx.kompara.data.service.DebugRecordings
import mx.kompara.parsers.snapshot.ParserNode
import mx.kompara.parsers.snapshot.ParserSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** TD-V4-25: a debug build keeps only the newest node snapshots, as it keeps only the newest OCR frames. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileSnapshotRecorderTest {
    private val cap = FileSnapshotRecorder.MAX_SNAPSHOT_FILES
    private val context = ApplicationProvider.getApplicationContext<Context>().apply {
        applicationInfo.flags = applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
    }
    private val dir get() = File(context.getExternalFilesDir(null), DebugRecordings.SNAPSHOTS)
    private fun names() = dir.list().orEmpty().toSet()
    private fun name(at: Long) = "com_ubercab_driver_${at}_NOT_AN_OFFER.json"
    private fun offer(at: Long) = ParserSnapshot("com.ubercab.driver", at, 500L, listOf(ParserNode(text = "$120.50 · 8 km · 15 min")))

    @Before fun clean() { dir.deleteRecursively(); dir.mkdirs() }

    // One 0.2.20 run kept 766 snapshots and nothing capped them. Files an earlier process left count too.
    @Test fun `recording keeps the newest snapshot files within the cap`() {
        (1L..cap).forEach { File(dir, name(it)).writeText("{}") }
        val recorder = FileSnapshotRecorder(context)
        recorder.record(offer(1_000_000), "PARSED")
        recorder.record(offer(1_000_900), "NOT_AN_OFFER")
        val names = names()
        assertEquals(cap, names.size)
        assertTrue(names.containsAll(listOf("com_ubercab_driver_1000000_PARSED.json", name(1_000_900))))
        assertFalse("The oldest two make room", name(1) in names || name(2) in names)
    }

    // As the OCR cap does: a file whose deletion fails stays counted and is tried again with the next write, and the
    // next oldest goes in its place meanwhile. (A directory with a file in it is a name delete() refuses.)
    @Test fun `a snapshot file the cap cannot delete stays counted and goes once it can`() {
        val busy = File(File(dir, name(1)).apply { mkdirs() }, "busy").apply { writeText("x") }
        (2L..cap).forEach { File(dir, name(it)).writeText("{}") }
        val recorder = FileSnapshotRecorder(context)
        recorder.record(offer(1_000_000), "NOT_AN_OFFER")
        assertEquals(cap, names().size)
        assertTrue("Its deletion failed", name(1) in names())
        assertFalse("Still counted: the next oldest goes in its place", name(2) in names())
        busy.delete()
        recorder.record(offer(1_000_001), "NOT_AN_OFFER")
        assertEquals(cap, names().size)
        assertFalse("Tried again, and gone", name(1) in names())
        assertTrue(name(3) in names())
    }

    // Codex review of TD-V4-25: a listing that fails is no empty folder. Nothing is counted from it, and the next write
    // lists the folder again.
    @Test fun `a failed first listing is tried again on the next write`() {
        (1L..cap).forEach { File(dir, name(it)).writeText("{}") }
        val recorder = FileSnapshotRecorder(context)
        assertTrue(dir.setReadable(false)) // list() answers null; writing a file in it still works
        try { recorder.record(offer(1_000_000), "NOT_AN_OFFER") } finally { dir.setReadable(true) }
        assertEquals("Nothing pruned without a listing", cap + 1, names().size)
        recorder.record(offer(1_000_001), "NOT_AN_OFFER")
        assertEquals(cap, names().size)
        assertFalse("The oldest two make room", name(1) in names() || name(2) in names())
    }

    // Codex review of TD-V4-25: a phone already holding far more than the cap drains it a few deletions per write, so
    // the process's first offer does not wait for all of them inside offer classification.
    @Test fun `an excess left by an earlier process drains a few deletions per write`() {
        val perWrite = FileSnapshotRecorder.MAX_DELETIONS_PER_WRITE
        (1L..cap + 3L * perWrite).forEach { File(dir, name(it)).writeText("{}") }
        val recorder = FileSnapshotRecorder(context)
        recorder.record(offer(1_000_000), "NOT_AN_OFFER")
        assertEquals("One write deletes at most $perWrite", cap + 2 * perWrite + 1, names().size)
        assertFalse(name(perWrite.toLong()) in names())
        assertTrue(name(perWrite + 1L) in names())
        var writes = 1
        while (names().size > cap) recorder.record(offer(1_000_000L + writes++), "NOT_AN_OFFER")
        assertEquals("Drained in a few writes", 4, writes)
        assertEquals(cap, names().size)
        assertFalse(name(3L * perWrite + writes) in names())
        assertTrue(name(3L * perWrite + writes + 1) in names())
    }
}
