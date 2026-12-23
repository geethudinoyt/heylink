package dev.heylink.app.util

/** Lowercase hex encoding/decoding used for ids, fingerprints and hashes. */
object Hex {
    private val DIGITS = "0123456789abcdef".toCharArray()

    fun encode(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xFF
            out[i * 2] = DIGITS[value ushr 4]
            out[i * 2 + 1] = DIGITS[value and 0x0F]
        }
        return String(out)
    }

    fun decode(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have an even length" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val high = Character.digit(hex[i * 2], 16)
            val low = Character.digit(hex[i * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "Invalid hex character" }
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    /** True when [hex] contains only hex digits and, optionally, [expectedBytes] bytes. */
    fun isValid(hex: String, expectedBytes: Int? = null): Boolean {
        if (hex.length % 2 != 0) return false
        if (expectedBytes != null && hex.length != expectedBytes * 2) return false
        return hex.all { Character.digit(it, 16) >= 0 }
    }
}
