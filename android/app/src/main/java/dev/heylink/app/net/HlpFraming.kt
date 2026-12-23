package dev.heylink.app.net

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A fatal HLP/1 error. [code] is one of the protocol error codes when known. */
class HlpProtocolException(message: String, val code: String? = null) : IOException(message)

/** One HLP/1 frame: a type byte plus its payload. */
data class HlpFrame(val type: Int, val payload: ByteArray)

/**
 * HLP/1 framing.
 *
 * Plaintext frame: u8 type, u32 big-endian length, payload.
 * The encrypted record wraps a complete frame; see EncryptedChannel.
 */
object HlpFraming {
    const val TYPE_JSON = 1
    const val TYPE_BINARY = 2

    /** Maximum frame payload (1 MiB). */
    const val MAX_PAYLOAD = 1 shl 20

    /** Maximum sealed record length (1 MiB + 64). */
    const val MAX_RECORD = MAX_PAYLOAD + 64

    /** Maximum file chunk carried by a binary frame. */
    const val MAX_CHUNK = 256 * 1024

    /** Maximum clipboard text size. */
    const val MAX_CLIPBOARD = 256 * 1024

    private const val HEADER_SIZE = 5

    fun read(input: InputStream): HlpFrame {
        val header = readFully(input, HEADER_SIZE)
        val type = header[0].toInt() and 0xFF
        val length = ((header[1].toLong() and 0xFF) shl 24) or
            ((header[2].toLong() and 0xFF) shl 16) or
            ((header[3].toLong() and 0xFF) shl 8) or
            (header[4].toLong() and 0xFF)
        if (length > MAX_PAYLOAD) {
            throw HlpProtocolException("Frame payload exceeds 1 MiB", "too-large")
        }
        if (type != TYPE_JSON && type != TYPE_BINARY) {
            throw HlpProtocolException("Unknown frame type $type", "bad-frame")
        }
        return HlpFrame(type, readFully(input, length.toInt()))
    }

    fun write(output: OutputStream, frame: HlpFrame) {
        require(frame.payload.size <= MAX_PAYLOAD) { "Frame payload exceeds 1 MiB" }
        val header = ByteArray(HEADER_SIZE)
        header[0] = frame.type.toByte()
        val length = frame.payload.size
        header[1] = (length ushr 24).toByte()
        header[2] = (length ushr 16).toByte()
        header[3] = (length ushr 8).toByte()
        header[4] = length.toByte()
        output.write(header)
        output.write(frame.payload)
        output.flush()
    }

    /** Serialize a frame to bytes (used for the plaintext inside an encrypted record). */
    fun encode(type: Int, payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD) { "Frame payload exceeds 1 MiB" }
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = type.toByte()
        val length = payload.size
        out[1] = (length ushr 24).toByte()
        out[2] = (length ushr 16).toByte()
        out[3] = (length ushr 8).toByte()
        out[4] = length.toByte()
        System.arraycopy(payload, 0, out, HEADER_SIZE, payload.size)
        return out
    }

    /** Parse a frame from an already decrypted byte array. */
    fun decode(bytes: ByteArray): HlpFrame {
        if (bytes.size < HEADER_SIZE) throw HlpProtocolException("Truncated frame", "bad-frame")
        val type = bytes[0].toInt() and 0xFF
        val length = ((bytes[1].toLong() and 0xFF) shl 24) or
            ((bytes[2].toLong() and 0xFF) shl 16) or
            ((bytes[3].toLong() and 0xFF) shl 8) or
            (bytes[4].toLong() and 0xFF)
        if (length > MAX_PAYLOAD) throw HlpProtocolException("Frame payload exceeds 1 MiB", "too-large")
        if (length.toInt() != bytes.size - HEADER_SIZE) {
            throw HlpProtocolException("Frame length mismatch", "bad-frame")
        }
        if (type != TYPE_JSON && type != TYPE_BINARY) {
            throw HlpProtocolException("Unknown frame type $type", "bad-frame")
        }
        return HlpFrame(type, bytes.copyOfRange(HEADER_SIZE, bytes.size))
    }

    fun readFully(input: InputStream, size: Int): ByteArray {
        val data = ByteArray(size)
        var read = 0
        while (read < size) {
            val count = input.read(data, read, size - read)
            if (count < 0) throw EOFException("Connection closed")
            read += count
        }
        return data
    }
}
