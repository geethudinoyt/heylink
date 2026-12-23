package dev.heylink.app.transfer

/**
 * Sanitizes peer supplied file names: strips directories, drive letters and
 * traversal, replaces characters that are illegal on Android or Windows and
 * avoids Windows reserved device names.
 */
object FileNames {
    private val ILLEGAL = Regex("[\\u0000-\\u001F<>:\"/\\\\|?*]")
    private val RESERVED = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    fun sanitize(raw: String): String {
        // Drop everything that looks like a directory, including Windows
        // separators and any drive prefix.
        var name = raw.replace('\\', '/').substringAfterLast('/')
        name = ILLEGAL.replace(name, "_").trim().trimEnd('.', ' ')
        if (name.isEmpty() || name == "." || name == "..") return "received.bin"

        val stem = name.substringBeforeLast('.', name).uppercase()
        if (stem in RESERVED) name = "_$name"

        if (name.length > 180) {
            val extension = name.substringAfterLast('.', "")
            name = name.take(160)
            if (extension.isNotEmpty() && extension.length <= 16) name += ".$extension"
        }
        return name
    }
}
