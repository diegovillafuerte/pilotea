package mx.kompara.sync.auth

import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/**
 * TD-009 on a real Android Keystore: [KeystoreSecretCipher] seals and opens, keeps each alias's values to its own
 * key, and fails cleanly on altered values and missing keys; [AuthSecrets] over it never deletes a token it cannot
 * open, and upgrades the plaintext store by sealing the token only. Each test uses its own aliases and deletes them.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreSecretCipherTest {

    private val aliasA = "kompara_test_a_${UUID.randomUUID()}"
    private val aliasB = "kompara_test_b_${UUID.randomUUID()}"
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var store: DataStore<Preferences>

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(context.cacheDir, "keystore-test-${UUID.randomUUID()}").apply { mkdirs() }
        file = File(dir, "kompara_auth.preferences_pb")
        store = PreferenceDataStoreFactory.create(produceFile = { file })
    }

    @After
    fun tearDown() {
        keyStore.deleteEntry(aliasA)
        keyStore.deleteEntry(aliasB)
        dir.deleteRecursively()
    }

    private fun secrets(alias: String) = AuthSecrets(store, Dispatchers.IO, KeystoreSecretCipher(alias))

    private suspend fun raw(name: String): String? = store.data.first()[stringPreferencesKey(name)]

    @Test
    fun roundTripWithAFreshIvPerSeal() {
        val cipher = KeystoreSecretCipher(aliasA)
        val plain = TOKEN.toByteArray()

        val first = cipher.seal(plain)
        val second = cipher.seal(plain)

        assertArrayEquals(plain, cipher.open(first))
        assertArrayEquals(plain, cipher.open(second))
        assertEquals(12 + plain.size + 16, first.size)
        assertFalse(first.copyOfRange(0, 12).contentEquals(second.copyOfRange(0, 12)))
        // A new instance (a new process) opens it with the stored key.
        assertArrayEquals(plain, KeystoreSecretCipher(aliasA).open(first))
    }

    @Test
    fun theKeyIsAes256GcmNotExportableAndNeedsNoUserAuthentication() {
        KeystoreSecretCipher(aliasA).seal(byteArrayOf(1))
        val key = keyStore.getKey(aliasA, null) as SecretKey

        assertNull("no key material leaves the Keystore", key.encoded)
        val info = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            .getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertEquals(256, info.keySize)
        assertFalse(info.isUserAuthenticationRequired)
        assertArrayEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM), info.blockModes)
        assertEquals(KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT, info.purposes)
        val level = if (Build.VERSION.SDK_INT >= 31) "securityLevel=${info.securityLevel}" else "insideSecureHardware"
        Log.i("KeystoreSecretCipherTest", "Key on API ${Build.VERSION.SDK_INT}: $level")
    }

    @Test
    fun aCallerCannotChooseTheIv() {
        KeystoreSecretCipher(aliasA).seal(byteArrayOf(1))
        val key = keyStore.getKey(aliasA, null) as SecretKey

        try {
            Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12)))
            fail("randomized encryption must refuse a caller-chosen IV")
        } catch (expected: InvalidAlgorithmParameterException) {
        }
    }

    @Test
    fun aSecondAliasDoesNotOpenTheFirstsValue() {
        val sealed = KeystoreSecretCipher(aliasA).seal(TOKEN.toByteArray())
        val other = KeystoreSecretCipher(aliasB).also { it.seal(byteArrayOf(0)) }

        assertFails { other.open(sealed) }
    }

    @Test
    fun anAlteredValueFailsCleanlyAndIsKept() = runBlocking {
        val cipher = KeystoreSecretCipher(aliasA)
        val sealed = cipher.seal(TOKEN.toByteArray())

        for (index in listOf(0, 12, sealed.size - 1)) { // the IV, the ciphertext, the tag
            val altered = sealed.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertFails { cipher.open(altered) }
        }
        assertFails { cipher.open(sealed.copyOf(20)) }
        assertArrayEquals(TOKEN.toByteArray(), cipher.open(sealed))

        // Stored altered, it reads as absent and stays until a new session replaces it.
        secrets(aliasA).writeSession(TOKEN, DRIVER)
        val stored = raw("session_token")!!
        val altered = stored.dropLast(4) + if (stored.endsWith("AAAA")) "BBBB" else "AAAA"
        store.edit { it[stringPreferencesKey("session_token")] = altered }
        assertNull(secrets(aliasA).token())
        assertEquals(altered, raw("session_token"))
    }

    @Test
    fun aMissingAliasLookupKeepsTheSessionAndTheNextHealthyReadOpensIt() = runBlocking {
        store.edit { it[stringPreferencesKey("anonymous_device_id")] = DEVICE_ID }
        secrets(aliasA).writeSession(TOKEN, DRIVER)
        val stored = raw("session_token")

        // The alias lookup finds no key, as a restarting Keystore answers on Android 11 and older.
        assertNull(secrets(aliasB).token())
        assertEquals(stored, raw("session_token"))
        assertEquals(DRIVER, raw("driver_profile_json"))
        assertEquals(DEVICE_ID, raw("anonymous_device_id"))
        assertFalse("a read never generates a key", keyStore.containsAlias(aliasB))

        assertEquals(TOKEN, secrets(aliasA).token())
        assertEquals(stored, raw("session_token"))
    }

    @Test
    fun aDeletedKeyKeepsTheStoredTokenAndTheNextSignInMakesANewKey() = runBlocking {
        secrets(aliasA).writeSession(TOKEN, DRIVER)
        val stored = raw("session_token")
        keyStore.deleteEntry(aliasA)

        assertNull(secrets(aliasA).token())
        assertEquals(stored, raw("session_token"))
        assertEquals(DRIVER, raw("driver_profile_json"))

        secrets(aliasA).writeSession(OTHER_TOKEN, DRIVER)
        assertTrue(keyStore.containsAlias(aliasA))
        assertEquals(OTHER_TOKEN, secrets(aliasA).token())
    }

    @Test
    fun authSecretsUpgradesThePlaintextStoreBySealingTheTokenOnly() = runBlocking {
        store.edit { prefs ->
            prefs[stringPreferencesKey("anonymous_device_id")] = DEVICE_ID
            prefs[stringPreferencesKey("session_token")] = TOKEN
            prefs[stringPreferencesKey("driver_profile_json")] = DRIVER
        }

        assertEquals(TOKEN, secrets(aliasA).token()) // the start-up bearer read

        assertTrue(raw("session_token")!!.startsWith("ks1:"))
        assertEquals(DEVICE_ID, raw("anonymous_device_id"))
        val text = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(text.contains(TOKEN))
        assertTrue(text.contains(DEVICE_ID))
        // A new process opens it with the stored key.
        assertEquals(TOKEN, secrets(aliasA).token())
    }

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            fail("expected the cipher to refuse")
        } catch (expected: Exception) {
        }
    }

    private companion object {
        const val TOKEN = "9c1f4e2a7b3d5f60a8e2c4b6d8f0a1c3e5b7d9f1a3c5e7b9d1f3a5c7e9b1d3f5"
        const val OTHER_TOKEN = "0d2e4f6a8b1c3d5e7f9a0b2c4d6e8f1a3b5c7d9e0f2a4b6c8d1e3f5a7b9c0d2e"
        const val DEVICE_ID = "2b6c3c8e-5d0f-4c1e-9a77-0e3d6f5b9a10"
        const val DRIVER = """{"id":"d-1","phone":"+521","tier":"free"}"""
    }
}
