package mx.kompara.sync.auth

import java.security.KeyStoreException
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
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

    /** Each seal runs the next of these (after taking its key): lets a test act between a read and its re-seal. */
    val sealHooks = ConcurrentLinkedQueue<() -> Unit>()

    /**
     * Every seal from now on meets a false "no such alias" and generates a key over it, as [KeystoreSecretCipher]
     * does on Android 11 and older while the Keystore restarts: whatever the old key sealed can no longer be opened.
     */
    @Volatile var regenerateOnSeal = false
    val sealCalls = AtomicInteger()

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
        sealCalls.incrementAndGet()
        if (regenerateOnSeal) key = newKey()
        val sealingKey = key
        sealHooks.poll()?.invoke()
        sealFailure?.let { throw it }
        seals.incrementAndGet()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, sealingKey)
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
