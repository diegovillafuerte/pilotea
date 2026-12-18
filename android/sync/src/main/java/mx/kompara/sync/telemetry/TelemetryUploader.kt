package mx.kompara.sync.telemetry

import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mx.kompara.data.db.dao.FixtureReportDao
import mx.kompara.data.db.dao.TelemetryCounterDao
import mx.kompara.data.db.entity.FixtureReportEntity
import mx.kompara.data.db.entity.TelemetryCounterEntity
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.api.ApiException
import mx.kompara.sync.api.FixtureReportBody
import mx.kompara.sync.api.FixtureSnapshotDto
import mx.kompara.sync.api.TelemetryCounterBody
import mx.kompara.parsers.snapshot.ParserSnapshot
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the anonymous-telemetry consent toggle. A thin seam over
 * [mx.kompara.data.settings.SettingsRepository] so [TelemetryUploader] stays
 * unit-testable without a DataStore (the Hilt binding adapts the repository).
 */
fun interface TelemetryConsent {
    /** Whether anonymous parse-health counters may be uploaded right now. */
    suspend fun isEnabled(): Boolean
}

/**
 * The queued counts and reports as one upload run read them. Erasing them ("Borrar datos del teléfono", account deletion)
 * advances it, and a run that read the queue before sends nothing more of what it read.
 */
@Singleton
class TelemetryQueueGeneration @Inject constructor() {
    private val generation = java.util.concurrent.atomic.AtomicLong()
    /** Codex final review, Part 1 leftover 9: an erase and a run's read of the queue never interleave. */
    private val lock = kotlinx.coroutines.sync.Mutex()
    /** Codex review of TD-V4-23: the request a run has on its way, which an erase cancels and waits for. */
    private var sending: Job? = null
    fun current(): Long = generation.get()

    /**
     * Erase the queue: the generation advances, a request on its way is cancelled (Ktor then cancels the OkHttp call)
     * and waited for, then [delete] runs; no run reads the queue or starts a request of what it read in between.
     */
    suspend fun <T> erase(delete: suspend () -> T): T = lock.withLock {
        synchronized(this) { generation.incrementAndGet(); sending }?.cancelAndJoin()
        delete()
    }

    /** One run's read of the queue, with the generation it belongs to; never in the middle of an erase. */
    suspend fun <T> read(snapshot: suspend (generation: Long) -> T): T = lock.withLock { snapshot(current()) }

    /**
     * Codex review of TD-V4-23: one request of a run that read the queue under [generation]. It starts only if no erase
     * has advanced the generation since, and an erase that comes while it is on its way (DNS or TLS still pending)
     * cancels it and waits for it to end. Null when an erase stopped it or came first: nothing of it is sent after the
     * erase. Cancelling the run itself still cancels the run.
     */
    suspend fun <T> send(generation: Long, request: suspend () -> T): T? {
        val call = SupervisorJob(currentCoroutineContext()[Job])
        try {
            if (synchronized(this) { (current() == generation).also { if (it) sending = call } }) {
                return withContext(call) { request() }
            }
            return null
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null
        } finally {
            call.complete()
            synchronized(this) { if (sending === call) sending = null }
        }
    }
}

/**
 * Uploads queued telemetry to the backend and deletes it on ack (B-034).
 *
 * Two independent queues, each store-and-forward and offline-tolerant:
 *  1. **Counters** — anonymous parse-health buckets ([TelemetryCounterEntity]),
 *     POSTed to `/v1/telemetry`. Gated by the `telemetryEnabled` consent toggle
 *     (default ON; the counters carry no personal data). When consent is off the
 *     upload short-circuits and nothing leaves the device.
 *  2. **Fixture reports** — explicitly-consented, PII-scrubbed snapshots
 *     ([FixtureReportEntity]), POSTed to `/v1/fixture-reports`. NOT gated by the
 *     telemetry toggle — each row already carries its own per-report consent
 *     (re-checked here as a belt-and-braces guard); a non-consented row is
 *     dropped without upload.
 *
 * Failure handling: each item is deleted only AFTER its POST returns 2xx
 * (delete-on-ack), at once and before the next POST, so a cancelled run never
 * resends it. A counter is sent as a batch (TD-V4-23, [TelemetryCounterDao.prepareBatches]): its counts move to a
 * row kept with a UUID, sent under that id with those counts until a 2xx, which deletes it; the backend adds an id
 * once, so a committed upload whose answer was lost is not added again. Counts that arrive meanwhile go in a later
 * batch under a new id; those already waiting behind a batch when the run began go in the same run once it is
 * acknowledged. A transport failure leaves the queue intact for the next run; the worker reports retry.
 * Erasing the queue mid-run ([TelemetryQueueGeneration]) deletes the batches with the counts and ends the run: a
 * request already on its way is cancelled and waited for, nothing else it read is sent, and an acknowledgement
 * deletes only its own batch, never counts recorded after the erase.
 *
 * Only the `_total` counters are sent (B-13): the backend adds every body under host, version, spec and day, with no
 * variant, so a variant row would count its attempts a second time. The variant rows, already counted in their
 * totals, are acknowledged with the batch without leaving the phone.
 */
@Singleton
class TelemetryUploader @Inject constructor(
    private val counterDao: TelemetryCounterDao,
    private val fixtureDao: FixtureReportDao,
    private val api: ApiClient,
    private val consent: TelemetryConsent,
    private val json: Json,
    private val queue: TelemetryQueueGeneration = TelemetryQueueGeneration(),
) {

    /** Aggregate outcome of one flush — drives the worker's success/retry decision. */
    data class Outcome(
        val countersUploaded: Int,
        val fixturesUploaded: Int,
        val failed: Boolean,
    )

    /**
     * Flush both queues. Returns an [Outcome]; [Outcome.failed] is true if any
     * upload hit a transport/5xx error so the caller can request a retry. Flushes run one at a time (Codex narrow
     * check), so [TelemetryQueueGeneration] always knows the one request on its way; an erase never takes this lock.
     */
    suspend fun flush(): Outcome = flushing.withLock { drain() }

    /** Codex narrow check of TD-V4-23: one flush at a time. */
    private val flushing = kotlinx.coroutines.sync.Mutex()

    private suspend fun drain(): Outcome {
        var counters = 0
        var fixtures = 0
        var failed = false
        val consented = consent.isEnabled()
        // The rows and the generation they belong to are read together, never between an erase's two steps.
        val (generation, queued, reports) = queue.read { generation ->
            Triple(generation, if (consented) counterDao.prepareBatches() else emptyList(), fixtureDao.oldest(FIXTURE_BATCH))
        }
        val erased = { queue.current() != generation }

        if (consented) {
            // A total still in its row waits behind its bucket's batch.
            val (batches, variants) = queued.filter { it.variant != TelemetryCounterEntity.TOTAL }
                .partition { it.variant.startsWith(TelemetryCounterEntity.BATCH) }
            val waiting = queued.filter { it.variant == TelemetryCounterEntity.TOTAL }.map { it.bucket() }.toSet()
            /** Send one batch: true once acknowledged, false when refused for good, null once the run stops. */
            suspend fun send(row: TelemetryCounterEntity): Boolean? {
                currentCoroutineContext().ensureActive()
                if (!consent.isEnabled() || erased()) return null
                val sent = runCatching { queue.send(generation) { api.uploadTelemetryCounter(row.toBody()) } }
                sent.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                if (sent.isSuccess && sent.getOrNull() == null) return null // an erase stopped it
                if (sent.isSuccess) {
                    if (!erased()) ack(row)
                    counters++
                    return true
                }
                if (sent.isPermanentFailure()) {
                    // A 4xx (e.g. validation) won't fix itself on retry — drop it so a
                    // single poison row can't wedge the whole queue forever.
                    if (!erased()) ack(row)
                    return false
                }
                failed = true
                return null // stop on the first transient failure; retry next run
            }
            for (row in batches) {
                val acknowledged = send(row) ?: break
                // Codex review of TD-V4-23: what waited behind this bucket's batch when the run began goes right after
                // it, once, under a new id, as it did before batches; only this bucket is prepared, and the switch and
                // the erase are checked again before the prepare and before the send.
                if (!acknowledged || row.bucket() !in waiting || !consent.isEnabled() || erased()) continue
                val next = queue.read { current -> if (current == generation) counterDao.prepareBatch(row.bucket()) else null }
                if (next != null && send(next) == null) break
            }
            if (variants.isNotEmpty() && !erased()) counterDao.deleteAcked(variants)
        }
        // Consent off → counters untouched on device; nothing uploaded.

        // Fixture reports always attempt (own per-report consent), oldest first.
        for (report in reports) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (erased()) break
            if (!report.consented) {
                // Defensive: a row should never lack consent, but never upload one that does.
                fixtureDao.delete(report)
                continue
            }
            val sent = runCatching { queue.send(generation) { api.uploadFixtureReport(report.toBody()) } }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            if (sent.isSuccess && sent.getOrNull() == null) break // an erase stopped it
            if (sent.isSuccess) {
                fixtureDao.delete(report)
                fixtures++
            } else if (sent.isPermanentFailure()) {
                fixtureDao.delete(report)
            } else {
                failed = true
                break
            }
        }

        return Outcome(countersUploaded = counters, fixturesUploaded = fixtures, failed = failed)
    }

    /**
     * Delete an answered batch before the next POST, even if the worker is cancelled meanwhile (connectivity goes
     * while a later POST is pending): an acknowledged count is never sent twice (B-13 review).
     */
    private suspend fun ack(row: TelemetryCounterEntity) =
        withContext(NonCancellable) { counterDao.deleteAcked(listOf(row)) }

    /** A batch row's body: the same row gives the same bytes on every retry. */
    private fun TelemetryCounterEntity.toBody(): TelemetryCounterBody = TelemetryCounterBody(
        hostPackage = hostPackage,
        // The backend keys on a host VERSION string; we send the numeric code as text.
        hostVersion = hostVersionCode.toString(),
        specVersion = specVersion,
        attempts = attempts.toInt(),
        successes = successes.toInt(),
        failures = failures.toInt(),
        day = dayUtc,
        batchId = variant.removePrefix(TelemetryCounterEntity.BATCH),
    )

    private fun FixtureReportEntity.toBody(): FixtureReportBody {
        val snapshot = json.decodeFromString(ParserSnapshot.serializer(), snapshotJson)
        return FixtureReportBody(
            consent = true,
            hostPackage = hostPackage,
            hostVersion = hostVersionCode?.toString(),
            specVersion = specVersion,
            reason = reason,
            snapshot = FixtureSnapshotDto(
                packageName = snapshot.packageName,
                timestampMs = snapshot.timestampMs,
                versionCode = snapshot.versionCode,
                nodes = snapshot.nodes.map {
                    mx.kompara.sync.api.FixtureNodeDto(
                        text = it.text,
                        viewId = it.viewId,
                        className = it.className,
                        bounds = mx.kompara.sync.api.FixtureBoundsDto(
                            left = it.bounds.left,
                            top = it.bounds.top,
                            right = it.bounds.right,
                            bottom = it.bounds.bottom,
                        ),
                        depth = it.depth,
                        index = it.index,
                    )
                },
            ),
        )
    }

    /** A 4xx is permanent (won't recover on retry); 5xx / transport errors are transient. */
    private fun Result<*>.isPermanentFailure(): Boolean {
        val ex = exceptionOrNull() ?: return false
        return ex is ApiException && ex.status in 400..499
    }

    private companion object {
        const val FIXTURE_BATCH = 20
    }
}
