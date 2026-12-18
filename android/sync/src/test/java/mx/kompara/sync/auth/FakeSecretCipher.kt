package mx.kompara.sync.auth

import java.security.KeyStoreException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Software [SecretCipher] for JVM tests: the same AES-256-GCM layout as [KeystoreSecretCipher] (IV ‖ ciphertext ‖
 * tag) with an in-memory key, and the same exceptions as [KeystoreSecretCipher] for a missing alias and another key.
 */
class FakeSecretCipher : SecretCipher {
    @Volatile private var key: SecretKey = newKey()
    @Volatile var sealFailure: Exception? = null
    @Volatile var openFailure: Exception? = null

    /** The next open finds no key under the alias, as a restarting Keystore answers on Android 11 and older. */
    @Volatile var missingAliasOnce = false

    /** Runs once at the start of the next seal: lets a test write to the store between a read and its re-seal. */
    @Volatile var beforeSeal: (() -> Unit)? = null

    /** When set, every open waits for it: lets a test hold a decryption while other readers arrive. */
    @Volatile var openGate: CountDownLatch? = null
    val openStarted = CountDownLatch(1)
    val seals = AtomicInteger()
    val opens = AtomicInteger()
    val threads: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The key is replaced (a Keystore reset): everything sealed before cannot be opened. */
    fun loseKey() {
        key = newKey()
    }

    override fun seal(plaintext: ByteArray): ByteArray {
        threads += Thread.currentThread().name.substringBefore(" @") // without the coroutine debug suffix
        beforeSeal?.let { beforeSeal = null; it() }
        sealFailure?.let { throw it }
        seals.incrementAndGet()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun open(sealed: ByteArray): ByteArray {
        threads += Thread.currentThread().name.substringBefore(" @") // without the coroutine debug suffix
        opens.incrementAndGet()
        openStarted.countDown()
        openGate?.await(5, TimeUnit.SECONDS)
        if (missingAliasOnce) {
            missingAliasOnce = false
            throw KeyStoreException("No key under the alias")
        }
        openFailure?.let { throw it }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
        return cipher.doFinal(sealed, 12, sealed.size - 12) // another key: AEADBadTagException, as on the Keystore
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}
