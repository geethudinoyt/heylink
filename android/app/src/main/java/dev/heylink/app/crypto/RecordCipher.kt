package dev.heylink.app.crypto

import java.security.Key
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-256-GCM record cipher for one direction of a session.
 * Nonce = 4 zero bytes || 8-byte big-endian counter, as required by HLP/1.
 */
class RecordCipher(key: ByteArray) {
    private val keySpec: Key = SecretKeySpec(key, "AES")
    private val lock = Any()
    private var counter = 0L

    fun seal(plaintext: ByteArray): ByteArray = synchronized(lock) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce(counter)))
        counter++
        cipher.doFinal(plaintext)
    }

    fun open(sealed: ByteArray): ByteArray = synchronized(lock) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(TAG_BITS, nonce(counter)))
        counter++
        cipher.doFinal(sealed)
    }

    private fun nonce(value: Long): ByteArray {
        val nonce = ByteArray(12)
        for (i in 0 until 8) {
            nonce[11 - i] = (value ushr (8 * i)).toByte()
        }
        return nonce
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }
}
