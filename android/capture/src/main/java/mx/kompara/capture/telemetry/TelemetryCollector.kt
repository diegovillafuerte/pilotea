package mx.kompara.capture.telemetry

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import mx.kompara.capture.HostVersionCodes
import mx.kompara.capture.OfferEvent
import mx.kompara.data.db.dao.TelemetryCounterDao
import mx.kompara.data.db.entity.TelemetryCounterEntity
import mx.kompara.data.service.HistoryErasures
import mx.kompara.parsers.snapshot.ParserSnapshot
import mx.kompara.parsers.spec.SpecRegistry
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Privacy-safe parse-health telemetry collector (B-034).
 *
 * Observes the existing [OfferEvent] stream (without modifying the pipeline that
 * produces it) and folds each outcome into per-`(hostPackage, hostVersionCode,
 * specVersion, variant, dayUtc)` counters in Room via [TelemetryCounterDao]. The
 * point is to learn that Uber/DiDi shipped a UI change our spec can't read —
 * surfaced as a failure-rate spike for a host version — BEFORE drivers complain.
 *
 * **No screen content ever enters telemetry, by construction.** This class only
 * ever passes to the DAO: host identifiers (package + version code resolved from
 * the OS), a spec revision (an int), a UTC day string, a spec-defined variant
 * tag, and integer deltas. It NEVER reads [OfferEvent.Parsed.card]'s extracted
 * fields or `raw` map. The counter entity has no column that can hold text, so
 * even a future careless edit can't leak a fare or a passenger name.
 *
 * Outcome → counter mapping:
 *  - [OfferEvent.Parsed]                  → attempt + success, variant = card.variant ?: _total
 *  - [OfferEvent.NoCard] NOT_AN_OFFER     → attempt + failure (a spec matched but couldn't read it —
 *                                            the breakage signal)
 *  - [OfferEvent.NoCard] NO_SPEC          → ignored (no spec targets this screen; not a breakage)
 *  - [OfferEvent.Unreadable]              → attempt + failure (WP-AD: a card on screen that could not be read;
 *                                            the node-path stream collected here never carries it today)
 *
 * Every supported host is read by OCR, so its outcomes arrive separately as [OcrReadOutcome]s ([collectOcr]), once
 * per offer: READ → attempt + success (variant and total), FAILED / UNREAD → attempt + failure (total).
 */
@Singleton
class TelemetryCollector @Inject constructor(
    private val dao: TelemetryCounterDao,
    private val registry: SpecRegistry,
    private val versionCodes: HostVersionCodes,
    private val clock: Clock = Clock.systemUTC(),
    private val history: HistoryErasures = HistoryErasures(),
) {

    /** Collect the whole [events] flow forever, recording each outcome. Started from an initializer. */
    suspend fun collect(events: Flow<OfferEvent>) {
        events.collect { event -> isolated(event.javaClass.simpleName) { record(event) } }
    }

    /** A-12/B-12: the OCR reader's per-offer outcomes, the reader every supported host runs on. */
    suspend fun collectOcr(outcomes: Flow<OcrReadOutcome>) {
        outcomes.collect { outcome -> isolated(outcome.kind.name) { record(outcome) } }
    }

    /** A failed counter write (a full disk) costs that one outcome, never the collector. Types only in the log. */
    private suspend fun isolated(what: String, write: suspend () -> Unit) {
        try {
            write()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            Log.e("KomparaCapture", "parse-telemetry dropped one $what after ${error.javaClass.simpleName}")
        }
    }

    /**
     * READ is a success against its variant and the total; FAILED and UNREAD are failed reads on the total. The counts
     * are phone history: an outcome counted before "Borrar datos del teléfono" is not added after it (Codex final
     * review, finding 1; [mx.kompara.data.service.ErasedSince]).
     */
    suspend fun record(outcome: OcrReadOutcome) {
        val packageName = outcome.packageName
        val versionCode = versionCodes.versionCodeOf(packageName) ?: UNKNOWN_VERSION
        val specVersion = specVersionFor(packageName, versionCode)
        val day = dayUtc()
        history.write<Unit>(outcome.erasures) {
            when (outcome.kind) {
                OcrReadOutcome.Kind.READ -> {
                    val variant = outcome.variant ?: TelemetryCounterEntity.TOTAL
                    dao.increment(hostPackage = packageName, hostVersionCode = versionCode, specVersion = specVersion,
                        variant = variant, dayUtc = day, attempts = 1, successes = 1)
                    if (variant != TelemetryCounterEntity.TOTAL) dao.increment(hostPackage = packageName,
                        hostVersionCode = versionCode, specVersion = specVersion, variant = TelemetryCounterEntity.TOTAL,
                        dayUtc = day, attempts = 1, successes = 1)
                }
                OcrReadOutcome.Kind.FAILED, OcrReadOutcome.Kind.UNREAD -> dao.increment(hostPackage = packageName,
                    hostVersionCode = versionCode, specVersion = specVersion, variant = TelemetryCounterEntity.TOTAL,
                    dayUtc = day, attempts = 1, failures = 1)
            }
        }
    }

    /** Fold a single [event] into the counters. Pure side effect on the DAO; never throws upward. */
    suspend fun record(event: OfferEvent) {
        val packageName = event.packageName
        val versionCode = versionCodes.versionCodeOf(packageName) ?: UNKNOWN_VERSION
        val day = dayUtc()

        when (event) {
            is OfferEvent.Parsed -> {
                val specVersion = specVersionFor(packageName, versionCode)
                val variant = event.card.variant ?: TelemetryCounterEntity.TOTAL
                // One success against the recognized variant…
                dao.increment(
                    hostPackage = packageName,
                    hostVersionCode = versionCode,
                    specVersion = specVersion,
                    variant = variant,
                    dayUtc = day,
                    attempts = 1,
                    successes = 1,
                )
                // …and one against the package-level aggregate (when the variant differs from it),
                // so the host/version totals the alerting reads are complete regardless of variant.
                if (variant != TelemetryCounterEntity.TOTAL) {
                    dao.increment(
                        hostPackage = packageName,
                        hostVersionCode = versionCode,
                        specVersion = specVersion,
                        variant = TelemetryCounterEntity.TOTAL,
                        dayUtc = day,
                        attempts = 1,
                        successes = 1,
                    )
                }
            }

            is OfferEvent.NoCard -> when (event.reason) {
                OfferEvent.Reason.NOT_AN_OFFER -> {
                    val specVersion = specVersionFor(packageName, versionCode)
                    dao.increment(
                        hostPackage = packageName,
                        hostVersionCode = versionCode,
                        specVersion = specVersion,
                        variant = TelemetryCounterEntity.TOTAL,
                        dayUtc = day,
                        attempts = 1,
                        failures = 1,
                    )
                }
                // No spec targets this screen → not a parser breakage, don't pollute the rates.
                OfferEvent.Reason.NO_SPEC, OfferEvent.Reason.CONFIRMED_ABSENCE,
                    OfferEvent.Reason.NOT_VISIBLE, OfferEvent.Reason.SIGNATURE_ABSENT -> Unit
            }

            // Remotely kill-switched platform (B-033): intentionally disabled, NOT a parser
            // breakage. Recording it as a failure would pollute the alert rates (and could even
            // self-trigger an alert on a platform we deliberately turned off), so don't count it.
            is OfferEvent.SpecDisabled, is OfferEvent.LayoutUncertain -> Unit

            // WP-AD: an offer card on screen that could not be read (the OCR reader's unread notice) is the
            // same breakage signal as NOT_AN_OFFER: a failed read, never a success. Its card carries no variant.
            is OfferEvent.Unreadable -> dao.increment(
                hostPackage = packageName,
                hostVersionCode = versionCode,
                specVersion = specVersionFor(packageName, versionCode),
                variant = TelemetryCounterEntity.TOTAL,
                dayUtc = day,
                attempts = 1,
                failures = 1,
            )
        }
    }

    /**
     * The active spec revision for this host+version, or 0 when none. Resolved via the registry
     * using a minimal snapshot (the registry only reads package + versionCode), so the collector
     * never has to touch the pipeline's internal spec selection.
     */
    private fun specVersionFor(packageName: String, versionCode: Long): Int {
        val probe = ParserSnapshot(packageName = packageName, timestampMs = 0L, versionCode = versionCode)
        return registry.specFor(probe)?.specVersion ?: NO_SPEC_VERSION
    }

    private fun dayUtc(): String =
        DAY_FORMAT.format(clock.instant().atZone(ZoneOffset.UTC).toLocalDate())

    private companion object {
        const val UNKNOWN_VERSION = 0L
        const val NO_SPEC_VERSION = 0
        val DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    }
}
