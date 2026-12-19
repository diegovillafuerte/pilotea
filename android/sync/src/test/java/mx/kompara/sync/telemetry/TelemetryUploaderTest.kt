package mx.kompara.sync.telemetry

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mx.kompara.data.db.dao.FixtureReportDao
import mx.kompara.data.db.dao.TelemetryCounterDao
import mx.kompara.data.db.entity.FixtureReportEntity
import mx.kompara.data.db.entity.TelemetryCounterEntity
import mx.kompara.parsers.snapshot.ParserNode
import mx.kompara.parsers.snapshot.ParserSnapshot
import mx.kompara.sync.api.ApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TelemetryUploader] tests (B-034): consent-off short-circuit, flush/ack deletion, transient-vs-
 * permanent failure handling, and the no-screen-content-in-payload property asserted against the
 * ACTUAL serialized HTTP body of every request the uploader sends.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TelemetryUploaderTest {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private fun uberCounter(attempts: Long = 10, successes: Long = 7, failures: Long = 3) =
        TelemetryCounterEntity(
            hostPackage = "com.ubercab.driver",
            hostVersionCode = 500L,
            specVersion = 7,
            variant = TelemetryCounterEntity.TOTAL,
            dayUtc = "2026-06-10",
            attempts = attempts,
            successes = successes,
            failures = failures,
        )

    /** A scrubbed-but-let's-be-paranoid snapshot; we still assert nothing recognizable leaks. */
    private fun reportRow(id: Long = 1L) = FixtureReportEntity(
        id = id,
        hostPackage = "com.ubercab.driver",
        hostVersionCode = 500L,
        specVersion = 7,
        reason = "NOT_AN_OFFER",
        snapshotJson = json.encodeToString(
            ParserSnapshot.serializer(),
            ParserSnapshot(
                packageName = "com.ubercab.driver",
                timestampMs = 1L,
                versionCode = 500L,
                nodes = listOf(
                    ParserNode(text = "«name»", viewId = "passenger", depth = 0, index = 0),
                    ParserNode(text = "Viaje", viewId = "title", depth = 1, index = 0),
                ),
            ),
        ),
        consented = true,
        createdAt = 100L,
    )

    /** Build an ApiClient over a MockEngine recording the serialized body of each request. */
    private fun api(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        recorder: MutableList<String>,
    ): ApiClient {
        val engine = MockEngine { req ->
            val bytes = (req.body as? OutgoingContent.ByteArrayContent)?.bytes() ?: ByteArray(0)
            recorder += bytes.decodeToString()
            handler(req)
        }
        val http = HttpClient(engine) {
            expectSuccess = false
            install(ContentNegotiation) { json(json) }
        }
        return ApiClient(http, "http://test.local", { null }, { "device-uuid" })
    }

    private fun MockRequestHandleScope.ok(): HttpResponseData = respond(
        content = "{\"ok\":true}",
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    @Test
    fun `turning telemetry off stops the remaining counters in a running batch`() = runTest {
        var consent = true
        val counters = FakeCounterDao().apply { put(uberCounter()); put(uberCounter().copy(dayUtc = "2026-06-02")) }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({ consent = false; ok() }, bodies), { consent }, json)
        val result = uploader.flush()
        assertEquals(1, bodies.size); assertEquals(1, result.countersUploaded)
        assertEquals(1, counters.count())
    }

    @Test
    fun `consent off short-circuits counter upload but still sends fixture reports`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val fixtures = FakeFixtureDao().apply { add(reportRow()) }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(
            counterDao = counters,
            fixtureDao = fixtures,
            api = api({ ok() }, bodies),
            consent = { false },
            json = json,
        )

        val outcome = uploader.flush()

        assertEquals(0, outcome.countersUploaded)
        assertEquals(1, outcome.fixturesUploaded)
        assertFalse(outcome.failed)
        // Counter row untouched on device; fixture row deleted on ack.
        assertEquals(1, counters.rows.size)
        assertTrue(fixtures.rows.isEmpty())
        // Only the fixture-report request was sent.
        assertEquals(1, bodies.size)
    }

    @Test
    fun `flush uploads counters and deletes them on ack`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val fixtures = FakeFixtureDao()
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(
            counterDao = counters,
            fixtureDao = fixtures,
            api = api({ ok() }, bodies),
            consent = { true },
            json = json,
        )

        val outcome = uploader.flush()

        assertEquals(1, outcome.countersUploaded)
        assertFalse(outcome.failed)
        assertTrue(counters.rows.isEmpty())
    }

    // B-13: the backend adds every body under host, version, spec and day; a variant row sent beside its _total row would
    // count the same attempts twice. Only the _total row leaves the phone, and the variant row goes with its upload.
    @Test
    fun `a variant row is never uploaded beside its total`() = runTest {
        val counters = FakeCounterDao().apply {
            put(uberCounter())
            put(uberCounter(attempts = 4, successes = 4, failures = 0).copy(variant = "surge"))
        }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({ ok() }, bodies), { true }, json)

        val outcome = uploader.flush()

        assertEquals(listOf("\"attempts\":10"), bodies.map { Regex("\"attempts\":\\d+").find(it)!!.value })
        assertEquals(1, outcome.countersUploaded)
        assertTrue(counters.rows.isEmpty())
    }

    // B-13: counts that arrive while an upload is in flight are sent on the next run, once, never with the acknowledged ones.
    @Test
    fun `counts added during an upload are sent once on the next run`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val bodies = mutableListOf<String>()
        var arriving = true
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (arriving) { counters.rows[0] = uberCounter(attempts = 11, successes = 8); arriving = false }
            ok()
        }, bodies), { true }, json)

        uploader.flush()
        uploader.flush()

        assertEquals(2, bodies.size)
        assertTrue(bodies[0], bodies[0].contains("\"attempts\":10"))
        assertTrue(bodies[1], bodies[1].contains("\"attempts\":1,") && bodies[1].contains("\"successes\":1,") &&
            bodies[1].contains("\"failures\":0"))
        assertTrue(counters.rows.isEmpty())
    }

    // B-13 review: WorkManager cancels the worker when connectivity goes while a later POST is pending. A total the
    // backend acknowledged is taken off before the next POST, so the cancellation can never send it again.
    @Test
    fun `an acknowledged total is never sent again when a later upload is cancelled`() = runTest {
        val didi = uberCounter(attempts = 2, successes = 1, failures = 1).copy(hostPackage = "com.didiglobal.driver")
        val counters = FakeCounterDao().apply { put(uberCounter()); put(didi) }
        val bodies = mutableListOf<String>()
        lateinit var run: Job
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (bodies.size == 2) { run.cancel(); awaitCancellation() }
            ok()
        }, bodies), { true }, json)
        run = launch { uploader.flush() }
        run.join()

        assertTrue(run.isCancelled)
        assertEquals("Only DiDi's unacknowledged total is left", listOf(didi), counters.rows)
        val next = mutableListOf<String>()
        TelemetryUploader(counters, FakeFixtureDao(), api({ ok() }, next), { true }, json).flush()
        assertEquals(1, next.size)
        assertTrue(next[0], next[0].contains("com.didiglobal.driver") && next[0].contains("\"attempts\":2"))
        assertTrue(counters.rows.isEmpty())
    }

    // "Borrar datos del teléfono" while a count is on its way. The run had already read the whole queue: nothing else it
    // read leaves the phone, and the count it waited on is not taken off counts recorded after the erase.
    @Test
    fun `erasing the phone's data during an upload sends nothing else the run had read`() = runTest {
        val queue = TelemetryQueueGeneration()
        val counters = FakeCounterDao().apply { put(uberCounter()); put(uberCounter().copy(dayUtc = "2026-06-02")) }
        val fixtures = FakeFixtureDao().apply { add(reportRow()) }
        val after = uberCounter(attempts = 1, successes = 1, failures = 0)
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(counters, fixtures, api({
            if (bodies.size == 1) {
                queue.erase { counters.rows.clear(); fixtures.rows.clear() } // the erase
                counters.put(after) // the next offer read after it
            }
            ok()
        }, bodies), { true }, json, queue)

        uploader.flush()

        assertEquals(1, bodies.size)
        assertEquals(listOf(after), counters.rows)
    }

    // Codex final review, Part 1 leftover 9: a worker that starts after the erase advanced the queue's generation but
    // before Room deleted the rows read the new generation with the old rows, and sent them after the erase succeeded.
    // Reading the queue now waits for the erase as a whole, so the run finds it empty.
    @Test
    fun `an upload that starts during an erase sends nothing it erased`() = runTest {
        val queue = TelemetryQueueGeneration()
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val fixtures = FakeFixtureDao().apply { add(reportRow()) }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(counters, fixtures, api({ ok() }, bodies), { true }, json, queue)
        lateinit var run: Job
        queue.erase {
            run = launch { uploader.flush() }
            kotlinx.coroutines.yield() // the worker runs as far as it can before the rows go
            counters.rows.clear(); fixtures.rows.clear()
        }
        run.join()

        assertEquals(emptyList<String>(), bodies)
    }

    @Test
    fun `transient failure leaves the queue intact and reports failed`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val fixtures = FakeFixtureDao()
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(
            counterDao = counters,
            fixtureDao = fixtures,
            api = api({ respondError(HttpStatusCode.ServiceUnavailable) }, bodies),
            consent = { true },
            json = json,
        )

        val outcome = uploader.flush()

        assertTrue(outcome.failed)
        assertEquals(0, outcome.countersUploaded)
        // Not deleted — a 5xx is retried next run.
        assertEquals(1, counters.rows.size)
    }

    @Test
    fun `permanent 4xx failure drops the poison counter so the queue does not wedge`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val fixtures = FakeFixtureDao()
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(
            counterDao = counters,
            fixtureDao = fixtures,
            api = api({ respondError(HttpStatusCode.BadRequest) }, bodies),
            consent = { true },
            json = json,
        )

        val outcome = uploader.flush()

        assertFalse(outcome.failed)
        assertEquals(0, outcome.countersUploaded)
        assertTrue(counters.rows.isEmpty()) // dropped, not stuck
    }

    @Test
    fun `no request body ever contains node text - only counters and masked structure`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val fixtures = FakeFixtureDao().apply { add(reportRow()) }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(
            counterDao = counters,
            fixtureDao = fixtures,
            api = api({ ok() }, bodies),
            consent = { true },
            json = json,
        )

        uploader.flush()

        assertEquals(2, bodies.size) // one counter POST + one fixture POST
        val counterBody = bodies.first { it.contains("\"attempts\"") }
        // Counter payload must be integers + identifiers only — no node text field at all.
        assertFalse(counterBody.contains("\"text\""))
        assertFalse(counterBody.contains("Viaje"))
        assertTrue(counterBody.contains("\"hostPackage\""))
        assertTrue(counterBody.contains("\"attempts\":10"))

        // Fixture payload carries scrubbed structure; the only "text" present is the mask, never
        // a recognizable passenger token.
        val fixtureBody = bodies.first { it.contains("\"snapshot\"") }
        assertTrue(fixtureBody.contains("«name»"))
        assertFalse(fixtureBody.contains("Juan"))
        assertFalse(fixtureBody.contains("Pérez"))
    }

    @Test
    fun `non-consented fixture row is dropped without upload (defensive)`() = runTest {
        val counters = FakeCounterDao()
        val fixtures = FakeFixtureDao().apply { add(reportRow().copy(consented = false)) }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(
            counterDao = counters,
            fixtureDao = fixtures,
            api = api({ ok() }, bodies),
            consent = { true },
            json = json,
        )

        val outcome = uploader.flush()

        assertEquals(0, outcome.fixturesUploaded)
        assertTrue(fixtures.rows.isEmpty())
        assertTrue(bodies.isEmpty())
    }
}

// ─── Fakes ────────────────────────────────────────────────────────────────

private class FakeCounterDao : TelemetryCounterDao {
    val rows = mutableListOf<TelemetryCounterEntity>()
    fun put(row: TelemetryCounterEntity) { rows += row }

    override suspend fun increment(
        hostPackage: String, hostVersionCode: Long, specVersion: Int, variant: String,
        dayUtc: String, attempts: Long, successes: Long, failures: Long,
    ) = error("unused")

    override suspend fun insertIgnore(row: TelemetryCounterEntity) = error("unused")
    override suspend fun addDeltas(
        hostPackage: String, hostVersionCode: Long, specVersion: Int, variant: String,
        dayUtc: String, attempts: Long, successes: Long, failures: Long,
    ) = error("unused")

    override suspend fun all(): List<TelemetryCounterEntity> = rows.toList()
    override suspend fun count(): Int = rows.size

    override suspend fun subtractAcked(
        hostPackage: String, hostVersionCode: Long, specVersion: Int, variant: String,
        dayUtc: String, attempts: Long, successes: Long, failures: Long,
    ) {
        val i = rows.indexOfFirst {
            it.hostPackage == hostPackage && it.hostVersionCode == hostVersionCode &&
                it.specVersion == specVersion && it.variant == variant && it.dayUtc == dayUtc
        }
        if (i >= 0) rows[i] = rows[i].let {
            it.copy(attempts = maxOf(it.attempts - attempts, 0), successes = maxOf(it.successes - successes, 0),
                failures = maxOf(it.failures - failures, 0))
        }
    }

    override suspend fun deleteIfEmpty(hostPackage: String, hostVersionCode: Long, specVersion: Int, variant: String, dayUtc: String) {
        rows.removeAll {
            it.hostPackage == hostPackage && it.hostVersionCode == hostVersionCode && it.specVersion == specVersion &&
                it.variant == variant && it.dayUtc == dayUtc && it.attempts == 0L && it.successes == 0L && it.failures == 0L
        }
    }
}

private class FakeFixtureDao : FixtureReportDao {
    val rows = mutableListOf<FixtureReportEntity>()
    fun add(row: FixtureReportEntity) { rows += row }

    override suspend fun insert(report: FixtureReportEntity): Long {
        rows += report; return report.id
    }
    override suspend fun oldest(limit: Int): List<FixtureReportEntity> =
        rows.sortedBy { it.createdAt }.take(limit)
    override suspend fun count(): Int = rows.size
    override suspend fun delete(report: FixtureReportEntity) { rows.removeAll { it.id == report.id } }
    override suspend fun deleteById(id: Long) { rows.removeAll { it.id == id } }
}
