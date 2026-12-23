package dev.heylink.app.crypto

import dev.heylink.app.util.Hex
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * HLP/1 cryptographic primitives. Only standard JCA providers are used so the
 * same code runs on every Android 8+ device.
 */
object HlpCrypto {
    private val random = SecureRandom()

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String = Hex.encode(sha256(data))

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(message)
        return mac.doFinal()
    }

    fun hmacSha256(key: ByteArray, message: String): ByteArray =
        hmacSha256(key, message.toByteArray(Charsets.UTF_8))

    /**
     * RFC 5869 HKDF with SHA-256 (extract + expand).
     * The protocol uses this with a 64-byte salt for the pair and session keys.
     */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length > 0) { "HKDF length must be positive" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(effectiveSalt, ikm)
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var block = 1
        while (offset < length) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(previous)
            mac.update(info)
            mac.update(block.toByte())
            previous = mac.doFinal()
            val copy = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, output, offset, copy)
            offset += copy
            block++
        }
        return output
    }

    /** Constant-time comparison for MACs and proofs. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean =
        MessageDigest.isEqual(a, b)

    /**
     * The 6-digit comparison PIN:
     * zero_padded_decimal(u32be(HMAC-SHA256(pair_key, "heylink/1/pin")[0..4]) mod 1000000).
     */
    fun pinFromPairKey(pairKey: ByteArray): String {
        val mac = hmacSha256(pairKey, "heylink/1/pin")
        val value = ((mac[0].toLong() and 0xFF) shl 24) or
            ((mac[1].toLong() and 0xFF) shl 16) or
            ((mac[2].toLong() and 0xFF) shl 8) or
            (mac[3].toLong() and 0xFF)
        return (value % 1_000_000L).toString().padStart(6, '0')
    }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun randomHex(size: Int): String = Hex.encode(randomBytes(size))
}
