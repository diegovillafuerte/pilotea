package mx.kompara.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import mx.kompara.data.db.entity.TelemetryCounterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** B-13: an acknowledged upload takes away exactly what it sent; counts that arrived during it stay to be sent once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TelemetryCounterAckTest {
    @Test fun `an acknowledged upload leaves only the counts that arrived during it`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val dao = db.telemetryCounterDao()
            suspend fun add(attempts: Long, successes: Long, failures: Long) = dao.increment("com.ubercab.driver", 500L, 7,
                TelemetryCounterEntity.TOTAL, "2026-12-17", attempts, successes, failures)
            add(100, 70, 30)
            val sent = dao.all()
            add(1, 1, 0) // one more attempt before the acknowledgement
            dao.deleteAcked(sent)
            val left = dao.all().single()
            assertEquals(listOf(1L, 1L, 0L), listOf(left.attempts, left.successes, left.failures))
            dao.deleteAcked(listOf(left))
            assertEquals("Nothing left once every count was acknowledged", emptyList<TelemetryCounterEntity>(), dao.all())
        } finally { db.close() }
    }

    // TD-V4-23: a batch keeps its id and exact counts in telemetry_counters until acknowledged, through a process that
    // dies between the upload and its answer; counts recorded meanwhile wait on the total for the next batch, which takes
    // a new id. "Borrar datos del teléfono" empties the table, batches included.
    @Test fun `a batch keeps its id and counts until acknowledged, across a reopened database`() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "telemetry-batch-test.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, KomparaDatabase::class.java, name).build()
        fun counts(row: TelemetryCounterEntity) = listOf(row.attempts, row.successes, row.failures)
        val batch = { row: TelemetryCounterEntity -> row.variant.startsWith(TelemetryCounterEntity.BATCH) }
        var db = open()
        try {
            suspend fun add(attempts: Long, successes: Long, failures: Long) = db.telemetryCounterDao().increment(
                "com.ubercab.driver", 500L, 7, TelemetryCounterEntity.TOTAL, "2026-12-17", attempts, successes, failures)
            add(100, 70, 30)
            val sent = db.telemetryCounterDao().prepareBatches().single()
            assertTrue(sent.variant, batch(sent) && java.util.UUID.fromString(sent.variant.removePrefix(TelemetryCounterEntity.BATCH)) != null)
            assertEquals(listOf(100L, 70L, 30L), counts(sent))
            add(1, 1, 0) // read while the upload is on its way

            db.close(); db = open() // the process died before the answer
            val retried = db.telemetryCounterDao().prepareBatches()
            assertEquals("The same batch, and no second one for its bucket", sent, retried.single(batch))
            assertEquals(listOf(1L, 1L, 0L), counts(retried.single { it.variant == TelemetryCounterEntity.TOTAL }))

            db.telemetryCounterDao().deleteAcked(listOf(sent)) // the 2xx
            val next = db.telemetryCounterDao().prepareBatches().single()
            assertTrue(batch(next)); assertNotEquals(sent.variant, next.variant)
            assertEquals(listOf(1L, 1L, 0L), counts(next))

            add(2, 1, 1)
            db.localDataDao().eraseHistory()
            assertEquals(emptyList<TelemetryCounterEntity>(), db.telemetryCounterDao().all())
        } finally { db.close(); context.deleteDatabase(name) }
    }

    // Codex narrow check of TD-V4-23: a follow-up prepares its own bucket only; another bucket's total stays a total.
    @Test fun `a follow-up prepares one bucket and leaves the others on their totals`() = runTest {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), KomparaDatabase::class.java).build()
        try {
            val dao = db.telemetryCounterDao()
            suspend fun add(host: String) = dao.increment(host, 500L, 7, TelemetryCounterEntity.TOTAL, "2026-12-17", 3, 2, 1)
            add("com.ubercab.driver"); add("com.didiglobal.driver")
            val uber = dao.all().first { it.hostPackage == "com.ubercab.driver" }.bucket()

            val batch = requireNotNull(dao.prepareBatch(uber))
            assertTrue(batch.variant.startsWith(TelemetryCounterEntity.BATCH))
            assertEquals(listOf(3L, 2L, 1L), listOf(batch.attempts, batch.successes, batch.failures))
            assertEquals(setOf(batch, TelemetryCounterEntity("com.didiglobal.driver", 500L, 7, TelemetryCounterEntity.TOTAL,
                "2026-12-17", 3, 2, 1)), dao.all().toSet())
            add("com.ubercab.driver")
            assertEquals("A batch is still waiting in the bucket", null, dao.prepareBatch(uber))
        } finally { db.close() }
    }
}
