package mx.kompara.data.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * What a failed read of the settings file does, as DataStoreModule builds the store (no corruption handler): it throws
 * an IOException to the reader and writes nothing. The app's start-up screen handles it (RootViewModel).
 */
class SettingsReadFailureTest {
    @get:Rule val folder = TemporaryFolder()
    private val scopes = mutableListOf<CoroutineScope>()
    @After fun cleanup() = scopes.forEach { it.cancel() }

    private fun repository(file: File) = SettingsRepository(PreferenceDataStoreFactory.create(
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob()).also { scopes += it }, produceFile = { file }))

    private fun readFailure(repository: SettingsRepository): Throwable =
        runBlocking { try { repository.settings.first(); fail("the read succeeded"); error("") } catch (e: Throwable) { e } }

    @Test fun `a corrupt file throws a CorruptionException, an IOException, and is left as it was`() {
        val file = folder.newFile("kompara_settings.preferences_pb").apply { writeBytes(byteArrayOf(0x0a, 0x7f, 0x01, 0x02)) }
        val error = readFailure(repository(file))
        assertTrue("$error", error is CorruptionException && error is IOException)
        assertArrayEquals(byteArrayOf(0x0a, 0x7f, 0x01, 0x02), file.readBytes())
    }

    @Test fun `an unreadable file throws an IOException`() {
        val error = readFailure(repository(folder.newFolder("kompara_settings.preferences_pb")))
        assertTrue("$error", error is IOException)
    }

    /** The start-up screen's "Reintentar" depends on this: a new read after a failed one opens the file again. */
    @Test fun `a read after a failed one reads the file again`() = runBlocking {
        val saved = File(folder.root, "saved.preferences_pb")
        repository(saved).setOnboardingCompleted(true)
        val file = folder.newFolder("kompara_settings.preferences_pb")
        val repository = repository(file)
        assertTrue(readFailure(repository) is IOException)
        check(file.delete()); saved.copyTo(file)
        assertEquals(true, repository.settings.first().onboardingCompleted)
    }

    /**
     * After a good read, a later reader is served from memory, not the file, but only until a write fails while writing
     * its temporary file (next test). So a screen behind the root can still meet a failed read after such a write
     * (TD-V4-98).
     */
    @Test fun `after a good read, later readers are served from memory until writing a temporary file fails`() = runBlocking {
        val file = File(folder.root, "kompara_settings.preferences_pb")
        val repository = repository(file)
        repository.setOnboardingCompleted(true)
        assertEquals(true, repository.settings.first().onboardingCompleted)
        file.writeBytes(byteArrayOf(0x0a, 0x7f, 0x01, 0x02))
        assertEquals(true, repository.settings.first().onboardingCompleted)
    }

    /**
     * Codex, from DataStore 1.2.1: a write bumps the store's version, then writes a temporary file. A failure while
     * writing that file (a full phone; here a folder that takes no new file) leaves the cache invalid, so the next read
     * goes to the file. This covers only that step: the new value reaches the cache before the temporary file replaces
     * the real one, and a failure of that replacement is not pinned here (TD-V4-98).
     */
    @Test fun `after a good read and a failure writing the temporary file, the next read goes to the file`() = runBlocking {
        val dir = folder.newFolder("datastore")
        val file = File(dir, "kompara_settings.preferences_pb")
        val repository = repository(file)
        repository.setOnboardingCompleted(true)
        assertEquals(true, repository.settings.first().onboardingCompleted)
        check(dir.setWritable(false))
        try {
            val write = runCatching { repository.setTelemetryEnabled(false) }.exceptionOrNull()
            assertTrue("$write", write is IOException)
        } finally { check(dir.setWritable(true)) }
        file.writeBytes(byteArrayOf(0x0a, 0x7f, 0x01, 0x02))
        assertTrue(readFailure(repository) is CorruptionException)
    }
}
