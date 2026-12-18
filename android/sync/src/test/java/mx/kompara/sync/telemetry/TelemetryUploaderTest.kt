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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import mx.kompara.data.db.dao.FixtureReportDao
import mx.kompara.data.db.dao.TelemetryCounterDao
import mx.kompara.data.db.entity.FixtureReportEntity
import mx.kompara.data.db.entity.TelemetryCounterEntity
import mx.kompara.parsers.snapshot.ParserNode
import mx.kompara.parsers.snapshot.ParserSnapshot
import mx.kompara.sync.api.ApiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
            if (arriving) { counters.record(attempts = 1, successes = 1, failures = 0); arriving = false }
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
        assertEquals("Only DiDi's unacknowledged counts are left", listOf(didi),
            counters.rows.map { it.copy(variant = TelemetryCounterEntity.TOTAL) })
        val next = mutableListOf<String>()
        TelemetryUploader(counters, FakeFixtureDao(), api({ ok() }, next), { true }, json).flush()
        assertEquals(1, next.size)
        assertTrue(next[0], next[0].contains("com.didiglobal.driver") && next[0].contains("\"attempts\":2"))
        assertTrue(counters.rows.isEmpty())
    }

    // "Borrar datos del teléfono" while a count is on its way. The run had already read the whole queue: nothing else it
    // read leaves the phone, and the count it waited on is not taken off counts recorded after the erase. (The erase comes
    // from outside the request, as from Tus datos: since the Codex review it cancels the request on its way.)
    @Test
    fun `erasing the phone's data during an upload sends nothing else the run had read`() = runTest {
        val queue = TelemetryQueueGeneration()
        val counters = FakeCounterDao().apply { put(uberCounter()); put(uberCounter().copy(dayUtc = "2026-06-02")) }
        val fixtures = FakeFixtureDao().apply { add(reportRow()) }
        val after = uberCounter(attempts = 1, successes = 1, failures = 0)
        val bodies = mutableListOf<String>()
        val received = CompletableDeferred<Unit>()
        val uploader = TelemetryUploader(counters, fixtures, api({
            received.complete(Unit)
            awaitCancellation() // the answer has not come back when the erase runs
        }, bodies), { true }, json, queue)

        val run = launch { uploader.flush() }
        received.await()
        queue.erase { counters.rows.clear(); fixtures.rows.clear() } // the erase
        counters.put(after) // the next offer read after it
        run.join()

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

    private fun batchId(body: String) = Regex("\"batchId\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)
    private fun counts(row: TelemetryCounterEntity) = listOf(row.attempts, row.successes, row.failures)

    // TD-V4-23: the backend adds an upload whose batch id it already added only once. An upload it committed whose answer
    // was lost goes again under the same id with the same counts, byte for byte, and is added once.
    @Test
    fun `a lost answer is retried with the same batch id and body and added once`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val server = FakeTelemetryServer(today = java.time.LocalDate.parse("2026-06-10"))
        val bodies = mutableListOf<String>()
        var lose = true
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            assertEquals(HttpStatusCode.OK, server.answer(bodies.last()))
            if (lose) { lose = false; throw java.io.IOException("answer lost") }
            ok()
        }, bodies), { true }, json)

        assertTrue(uploader.flush().failed)
        assertFalse(uploader.flush().failed)

        assertEquals(2, bodies.size)
        assertEquals(bodies[0], bodies[1])
        assertTrue(bodies[0], batchId(bodies[0])!!.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
        assertEquals("Added once", 10L, server.attempts)
        assertTrue(counters.rows.isEmpty())
    }

    // TD-V4-23: a 2xx takes off exactly the counts its batch carried. Codex review: counts that were waiting behind a
    // batch when the flush began go in that same flush once the batch is acknowledged, under a new id, as they did before
    // batches. Left for the next scheduled upload (12 h later) they could fall past the server's 30-day window, be refused
    // and be dropped. Counts read during the flush's last upload stay for the next one.
    @Test
    fun `counts waiting behind a batch go in the same flush once it is acknowledged`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) } // 10 attempts on 2026-06-10
        val server = FakeTelemetryServer(today = java.time.LocalDate.parse("2026-06-10"))
        val bodies = mutableListOf<String>()
        var reachable = false
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (!reachable) throw java.io.IOException("no route to the server")
            val status = server.answer(bodies.last())
            counters.record(attempts = 1, successes = 1, failures = 0) // an offer read while the upload is on its way
            if (status == HttpStatusCode.OK) ok() else respondError(status)
        }, bodies), { true }, json)

        assertTrue("The batch of 10 never reached the server", uploader.flush().failed)
        counters.record(attempts = 2, successes = 1, failures = 1) // two more in the same bucket
        server.today = java.time.LocalDate.parse("2026-07-10") // uploads were off a while: the window's last day
        reachable = true
        assertFalse(uploader.flush().failed)

        assertEquals(3, bodies.size)
        assertEquals("The retry carries the first batch unchanged", bodies[0], bodies[1])
        assertTrue(bodies[2], bodies[2].contains("\"attempts\":3,\"successes\":2,\"failures\":1,"))
        assertNotEquals(batchId(bodies[1]), batchId(bodies[2]))
        assertEquals("All 13 added in the one flush that reached the server", 13L, server.attempts)
        assertEquals("Only the offer read during the last upload stays", listOf(1L, 1L, 0L), counts(counters.rows.single()))
    }

    // TD-V4-23: the uploader drops a batch the backend refuses for good (a 4xx: invalid, or its id used for another
    // upload), as it dropped a refused counter before, so it is never sent again.
    @Test
    fun `a refused batch is dropped and never sent again`() = runTest {
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.Conflict)) {
            val counters = FakeCounterDao().apply { put(uberCounter()) }
            val bodies = mutableListOf<String>()
            val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({ respondError(status) }, bodies), { true }, json)
            assertFalse(uploader.flush().failed)
            uploader.flush()
            assertEquals("$status", 1, bodies.size)
            assertTrue("$status", counters.rows.isEmpty())
        }
    }

    // TD-V4-23: the process dies after the upload left and before its answer came. The batch is kept with its id and
    // counts where the counters live, so the next process sends it again unchanged; offers read since, waiting behind it
    // when that flush begins, follow in the same flush under a new id (Codex review).
    @Test
    fun `a batch sent just before the process died goes again unchanged`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val bodies = mutableListOf<String>()
        lateinit var run: Job
        val dying = TelemetryUploader(counters, FakeFixtureDao(), api({ run.cancel(); awaitCancellation() }, bodies), { true }, json)
        run = launch { dying.flush() }
        run.join()
        counters.record(attempts = 1, successes = 1, failures = 0) // read after the restart

        val next = mutableListOf<String>()
        TelemetryUploader(counters, FakeFixtureDao(), api({ ok() }, next), { true }, json).flush()

        assertEquals(2, next.size)
        assertEquals(bodies.single(), next[0])
        assertTrue(next[1], next[1].contains("\"attempts\":1,\"successes\":1,\"failures\":0,"))
        assertNotEquals(batchId(next[0]), batchId(next[1]))
        assertTrue(counters.rows.isEmpty())
    }

    // TD-V4-23: "Borrar datos del teléfono" while an upload waits for its answer. Its batch went with the erase (and,
    // since the Codex review, the request with it): nothing it carried comes back, and the offer read after the erase
    // goes alone, under a new id.
    @Test
    fun `an erase during an upload brings nothing back and later counts go under a new id`() = runTest {
        val queue = TelemetryQueueGeneration()
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val bodies = mutableListOf<String>()
        val received = CompletableDeferred<Unit>()
        var first = true
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (first) { first = false; received.complete(Unit); awaitCancellation() }
            ok()
        }, bodies), { true }, json, queue)

        val run = launch { uploader.flush() }
        received.await()
        queue.erase { counters.rows.clear() }
        counters.record(attempts = 1, successes = 1, failures = 0)
        run.join()
        uploader.flush()

        assertEquals(2, bodies.size)
        assertTrue(bodies[1], bodies[1].contains("\"attempts\":1,\"successes\":1,\"failures\":0,"))
        assertNotEquals(batchId(bodies[0]), batchId(bodies[1]))
        assertTrue(counters.rows.isEmpty())
    }

    // Codex review of TD-V4-23: an upload whose request is on its way but has not sent its body yet (DNS or TLS still
    // pending) when "Borrar datos del teléfono" runs. The erase cancels it, which aborts the HTTP call, and waits for it to
    // end before it deletes and reports success: nothing it carried is transmitted afterwards, counts and reports alike.
    @Test
    fun `an erase cancels an upload still connecting and nothing it carried is sent after`() = runTest {
        for (kind in listOf("counter", "report")) {
            val queue = TelemetryQueueGeneration()
            val counters = FakeCounterDao().apply { if (kind == "counter") put(uberCounter()) }
            val fixtures = FakeFixtureDao().apply { if (kind == "report") add(reportRow()) }
            val connecting = CompletableDeferred<Unit>()
            val connected = CompletableDeferred<Unit>()
            val transmitted = java.util.concurrent.CopyOnWriteArrayList<String>()
            val uploader = TelemetryUploader(counters, fixtures, api({ request ->
                connecting.complete(Unit)
                connected.await() // the connection is not up yet: the body has not left
                transmitted += request.url.encodedPath
                ok()
            }, mutableListOf()), { true }, json, queue)

            val run = launch { uploader.flush() }
            connecting.await()
            queue.erase { counters.rows.clear(); fixtures.rows.clear() }
            connected.complete(Unit)
            run.join()

            assertEquals(kind, emptyList<String>(), transmitted.toList())
        }
    }

    // Codex review of TD-V4-23: the erase deletes and reports success only after the request it cancelled has ended; a
    // request of a generation already erased never starts; and the run's own cancellation (the worker stopped) is not
    // taken for an erase.
    @Test
    fun `an erase deletes only after the request it cancelled has ended`() = runTest {
        val queue = TelemetryQueueGeneration()
        val started = CompletableDeferred<Unit>()
        var ended = false
        val run = launch {
            assertEquals(null, queue.send(queue.current()) {
                started.complete(Unit)
                try { awaitCancellation() } finally { ended = true }
            })
        }
        started.await()
        queue.erase { assertTrue("The request ended before the delete", ended) }
        run.join()
        assertFalse(run.isCancelled)

        var ran = false
        assertEquals(null, queue.send(queue.current() - 1) { ran = true })
        assertFalse("A request of an erased generation never starts", ran)

        var carriedOn = false
        val stopped = launch { queue.send(queue.current()) { awaitCancellation() }; carriedOn = true }
        kotlinx.coroutines.yield()
        stopped.cancel(); stopped.join()
        assertFalse("The run's own cancellation goes on up", carriedOn)
    }

    // TD-V4-23: with "Enviar conteos de lectura" off the counts stay on the phone unsent, as before, and so does a batch
    // waiting for its retry. Nothing leaves while it is off; once it is back on the same batch goes unchanged.
    @Test
    fun `a batch waiting while sending is off goes unchanged once it is back on`() = runTest {
        var consent = true
        var answer = HttpStatusCode.ServiceUnavailable
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val bodies = mutableListOf<String>()
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (answer == HttpStatusCode.OK) ok() else respondError(answer)
        }, bodies), { consent }, json)

        uploader.flush()
        consent = false
        counters.record(attempts = 1, successes = 1, failures = 0)
        uploader.flush()
        assertEquals("Nothing leaves while it is off", 1, bodies.size)

        consent = true; answer = HttpStatusCode.OK
        uploader.flush()
        assertEquals(bodies[0], bodies[1])
        assertTrue("What waited behind it follows (Codex review)", bodies[2].contains("\"attempts\":1,\"successes\":1,\"failures\":0,"))
        assertNotEquals(batchId(bodies[1]), batchId(bodies[2]))
        assertTrue(counters.rows.isEmpty())
    }

    // Codex review of TD-V4-23: the follow-up for counts that waited behind a batch checks the switch and the erase again
    // before it prepares anything: no follow-up is prepared, and the count behind the batch stays on its total (or goes
    // with the erase). With sending left on, the same run prepares and sends exactly one follow-up.
    @Test
    fun `the follow-up stops before it prepares when sending is turned off or the data erased`() = runTest {
        for (stop in listOf("off", "erase", "none")) {
            var consent = true
            var answer = HttpStatusCode.ServiceUnavailable
            val queue = TelemetryQueueGeneration()
            val counters = FakeCounterDao().apply { put(uberCounter()) }
            val bodies = mutableListOf<String>()
            val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
                if (answer == HttpStatusCode.OK) ok() else respondError(answer)
            }, bodies), { consent }, json, queue)
            uploader.flush() // the batch waits
            counters.record(attempts = 1, successes = 1, failures = 0) // and a count behind it

            counters.afterAck = {
                when (stop) { "off" -> consent = false; "erase" -> queue.erase { counters.rows.clear() } }
            }
            answer = HttpStatusCode.OK
            uploader.flush()

            assertEquals(stop, if (stop == "none") 1 else 0, counters.followUps)
            assertEquals(stop, if (stop == "none") 3 else 2, bodies.size)
            assertEquals(stop, if (stop == "off") listOf(uberCounter(attempts = 1, successes = 1, failures = 0)) else emptyList(),
                counters.rows)
        }
    }

    private val didi = "com.didiglobal.driver"
    private fun host(body: String) = Regex("\"hostPackage\":\"([^\"]+)\"").find(body)!!.groupValues[1]

    // Codex narrow check: the follow-up of bucket A goes right after A's batch is acknowledged, so bucket B failing
    // later in the run cannot hold back A's waiting counts (which could be on the server's last day).
    @Test
    fun `a bucket's follow-up goes right after its batch even if a later bucket fails`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()); put(uberCounter().copy(hostPackage = didi)) }
        val bodies = mutableListOf<String>()
        var uberAnswers = HttpStatusCode.ServiceUnavailable
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (host(bodies.last()) == didi || uberAnswers != HttpStatusCode.OK) respondError(HttpStatusCode.ServiceUnavailable) else ok()
        }, bodies), { true }, json)
        uploader.flush() // A's batch fails; B's batch is prepared and waits
        counters.record(attempts = 2, successes = 1, failures = 1) // a count waiting behind A's batch

        uberAnswers = HttpStatusCode.OK
        assertTrue(uploader.flush().failed) // B fails again

        val run = bodies.drop(1)
        assertEquals(listOf("com.ubercab.driver", "com.ubercab.driver", didi), run.map(::host))
        assertEquals("A's batch unchanged", bodies[0], run[0])
        assertTrue(run[1], run[1].contains("\"attempts\":2,\"successes\":1,\"failures\":1,"))
        assertNotEquals(batchId(run[0]), batchId(run[1]))
        assertEquals("Only B's batch is left", listOf(didi), counters.rows.map { it.hostPackage })
        assertTrue(counters.rows.single().variant.startsWith(TelemetryCounterEntity.BATCH))
    }

    // Codex narrow check: A's follow-up prepares A alone. A count read for bucket B while A's batch is on its way stays
    // on B's total, so B's next upload carries it whole in one request, not a frozen batch plus a second request.
    @Test
    fun `a count for another bucket is not frozen by a follow-up and goes whole in one request`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val bodies = mutableListOf<String>()
        var answer = HttpStatusCode.ServiceUnavailable
        var readForB = false
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            if (answer == HttpStatusCode.OK && !readForB) {
                readForB = true
                counters.record(attempts = 1, successes = 1, failures = 0, host = didi) // read while A's batch is on its way
            }
            if (answer == HttpStatusCode.OK) ok() else respondError(answer)
        }, bodies), { true }, json)
        uploader.flush() // A's batch waits
        counters.record(attempts = 2, successes = 1, failures = 1) // a count behind it
        answer = HttpStatusCode.OK
        uploader.flush() // A's batch, then A's follow-up

        assertEquals("B's count stays on its total", listOf(uberCounter(1, 1, 0).copy(hostPackage = didi)), counters.rows)
        counters.record(attempts = 1, successes = 0, failures = 1, host = didi)
        val next = bodies.size
        uploader.flush()

        assertEquals("One request for B", 1, bodies.size - next)
        assertTrue(bodies.last(), host(bodies.last()) == didi && bodies.last().contains("\"attempts\":2,\"successes\":1,\"failures\":1,"))
        assertTrue(counters.rows.isEmpty())
    }

    // Codex narrow check: flushes run one at a time, so the erase always knows the one request on its way.
    @Test
    fun `two flushes never have requests on their way at once`() = runTest {
        val counters = FakeCounterDao().apply { put(uberCounter()) }
        val inFlight = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val first = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val uploader = TelemetryUploader(counters, FakeFixtureDao(), api({
            most.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try { first.complete(Unit); release.await(); respondError(HttpStatusCode.ServiceUnavailable) }
            finally { inFlight.decrementAndGet() }
        }, mutableListOf()), { true }, json)

        val one = launch { uploader.flush() }
        first.await()
        val two = launch { uploader.flush() }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { kotlinx.coroutines.delay(300) }
        release.complete(Unit)
        one.join(); two.join()

        assertEquals(1, most.get())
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

    /** Runs after each acknowledgement is applied: the moment between a batch's 2xx and the run's next step. */
    var afterAck: (suspend () -> Unit)? = null
    override suspend fun deleteAcked(rows: List<TelemetryCounterEntity>) {
        super.deleteAcked(rows)
        if (rows.any { it.variant.startsWith(TelemetryCounterEntity.BATCH) }) afterAck?.invoke()
    }

    /** How many follow-ups were prepared (one bucket each). */
    var followUps = 0
    override suspend fun prepareBatch(bucket: TelemetryCounterEntity): TelemetryCounterEntity? {
        followUps++
        return super.prepareBatch(bucket)
    }

    /** An offer read by the collector: its write path, on the uploader tests' Uber bucket. */
    suspend fun record(attempts: Long, successes: Long, failures: Long, host: String = "com.ubercab.driver") =
        increment(host, 500L, 7, TelemetryCounterEntity.TOTAL, "2026-06-10", attempts, successes, failures)

    override suspend fun insertIgnore(row: TelemetryCounterEntity) {
        if (rows.none { it.sameKey(row.hostPackage, row.hostVersionCode, row.specVersion, row.variant, row.dayUtc) }) rows += row
    }
    override suspend fun addDeltas(
        hostPackage: String, hostVersionCode: Long, specVersion: Int, variant: String,
        dayUtc: String, attempts: Long, successes: Long, failures: Long,
    ) {
        val i = rows.indexOfFirst { it.sameKey(hostPackage, hostVersionCode, specVersion, variant, dayUtc) }
        if (i >= 0) rows[i] = rows[i].let {
            it.copy(attempts = it.attempts + attempts, successes = it.successes + successes, failures = it.failures + failures)
        }
    }

    private fun TelemetryCounterEntity.sameKey(hostPackage: String, hostVersionCode: Long, specVersion: Int, variant: String, dayUtc: String) =
        this.hostPackage == hostPackage && this.hostVersionCode == hostVersionCode && this.specVersion == specVersion &&
            this.variant == variant && this.dayUtc == dayUtc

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

/**
 * The backend's rules (`backend/src/routes/telemetry.ts`): a bucket's day must lie within 30 days before [today] and one
 * after (400), an upload whose batch id was already added adds nothing again, and the same id with other counts is
 * refused (409).
 */
private class FakeTelemetryServer(var today: java.time.LocalDate) {
    private val batches = mutableMapOf<String, String>()
    var attempts = 0L
    fun answer(body: String): HttpStatusCode {
        val fields = Json.parseToJsonElement(body).jsonObject
        val day = java.time.LocalDate.parse(fields.getValue("day").jsonPrimitive.content)
        if (day < today.minusDays(30) || day > today.plusDays(1)) return HttpStatusCode.BadRequest
        val payload = (fields - "batchId").toString()
        val previous = batches.putIfAbsent(fields.getValue("batchId").jsonPrimitive.content, payload)
        if (previous == null) attempts += fields.getValue("attempts").jsonPrimitive.long
        return if (previous == null || previous == payload) HttpStatusCode.OK else HttpStatusCode.Conflict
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
