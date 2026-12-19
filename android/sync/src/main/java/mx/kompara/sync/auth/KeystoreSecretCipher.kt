package mx.kompara.sync.auth

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * [SecretCipher] over one AES-256-GCM key in the Android Keystore (TD-009).
 *
 * The key never leaves the Keystore (no exportable material; in secure hardware where the phone has it). It needs
 * no screen lock or biometrics, because background uploads read the token while the phone is locked. Randomized
 * encryption is required, so the Keystore picks a fresh 12-byte IV for every seal and no IV can be reused. Sealed
 * form: IV (12) ‖ ciphertext ‖ GCM tag (16).
 *
 * A seal that finds no key under [alias] generates one. That is safe even if an older value was sealed with a key
 * the lookup could not see: only the session token is sealed, and the value being sealed replaces it.
 * [open] never generates a key.
 *
 * On the JVM (unit tests, Robolectric) there is no `AndroidKeyStore` provider: [seal] and [open] throw, which
 * [AuthSecrets] treats as "the Keystore cannot be used now".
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
        if (sealed.size < IV_BYTES + TAG_BYTES) throw GeneralSecurityException("Sealed value too short")
        // On Android 11 and older a restarting Keystore answers "no such alias" for a key that exists, so a
        // missing key is only ever "cannot open it now".
        val key = keyStore().getKey(alias, null) as? SecretKey ?: throw KeyStoreException("No key under the alias")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, sealed, 0, IV_BYTES))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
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
