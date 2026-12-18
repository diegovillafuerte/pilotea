package mx.kompara.sync.auth

import java.security.GeneralSecurityException

/**
 * Seals the session token and the device id at rest (TD-009). The app uses [KeystoreSecretCipher]; JVM tests
 * use a software fake, because Robolectric has no Android Keystore. [AuthSecrets] owns the stored format and
 * the rules for every failure.
 */
interface SecretCipher {
    /** [plaintext] sealed, together with what [open] needs (its IV). Throws when it cannot seal now. */
    fun seal(plaintext: ByteArray): ByteArray

    /**
     * Opens what [seal] produced. Throws [SecretLostException] when the value can never be opened (no key,
     * another key, an altered value); any other exception means the cipher cannot open it now.
     */
    fun open(sealed: ByteArray): ByteArray
}

/** The sealed value can never be opened again: its key is gone, or this key did not seal it as it is. */
class SecretLostException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)
