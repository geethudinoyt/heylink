package dev.heylink.app.transfer

import dev.heylink.app.crypto.HlpCrypto
import dev.heylink.app.net.HlpFraming
import dev.heylink.app.net.HlpProtocolException
import dev.heylink.app.net.PeerSession
import dev.heylink.app.service.NotificationHelper
import dev.heylink.app.util.Hex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Sends one file: hashes it, offers it, waits for accept (with resume offset),
 * streams 256 KiB chunks and waits for the receiver's completion.
 */
class FileSender(
    private val session: PeerSession,
    private val notifications: NotificationHelper,
    private val source: FileSource,
) {
    val xfer: String = HlpCrypto.randomHex(16)

    private val notificationId = NotificationHelper.nextTransferId()
    private val acceptOffset = CompletableDeferred<Long>()
    private val finalResult = CompletableDeferred<String>()
    private val displayName = source.name

    private var size = 0L
    private var hash = ""

    suspend fun run() {
        try {
            notifications.showTransferProgress(notificationId, displayName, 0, 0, incoming = false)

            // First pass: SHA-256 and the real size (content URIs may not report one).
            val digest = MessageDigest.getInstance("SHA-256")
            var counted = 0L
            source.open().use { stream ->
                val buffer = ByteArray(IO_BUFFER)
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    counted += read
                }
            }
            size = counted
            hash = Hex.encode(digest.digest())

            session.sendJson(
                JSONObject()
                    .put("t", "file-offer")
                    .put("xfer", xfer)
                    .put("name", displayName)
                    .put("size", size)
                    .put("sha256", hash)
                    .put("mime", source.mime),
            )

            val offset = withTimeoutOrNull(ACCEPT_TIMEOUT_MS) { acceptOffset.await() }
            if (offset == null) {
                notifications.showTransferFailed(notificationId, displayName)
                runCatching {
                    session.sendJson(
                        JSONObject().put("t", "file-error").put("xfer", xfer).put("message", "Sender timed out"),
                    )
                }
                return
            }
            if (offset < 0 || offset > size) throw HlpProtocolException("Bad resume offset")

            // Second pass: stream from the accepted offset.
            var sent = offset
            source.open().use { stream ->
                skipFully(stream, offset)
                val buffer = ByteArray(HlpFraming.MAX_CHUNK)
                var lastNotify = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    session.sendFileData(xfer, sent, buffer, read)
                    sent += read
                    val now = System.currentTimeMillis()
                    if (now - lastNotify > 500) {
                        lastNotify = now
                        notifications.showTransferProgress(notificationId, displayName, sent, size, incoming = false)
                    }
                }
            }
            if (sent != size) throw HlpProtocolException("The file changed while it was being sent")

            session.sendJson(JSONObject().put("t", "file-done").put("xfer", xfer).put("sha256", hash))
            val result = withTimeoutOrNull(COMPLETE_TIMEOUT_MS) { finalResult.await() }
            if (result != null) {
                notifications.showTransferComplete(notificationId, displayName, incoming = false)
            } else {
                notifications.showTransferFailed(notificationId, displayName)
            }
        } catch (e: CancellationException) {
            notifications.cancelTransfer(notificationId)
            throw e
        } catch (e: Exception) {
            notifications.showTransferFailed(notificationId, displayName)
        }
    }

    fun onAccept(offset: Long) {
        acceptOffset.complete(offset)
    }

    fun onRejected(reason: String) {
        acceptOffset.completeExceptionally(HlpProtocolException("Peer rejected the file: $reason"))
    }

    fun onComplete(path: String) {
        finalResult.complete(path)
    }

    fun onError(message: String) {
        finalResult.completeExceptionally(HlpProtocolException(message.ifBlank { "Peer reported a transfer error" }))
    }

    private fun skipFully(stream: InputStream, offset: Long) {
        var remaining = offset
        val buffer = ByteArray(IO_BUFFER)
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
                continue
            }
            val read = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) throw IOException("Unexpected end of file")
            remaining -= read
        }
    }

    private companion object {
        const val IO_BUFFER = 64 * 1024
        const val ACCEPT_TIMEOUT_MS = 120_000L

        // The receiver hashes the whole file before answering; large files need time.
        const val COMPLETE_TIMEOUT_MS = 600_000L
    }
}
