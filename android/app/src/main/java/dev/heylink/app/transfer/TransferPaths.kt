package dev.heylink.app.transfer

import android.content.Context
import android.os.Environment
import java.io.File

/** Canonical locations for received files and resumable partial downloads. */
object TransferPaths {
    /** .../Android/data/dev.heylink.app/files/Download/HeyLink */
    fun receiveDir(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        return File(base, "HeyLink").apply { mkdirs() }
    }

    /** Partial files keyed by their SHA-256, kept for resume. */
    fun partsDir(context: Context): File = File(receiveDir(context), ".parts").apply { mkdirs() }
}
