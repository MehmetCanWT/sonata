package dev.sonata.android.data

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

/** Maximum playlist import size enforced across all Sonata clients (16 MiB). */
const val MAX_PLAYLIST_IMPORT_BYTES: Int = 16 * 1024 * 1024

/** Exception thrown when a selected playlist import file exceeds [MAX_PLAYLIST_IMPORT_BYTES]. */
class PlaylistImportTooLargeException : IllegalArgumentException("Playlist exceeds 16 MiB limit")

/** Supported playlist export formats. */
enum class PlaylistExportFormat(
    val extension: String,
    val mimeType: String,
    val displayLabel: String,
) {
    M3U8(extension = "m3u8", mimeType = "audio/x-mpegurl", displayLabel = "M3U8"),
    JSON(extension = "json", mimeType = "application/json", displayLabel = "JSON"),
    ;

    companion object {
        fun parse(raw: String): PlaylistExportFormat? = when (raw.trim().lowercase()) {
            "m3u8", "m3u" -> M3U8
            "json" -> JSON
            else -> null
        }
    }
}

/** Sanitizes a playlist title into a filesystem-safe filename stem without path separators or control chars. */
fun sanitizePlaylistFilename(name: String, fallback: String = "playlist"): String {
    val cleaned = buildString(name.length) {
        for (ch in name.trim()) {
            when {
                ch.code < 0x20 || ch == '/' || ch == '\\' || ch == ':' || ch == '*' ||
                    ch == '?' || ch == '"' || ch == '<' || ch == '>' || ch == '|' -> append('_')
                else -> append(ch)
            }
        }
    }.trim('.', ' ', '_')
    return cleaned.ifBlank { fallback }.take(96)
}

/** Derives a human-readable fallback playlist name from a document display name or URI segment. */
fun derivePlaylistFallbackName(fileName: String?, defaultName: String): String {
    val base = fileName
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.trim()
        .orEmpty()
    if (base.isEmpty()) return defaultName
    val stem = base.substringBeforeLast('.', missingDelimiterValue = base).trim()
    return stem.ifBlank { defaultName }
}

/** Reads at most [maxBytes] UTF-8 bytes from [inputStream], failing with [PlaylistImportTooLargeException] if larger. */
fun readUtf8Bounded(
    inputStream: InputStream,
    maxBytes: Int = MAX_PLAYLIST_IMPORT_BYTES,
): Result<String> = runCatching {
    val buffer = ByteArray(16 * 1024)
    val out = ByteArrayOutputStream()
    var total = 0
    while (true) {
        val read = inputStream.read(buffer)
        if (read <= 0) break
        total += read
        if (total > maxBytes) {
            throw PlaylistImportTooLargeException()
        }
        out.write(buffer, 0, read)
    }
    out.toString(StandardCharsets.UTF_8.name())
}
