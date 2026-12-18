package mx.kompara.sync.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The one place the session token and the anonymous device id are read and written (TD-009). [AuthRepository],
 * the bearer [mx.kompara.sync.api.TokenProvider] and the `X-Device-Id` [mx.kompara.sync.api.DeviceIdProvider]
 * all go through it.
 *
 * Both values live in the `kompara_auth` DataStore sealed by [cipher], stored as `ks1:` + Base64(the sealed
 * bytes). A value without that prefix is plaintext: what 0.3.1 and earlier wrote, or what a write stored while
 * the Keystore was unavailable. Both forms are read, and a plaintext value is sealed in place on its first read
 * (only if it has not changed meanwhile), so an upgrade keeps the session and the device id as they were.
 *
 * Failure rules, all enforced here:
 *  - **Cannot seal** (no Keystore, key generation refused): the value is stored as plaintext, as before
 *    TD-009, and the next write or read tries again. A session is never lost for this.
 *  - **Can never be opened** ([SecretLostException]: no key, another key, an altered value, not Base64): the
 *    token counts as absent, and it is removed with the cached profile, so the driver is signed out and can
 *    sign in again; [onSessionLost] drops what the session unlocked. The device id is replaced by a new one:
 *    the old one cannot be recovered, and without an id the install can neither sign in nor send
 *    device-authed calls. The server then sees a new anonymous install.
 *  - **Cannot be opened now** (any other cipher error): nothing is removed or replaced. The token counts as
 *    absent for that read only; the device-id read fails with an [IOException], which its callers already
 *    treat as a failed network call, rather than change the install's identity on a passing error.
 *  - A cipher error never escapes [tokenIn] or [token]: `sessionState` and every request read them.
 *
 * Without an account nothing here touches the Keystore: an absent token is never opened, and the device id is
 * read only for network calls (sign-in, referral, fixture reports).
 */
class AuthSecrets(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher = KeystoreSecretCipher(),
    private val log: (String) -> Unit = {},
    private val onSessionLost: suspend () -> Unit = {},
) {
    /** Last opened value per key (stored form → plaintext), so a read does not reach the Keystore every time. */
    private val opened = ConcurrentHashMap<String, Pair<String, String>>()

    /** The token held in [prefs]; null when there is none or it cannot be opened. Never writes, never throws. */
    internal fun tokenIn(prefs: Preferences): String? =
        (prefs[TOKEN]?.let { open(TOKEN, it) } as? Opened.Value)?.plain

    /** The current token. Seals a plaintext one; a lost one is removed with the session. */
    internal suspend fun token(): String? {
        val stored = dataStore.data.first()[TOKEN] ?: return null
        return when (val result = open(TOKEN, stored)) {
            is Opened.Value -> result.plain.also { if (!isSealed(stored)) reseal(TOKEN, stored, it) }
            Opened.Lost -> {
                forgetLostToken(stored)
                null
            }
            is Opened.Unavailable -> null
        }
    }

    /**
     * This install's device id, created on the first call ([DeviceId.created]). Seals a plaintext one and
     * replaces a lost one. Throws [IOException] when the stored id cannot be opened now; it is kept.
     */
    internal suspend fun deviceId(): DeviceId {
        val stored = dataStore.data.first()[DEVICE_ID]
        if (stored != null) {
            when (val result = open(DEVICE_ID, stored)) {
                is Opened.Value -> {
                    if (!isSealed(stored)) reseal(DEVICE_ID, stored, result.plain)
                    return DeviceId(result.plain, created = false)
                }
                is Opened.Unavailable -> throw IOException("The device id cannot be opened now", result.cause)
                Opened.Lost -> log("The device id can never be opened (key lost): a new one replaces it")
            }
        }
        val fresh = UUID.randomUUID().toString()
        val toStore = seal(DEVICE_ID, fresh)
        var other: String? = null
        dataStore.edit { prefs ->
            val current = prefs[DEVICE_ID]
            if (current == stored || current == null) prefs[DEVICE_ID] = toStore else other = current
        }
        // Another reader created or replaced it first: everyone keeps that one.
        val winner = other ?: return DeviceId(fresh, created = true)
        return when (val result = open(DEVICE_ID, winner)) {
            is Opened.Value -> DeviceId(result.plain, created = false)
            else -> throw IOException("The device id changed while it was being read")
        }
    }

    /** Stores a new session: the sealed token and the cached profile JSON, in one write. */
    internal suspend fun writeSession(token: String, driverJson: String) {
        val toStore = seal(TOKEN, token)
        dataStore.edit { prefs ->
            prefs[TOKEN] = toStore
            prefs[DRIVER_JSON] = driverJson
        }
    }

    /**
     * Removes the token and the cached profile if the token readable now is still [expected] (null: none), so
     * an older request cannot sign out a newer session. True when they were removed.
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
        if (removed) opened.remove(TOKEN.name)
        return removed
    }

    private fun open(key: Preferences.Key<String>, stored: String): Opened {
        if (!isSealed(stored)) return Opened.Value(stored)
        opened[key.name]?.let { (seen, plain) -> if (seen == stored) return Opened.Value(plain) }
        val sealed = try {
            Base64.getDecoder().decode(stored.substring(PREFIX.length))
        } catch (e: IllegalArgumentException) {
            return Opened.Lost
        }
        return try {
            val plain = String(cipher.open(sealed), Charsets.UTF_8)
            opened[key.name] = stored to plain
            Opened.Value(plain)
        } catch (e: SecretLostException) {
            Opened.Lost
        } catch (e: Exception) {
            log("${key.name} cannot be opened now (${e.javaClass.simpleName})")
            Opened.Unavailable(e)
        }
    }

    /** [plain] sealed, or [plain] itself when the cipher cannot seal now. */
    private fun seal(key: Preferences.Key<String>, plain: String): String = trySeal(key, plain) ?: plain

    private fun trySeal(key: Preferences.Key<String>, plain: String): String? = try {
        val stored = PREFIX + Base64.getEncoder().encodeToString(cipher.seal(plain.toByteArray(Charsets.UTF_8)))
        opened[key.name] = stored to plain
        stored
    } catch (e: Exception) {
        log("${key.name} kept without encryption: the Keystore cannot seal now (${e.javaClass.simpleName})")
        null
    }

    /** Seals a plaintext value in place, unless it changed since it was read. Best effort: the read stands. */
    private suspend fun reseal(key: Preferences.Key<String>, stored: String, plain: String) {
        val sealed = trySeal(key, plain) ?: return
        try {
            dataStore.edit { prefs -> if (prefs[key] == stored) prefs[key] = sealed }
        } catch (e: IOException) {
            log("${key.name} could not be stored sealed (${e.javaClass.simpleName})")
        }
    }

    private suspend fun forgetLostToken(stored: String) {
        log("The session token can never be opened (key lost): signed out")
        try {
            var removed = false
            dataStore.edit { prefs ->
                if (prefs[TOKEN] == stored) {
                    prefs.remove(TOKEN)
                    prefs.remove(DRIVER_JSON)
                    removed = true
                }
            }
            if (removed) onSessionLost()
        } catch (e: IOException) {
            log("The lost session could not be removed (${e.javaClass.simpleName})")
        }
    }

    private fun isSealed(stored: String) = stored.startsWith(PREFIX)

    private sealed interface Opened {
        data class Value(val plain: String) : Opened
        data object Lost : Opened
        data class Unavailable(val cause: Exception) : Opened
    }

    internal data class DeviceId(val value: String, val created: Boolean)

    internal companion object {
        /** Version 1: [KeystoreSecretCipher]'s AES-256-GCM. A colon never occurs in a token or a UUID. */
        const val PREFIX = "ks1:"
        val TOKEN = stringPreferencesKey("session_token")
        val DEVICE_ID = stringPreferencesKey("anonymous_device_id")
        val DRIVER_JSON = stringPreferencesKey("driver_profile_json")
    }
}
