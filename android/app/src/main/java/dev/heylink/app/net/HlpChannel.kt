package dev.heylink.app.net

import dev.heylink.app.crypto.RecordCipher
import java.io.InputStream
import java.io.OutputStream

/** Transport used by a session: plaintext during the handshake, encrypted after it. */
interface HlpChannel {
    fun read(): HlpFrame
    fun write(frame: HlpFrame)
}

/** Plaintext framing, used only for handshake messages. */
class PlaintextChannel(
    private val input: InputStream,
    private val output: OutputStream,
) : HlpChannel {
    override fun read(): HlpFrame = HlpFraming.read(input)

    override fun write(frame: HlpFrame) = HlpFraming.write(output, frame)
}

/**
 * Encrypted records after authentication:
 * u32 sealed_length, then AES-256-GCM(inner frame bytes).
 * Each direction has its own key and counter.
 */
class EncryptedChannel(
    private val input: InputStream,
    private val output: OutputStream,
    private val readCipher: RecordCipher,
    private val writeCipher: RecordCipher,
) : HlpChannel {
    override fun read(): HlpFrame {
        val length = readU32()
        if (length < GCM_TAG_SIZE || length > HlpFraming.MAX_RECORD.toLong()) {
            throw HlpProtocolException("Bad encrypted record length $length", "too-large")
        }
        val sealed = HlpFraming.readFully(input, length.toInt())
        val inner = readCipher.open(sealed)
        return HlpFraming.decode(inner)
    }

    override fun write(frame: HlpFrame) {
        val inner = HlpFraming.encode(frame.type, frame.payload)
        val sealed = writeCipher.seal(inner)
        writeU32(sealed.size.toLong())
        output.write(sealed)
        output.flush()
    }

    private fun readU32(): Long {
        val bytes = HlpFraming.readFully(input, 4)
        return ((bytes[0].toLong() and 0xFF) shl 24) or
            ((bytes[1].toLong() and 0xFF) shl 16) or
            ((bytes[2].toLong() and 0xFF) shl 8) or
            (bytes[3].toLong() and 0xFF)
    }

    private fun writeU32(value: Long) {
        output.write(
            byteArrayOf(
                (value ushr 24).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte(),
            ),
        )
    }

    private companion object {
        const val GCM_TAG_SIZE = 16L
    }
}
