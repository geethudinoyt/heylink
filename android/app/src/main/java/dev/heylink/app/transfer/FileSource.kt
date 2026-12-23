package dev.heylink.app.transfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A readable file-like source: either a SAF/share content URI or a local file.
 * Streams are opened on demand so a transfer can do a hash pass and then a
 * send pass, and so resumed transfers can seek by skipping.
 */
abstract class FileSource {
    abstract val name: String
    abstract val mime: String
    abstract fun open(): InputStream

    class UriSource(
        private val resolver: ContentResolver,
        private val uri: Uri,
    ) : FileSource() {
        override val name: String by lazy { queryName() }

        override val mime: String
            get() = resolver.getType(uri) ?: "application/octet-stream"

        override fun open(): InputStream =
            resolver.openInputStream(uri) ?: throw IOException("Cannot open the shared file")

        private fun queryName(): String {
            try {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (index >= 0) {
                            val value = cursor.getString(index)
                            if (!value.isNullOrBlank()) return value
                        }
                    }
                }
            } catch (e: Exception) {
                // Fall back to the URI's last segment.
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: "shared-file"
        }
    }

    class LocalFile(private val file: File) : FileSource() {
        override val name: String get() = file.name

        override val mime: String
            get() = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase())
                ?: "application/octet-stream"

        override fun open(): InputStream = FileInputStream(file)
    }

    companion object {
        fun fromUri(context: Context, uri: Uri): FileSource = UriSource(context.contentResolver, uri)

        fun fromFile(file: File): FileSource = LocalFile(file)
    }
}
