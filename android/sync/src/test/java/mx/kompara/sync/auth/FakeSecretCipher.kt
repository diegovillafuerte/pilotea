package mx.kompara.sync.auth

import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Software [SecretCipher] for JVM tests: the same AES-256-GCM layout as [KeystoreSecretCipher] (IV ‖ ciphertext ‖
 * tag) with an in-memory key. [loseKey] models a Keystore reset; [sealFailure] and [openFailure] model a Keystore
 * that cannot be used right now.
 */
class FakeSecretCipher : SecretCipher {
    private var key: SecretKey = newKey()
    var sealFailure: Exception? = null
    var openFailure: Exception? = null

    /** Runs once at the start of the next seal: lets a test write to the store between a read and its re-seal. */
    var beforeSeal: (() -> Unit)? = null
    var seals = 0
        private set
    var opens = 0
        private set

    /** The key is gone (a Keystore reset): everything sealed before can never be opened. */
    fun loseKey() {
        key = newKey()
    }

    override fun seal(plaintext: ByteArray): ByteArray {
        beforeSeal?.let { beforeSeal = null; it() }
        sealFailure?.let { throw it }
        seals++
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun open(sealed: ByteArray): ByteArray {
        openFailure?.let { throw it }
        opens++
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
        return try {
            cipher.doFinal(sealed, 12, sealed.size - 12)
        } catch (e: AEADBadTagException) {
            throw SecretLostException("wrong key", e)
        }
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}
