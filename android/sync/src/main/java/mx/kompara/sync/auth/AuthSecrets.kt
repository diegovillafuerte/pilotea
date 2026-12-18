package mx.kompara.sync.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * The one place the session token is read and written (TD-009): [AuthRepository], the bearer
 * [mx.kompara.sync.api.TokenProvider] and the 401 [mx.kompara.sync.api.SessionInvalidator] all go through it.
 *
 * The token lives in the `kompara_auth` DataStore sealed by [cipher], stored as `ks1:` + Base64(the sealed bytes).
 * A value without that prefix is plaintext: what 0.3.1 wrote, or what a write stored while the Keystore could not
 * seal. Both are read; a plaintext token is sealed in place on its first suspend read (the start-up bearer
 * request), only if it has not changed meanwhile. The device id and the cached profile are not secrets here: they
 * stay plaintext, read and written by their owners exactly as in 0.3.1.
 *
 * Two rules, both enforced here:
 *  - **A cipher failure never destroys anything.** A token that cannot be opened, for any reason (no key under the
 *    alias, another key, an altered value, any Keystore error), reads as absent for that read; the stored bytes
 *    stay until a new session is written or logout, account deletion or a real 401 clears them. No cipher error
 *    leaves [tokenIn] or [token], which `sessionState` and every request read.
 *  - **A seal that fails keeps plaintext**, as before TD-009, and the next write or read tries again.
 *
 * Cipher work runs on [io], never on the caller's thread; concurrent first reads of one sealed value share one
 * decryption. Each successful decryption moves [opened], so a session flow that read "cannot read it now" re-emits
 * once any reader opens the token. Without an account nothing here reaches the Keystore.
 */
class AuthSecrets(
    private val dataStore: DataStore<Preferences>,
    private val io: CoroutineDispatcher,
    private val cipher: SecretCipher = KeystoreSecretCipher(),
    private val log: (String) -> Unit = {},
) {
    private val decryptions = CoroutineScope(SupervisorJob() + io)
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /** The last token opened or sealed (stored form → plaintext), so a read does not reach the Keystore every time. */
    @Volatile private var known: Pair<String, String>? = null

    private val openings = MutableStateFlow(0)

    /** Moves on every successful decryption: combine a session flow with it so it re-reads the store. */
    internal val opened: StateFlow<Int> = openings.asStateFlow()

    /** The token held in [prefs]; null when there is none or it cannot be read now. Never writes. */
    internal suspend fun tokenIn(prefs: Preferences): String? = prefs[TOKEN]?.let { open(it) }

    /** The current token, or null. Seals a plaintext one in place. */
    internal suspend fun token(): String? {
        val stored = dataStore.data.first()[TOKEN] ?: return null
        val plain = open(stored) ?: return null
        if (!isSealed(stored)) reseal(stored, plain)
        return plain
    }

    /** Stores a new session: the sealed token and the cached profile JSON, in one write. */
    internal suspend fun writeSession(token: String, driverJson: String) {
        val toStore = withContext(io) { trySeal(token) } ?: token
        dataStore.edit { prefs ->
            prefs[TOKEN] = toStore
            prefs[DRIVER_JSON] = driverJson
        }
    }

    /**
     * Removes the token and the cached profile, in one edit, only if the stored token (plaintext or sealed) reads
     * as [expected]; null means "no readable token". So a stale 401 or an older logout cannot end a newer session,
     * and a token that cannot be read is never matched to a real one. True when they were removed.
     */
    internal suspend fun clearSession(expected: String?): Boolean {
        var removed = false
        dataStore.edit { prefs ->
            if (tokenIn(prefs) == expected) {
                prefs.remove(TOKEN)
                prefs.remove(DRIVER_JSON)
                removed = true
            }
        }
        if (removed) known = null
        return removed
    }

    private suspend fun open(stored: String): String? {
        if (!isSealed(stored)) return stored
        known?.let { (seen, plain) -> if (seen == stored) return plain }
        val started = decryptions.async(start = CoroutineStart.LAZY) { decrypt(stored) }
        val decryption = inFlight.putIfAbsent(stored, started)?.also { started.cancel() } ?: started.also { it.start() }
        return try {
            decryption.await()
        } finally {
            inFlight.remove(stored, decryption)
        }
    }

    /** Runs on [io]. Null when the token cannot be read now; the stored value is left as it is. */
    private fun decrypt(stored: String): String? = try {
        val plain = String(cipher.open(Base64.getDecoder().decode(stored.substring(PREFIX.length))), Charsets.UTF_8)
        known = stored to plain
        openings.update { it + 1 }
        plain
    } catch (e: Exception) {
        log("The session token cannot be read now (${e.javaClass.simpleName}); it is kept")
        null
    }

    /** Runs on [io]. The sealed form of [plain], or null when the cipher cannot seal now. */
    private fun trySeal(plain: String): String? = try {
        val stored = PREFIX + Base64.getEncoder().encodeToString(cipher.seal(plain.toByteArray(Charsets.UTF_8)))
        known = stored to plain
        stored
    } catch (e: Exception) {
        log("The session token is kept without encryption: the Keystore cannot seal now (${e.javaClass.simpleName})")
        null
    }

    /** Seals a plaintext token in place, unless it changed since it was read. Best effort: the read stands. */
    private suspend fun reseal(stored: String, plain: String) {
        val sealed = withContext(io) { trySeal(plain) } ?: return
        try {
            dataStore.edit { prefs -> if (prefs[TOKEN] == stored) prefs[TOKEN] = sealed }
        } catch (e: IOException) {
            log("The session token could not be stored sealed (${e.javaClass.simpleName})")
        }
    }

    private fun isSealed(stored: String) = stored.startsWith(PREFIX)

    internal companion object {
        /** Version 1: [KeystoreSecretCipher]'s AES-256-GCM. A colon never occurs in a token. */
        const val PREFIX = "ks1:"
        val TOKEN = stringPreferencesKey("session_token")
        val DRIVER_JSON = stringPreferencesKey("driver_profile_json")
    }
}
