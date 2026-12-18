package mx.kompara.data.settings

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** [retryReadFailures], under virtual time: what a settings reader with no screen does when the file cannot be read. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsReadRetryTest {
    /** A settings file: each collection is one read, at the virtual time it happened; [failure] makes it fail. */
    private class File(private val scope: TestScope, vararg values: Int) {
        var failure: Throwable? = null
        val reads = mutableListOf<Long>()
        private val values = values.toList()
        val data: Flow<Int> = flow {
            reads += scope.testScheduler.currentTime
            failure?.let { throw it }
            values.forEach { emit(it) }
        }
    }

    @Test fun `a file that reads changes nothing - same values, same order, one read, no wait`() = runTest {
        val file = File(this, 1, 2, 2, 3)
        assertEquals(file.data.toList(), file.data.retryReadFailures().toList())
        assertEquals(listOf(0L, 0L), file.reads)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun `a failed read is read again after a second and then emits`() = runTest {
        val file = File(this, 7).apply { failure = IOException("unreadable") }
        val seen = mutableListOf<Int>()
        backgroundScope.launch { file.data.retryReadFailures().collect { seen += it } }
        runCurrent()
        assertEquals(emptyList<Int>(), seen)
        file.failure = null
        advanceTimeBy(1_001)
        assertEquals(listOf(7), seen)
        assertEquals(listOf(0L, 1_000L), file.reads)
    }

    @Test fun `a file that keeps failing is read with a capped back-off, never in a spin`() = runTest {
        val file = File(this, 7).apply { failure = IOException("unreadable") }
        val seen = mutableListOf<Int>()
        backgroundScope.launch { file.data.retryReadFailures().collect { seen += it } }
        advanceTimeBy(121_001)
        // Waits of 1, 2, 4, 8, 16, then 30 s each.
        assertEquals(listOf(0L, 1_000L, 3_000L, 7_000L, 15_000L, 31_000L, 61_000L, 91_000L, 121_000L), file.reads)
        assertEquals(emptyList<Int>(), seen)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), (0L..6L).map(::readRetryDelayMs))
    }

    @Test fun `cancelling the reader ends the retries`() = runTest {
        val file = File(this, 7).apply { failure = IOException("unreadable") }
        val job = backgroundScope.launch { file.data.retryReadFailures().collect() }
        advanceTimeBy(3_500)
        job.cancel()
        advanceTimeBy(600_000)
        assertEquals(listOf(0L, 1_000L, 3_000L), file.reads)
        assertTrue(job.isCancelled)
    }

    @Test fun `cancellation and other failures are not retried`() = runTest {
        for (failure in listOf(CancellationException("cancelled"), IllegalStateException("bug"))) {
            val file = File(this, 7).apply { this.failure = failure }
            val thrown = runCatching { file.data.retryReadFailures().toList() }.exceptionOrNull()
            assertEquals(failure, thrown)
            assertEquals(1, file.reads.size)
        }
    }

    /** A flow that keeps emitting (as DataStore's does) is passed through as it emits. */
    @Test fun `a live flow that reads passes every value through as it comes`() = runTest {
        val live = MutableStateFlow(1)
        val seen = mutableListOf<Int>()
        backgroundScope.launch { live.retryReadFailures().onEach { seen += it }.collect() }
        runCurrent(); live.value = 2; runCurrent(); live.value = 3; runCurrent()
        assertEquals(listOf(1, 2, 3), seen)
        assertEquals(0L, testScheduler.currentTime)
    }
}
