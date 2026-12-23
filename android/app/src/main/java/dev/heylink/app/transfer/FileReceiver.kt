package dev.heylink.app.transfer

import android.content.Context
import dev.heylink.app.net.HlpFraming
import dev.heylink.app.net.HlpProtocolException
import dev.heylink.app.net.PeerSession
import dev.heylink.app.service.NotificationHelper
import dev.heylink.app.util.Hex
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Receives one file offer into a resumable <sha256>.part file and only moves it
 * into the receive folder after the size and SHA-256 have been verified.
 */
class FileReceiver(
    private val context: Context,
    private val session: PeerSession,
    private val notifications: NotificationHelper,
    val xfer: String,
    rawName: String,
    private val size: Long,
    val expectedSha256: String,
) {
    val displayName: String = FileNames.sanitize(rawName)

    private val partFile = File(TransferPaths.partsDir(context), "$expectedSha256.part")
    private val notificationId = NotificationHelper.nextTransferId()

    private var raf: RandomAccessFile? = null
    private var expectedOffset = 0L
    private var lastNotifyAt = 0L
    private var lastAckAt = 0L

    /** Opens (or resumes) the partial file and returns the offset to accept from. */
    fun start(): Long {
        partFile.parentFile?.mkdirs()
        var offset = if (partFile.exists()) partFile.length() else 0L
        if (offset > size) {
            partFile.delete()
            offset = 0L
        }
        if (offset == size && size > 0) {
            // A complete-looking partial is verified on the next run instead of
            // trusting it; start over so the hash check is meaningful.
            partFile.delete()
            offset = 0L
        }
        val file = RandomAccessFile(partFile, "rw")
        file.seek(offset)
        file.setLength(offset)
        raf = file
        expectedOffset = offset
        lastAckAt = offset
        notifications.showTransferProgress(notificationId, displayName, offset, size, incoming = true)
        return offset
    }

    suspend fun write(offset: Long, buffer: ByteArray, dataOffset: Int, length: Int) {
        val file = raf ?: throw HlpProtocolException("No active file", "bad-frame")
        if (length <= 0) throw HlpProtocolException("Empty file chunk", "bad-frame")
        if (length > HlpFraming.MAX_CHUNK) throw HlpProtocolException("Chunk too large", "too-large")
        if (offset != expectedOffset) throw HlpProtocolException("Unexpected file offset", "bad-frame")
        if (length.toLong() > size - expectedOffset) throw HlpProtocolException("File exceeds the offered size", "too-large")
        try {
            file.write(buffer, dataOffset, length)
        } catch (e: IOException) {
            throw HlpProtocolException("Write failed: ${e.message}", "unsupported")
        }
        expectedOffset += length

        val now = System.currentTimeMillis()
        if (now - lastNotifyAt > 500) {
            lastNotifyAt = now
            notifications.showTransferProgress(notificationId, displayName, expectedOffset, size, incoming = true)
        }
        if (expectedOffset - lastAckAt >= ACK_INTERVAL) {
            lastAckAt = expectedOffset
            session.sendAck(xfer, expectedOffset)
        }
    }

    suspend fun onDone() {
        val file = raf
        raf = null
        if (file != null) {
            runCatching { file.fd.sync() }
            runCatching { file.close() }
        }

        if (partFile.length() != size) {
            partFile.delete()
            fail("Size mismatch")
            return
        }
        if (sha256File(partFile) != expectedSha256) {
            partFile.delete()
            fail("SHA-256 mismatch")
            return
        }

        val destination = moveIntoPlace()
        if (destination == null) {
            fail("Could not move the file into the receive folder")
            return
        }

        try {
            session.sendJson(JSONObject().put("t", "file-complete").put("xfer", xfer).put("path", destination.name))
        } finally {
            notifications.showTransferComplete(notificationId, destination.name, incoming = true)
        }
    }

    /** Picks a unique destination and moves the verified part file there atomically. */
    private fun moveIntoPlace(): File? = synchronized(MOVE_LOCK) {
        val destination = uniqueDestination()
        destination.parentFile?.mkdirs()
        var moved = false
        if (!destination.exists()) moved = partFile.renameTo(destination)
        if (!moved) {
            try {
                partFile.copyTo(destination, overwrite = false)
                partFile.delete()
                moved = true
            } catch (e: IOException) {
                moved = false
            }
        }
        if (moved) destination else null
    }

    fun onPeerError(message: String) {
        abort()
        notifications.showTransferFailed(notificationId, displayName)
    }

    /** Local failure while verifying or moving (outside the protocol error path). */
    fun failLocally() {
        abort()
        notifications.showTransferFailed(notificationId, displayName)
    }

    fun abort() {
        val file = raf
        raf = null
        runCatching { file?.close() }
        notifications.cancelTransfer(notificationId)
    }

    private suspend fun fail(message: String) {
        notifications.showTransferFailed(notificationId, displayName)
        runCatching {
            session.sendJson(JSONObject().put("t", "file-error").put("xfer", xfer).put("message", message))
        }
    }

    private fun uniqueDestination(): File {
        val directory = TransferPaths.receiveDir(context)
        var candidate = File(directory, displayName)
        if (!candidate.exists()) return candidate
        val stem = displayName.substringBeforeLast('.', displayName)
        val extension = displayName.substringAfterLast('.', "")
        var index = 1
        while (candidate.exists()) {
            val suffix = " ($index)"
            candidate = File(directory, if (extension.isEmpty()) "$stem$suffix" else "$stem$suffix.$extension")
            index++
        }
        return candidate
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return Hex.encode(digest.digest())
    }

    private companion object {
        const val ACK_INTERVAL = 4L * 1024 * 1024
        val MOVE_LOCK = Any()
    }
}
