package mx.kompara.capture.lifecycle

import android.database.sqlite.SQLiteFullException
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import mx.kompara.data.db.dao.CostProfileDao
import mx.kompara.data.db.dao.OfferDao
import mx.kompara.data.db.dao.ShiftDao
import mx.kompara.data.db.dao.TripDao
import mx.kompara.data.db.entity.OfferEntity
import mx.kompara.data.service.HistoryErasures
import mx.kompara.data.settings.CostProfileRepository
import mx.kompara.data.settings.SettingsRepository
import mx.kompara.metrics.NetProfitEngine
import mx.kompara.metrics.OfferRecorder
import mx.kompara.parsers.model.OfferCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A-05, B-05, D-01: one failed ledger write (a full disk) costs that one signal. The collector keeps
 * booking the signals after it, logs types only, never replays the failed one, and still ends on
 * cancellation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TripLedgerFailureTest {
    @get:Rule val folder = TemporaryFolder()
    private val uber = "com.ubercab.driver"

    /** The offer rows the ledger booked, by session; [failInserts] inserts throw first. */
    private class Ledger(var failInserts: Int = 0, val failWith: () -> Throwable = { SQLiteFullException("database or disk is full") }) {
        val booked = mutableListOf<OfferEntity>()
        var insertCalls = 0
        val offers: OfferDao = proxy { name, args ->
            when (name) {
                "insert" -> {
                    insertCalls++
                    if (failInserts > 0) { failInserts--; throw failWith() }
                    val row = (args!![0] as OfferEntity).copy(id = booked.size + 1L)
                    booked += row
                    row.id
                }
                "forSession" -> booked.firstOrNull { it.sessionId == args!![0] }
                "retireOlderPending", "attachShift", "touch" -> Unit
                else -> error("Unexpected OfferDao call: $name")
            }
        }
    }

    private fun tracker(ledger: Ledger, history: HistoryErasures = HistoryErasures(),
        shiftInsert: () -> Long = { 1L }): TripLifecycleTracker {
        val settings = SettingsRepository(PreferenceDataStoreFactory.create { folder.newFile("s.preferences_pb").also { it.delete() } })
        val costs: CostProfileDao = proxy { name, _ ->
            when (name) {
                "observe" -> flowOf(null)
                "observeVersions", "versions" -> if (name == "versions") emptyList<Any>() else flowOf(emptyList<Any>())
                "initializeVersion" -> Unit
                else -> error("Unexpected CostProfileDao call: $name")
            }
        }
        val shifts: ShiftDao = proxy { name, _ ->
            when (name) {
                "latestOpen" -> null
                "insert" -> shiftInsert()
                else -> error("Unexpected ShiftDao call: $name")
            }
        }
        // Every signal here opens a shift (latestOpen is null), which first ends any trip left open before it: none.
        val trips: TripDao = proxy { name, _ -> if (name == "endOpenBefore") false else error("Unexpected TripDao call: $name") }
        return TripLifecycleTracker(ledger.offers, trips, shifts,
            OfferRecorder(ledger.offers, CostProfileRepository(costs), settings, NetProfitEngine(), history), { },
            history = history)
    }

    private fun seen(session: String, at: Long, erasures: Long = 0L) = LifecycleSignal.OfferSeen(uber, at, OfferCard(
        platform = uber, fare = 100.0, pickupDistanceKm = 1.0, pickupEtaMin = 3.0, tripDistanceKm = 10.0, tripDurationMin = 20.0,
        paymentBasis = "DRIVER_PAYMENT", captureSource = "OCR", sessionId = session, sessionStartedAt = at), erasures)

    // Codex final review, finding 1: an OfferSeen already in the app's collector, waiting on a busy database, when the
    // driver confirms "Borrar datos del teléfono". The erase ends first; the offer was then booked with its old session
    // and first-seen time. It is dropped like a failed write, and the next offer is booked under the new count.
    @Test fun `an offer seen before the erase and handled after it is never booked`() = runBlocking {
        ShadowLog.clear()
        val ledger = Ledger()
        val history = HistoryErasures()
        val waiting = seen("erased", 1_000_000, erasures = history.count())
        history.erase { ledger.booked.clear() }
        tracker(ledger, history).collect(flowOf(waiting, seen("next", 1_060_000, erasures = history.count())))
        assertEquals(listOf("next"), ledger.booked.map { it.sessionId })
        assertEquals(listOf("trip-ledger dropped one OfferSeen after ErasedSince"),
            ShadowLog.getLogsForTag("KomparaCapture").map { it.msg })
    }

    /** The erase asked for while the offer's own write is under way waits for it, and then deletes it: no window. */
    @Test fun `an erase asked for during an offer's write deletes it and nothing of the offer follows`() = runBlocking {
        val ledger = Ledger()
        val history = HistoryErasures()
        val inside = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val tracker = tracker(ledger, history, shiftInsert = { inside.countDown(); busy.await(); 1L })
        val handling = async(Dispatchers.IO) { tracker.collect(flowOf(seen("erased", 1_000_000))) }
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        val erasing = async(Dispatchers.IO) { history.erase { ledger.booked.clear() } }
        assertNull("The erase waits for the write under way", withTimeoutOrNull(200) { erasing.await() })
        busy.countDown()
        handling.await(); erasing.await()
        assertEquals(emptyList<OfferEntity>(), ledger.booked)
    }

    @Test fun `one failed write costs that signal only and the ledger keeps booking`() = runBlocking {
        ShadowLog.clear()
        val ledger = Ledger(failInserts = 1)
        tracker(ledger).collect(flowOf(seen("first", 1_000_000), seen("second", 1_060_000), seen("third", 1_120_000)))
        assertEquals("The failed signal is lost, the later ones are booked", listOf("second", "third"),
            ledger.booked.map { it.sessionId })
        assertEquals("No replay: one attempt per signal", 3, ledger.insertCalls)
        val lines = ShadowLog.getLogsForTag("KomparaCapture").map { it.msg }
        assertEquals(listOf("trip-ledger dropped one OfferSeen after SQLiteFullException"), lines)
        assertFalse("Types only, never the exception's text", lines.any { "disk" in it })
    }

    @Test fun `cancellation still ends the collector`() = runBlocking {
        val ledger = Ledger(failInserts = 1, failWith = { CancellationException("the collector's scope ended") })
        try {
            tracker(ledger).collect(flowOf(seen("first", 1_000_000), seen("second", 1_060_000)))
            fail("Cancellation must propagate")
        } catch (expected: CancellationException) {
            assertTrue(ledger.booked.isEmpty())
            assertEquals("Nothing after the cancellation", 1, ledger.insertCalls)
        }
    }

    private companion object {
        inline fun <reified T> proxy(crossinline answer: (String, Array<out Any?>?) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
                // A suspend DAO call's last argument is its continuation; the answers ignore it.
                answer(method.name, args)
            } as T
    }
}
