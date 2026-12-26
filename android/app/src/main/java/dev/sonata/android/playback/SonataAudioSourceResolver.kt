package dev.sonata.android.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SmbProfileRegistry
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidServerProfile
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.math.min

/**
 * Resolved audio source ready for MediaCodec decoding (CLAP Audio, Beat This! small0, Silero VAD).
 * Always call [close] (e.g. via `.use { ... }`) so any private temp file copied from
 * Media3 `SimpleCache` or SMB is deleted immediately after decode completes.
 */
data class ResolvedAutomixAudioSource(
    val uri: Uri?,
    val path: String,
    val headers: Map<String, String> = emptyMap(),
    private val tempFileToDelete: File? = null,
) : Closeable {
    override fun close() {
        val tmp = tempFileToDelete ?: return
        dev.sonata.android.data.runCatchingUnit { tmp.delete() }
    }
}

/**
 * Unified priority-order audio source resolver shared by CLAP Audio, Beat This! small0, and Silero VAD:
 * 1. Offline download URI
 * 2. Local MediaStore URI
 * 3. Complete Media3 `SimpleCache` (`exo_media`) entry copied to private `0600` temp file
 * 4. Bounded `smb://` file copied via [SmbClient.openReadSession] to private `0600` temp file
 * 5. Active/cached HTTP stream URL + headers
 */
object SonataAudioSourceResolver {
    private const val TAG = "SonataAudioSource"
    private const val AUTOMIX_TMP_DIR_NAME = "automix_tmp"
    private const val MAX_SIMPLE_CACHE_COPY_BYTES = 64L * 1024L * 1024L
    private const val MAX_SMB_COPY_BYTES = 64L * 1024L * 1024L
    private const val COPY_BUF_BYTES = 32 * 1024

    fun resolve(
        context: Context?,
        trackId: String,
        offlineDownloadUri: String? = null,
        localContentUri: String? = null,
        activeStream: AndroidResolvedStream? = null,
        cachedStream: AndroidResolvedStream? = null,
        servers: List<AndroidServerProfile> = emptyList(),
        allowNetworkStreamFallback: Boolean = true,
    ): ResolvedAutomixAudioSource? {
        // 1. Offline download URI
        offlineDownloadUri?.takeIf { it.isNotBlank() }?.let { raw ->
            return ResolvedAutomixAudioSource(
                uri = runCatching { Uri.parse(raw) }.getOrNull(),
                path = raw,
            )
        }

        // 2. Local MediaStore URI
        localContentUri?.takeIf { it.isNotBlank() }?.let { raw ->
            return ResolvedAutomixAudioSource(
                uri = runCatching { Uri.parse(raw) }.getOrNull(),
                path = raw,
            )
        }

        val preferredStream = activeStream ?: cachedStream

        // 3. Complete Media3 SimpleCache entry (zero extra HTTP fetch)
        if (context != null && trackId.isNotBlank() && !trackId.startsWith("smb:")) {
            copyCompleteSimpleCacheToTemp(
                context = context,
                trackId = trackId,
                preferredBadge = preferredStream?.badge.orEmpty(),
            )?.let { tmp ->
                return ResolvedAutomixAudioSource(
                    uri = Uri.fromFile(tmp),
                    path = tmp.absolutePath,
                    tempFileToDelete = tmp,
                )
            }
        }

        // 4. SMB share file copied boundedly into private 0600 temp file
        if (context != null && trackId.startsWith("smb:")) {
            copySmbToTemp(context = context, trackId = trackId, servers = servers)?.let { tmp ->
                return ResolvedAutomixAudioSource(
                    uri = Uri.fromFile(tmp),
                    path = tmp.absolutePath,
                    tempFileToDelete = tmp,
                )
            }
            return null
        }

        // 5. Active/cached HTTP stream + headers
        if (allowNetworkStreamFallback && preferredStream != null && preferredStream.url.isNotBlank()) {
            val streamUrl = preferredStream.url
            if (streamUrl.startsWith("${SmbClient.STREAM_SCHEME}://", ignoreCase = true)) {
                return null
            }
            return ResolvedAutomixAudioSource(
                uri = runCatching { Uri.parse(streamUrl) }.getOrNull(),
                path = streamUrl,
                headers = preferredStream.headers.associate { it.name to it.value },
            )
        }

        return null
    }

    internal fun createPrivateTempFile(context: Context, prefix: String): File? {
        val tmpDir = File(context.cacheDir, AUTOMIX_TMP_DIR_NAME)
        if (!tmpDir.exists() && !tmpDir.mkdirs()) return null
        dev.sonata.android.data.runCatchingUnit {
            Files.setPosixFilePermissions(
                tmpDir.toPath(),
                PosixFilePermissions.fromString("rwx------"),
            )
        }
        return runCatching {
            Files.createTempFile(
                tmpDir.toPath(),
                prefix,
                ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            ).toFile()
        }.getOrNull()
    }

    @OptIn(UnstableApi::class)
    private fun copyCompleteSimpleCacheToTemp(
        context: Context,
        trackId: String,
        preferredBadge: String,
    ): File? {
        val candidates = linkedSetOf<String>()
        if (preferredBadge.isNotBlank()) {
            MediaPipelineStore.stableStreamCacheKey(trackId, preferredBadge)
                .takeIf { it.isNotBlank() }
                ?.let(candidates::add)
        }
        candidates.add("$trackId:lossless")
        candidates.add("$trackId:lossy")

        return runCatching {
            val cache = MediaPipelineStore.getOrCreateCache(context)
            for (key in candidates) {
                val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
                if (contentLength <= 0L || contentLength > MAX_SIMPLE_CACHE_COPY_BYTES) continue
                if (!cache.isCached(key, 0L, contentLength)) continue
                val spans = cache.getCachedSpans(key)
                    .filter { it.isCached && it.file != null && it.length > 0L }
                    .sortedBy { it.position }
                if (spans.isEmpty()) continue

                val tmp = createPrivateTempFile(context, "amx_cache_") ?: return@runCatching null
                val ok = runCatching {
                    FileOutputStream(tmp).use { out ->
                        val buf = ByteArray(COPY_BUF_BYTES)
                        var cursor = 0L
                        for (span in spans) {
                            if (cursor >= contentLength) break
                            if (span.position > cursor) return@runCatching false
                            val spanEnd = span.position + span.length
                            if (spanEnd <= cursor) continue
                            val skipBytes = cursor - span.position
                            val toCopy = min(spanEnd, contentLength) - cursor
                            val file = span.file ?: return@runCatching false
                            FileInputStream(file).use { input ->
                                var skipped = 0L
                                while (skipped < skipBytes) {
                                    val s = input.skip(skipBytes - skipped)
                                    if (s <= 0L) return@runCatching false
                                    skipped += s
                                }
                                var remaining = toCopy
                                while (remaining > 0L) {
                                    val read = input.read(buf, 0, min(buf.size.toLong(), remaining).toInt())
                                    if (read <= 0) return@runCatching false
                                    out.write(buf, 0, read)
                                    remaining -= read
                                    cursor += read
                                }
                            }
                        }
                        cursor == contentLength
                    }
                }.getOrDefault(false)
                if (ok) return@runCatching tmp
                dev.sonata.android.data.runCatchingUnit { tmp.delete() }
            }
            null
        }.onFailure { err ->
            Log.w(TAG, "SimpleCache copy skipped for track=$trackId: ${err.message}")
        }.getOrNull()
    }

    private fun copySmbToTemp(
        context: Context,
        trackId: String,
        servers: List<AndroidServerProfile>,
    ): File? {
        val (serverId, relPath) = SmbClient.parseTrackId(trackId) ?: return null
        val profile = SmbProfileRegistry.get(serverId)
            ?: servers.firstOrNull { it.id == serverId }?.also { SmbProfileRegistry.put(it) }
            ?: run {
                Log.w(TAG, "SMB profile missing for server=$serverId; skipping analysis")
                return null
            }
        val tmp = createPrivateTempFile(context, "amx_smb_") ?: return null
        return try {
            SmbClient.openReadSession(profile, relPath).use { handle ->
                if (handle.length <= 0L || handle.length > MAX_SMB_COPY_BYTES) {
                    dev.sonata.android.data.runCatchingUnit { tmp.delete() }
                    Log.w(TAG, "SMB file size (${handle.length}) outside copy bounds for track=$trackId")
                    return null
                }
                val buf = ByteArray(COPY_BUF_BYTES)
                var offset = 0L
                FileOutputStream(tmp).use { out ->
                    while (offset < handle.length) {
                        val toRead = min(buf.size.toLong(), handle.length - offset).toInt()
                        val n = handle.file.read(buf, offset, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        offset += n
                    }
                }
                if (offset <= 0L) {
                    dev.sonata.android.data.runCatchingUnit { tmp.delete() }
                    null
                } else {
                    tmp
                }
            }
        } catch (err: Throwable) {
            dev.sonata.android.data.runCatchingUnit { tmp.delete() }
            Log.w(TAG, "SMB temp copy failed for track=$trackId: ${err.message}")
            null
        }
    }
}
