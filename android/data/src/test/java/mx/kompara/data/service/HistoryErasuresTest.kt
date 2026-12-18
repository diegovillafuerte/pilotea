package mx.kompara.data.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Clock

/**
 * Codex final review, finding 1: "Borrar datos del teléfono" and a writer of what the reader saw never interleave. A
 * write under way finishes before the erase deletes the history; a reading observed before the erase is refused after it.
 */
class HistoryErasuresTest {
    @Test fun `a write under way when the erase is asked for finishes first and the erase deletes it`() = runBlocking {
        val history = HistoryErasures()
        val ledger = mutableListOf<String>()
        val busy = CompletableDeferred<Unit>()
        val inside = CompletableDeferred<Unit>()
        val writing = async(Dispatchers.Default) {
            history.write(0L) { inside.complete(Unit); busy.await(); ledger += "offer" }
        }
        inside.await()
        val erasing = async(Dispatchers.Default) { history.erase { ledger.clear() } }
        assertNull("The erase waits for the write in progress", withTimeoutOrNull(200) { erasing.await() })
        busy.complete(Unit)
        writing.await(); erasing.await()
        assertEquals(emptyList<String>(), ledger)
        assertEquals(1L, history.count())
    }

    @Test fun `a reading observed before the erase is refused after it and a new one is written`() = runBlocking {
        val history = HistoryErasures()
        val observed = history.count()
        history.erase {}
        try {
            history.write(observed) { fail("Written after the erase") }
        } catch (expected: ErasedSince) {}
        assertEquals("observed after", history.count(), history.write(history.count()) { history.count() })
    }

    /** A frame read before the erase carries the old capture token: it is never read under the new count. */
    @Test fun `the reader ends queued reads before the count advances`() = runBlocking {
        val reader = ReaderReadinessRepository(object : ReaderMemoryStore {
            private var memory = ReaderMemory()
            override fun load() = memory
            override fun save(memory: ReaderMemory) { this.memory = memory }
        }, Clock.systemDefaultZone())
        reader.disclosure(true); reader.observeEnvironment(true, false)
        reader.supportedApps(setOf(ReaderReadinessReducer.UBER)); reader.bound(); reader.captureRunning(true)
        val queued = reader.captureToken()
        assertTrue(reader.canRead(token = queued))
        reader.forgetHistory {
            assertEquals(1L, reader.erasures())
            assertFalse(reader.canRead(token = queued))
        }
    }
}
