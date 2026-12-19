package mx.kompara.ui.stats

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import mx.kompara.data.settings.SettingsRepository
import java.io.IOException

/**
 * Settings with DataStore's failure shape (TD-V4-98): a good read, then a write that fails, after which every
 * collector's read fails until the file reads again. [reads] counts collections, [writes] the writes that landed.
 * Every collector sees the failure, the root's too: in the app the root then shows its start-up error over the screens,
 * which recover alone behind it (LectorViewModelTest's shared failure); a screen test alone shows only the screen.
 */
internal class FailingReads(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
    /** The file: its preferences, or the IOException a read of it throws. */
    private val file = MutableStateFlow<Any>(initial)
    private var writeFails = false
    var reads = 0
    var writes = 0
    override val data: Flow<Preferences> = flow {
        reads++
        file.collect { if (it is IOException) throw it else emit(it as Preferences) }
    }
    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
        if (writeFails) throw IOException("disk full")
        val current = file.value as? Preferences ?: throw file.value as IOException
        return transform(current).also { file.value = it; writes++ }
    }

    /** A write fails (a full phone), then the next read of the file fails too, for every collector. */
    suspend fun failWriteThenReads(settings: SettingsRepository) {
        writeFails = true
        check(runCatching { settings.setTelemetryEnabled(false) }.isFailure)
        file.value = IOException("unreadable")
    }

    /** The file reads again, holding [prefs]. */
    fun readsAgain(prefs: Preferences) { writeFails = false; file.value = prefs }
}
