package mx.kompara.sync.auth

import android.os.Build
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
 * key, fails cleanly (as lost) on altered values and deleted keys, and drives [AuthSecrets]' upgrade from the
 * plaintext store. Each test uses its own aliases and deletes them afterwards.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreSecretCipherTest {

    private val aliasA = "kompara_test_a_${UUID.randomUUID()}"
    private val aliasB = "kompara_test_b_${UUID.randomUUID()}"
    private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private lateinit var dir: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        dir = File(context.cacheDir, "keystore-test-${UUID.randomUUID()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        keyStore.deleteEntry(aliasA)
        keyStore.deleteEntry(aliasB)
        dir.deleteRecursively()
    }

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

        assertLost { other.open(sealed) }
    }

    @Test
    fun anAlteredValueFailsCleanly() {
        val cipher = KeystoreSecretCipher(aliasA)
        val sealed = cipher.seal(TOKEN.toByteArray())

        for (index in listOf(0, 12, sealed.size - 1)) { // the IV, the ciphertext, the tag
            val altered = sealed.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertLost { cipher.open(altered) }
        }
        assertLost { cipher.open(sealed.copyOf(20)) }
        assertArrayEquals(TOKEN.toByteArray(), cipher.open(sealed))
    }

    @Test
    fun aDeletedKeyReadsAsLost() {
        val sealed = KeystoreSecretCipher(aliasA).seal(TOKEN.toByteArray())
        keyStore.deleteEntry(aliasA)

        assertLost { KeystoreSecretCipher(aliasA).open(sealed) }
    }

    @Test
    fun authSecretsUpgradesThePlaintextStoreOnTheRealKeystore() = runBlocking {
        val file = File(dir, "kompara_auth.preferences_pb")
        val store = PreferenceDataStoreFactory.create(produceFile = { file })
        store.edit { prefs ->
            prefs[stringPreferencesKey("anonymous_device_id")] = DEVICE_ID
            prefs[stringPreferencesKey("session_token")] = TOKEN
            prefs[stringPreferencesKey("driver_profile_json")] = """{"id":"d-1","phone":"+521","tier":"free"}"""
        }

        val secrets = AuthSecrets(store, KeystoreSecretCipher(aliasA))
        assertEquals(TOKEN, secrets.token())
        assertEquals(DEVICE_ID, secrets.deviceId().value)

        val prefs = store.data.first()
        assertTrue(prefs[stringPreferencesKey("session_token")]!!.startsWith("ks1:"))
        assertTrue(prefs[stringPreferencesKey("anonymous_device_id")]!!.startsWith("ks1:"))
        val text = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(text.contains(TOKEN))
        assertFalse(text.contains(DEVICE_ID))

        // A new process opens both with the stored key.
        val next = AuthSecrets(store, KeystoreSecretCipher(aliasA))
        assertEquals(TOKEN, next.token())
        assertEquals(DEVICE_ID, next.deviceId().value)

        // A Keystore reset: the token is forgotten, the device id replaced by a new one.
        keyStore.deleteEntry(aliasA)
        val afterReset = AuthSecrets(store, KeystoreSecretCipher(aliasA))
        assertNull(afterReset.token())
        val replaced = afterReset.deviceId()
        assertTrue(replaced.created)
        assertNotEquals(DEVICE_ID, replaced.value)
    }

    private fun assertLost(block: () -> Unit) {
        try {
            block()
            fail("expected SecretLostException")
        } catch (expected: SecretLostException) {
        }
    }

    private companion object {
        const val TOKEN = "9c1f4e2a7b3d5f60a8e2c4b6d8f0a1c3e5b7d9f1a3c5e7b9d1f3a5c7e9b1d3f5"
        const val DEVICE_ID = "2b6c3c8e-5d0f-4c1e-9a77-0e3d6f5b9a10"
    }
}
