package mx.kompara.capture.lifecycle

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import mx.kompara.data.db.dao.OfferDao
import mx.kompara.data.db.dao.ShiftDao
import mx.kompara.data.db.dao.TripDao
import mx.kompara.data.db.entity.*
import mx.kompara.data.service.HistoryErasures
import mx.kompara.metrics.OfferRecorder
import mx.kompara.metrics.TripOffer
import javax.inject.Inject
import javax.inject.Singleton

/** Folds observed host evidence into durable lifecycle states. Advertised minutes never end a trip. */
@Singleton
class TripLifecycleTracker @Inject constructor(
    private val offerDao: OfferDao,
    private val tripDao: TripDao,
    private val shiftDao: ShiftDao,
    private val recorder: OfferRecorder,
    private val rollupTrigger: RollupTrigger,
    private val heuristics: TripStateHeuristics = TripStateHeuristics.DEFAULT,
    private val history: HistoryErasures = HistoryErasures(),
) {
    private val mutex = Mutex()
    /** The shift whose earlier trips this process has retired (see [ensureShift]). */
    private var reconciledShiftId: Long? = null

    /**
     * A failed write (a full disk) costs its own signal, never the ledger: later signals are still booked. The failed
     * signal is not replayed, because [handle] is several writes, not one transaction, and a replay could book its
     * first half twice. Types only in the log: an exception's text can carry offer content.
     */
    suspend fun collect(signals: Flow<LifecycleSignal>) {
        signals.collect { signal ->
            try {
                handle(signal)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // The cause first: a refused offer row arrives as the recorder's UnsavedJudgement.
                Log.e("KomparaCapture", "trip-ledger dropped one ${signal.javaClass.simpleName} after " +
                    (error.cause ?: error).javaClass.simpleName)
            }
        }
    }

    /**
     * Codex final review, finding 1: a signal observed before "Borrar datos del teléfono" may wait here, or on a busy
     * database, until the erase is done. Its writes run under [history] for the erase count it was observed under, so
     * an erase since refuses them ([mx.kompara.data.service.ErasedSince], dropped as a failed write) and none lands
     * after it. The recorder books an offer under its own lock and gates that write itself, so [history] is never held
     * while the recorder's lock is awaited (the order is the recorder's lock, then [history]).
     */
    suspend fun handle(signal: LifecycleSignal) = mutex.withLock {
        if (signal is LifecycleSignal.OfferSeen) seen(signal) else history.write(signal.erasures) { observe(signal) }
    }

    private suspend fun seen(signal: LifecycleSignal.OfferSeen) {
        val platform = PackagePlatform.of(signal.packageName).name
        val now = signal.timestampMs
        val card = signal.card
        val session = card.sessionId ?: "${signal.packageName}:$now"
        val shiftId: Long? = history.write(signal.erasures) {
            ensureShift(now).id.also { offerDao.retireOlderPending(platform, card.sessionStartedAt ?: now, now) }
        }
        val row = recorder.record(session, card.sessionStartedAt ?: now,
            TripOffer(platform.lowercase(), card.fare, card.pickupDistanceKm, card.pickupEtaMin,
                card.tripDistanceKm, card.tripDurationMin, card.paymentBasis), card.captureSource, card.surge, observedAt = now,
            erasures = signal.erasures)
        history.write(signal.erasures) {
            offerDao.attachShift(row.id, shiftId)
            offerDao.touch(row.id, now)
        }
    }

    private suspend fun observe(signal: LifecycleSignal) {
        val platform = PackagePlatform.of(signal.packageName).name
        val now = signal.timestampMs
        val shift = ensureShift(now)
        val shiftId: Long? = shift.id
        when (signal) {
            is LifecycleSignal.OfferSeen -> Unit // [seen] books it
            is LifecycleSignal.TripStateEntered -> {
                val open = tripDao.latestOpen(platform)
                val pending = offerDao.latestPending(platform)
                val candidate = pending?.takeIf { now - it.lastSeenAt in 0..heuristics.acceptWindowMs }
                // A-04: an offer first seen after the open trip began, then a trip screen, is another
                // acceptance (the open trip's end went unseen). Any other trip screen is the open trip still going.
                val fresh = candidate?.takeIf { open == null || it.seenAt > open.startedAt && now >= open.lastObservedAt }
                // A trip screen already up before the card comes back the same way whether the card was taken,
                // declined or let go; so may an open trip's screen when none was seen before the card (the reader
                // had just started). The card is then not known taken: it links nothing and the open trip goes on.
                // A screen read before this shift began says nothing of the card (Codex 3, finding 1): the shift's
                // start retired every trip open then, so the card is judged as after a restart.
                val screenBefore = signal.tripScreenBeforeOffer?.takeIf { signal.tripScreenReadAt?.let { it >= shift.startedAt } != false }
                val unconfirmed = fresh?.takeIf { screenBefore ?: (open != null) }
                if (open != null && (fresh == null || unconfirmed != null)) {
                    unconfirmed?.let { offerDao.resolvePending(it.id, OfferOutcome.UNKNOWN.name, now) }
                    if (now >= open.lastObservedAt) tripDao.update(open.copy(lastObservedAt = now,
                        lifecycle = if (open.offerId == null) TripLifecycle.UNKNOWN.name
                            else if (signal.inProgress) TripLifecycle.IN_PROGRESS.name else open.lifecycle))
                } else {
                    if (pending != null && candidate == null && now >= pending.lastSeenAt) {
                        offerDao.resolvePending(pending.id, OfferOutcome.UNKNOWN.name, now,
                            lastSeenAtMost = now - heuristics.acceptWindowMs - 1)
                    }
                    // A-02: the card that left was of unresolved identity (maybe the next offer's first
                    // frame): which card was taken is unknown. Link none; the held offer is not known taken.
                    val linked = fresh?.takeUnless { signal.offerIdentityUnresolved || unconfirmed != null }
                    if (fresh != null && linked == null) offerDao.resolvePending(fresh.id, OfferOutcome.UNKNOWN.name, now)
                    val trip = TripEntity(offerId = linked?.id, shiftId = shiftId ?: linked?.shiftId,
                        startedAt = now, platform = platform, grossMxn = linked?.fareMxn,
                        distanceKm = linked?.distanceKm, durationMin = linked?.durationMin,
                        lifecycle = if (linked == null) TripLifecycle.UNKNOWN.name
                            else if (signal.inProgress) TripLifecycle.IN_PROGRESS.name else TripLifecycle.ACCEPTED_ESTIMATE.name,
                        paymentBasis = linked?.paymentBasis ?: "UNCONFIRMED")
                    // The open trip's end was not seen: it keeps no end time and takes nothing more.
                    if (open != null) tripDao.acceptSuperseding(open, trip) else tripDao.accept(trip)
                    rollupTrigger.requestRollup()
                }
            }
            is LifecycleSignal.IdleStateEntered -> {
                resolvePending(platform, now, OfferOutcome.NOT_TAKEN, shiftId)
                val open = tripDao.latestOpen(platform)
                if (open != null && now >= open.lastObservedAt) {
                    val noise = now - open.startedAt < heuristics.minTripDurationMs
                    tripDao.update(open.copy(endedAt = now, lastObservedAt = now,
                        lifecycle = if (noise || open.offerId == null) TripLifecycle.UNKNOWN.name else TripLifecycle.FINISHED.name))
                    if (noise) open.offerId?.let { tripDao.resolveOffer(it, OfferOutcome.UNKNOWN.name, false, now) }
                    rollupTrigger.requestRollup()
                }
            }
            is LifecycleSignal.TripCancelled -> {
                val open = tripDao.latestOpen(platform)
                if (open != null && tripDao.cancel(open.id, now, "OBSERVED_HOST")) rollupTrigger.requestRollup()
                resolvePending(platform, now, OfferOutcome.UNKNOWN, shiftId)
            }
            is LifecycleSignal.ShiftHeartbeat -> Unit // the shift, touched above, is all it moves
            is LifecycleSignal.ObservationLost -> {
                // Losing visibility is not evidence that a taken trip ended or was cancelled.
                // Retain a pending candidate until a subsequent observed state resolves it.
            }
        }
    }

    suspend fun cancelTrip(tripId: Long, at: Long): Boolean = mutex.withLock {
        tripDao.cancel(tripId, at).also { if (it) rollupTrigger.requestRollup() }
    }

    /**
     * An offer still pending from an earlier shift is not judged by this shift's screens: nothing was read in the gap, so
     * it is unknown whether it was taken. 0.2.x and 0.3.0 called such an offer not taken from the next shift's first idle
     * screen, up to days later.
     */
    private suspend fun resolvePending(platform: String, now: Long, outcome: OfferOutcome, shiftId: Long?) {
        val pending = offerDao.latestPending(platform) ?: return
        offerDao.resolvePending(pending.id, (if (pending.shiftId == shiftId) outcome else OfferOutcome.UNKNOWN).name, now)
    }

    /**
     * An open trip only takes what plausibly continues it: signals of its own shift. Nothing was observed for the
     * shift's inactivity gap, so a trip still open then ended unseen (Codex reader 2, blocker 1): a later shift's
     * acceptance, trip screen, end or cancellation is never its own. The cost: a trip that really runs on through the
     * whole gap with the reader seeing nothing at all keeps its money but no end time. One reconciliation, the first time
     * this process meets a shift, whoever began it: an older build began shifts and left other apps' trips open
     * (Codex 3, finding 2). After it, every open trip is this shift's.
     */
    private suspend fun ensureShift(now: Long): ShiftEntity {
        val shift = currentShift(now)
        if (shift.id != reconciledShiftId) {
            if (tripDao.endOpenBefore(shift.id, shift.startedAt)) rollupTrigger.requestRollup()
            reconciledShiftId = shift.id
        }
        return shift
    }

    private suspend fun currentShift(now: Long): ShiftEntity {
        val open = shiftDao.latestOpen() ?: return startShift(now)
        if (now < open.lastEventAt) return open
        if (now - open.lastEventAt >= ShiftEntity.INACTIVITY_GAP_MS) {
            shiftDao.update(open.copy(endedAt = open.lastEventAt))
            return startShift(now)
        }
        return open.copy(lastEventAt = now).also { shiftDao.update(it) }
    }

    private suspend fun startShift(now: Long): ShiftEntity =
        ShiftEntity(startedAt = now, lastEventAt = now).let { it.copy(id = shiftDao.insert(it)) }
}

fun interface RollupTrigger { fun requestRollup() }
