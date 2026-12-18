package mx.kompara.sync.auth

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [SecretCipher] over one AES-256-GCM key in the Android Keystore (TD-009).
 *
 * The key is generated on the first seal under [alias] and never leaves the Keystore (no exportable material;
 * in secure hardware where the phone has it). It needs no screen lock or biometrics, because background
 * uploads read the token while the phone is locked. Randomized encryption is required, so the Keystore picks
 * a fresh 12-byte IV for every seal and no IV can be reused. Sealed form: IV (12) ‖ ciphertext ‖ GCM tag (16).
 *
 * On the JVM (unit tests, Robolectric) there is no `AndroidKeyStore` provider: [seal] and [open] throw, which
 * [AuthSecrets] treats as "Keystore unavailable".
 */
class KeystoreSecretCipher(private val alias: String = DEFAULT_ALIAS) : SecretCipher {

    override fun seal(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyForSealing())
        val iv = cipher.iv
        check(iv.size == IV_BYTES) { "Unexpected IV size ${iv.size}" }
        return iv + cipher.doFinal(plaintext)
    }

    override fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < IV_BYTES + TAG_BYTES) throw SecretLostException("Sealed value too short")
        // getKey answers null only when the alias does not exist; a Keystore it cannot reach throws.
        val key = keyStore().getKey(alias, null) as? SecretKey ?: throw SecretLostException("No key under the alias")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, sealed, 0, IV_BYTES))
            return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
        } catch (e: AEADBadTagException) {
            throw SecretLostException("Not sealed by this key, or altered", e)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw SecretLostException("Key permanently invalidated", e)
        }
    }

    /** The existing key, or a new one. Serialized so two first seals cannot each generate (and so replace) it. */
    private fun keyForSealing(): SecretKey = synchronized(LOCK) {
        keyStore().getKey(alias, null) as? SecretKey ?: generateKey()
    }

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_BITS)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val DEFAULT_ALIAS = "kompara_auth_secrets"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        val LOCK = Any()
    }
}
