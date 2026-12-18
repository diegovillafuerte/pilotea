package mx.kompara.sync.auth

/**
 * Seals the session token at rest (TD-009). The app uses [KeystoreSecretCipher]; JVM tests use a software fake,
 * because Robolectric has no Android Keystore. [AuthSecrets] owns the stored format and the failure rule.
 */
interface SecretCipher {
    /** [plaintext] sealed, together with what [open] needs (its IV). Throws when it cannot seal now. */
    fun seal(plaintext: ByteArray): ByteArray

    /**
     * Opens what [seal] produced. Throws when it cannot. No failure proves the value is gone for good (a restarting
     * Keystore can answer "no such key" for a key that exists), so [AuthSecrets] treats every one as "cannot read
     * it now".
     */
    fun open(sealed: ByteArray): ByteArray
}
