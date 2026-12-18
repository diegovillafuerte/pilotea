package mx.kompara.data.service

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Borrar datos del teléfono" against every writer of what the reader saw (Codex final review, finding 1). A reading
 * carries the erase count it was observed under ([count], which the OCR pipeline reads through
 * [ReaderReadinessRepository.erasures]); its writers book it only through [write], under the lock [erase] holds while it
 * advances the count and empties the history. A reading that waited on a busy database across an erase is refused, and
 * one booked before the erase began is deleted by it: none is written after it, with its old session, time or values.
 */
@Singleton
class HistoryErasures @Inject constructor() {
    private val lock = Mutex()
    @Volatile private var count = 0L

    /** The erases of this process so far: what a reading observed now carries. */
    fun count(): Long = count

    /** Advance the count, then [delete] the history; no [write] runs meanwhile. */
    suspend fun <T> erase(delete: suspend () -> T): T = lock.withLock {
        count++
        delete()
    }

    /** [book] a reading observed under [observedUnder], with no erase meanwhile; [ErasedSince] if one came since. */
    suspend fun <T> write(observedUnder: Long, book: suspend () -> T): T = lock.withLock {
        if (observedUnder != count) throw ErasedSince()
        book()
    }
}

/** The history was erased after the reading was observed, so it is not written. A writer logs only this type. */
class ErasedSince : Exception()
