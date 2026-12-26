/*
 * Native Android SMB2/SMB3 client and seekable Media3 ExoPlayer DataSource backed by smbj.
 *
 * Allows browsing SMB shares, probing reachability, benchmarking download throughput, searching
 * remote audio collections, and streaming Hi-Res/FLAC/MP3 files directly over TCP port 445
 * without requiring OS-level local mounts.
 */
package dev.sonata.android.data

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import dev.sonata.android.PlaybackService
import dev.sonata.android.ServerSourceSummary
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.SonataStringsResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.sonata_android.AndroidFlacHeaderMetadata
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerLibrary
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidServerSpeedTestReport
import uniffi.sonata_android.AndroidTrack
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Parsed SMB2/SMB3 connection target derived from an [AndroidServerProfile].
 */
data class SmbEndpoint(
    val host: String,
    val port: Int,
    val share: String,
    val baseSubpath: String,
    val username: String,
    val password: String,
    val domain: String,
)

/**
 * Result of listing a single SMB directory.
 */
data class SmbDirectoryListing(
    val folders: List<AndroidServerLibrary>,
    val tracks: List<AndroidTrack>,
)

/** Parsed metadata read from an artist folder (`artist.json`, `artist.nfo`, `info.json`). */
data class ParsedArtistMetadata(
    val name: String? = null,
    val bio: String? = null,
    val subtitle: String? = null,
)

/** Rich SMB artist profile combining artist folder metadata/avatar with scanned albums and tracks. */
data class SmbArtistProfile(
    val name: String,
    val avatarUrl: String?,
    val bio: String?,
    val subtitle: String?,
    val albums: List<AndroidHomeCard>,
    val tracks: List<AndroidTrack>,
    val relatedArtists: List<AndroidHomeCard>,
)

/**
 * Thread-safe in-memory registry mapping `serverId -> AndroidServerProfile` so
 * [SmbDataSource] inside `PlaybackService` can authenticate without exposing passwords in URIs.
 */
object SmbProfileRegistry {
    private val profiles = ConcurrentHashMap<String, AndroidServerProfile>()

    fun replaceAll(list: List<AndroidServerProfile>) {
        val nextIds = list.filter { it.kind == AndroidServerKind.SMB }.mapTo(HashSet()) { it.id }
        profiles.keys.retainAll(nextIds)
        list.filter { it.kind == AndroidServerKind.SMB }.forEach { srv ->
            profiles[srv.id] = srv
        }
    }

    fun put(profile: AndroidServerProfile) {
        if (profile.kind == AndroidServerKind.SMB && profile.id.isNotBlank()) {
            profiles[profile.id] = profile
        }
    }

    fun get(serverId: String): AndroidServerProfile? = profiles[serverId]
}

/**
 * Native SMB2/SMB3 client for Sonata Android.
 */
object SmbClient {
    private const val TAG = "SonataSmb"
    const val STREAM_SCHEME = "sonata-smb"
    const val DEFAULT_SMB_PORT = 445
    private const val MAX_SCAN_DEPTH = 6
    private const val MAX_SCAN_TRACKS = 1500
    private const val SPEED_TEST_MAX_BYTES = 1024 * 1024
    private const val MAX_ART_BYTES = 8 * 1024 * 1024
    private const val MAX_LYRICS_BYTES = 512 * 1024
    private const val FLAC_HEADER_READ_BYTES = 128 * 1024
    private const val FLAC_PICTURE_READ_BYTES = 768 * 1024
    private const val MAX_FLAC_TAG_READS_PER_FOLDER = 60

    @Volatile
    private var smbArtCacheDir: File? = null

    private val SUPPORTED_AUDIO_EXTS = setOf(
        "flac", "mp3", "m4a", "aac", "opus", "ogg", "oga", "wav", "alac", "aiff", "aif", "wma", "wv", "m4b",
    )

    private val SUPPORTED_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")

    private val GENERIC_CONTAINER_SEGMENTS = setOf(
        "music", "musix", "audio", "media", "library", "share", "songs", "tracks", "flac", "lossless", "mp3",
    )

    private val DISC_FOLDER_REGEX = Regex("^(?:cd|disc|disk)\\s*\\d+$", RegexOption.IGNORE_CASE)

    private val COVER_PRIORITY_BASENAMES = listOf("cover", "folder", "front", "album", "artwork", "thumb")
    private val ARTIST_IMAGE_BASENAMES = listOf("artist", "avatar", "photo", "portrait", "folder", "cover", "thumb")
    private val ARTIST_META_FILENAMES = listOf("artist.json", "artist.nfo", "info.json", "metadata.json")

    private val artistMetaCache = ConcurrentHashMap<String, MutableMap<String, CachedArtistFolderMeta>>()

    private data class CachedArtistFolderMeta(
        val relDir: String,
        val metadata: ParsedArtistMetadata,
        val avatarUrl: String?,
    )

    internal interface CoreParserBridge {
        fun parseFlacHeader(bytes: ByteArray, extractPicture: Boolean): AndroidFlacHeaderMetadata?
        fun parseTtmlLyrics(xml: String): List<AndroidLyricLine>
        fun parseLyricsText(raw: String): List<AndroidLyricLine>
    }

    private object UniFfiCoreParserBridge : CoreParserBridge {
        override fun parseFlacHeader(
            bytes: ByteArray,
            extractPicture: Boolean,
        ): AndroidFlacHeaderMetadata? = uniffi.sonata_android.parseFlacHeader(bytes, extractPicture)

        override fun parseTtmlLyrics(xml: String): List<AndroidLyricLine> =
            uniffi.sonata_android.parseTtmlLyrics(xml)

        override fun parseLyricsText(raw: String): List<AndroidLyricLine> =
            uniffi.sonata_android.parseLyricsText(raw)
    }

    @Volatile
    internal var coreParserBridge: CoreParserBridge = UniFfiCoreParserBridge

    fun initCacheDir(baseCacheDir: File) {
        val dir = File(baseCacheDir, "smb_art")
        dev.sonata.android.data.runCatchingUnit { dir.mkdirs() }
        smbArtCacheDir = dir
    }

    private val summaryCache = ConcurrentHashMap<String, CachedSummary>()

    private data class CachedSummary(
        val summary: ServerSourceSummary,
        val cachedAtMs: Long,
    )

    fun invalidateCache(serverId: String? = null) {
        if (serverId.isNullOrBlank()) {
            summaryCache.clear()
            artistMetaCache.clear()
            measuredTrackBadges.clear()
        } else {
            summaryCache.remove(serverId)
            artistMetaCache.remove(serverId)
            val prefix = "$serverId|"
            measuredTrackBadges.keys.removeIf { it.startsWith(prefix) }
        }
    }

    private fun <K : Any, V : Any> putBounded(
        map: ConcurrentHashMap<K, V>,
        key: K,
        value: V,
        maxSize: Int,
    ) {
        if (map.size >= maxSize && !map.containsKey(key)) {
            val evictCount = (maxSize / 8).coerceAtLeast(1)
            val it = map.keys.iterator()
            var removed = 0
            while (it.hasNext() && removed < evictCount) {
                val _ = it.next()
                it.remove()
                removed++
            }
        }
        map[key] = value
    }

    fun clearArtworkCache() {
        smbArtCacheDir?.listFiles()?.forEach { file ->
            dev.sonata.android.data.runCatchingUnit { file.delete() }
        }
    }

    /**
     * Parses `smb://host[:port]/share[/subpath]`, UNC `\\host\share[\subpath]`, or `host[:port]` + [profile.share].
     */
    fun parseEndpoint(profile: AndroidServerProfile): Result<SmbEndpoint> {
        val rawInput = profile.baseUrl.trim()
        val explicitShare = profile.share?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
        if (rawInput.isBlank()) {
            return Result.failure(IllegalArgumentException("SMB server host is required"))
        }

        var host = ""
        var port = DEFAULT_SMB_PORT
        var parsedShare: String? = null
        var subpathSegments: List<String> = emptyList()

        if (rawInput.startsWith("\\\\") || rawInput.startsWith("//")) {
            val parts = rawInput.trimStart('\\', '/').split('\\', '/').filter { it.isNotBlank() }
            val hostPort = parts.firstOrNull().orEmpty()
            val (h, p) = splitHostPort(hostPort)
            host = h
            port = p
            parsedShare = parts.getOrNull(1)
            subpathSegments = parts.drop(2)
        } else {
            val normalized = if (rawInput.contains("://")) rawInput else "smb://$rawInput"
            val uri = runCatching { URI(normalized) }.getOrElse { err ->
                return Result.failure(IllegalArgumentException("Invalid SMB address: ${err.message}"))
            }
            host = uri.host.orEmpty().trim()
            if (host.isBlank() && uri.authority != null) {
                val (h, p) = splitHostPort(uri.authority.substringAfterLast('@'))
                host = h
                port = p
            } else if (uri.port > 0) {
                port = uri.port
            }
            val pathParts = uri.rawPath.orEmpty()
                .split('/')
                .filter { it.isNotBlank() }
                .map { seg -> runCatching { URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg) }
            if (pathParts.isNotEmpty()) {
                parsedShare = pathParts.first()
                subpathSegments = pathParts.drop(1)
            }
        }

        if (host.isBlank()) {
            return Result.failure(IllegalArgumentException("SMB server hostname or IP is required"))
        }
        val share = (parsedShare?.takeIf { it.isNotBlank() } ?: explicitShare).orEmpty()
        if (share.isBlank()) {
            return Result.failure(IllegalArgumentException("SMB share name is required (e.g. smb://host/music)"))
        }

        return Result.success(
            SmbEndpoint(
                host = host,
                port = port,
                share = share,
                baseSubpath = subpathSegments.joinToString("/"),
                username = profile.username.orEmpty().trim(),
                password = profile.password.orEmpty(),
                domain = profile.domain.orEmpty().trim(),
            ),
        )
    }

    private fun splitHostPort(authority: String): Pair<String, Int> {
        val clean = authority.trim()
        if (clean.startsWith("[")) {
            val closeIdx = clean.indexOf(']')
            if (closeIdx > 1) {
                val ipv6 = clean.substring(1, closeIdx)
                val rem = clean.substring(closeIdx + 1)
                val p = rem.removePrefix(":").toIntOrNull()?.takeIf { it in 1..65535 } ?: DEFAULT_SMB_PORT
                return ipv6 to p
            }
        }
        val lastColon = clean.lastIndexOf(':')
        if (lastColon > 0 && clean.indexOf(':') == lastColon) {
            val p = clean.substring(lastColon + 1).toIntOrNull()
            if (p != null && p in 1..65535) {
                return clean.substring(0, lastColon) to p
            }
        }
        return clean to DEFAULT_SMB_PORT
    }

    /**
     * Assembles a canonical `smb://host[:port]/share[/subpath]` URL from separate UI form fields.
     */
    fun buildBaseUrl(host: String, portText: String, share: String, subpath: String = ""): String {
        val cleanHost = host.trim()
            .removePrefix("smb://")
            .removePrefix("SMB://")
            .trimStart('\\', '/')
            .substringBefore('/')
            .substringBefore('\\')
            .trim()
        val parsedPort = portText.trim().toIntOrNull()?.takeIf { it in 1..65535 && it != DEFAULT_SMB_PORT }
        val hostPart = if (parsedPort != null) "$cleanHost:$parsedPort" else cleanHost
        val cleanShare = share.trim().trim('/', '\\')
        val cleanSub = subpath.trim().trim('/', '\\').replace('\\', '/')
        return buildString {
            append("smb://")
            append(hostPart)
            if (cleanShare.isNotEmpty()) {
                append('/')
                append(cleanShare)
                if (cleanSub.isNotEmpty()) {
                    append('/')
                    append(cleanSub)
                }
            }
        }
    }

    /** Builds a secret-free custom Media3 stream URI for an SMB track. */
    fun buildStreamUri(serverId: String, relativePath: String): String {
        val encodedServer = URLEncoder.encode(serverId, "UTF-8").replace("+", "%20")
        val encoded = URLEncoder.encode(relativePath.trimStart('/'), "UTF-8").replace("+", "%20")
        return "$STREAM_SCHEME://$encodedServer/$encoded"
    }

    /** Parses `sonata-smb://<serverId>/<encodedPath>` back into `(serverId, relativePath)`. */
    fun parseStreamUri(rawUri: String): Pair<String, String>? {
        val parsed = runCatching { URI(rawUri) }.getOrNull() ?: return null
        if (!parsed.scheme.equals(STREAM_SCHEME, ignoreCase = true)) return null
        val rawHost = parsed.rawAuthority?.substringBefore(':') ?: return null
        val serverId = runCatching { URLDecoder.decode(rawHost, "UTF-8") }.getOrDefault(rawHost)
            .takeIf { it.isNotBlank() } ?: return null
        val rawPath = parsed.rawPath?.removePrefix("/").orEmpty()
        if (rawPath.isBlank()) return null
        val decoded = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
        return serverId to decoded
    }

    /** Parses an Android [Uri] `sonata-smb://<serverId>/<encodedPath>` back into `(serverId, relativePath)`. */
    fun parseStreamUri(uri: Uri): Pair<String, String>? = parseStreamUri(uri.toString())

    /** Extracts `(serverId, relativePath)` from `smb:<serverId>:<relativePath>` track IDs. */
    fun parseTrackId(trackId: String): Pair<String, String>? {
        if (!trackId.startsWith("smb:")) return null
        val rest = trackId.removePrefix("smb:")
        val sep = rest.indexOf(':')
        if (sep <= 0 || sep >= rest.lastIndex) return null
        val serverId = rest.substring(0, sep)
        val relPath = rest.substring(sep + 1)
        return serverId to relPath
    }

    /** Infers a clean audio codec badge from an SMB filename without appending server protocol names. */
    fun initialBadgeForPath(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "flac" -> "FLAC"
            "alac" -> "ALAC"
            "wav", "aiff", "aif" -> "PCM"
            "opus" -> "OPUS"
            "ogg", "oga" -> "OGG"
            "mp3" -> "MP3"
            "m4a", "aac", "m4b" -> "AAC"
            "wv" -> "WV"
            else -> ""
        }
    }

    private val measuredTrackBadges = ConcurrentHashMap<String, String>()

    /** Returns a pre-measured quality badge for an SMB track if parsed during folder scan, else codec badge. */
    fun initialBadgeForTrack(serverId: String, relativePath: String): String =
        measuredTrackBadges["$serverId|$relativePath"] ?: initialBadgeForPath(relativePath)

    private fun newConfig(): SmbConfig = SmbConfig.builder()
        .withTimeout(10_000L, TimeUnit.MILLISECONDS)
        .withSoTimeout(15_000L, TimeUnit.MILLISECONDS)
        .build()

    private data class ConnectedSmbShare(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
    ) {
        fun closeQuietly() {
            dev.sonata.android.data.runCatchingUnit { share.close() }
            dev.sonata.android.data.runCatchingUnit { session.close() }
            dev.sonata.android.data.runCatchingUnit { connection.close() }
            dev.sonata.android.data.runCatchingUnit { client.close() }
        }
    }

    private fun connectDiskShare(profile: AndroidServerProfile): Pair<SmbEndpoint, ConnectedSmbShare> {
        val endpoint = parseEndpoint(profile).getOrThrow()
        val client = SMBClient(newConfig())
        var connection: Connection? = null
        var session: Session? = null
        var diskShare: DiskShare? = null
        try {
            connection = client.connect(endpoint.host, endpoint.port)
            val domain = endpoint.domain.ifBlank { null }
            val authCandidates = if (endpoint.username.isBlank() && endpoint.password.isBlank()) {
                listOf(AuthenticationContext.anonymous(), AuthenticationContext.guest())
            } else {
                listOf(AuthenticationContext(endpoint.username, endpoint.password.toCharArray(), domain))
            }
            var lastAuthErr: Throwable? = null
            for (ctx in authCandidates) {
                try {
                    session = connection.authenticate(ctx)
                    lastAuthErr = null
                    break
                } catch (err: Throwable) {
                    lastAuthErr = err
                }
            }
            val activeSession = session ?: throw (lastAuthErr ?: IOException("SMB authentication failed"))
            diskShare = activeSession.connectShare(endpoint.share) as? DiskShare
                ?: throw IOException("SMB share '${endpoint.share}' is not a disk share")
            return endpoint to ConnectedSmbShare(
                client = client,
                connection = connection,
                session = activeSession,
                share = diskShare,
            )
        } catch (err: Throwable) {
            dev.sonata.android.data.runCatchingUnit { diskShare?.close() }
            dev.sonata.android.data.runCatchingUnit { session?.close() }
            dev.sonata.android.data.runCatchingUnit { connection?.close() }
            dev.sonata.android.data.runCatchingUnit { client.close() }
            throw err
        }
    }

    private inline fun <T> withShare(profile: AndroidServerProfile, block: (SmbEndpoint, DiskShare) -> T): T {
        val (endpoint, conn) = connectDiskShare(profile)
        return try {
            block(endpoint, conn.share)
        } finally {
            conn.closeQuietly()
        }
    }

    suspend fun testConnection(profile: AndroidServerProfile): String = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        withShare(profile) { endpoint, diskShare ->
            val rootWinPath = toSmbWinPath(endpoint.baseSubpath, "")
            diskShare.list(rootWinPath)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0).coerceAtLeast(1L)
            "SMB2/3 OK (${endpoint.host}:${endpoint.port}/${endpoint.share}, ${elapsedMs}ms)"
        }
    }

    suspend fun probeHealth(profile: AndroidServerProfile): AndroidServerHealthReport = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        runCatching {
            withShare(profile) { endpoint, diskShare ->
                val rootWinPath = toSmbWinPath(endpoint.baseSubpath, "")
                diskShare.list(rootWinPath)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0).coerceAtLeast(1L)
                AndroidServerHealthReport(
                    alive = true,
                    latencyMs = elapsedMs.toULong(),
                    message = "SMB2/3 (${endpoint.host}:${endpoint.port}/${endpoint.share})",
                )
            }
        }.getOrElse { err ->
            Log.w(TAG, "SMB health check failed for ${profile.id}: ${err.message}")
            AndroidServerHealthReport(
                alive = false,
                latencyMs = null,
                message = err.message ?: "SMB connection failed",
            )
        }
    }

    suspend fun runSpeedTest(profile: AndroidServerProfile): AndroidServerSpeedTestReport = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        runCatching {
            withShare(profile) { endpoint, diskShare ->
                val connectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0).coerceAtLeast(1L)
                val sampleRel = findFirstAudioFile(diskShare, endpoint.baseSubpath, "", 0)
                if (sampleRel == null) {
                    return@withShare AndroidServerSpeedTestReport(
                        alive = true,
                        latencyMs = connectMs.toULong(),
                        downloadMbps = null,
                        bytesTested = 0uL,
                        sampleNote = "Connected (${connectMs}ms), no audio sample found",
                    )
                }
                val winPath = toSmbWinPath(endpoint.baseSubpath, sampleRel)
                val smbFile = diskShare.openFile(
                    winPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
                try {
                    val buf = ByteArray(65_536)
                    var offset = 0L
                    var totalRead = 0L
                    val readStart = System.nanoTime()
                    while (totalRead < SPEED_TEST_MAX_BYTES) {
                        val toRead = min(buf.size, SPEED_TEST_MAX_BYTES - totalRead.toInt())
                        val n = smbFile.read(buf, offset, 0, toRead)
                        if (n <= 0) break
                        offset += n
                        totalRead += n
                    }
                    val readNs = (System.nanoTime() - readStart).coerceAtLeast(1L)
                    val mbps = if (totalRead > 0L) {
                        (totalRead * 8.0) / (readNs / 1_000_000_000.0) / 1_000_000.0
                    } else {
                        null
                    }
                    AndroidServerSpeedTestReport(
                        alive = true,
                        latencyMs = connectMs.toULong(),
                        downloadMbps = mbps,
                        bytesTested = totalRead.toULong(),
                        sampleNote = "${totalRead / 1024} KB sampled from ${sampleRel.substringAfterLast('/')}",
                    )
                } finally {
                    dev.sonata.android.data.runCatchingUnit { smbFile.close() }
                }
            }
        }.getOrElse { err ->
            Log.w(TAG, "SMB speed test failed for ${profile.id}: ${err.message}")
            AndroidServerSpeedTestReport(
                alive = false,
                latencyMs = 0uL,
                downloadMbps = null,
                bytesTested = 0uL,
                sampleNote = err.message ?: "SMB speed test failed",
            )
        }
    }

    suspend fun listFolder(profile: AndroidServerProfile, relativePath: String?): SmbDirectoryListing =
        withContext(Dispatchers.IO) {
            withShare(profile) { endpoint, diskShare ->
                listFolderInternal(profile, endpoint, diskShare, relativePath.orEmpty())
            }
        }

    suspend fun scanSummary(
        profile: AndroidServerProfile,
        forceRefresh: Boolean = false,
    ): ServerSourceSummary = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            summaryCache[profile.id]?.let { cached ->
                if (now - cached.cachedAtMs < 5 * 60_000L) {
                    return@withContext cached.summary
                }
            }
        }
        val strings = SonataStringsResolver.current()
        val tracks = ArrayList<AndroidTrack>()
        val albumsMap = LinkedHashMap<String, MutableList<AndroidTrack>>()
        val artistsMap = LinkedHashMap<String, MutableList<AndroidTrack>>()
        val discoveredArtistMeta = LinkedHashMap<String, CachedArtistFolderMeta>()

        withShare(profile) { endpoint, diskShare ->
            fun walk(relDir: String, depth: Int) {
                if (depth > MAX_SCAN_DEPTH || tracks.size >= MAX_SCAN_TRACKS) return
                val listing = listFolderInternal(profile, endpoint, diskShare, relDir)
                if (listing.folders.isNotEmpty() && relDir.isNotBlank()) {
                    val folderMeta = readArtistFolderMetadata(profile, endpoint, diskShare, relDir)
                    if (folderMeta != null) {
                        val folderKey = relDir.substringAfterLast('/').trim().lowercase(Locale.ROOT)
                        if (folderKey.isNotEmpty()) {
                            discoveredArtistMeta.putIfAbsent(folderKey, folderMeta)
                        }
                        folderMeta.metadata.name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let {
                            discoveredArtistMeta.putIfAbsent(it, folderMeta)
                        }
                    }
                }
                if (listing.tracks.isNotEmpty()) {
                    tracks.addAll(listing.tracks.take(MAX_SCAN_TRACKS - tracks.size))
                    val albumKey = relDir.ifBlank { listing.tracks.first().album }
                    albumsMap.getOrPut(albumKey) { ArrayList() }.addAll(listing.tracks)
                    listing.tracks.forEach { t ->
                        val artistName = t.artist.ifBlank { strings.unknownArtist }
                        artistsMap.getOrPut(artistName) { ArrayList() }.add(t)
                    }
                }
                listing.folders.forEach { dir ->
                    if (tracks.size < MAX_SCAN_TRACKS) {
                        walk(dir.id, depth + 1)
                    }
                }
            }
            walk("", 0)
        }
        putBounded(artistMetaCache, profile.id, ConcurrentHashMap(discoveredArtistMeta), MAX_ARTIST_META_SERVERS)

        val isUnknownAlbum: (String) -> Boolean = { value ->
            value.isBlank() ||
                value.equals(strings.unknownAlbum, ignoreCase = true) ||
                value.equals(EnglishSonataStrings.unknownAlbum, ignoreCase = true)
        }
        val isUnknownArtist: (String) -> Boolean = { value ->
            value.isBlank() ||
                value.equals(strings.unknownArtist, ignoreCase = true) ||
                value.equals(EnglishSonataStrings.unknownArtist, ignoreCase = true)
        }
        val albums = albumsMap.entries.map { (key, list) ->
            val firstTrack = list.firstOrNull()
            val title = firstTrack?.album
                ?.takeUnless(isUnknownAlbum)
                ?: key.substringAfterLast('/').ifBlank { strings.unknownAlbum }
            val subtitle = firstTrack?.artist?.takeUnless(isUnknownArtist)
                ?: strings.servers.serverTracksCount(list.size)
            val coverThumb = list.firstNotNullOfOrNull { it.thumbnailUrl }
            AndroidHomeCard(
                kind = AndroidHomeCardKind.ALBUM,
                id = "smb:${profile.id}:dir:$key",
                title = title,
                subtitle = subtitle,
                thumbnailUrl = coverThumb,
                track = firstTrack,
            )
        }
        val artists = artistsMap.entries.map { (name, list) ->
            val meta = discoveredArtistMeta[name.trim().lowercase(Locale.ROOT)]
            AndroidHomeCard(
                kind = AndroidHomeCardKind.ARTIST,
                id = "smb:${profile.id}:artist:$name",
                title = meta?.metadata?.name ?: name,
                subtitle = meta?.metadata?.subtitle ?: strings.servers.serverTracksCount(list.size),
                thumbnailUrl = meta?.avatarUrl ?: list.firstNotNullOfOrNull { it.thumbnailUrl },
                track = list.firstOrNull(),
            )
        }
        val summary = ServerSourceSummary(
            serverId = profile.id,
            albums = albums,
            playlists = emptyList(),
            artists = artists,
            tracks = tracks,
            loading = false,
            error = null,
        )
        putBounded(summaryCache, profile.id, CachedSummary(summary, System.currentTimeMillis()), MAX_SUMMARY_CACHE_ENTRIES)
        summary
    }

    /**
     * Parses artist metadata from JSON (`artist.json`, `info.json`, `metadata.json`) or XML (`artist.nfo`).
     */
    fun parseArtistMetadataText(raw: String, isXml: Boolean = false): ParsedArtistMetadata {
        val cleaned = raw.trim().removePrefix("\uFEFF")
        if (cleaned.isEmpty()) return ParsedArtistMetadata()

        if (!isXml && cleaned.startsWith("{")) {
            return runCatching {
                val obj = JSONObject(cleaned)
                val name = obj.optString("name").trim().ifBlank { null }
                val bio = obj.optString("bio")
                    .ifBlank { obj.optString("biography") }
                    .ifBlank { obj.optString("description") }
                    .trim()
                    .ifBlank { null }
                val genre = obj.optString("genre").trim().ifBlank { null }
                val origin = obj.optString("origin")
                    .ifBlank { obj.optString("country") }
                    .ifBlank { obj.optString("formed") }
                    .trim()
                    .ifBlank { null }
                val subtitle = obj.optString("subtitle").trim().ifBlank { null }
                    ?: listOfNotNull(genre, origin).joinToString(" · ").ifBlank { null }
                ParsedArtistMetadata(name = name, bio = bio, subtitle = subtitle)
            }.getOrDefault(ParsedArtistMetadata())
        }

        fun xmlTag(tag: String): String? {
            val regex = Regex("""<$tag\b[^>]*>(.*?)</$tag>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            return regex.find(cleaned)?.groupValues?.getOrNull(1)
                ?.replace("<![CDATA[", "")
                ?.replace("]]>", "")
                ?.trim()
                ?.ifBlank { null }
        }

        val name = xmlTag("name")
        val bio = xmlTag("biography") ?: xmlTag("plot") ?: xmlTag("description")
        val genre = xmlTag("genre")
        val origin = xmlTag("origin") ?: xmlTag("formed") ?: xmlTag("country")
        val subtitle = listOfNotNull(genre, origin).joinToString(" · ").ifBlank { null }
        return ParsedArtistMetadata(name = name, bio = bio, subtitle = subtitle)
    }

    private fun readArtistFolderMetadata(
        profile: AndroidServerProfile,
        endpoint: SmbEndpoint,
        diskShare: DiskShare,
        relDir: String,
    ): CachedArtistFolderMeta? {
        val cleanRel = relDir.trim('/', '\\').replace('\\', '/')
        val winDir = toSmbWinPath(endpoint.baseSubpath, cleanRel)
        val entries = runCatching { diskShare.list(winDir) }.getOrNull() ?: return null

        val imageFiles = ArrayList<String>()
        var metaFileName: String? = null

        for (entry in entries) {
            val name = entry.fileName ?: continue
            if (name.startsWith(".")) continue
            val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            if (isDir) continue
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext in SUPPORTED_IMAGE_EXTS) {
                imageFiles += name
            } else if (metaFileName == null && ARTIST_META_FILENAMES.any { it.equals(name, ignoreCase = true) }) {
                metaFileName = name
            }
        }

        if (imageFiles.isEmpty() && metaFileName == null) return null

        val chosenImage = ARTIST_IMAGE_BASENAMES.firstNotNullOfOrNull { base ->
            imageFiles.firstOrNull { it.substringBeforeLast('.').equals(base, ignoreCase = true) }
        } ?: imageFiles.firstOrNull()

        val avatarUri = chosenImage?.let { imgName ->
            val ext = imgName.substringAfterLast('.', "jpg").lowercase(Locale.ROOT)
            val cacheKey = "${profile.id}|$winDir|artist|$imgName"
            cachedArtworkUriIfExists(cacheKey, ext) ?: runCatching {
                val imgRel = if (cleanRel.isBlank()) imgName else "$cleanRel/$imgName"
                val imgBytes = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, imgRel), MAX_ART_BYTES)
                cacheArtworkBytes(cacheKey, ext, imgBytes)
            }.getOrNull()
        }

        val parsedMeta = metaFileName?.let { mName ->
            runCatching {
                val metaRel = if (cleanRel.isBlank()) mName else "$cleanRel/$mName"
                val raw = String(readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, metaRel), 64 * 1024), StandardCharsets.UTF_8)
                parseArtistMetadataText(raw, isXml = mName.endsWith(".nfo", ignoreCase = true))
            }.getOrNull()
        } ?: ParsedArtistMetadata()

        return CachedArtistFolderMeta(
            relDir = cleanRel,
            metadata = parsedMeta,
            avatarUrl = avatarUri,
        )
    }

    /**
     * Builds a rich [SmbArtistProfile] (avatar, bio, subtitle, albums, tracks, related artists) for [artistName].
     */
    suspend fun fetchArtistProfile(profile: AndroidServerProfile, artistName: String): SmbArtistProfile? =
        withContext(Dispatchers.IO) {
            val targetName = artistName.trim()
            if (targetName.isEmpty()) return@withContext null
            val summary = scanSummary(profile)
            val matchedTracks = summary.tracks.filter { it.artist.equals(targetName, ignoreCase = true) }
            val matchedAlbums = summary.albums.filter {
                it.subtitle.equals(targetName, ignoreCase = true) ||
                    matchedTracks.any { tr -> tr.albumId != null && tr.albumId == it.id }
            }
            val metaKey = targetName.lowercase(Locale.ROOT)
            var cachedFolderMeta = artistMetaCache[profile.id]?.get(metaKey)
            if (cachedFolderMeta == null && matchedTracks.isNotEmpty()) {
                val firstTrackAlbumDir = matchedTracks.firstNotNullOfOrNull { it.albumId }
                    ?.removePrefix("smb:${profile.id}:dir:")
                    ?.trim('/')
                val parentArtistDir = firstTrackAlbumDir?.substringBeforeLast('/', "")?.takeIf { '/' in firstTrackAlbumDir }
                if (!parentArtistDir.isNullOrBlank()) {
                    cachedFolderMeta = runCatching {
                        withShare(profile) { endpoint, diskShare ->
                            readArtistFolderMetadata(profile, endpoint, diskShare, parentArtistDir)
                        }
                    }.getOrNull()?.also { fetched ->
                        val map = artistMetaCache.getOrPut(profile.id) { ConcurrentHashMap() }
                        if (map.size < MAX_ARTIST_META_PER_SERVER) {
                            map[metaKey] = fetched
                        }
                    }
                }
            }

            if (matchedTracks.isEmpty() && matchedAlbums.isEmpty() && cachedFolderMeta == null) {
                return@withContext null
            }

            val resolvedName = cachedFolderMeta?.metadata?.name
                ?: matchedTracks.firstOrNull()?.artist?.takeIf { it.isNotBlank() }
                ?: targetName
            val avatar = cachedFolderMeta?.avatarUrl
                ?: matchedAlbums.firstNotNullOfOrNull { it.thumbnailUrl }
                ?: matchedTracks.firstNotNullOfOrNull { it.thumbnailUrl }
            val related = summary.artists.filterNot { it.title.equals(resolvedName, ignoreCase = true) }

            SmbArtistProfile(
                name = resolvedName,
                avatarUrl = avatar,
                bio = cachedFolderMeta?.metadata?.bio,
                subtitle = cachedFolderMeta?.metadata?.subtitle,
                albums = matchedAlbums,
                tracks = matchedTracks,
                relatedArtists = related,
            )
        }

    suspend fun getAlbumTracks(profile: AndroidServerProfile, cardId: String): List<AndroidTrack> =
        withContext(Dispatchers.IO) {
            val prefix = "smb:${profile.id}:dir:"
            if (cardId.startsWith(prefix)) {
                val relDir = cardId.removePrefix(prefix).takeUnless { it == profile.name }.orEmpty()
                return@withContext listFolder(profile, relDir).tracks
            }
            val artistPrefix = "smb:${profile.id}:artist:"
            if (cardId.startsWith(artistPrefix)) {
                val targetArtist = cardId.removePrefix(artistPrefix)
                val summary = scanSummary(profile)
                return@withContext summary.tracks.filter {
                    it.artist.equals(targetArtist, ignoreCase = true)
                }
            }
            emptyList()
        }

    suspend fun searchTracks(profile: AndroidServerProfile, query: String): AndroidServerSearchResult =
        withContext(Dispatchers.IO) {
            val q = query.trim()
            val summary = scanSummary(profile)
            if (q.isBlank()) {
                return@withContext AndroidServerSearchResult(
                    tracks = summary.tracks.take(40),
                    albums = summary.albums.take(20),
                    artists = summary.artists.take(20),
                    playlists = emptyList(),
                )
            }
            val matchedTracks = summary.tracks.filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.artist.contains(q, ignoreCase = true) ||
                    it.album.contains(q, ignoreCase = true) ||
                    it.id.contains(q, ignoreCase = true)
            }.take(40)
            val matchedAlbums = summary.albums.filter {
                it.title.contains(q, ignoreCase = true) ||
                    it.subtitle.contains(q, ignoreCase = true)
            }.take(20)
            val matchedArtists = summary.artists.filter {
                it.title.contains(q, ignoreCase = true)
            }.take(20)
            AndroidServerSearchResult(
                tracks = matchedTracks,
                albums = matchedAlbums,
                artists = matchedArtists,
                playlists = emptyList(),
            )
        }

    private fun findFirstAudioFile(
        diskShare: DiskShare,
        baseSubpath: String,
        relDir: String,
        depth: Int,
    ): String? {
        if (depth > 4) return null
        val winPath = toSmbWinPath(baseSubpath, relDir)
        val entries = runCatching { diskShare.list(winPath) }.getOrNull() ?: return null
        val subdirs = ArrayList<String>()
        for (entry in entries) {
            val name = entry.fileName ?: continue
            if (name == "." || name == ".." || name.startsWith(".")) continue
            val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            val childRel = if (relDir.isBlank()) name else "$relDir/$name"
            if (isDir) {
                subdirs += childRel
            } else if (isSupportedAudioFile(name)) {
                return childRel
            }
        }
        for (dir in subdirs) {
            val found = findFirstAudioFile(diskShare, baseSubpath, dir, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private data class FolderSidecarMetadata(
        val artist: String? = null,
        val album: String? = null,
    )

    data class FlacHeaderMetadata(
        val title: String? = null,
        val artist: String? = null,
        val albumArtist: String? = null,
        val album: String? = null,
        val durationSecs: Long? = null,
        val exactDurationSecs: Double? = null,
        val sampleRateHz: Int = 0,
        val channels: Int = 0,
        val bitsPerSample: Int = 0,
        val lyrics: String? = null,
        val pictureMime: String? = null,
        val pictureBytes: ByteArray? = null,
        val hasPictureBlock: Boolean = false,
    )

    /**
     * Parses FLAC `STREAMINFO`, `VORBIS_COMMENT`, and optional bounded `PICTURE` metadata blocks
     * via the shared `sonata-core` Rust parser over UniFFI.
     */
    fun parseFlacHeader(
        bytes: ByteArray,
        extractPicture: Boolean = true,
    ): FlacHeaderMetadata? {
        if (bytes.size < 8) return null
        val parsed = coreParserBridge.parseFlacHeader(bytes, extractPicture) ?: return null
        return FlacHeaderMetadata(
            title = parsed.title,
            artist = parsed.artist,
            albumArtist = parsed.albumArtist,
            album = parsed.album,
            durationSecs = parsed.durationSecs?.toLong(),
            exactDurationSecs = parsed.exactDurationSecs,
            sampleRateHz = parsed.sampleRateHz.toInt(),
            channels = parsed.channels.toInt(),
            bitsPerSample = parsed.bitsPerSample.toInt(),
            lyrics = parsed.lyrics,
            pictureMime = parsed.pictureMime,
            pictureBytes = parsed.pictureBytes,
            hasPictureBlock = parsed.hasPictureBlock,
        )
    }

    /**
     * Parses Apple-style TTML XML lyrics via the shared `sonata-core` Rust parser over UniFFI.
     */
    fun parseTtmlLyrics(xml: String): List<AndroidLyricLine> =
        coreParserBridge.parseTtmlLyrics(xml)

    /**
     * Parses TTML XML, enhanced/standard LRC, or plain lyrics text via `sonata-core` over UniFFI.
     */
    fun parseLyricsText(raw: String): List<AndroidLyricLine> =
        coreParserBridge.parseLyricsText(raw)

    /**
     * Fetches synced `.ttml` / `.lrc` / `.txt` sidecar lyrics from the track's SMB folder or
     * embedded FLAC Vorbis tags.
     */
    suspend fun fetchLyrics(profile: AndroidServerProfile, relativePath: String): List<AndroidLyricLine> =
        withContext(Dispatchers.IO) {
            val cleanRel = relativePath.trim('/', '\\').replace('\\', '/')
            if (cleanRel.isEmpty()) return@withContext emptyList()
            runCatching {
                withShare(profile) { endpoint, diskShare ->
                    val folderRel = cleanRel.substringBeforeLast('/', "").takeIf { '/' in cleanRel }.orEmpty()
                    val fileName = cleanRel.substringAfterLast('/')
                    val fileStem = fileName.substringBeforeLast('.')
                    val cleanStem = cleanTrackTitle(fileName)
                    val winDir = toSmbWinPath(endpoint.baseSubpath, folderRel)
                    val entries = diskShare.list(winDir)

                    val lyricFiles = entries.mapNotNull { entry ->
                        val name = entry.fileName ?: return@mapNotNull null
                        val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                        if (isDir || name.startsWith(".")) return@mapNotNull null
                        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (ext == "ttml" || ext == "lrc" || ext == "txt") name else null
                    }
                    val audioCount = entries.count { entry ->
                        val name = entry.fileName ?: return@count false
                        val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                        !isDir && isSupportedAudioFile(name)
                    }

                    val chosenLyricFile = lyricFiles.firstOrNull {
                        it.substringBeforeLast('.').equals(fileStem, ignoreCase = true) &&
                            it.endsWith(".ttml", ignoreCase = true)
                    } ?: lyricFiles.firstOrNull {
                        it.substringBeforeLast('.').equals(cleanStem, ignoreCase = true) &&
                            it.endsWith(".ttml", ignoreCase = true)
                    } ?: lyricFiles.firstOrNull {
                        it.substringBeforeLast('.').equals(fileStem, ignoreCase = true) &&
                            it.endsWith(".lrc", ignoreCase = true)
                    } ?: lyricFiles.firstOrNull {
                        it.substringBeforeLast('.').equals(cleanStem, ignoreCase = true) &&
                            it.endsWith(".lrc", ignoreCase = true)
                    } ?: lyricFiles.firstOrNull {
                        it.substringBeforeLast('.').equals(fileStem, ignoreCase = true) ||
                            it.substringBeforeLast('.').equals(cleanStem, ignoreCase = true)
                    } ?: lyricFiles.firstOrNull {
                        it.equals("lyrics.ttml", ignoreCase = true)
                    } ?: lyricFiles.firstOrNull {
                        it.equals("lyrics.lrc", ignoreCase = true)
                    } ?: lyricFiles.singleOrNull { it.endsWith(".ttml", ignoreCase = true) && audioCount == 1 }
                        ?: lyricFiles.singleOrNull { it.endsWith(".lrc", ignoreCase = true) && audioCount == 1 }

                    if (chosenLyricFile != null) {
                        val lyricRel = if (folderRel.isBlank()) chosenLyricFile else "$folderRel/$chosenLyricFile"
                        val rawBytes = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, lyricRel), MAX_LYRICS_BYTES)
                        val parsed = parseLyricsText(String(rawBytes, StandardCharsets.UTF_8))
                        if (parsed.isNotEmpty()) return@withShare parsed
                    }

                    if (fileName.endsWith(".flac", ignoreCase = true)) {
                        val prefix = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, cleanRel), FLAC_HEADER_READ_BYTES)
                        val flacMeta = parseFlacHeader(prefix, extractPicture = false)
                        val embeddedLyrics = flacMeta?.lyrics?.let { parseLyricsText(it) }.orEmpty()
                        if (embeddedLyrics.isNotEmpty()) return@withShare embeddedLyrics
                    }

                    emptyList()
                }
            }.getOrDefault(emptyList())
        }

    private fun readFileBytes(
        diskShare: DiskShare,
        winPath: String,
        maxBytes: Int,
    ): ByteArray {
        val smbFile = diskShare.openFile(
            winPath,
            EnumSet.of(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        try {
            val out = ByteArrayOutputStream(min(maxBytes, 16_384))
            val buf = ByteArray(32_768)
            var offset = 0L
            while (offset < maxBytes) {
                val toRead = min(buf.size, maxBytes - offset.toInt())
                val n = smbFile.read(buf, offset, 0, toRead)
                if (n <= 0) break
                out.write(buf, 0, n)
                offset += n
            }
            return out.toByteArray()
        } finally {
            dev.sonata.android.data.runCatchingUnit { smbFile.close() }
        }
    }

    private fun cacheArtworkBytes(cacheKey: String, ext: String, bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val dir = smbArtCacheDir ?: return null
        dev.sonata.android.data.runCatchingUnit { if (!dir.exists()) dir.mkdirs() }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val safeExt = ext.lowercase(Locale.ROOT).takeIf { it in SUPPORTED_IMAGE_EXTS } ?: "jpg"
        val outFile = File(dir, "$digest.$safeExt")
        if (!outFile.isFile || outFile.length() == 0L) {
            runCatching {
                val tmp = File(dir, "$digest.$safeExt.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(outFile)) {
                    outFile.writeBytes(bytes)
                    tmp.delete()
                }
            }.getOrElse { return null }
        }
        return outFile.toURI().toString()
    }

    private fun cachedArtworkUriIfExists(cacheKey: String, ext: String): String? {
        val dir = smbArtCacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(cacheKey.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val safeExt = ext.lowercase(Locale.ROOT).takeIf { it in SUPPORTED_IMAGE_EXTS } ?: "jpg"
        val outFile = File(dir, "$digest.$safeExt")
        return if (outFile.isFile && outFile.length() > 0L) outFile.toURI().toString() else null
    }

    private fun listFolderInternal(
        profile: AndroidServerProfile,
        endpoint: SmbEndpoint,
        diskShare: DiskShare,
        relDir: String,
    ): SmbDirectoryListing {
        val cleanRel = relDir.trim('/', '\\').replace('\\', '/')
        val winPath = toSmbWinPath(endpoint.baseSubpath, cleanRel)
        val entries = diskShare.list(winPath)
        val folders = ArrayList<AndroidServerLibrary>()
        val tracks = ArrayList<AndroidTrack>()

        val sorted = entries
            .filter {
                val name = it.fileName
                !name.isNullOrBlank() && name != "." && name != ".." && !name.startsWith(".")
            }
            .sortedBy { it.fileName.lowercase(Locale.ROOT) }

        val dirNames = ArrayList<String>()
        val audioFileNames = ArrayList<String>()
        val audioFileSizes = HashMap<String, Long>()
        val imageFileNames = ArrayList<String>()
        var jsonMetaName: String? = null

        for (entry in sorted) {
            val name = entry.fileName
            val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
            if (isDir) {
                dirNames += name
            } else {
                val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                when {
                    isSupportedAudioFile(name) -> {
                        audioFileNames += name
                        if (entry.endOfFile > 0L) {
                            audioFileSizes[name] = entry.endOfFile
                        }
                    }
                    ext in SUPPORTED_IMAGE_EXTS -> imageFileNames += name
                    name.equals("metadata.json", ignoreCase = true) || name.equals("album.json", ignoreCase = true) -> {
                        if (jsonMetaName == null) jsonMetaName = name
                    }
                }
            }
        }

        for (name in dirNames) {
            val childRel = if (cleanRel.isBlank()) name else "$cleanRel/$name"
            folders += AndroidServerLibrary(id = childRel, name = name, kind = "folder")
        }

        val folderMeta = jsonMetaName?.let { metaName ->
            runCatching {
                val metaRel = if (cleanRel.isBlank()) metaName else "$cleanRel/$metaName"
                val raw = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, metaRel), 64 * 1024)
                val obj = JSONObject(String(raw, StandardCharsets.UTF_8))
                FolderSidecarMetadata(
                    artist = obj.optString("albumArtist").ifBlank { obj.optString("artist") }.ifBlank { null },
                    album = obj.optString("album").ifBlank { null },
                )
            }.getOrNull()
        }

        val folderCoverName = COVER_PRIORITY_BASENAMES.firstNotNullOfOrNull { targetBase ->
            imageFileNames.firstOrNull { it.substringBeforeLast('.').equals(targetBase, ignoreCase = true) }
        } ?: imageFileNames.firstOrNull()

        val imageCacheByName = HashMap<String, String>()
        fun resolveImageUri(imgName: String): String? {
            imageCacheByName[imgName]?.let { return it }
            val ext = imgName.substringAfterLast('.', "jpg").lowercase(Locale.ROOT)
            val cacheKey = "${profile.id}|$winPath|$imgName"
            val uri = cachedArtworkUriIfExists(cacheKey, ext)
                ?: runCatching {
                    val imgRel = if (cleanRel.isBlank()) imgName else "$cleanRel/$imgName"
                    val imgBytes = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, imgRel), MAX_ART_BYTES)
                    cacheArtworkBytes(cacheKey, ext, imgBytes)
                }.getOrNull()
            if (uri != null) {
                imageCacheByName[imgName] = uri
            }
            return uri
        }

        val defaultFolderCoverUri = folderCoverName?.let { resolveImageUri(it) }
        val (inferredArtist, inferredAlbum) = inferArtistAndAlbum(cleanRel)
        var flacReads = 0

        for (name in audioFileNames) {
            val childRel = if (cleanRel.isBlank()) name else "$cleanRel/$name"
            val stem = name.substringBeforeLast('.')
            val perTrackImage = imageFileNames.firstOrNull {
                it.substringBeforeLast('.').equals(stem, ignoreCase = true)
            }
            var thumbnailUri = perTrackImage?.let { resolveImageUri(it) } ?: defaultFolderCoverUri

            var flacMeta: FlacHeaderMetadata? = null
            if (name.endsWith(".flac", ignoreCase = true) && flacReads < MAX_FLAC_TAG_READS_PER_FOLDER) {
                flacReads += 1
                flacMeta = runCatching {
                    val headerBytes = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, childRel), FLAC_HEADER_READ_BYTES)
                    val initial = parseFlacHeader(headerBytes, extractPicture = thumbnailUri == null)
                    if (thumbnailUri == null && initial?.hasPictureBlock == true && initial.pictureBytes == null) {
                        val bigger = readFileBytes(diskShare, toSmbWinPath(endpoint.baseSubpath, childRel), FLAC_PICTURE_READ_BYTES)
                        parseFlacHeader(bigger, extractPicture = true) ?: initial
                    } else {
                        initial
                    }
                }.getOrNull()
            }

            if (thumbnailUri == null && flacMeta?.pictureBytes != null) {
                val picExt = when (flacMeta.pictureMime?.lowercase(Locale.ROOT)) {
                    "image/png" -> "png"
                    "image/webp" -> "webp"
                    else -> "jpg"
                }
                thumbnailUri = cacheArtworkBytes("${profile.id}|$childRel|embedded", picExt, flacMeta.pictureBytes)
            }

            val resolvedTitle = flacMeta?.title?.takeIf { it.isNotBlank() } ?: cleanTrackTitle(name)
            val resolvedArtist = flacMeta?.artist?.takeIf { it.isNotBlank() }
                ?: flacMeta?.albumArtist?.takeIf { it.isNotBlank() }
                ?: folderMeta?.artist?.takeIf { it.isNotBlank() }
                ?: inferredArtist
            val resolvedAlbum = flacMeta?.album?.takeIf { it.isNotBlank() }
                ?: folderMeta?.album?.takeIf { it.isNotBlank() }
                ?: inferredAlbum

            val fileSizeBytes = audioFileSizes[name] ?: 0L
            if (fileSizeBytes > 0L) {
                val durSecs = flacMeta?.exactDurationSecs
                    ?: flacMeta?.durationSecs?.takeIf { it > 0L }?.toDouble()
                    ?: 0.0
                val kbps = if (durSecs > 0.0) {
                    computeMeasuredBitrateKbps(fileSizeBytes, (durSecs * 1000.0).toLong())
                } else {
                    0
                }
                val codec = initialBadgeForPath(name)
                if (codec.isNotEmpty() && (kbps > 0 || (flacMeta?.sampleRateHz ?: 0) > 0)) {
                    val preBadge = formatMeasuredAudioBadge(
                        codec = codec,
                        bitrateKbps = kbps,
                        sampleRateHz = flacMeta?.sampleRateHz ?: 0,
                        bitDepthBits = flacMeta?.bitsPerSample ?: 0,
                    )
                    if (preBadge.isNotBlank()) {
                        putBounded(measuredTrackBadges, "${profile.id}|$childRel", preBadge, MAX_MEASURED_BADGE_ENTRIES)
                    }
                }
            }

            tracks += AndroidTrack(
                id = "smb:${profile.id}:$childRel",
                title = resolvedTitle,
                artist = resolvedArtist,
                album = resolvedAlbum,
                durationSecs = flacMeta?.durationSecs?.takeIf { it > 0L }?.toULong(),
                thumbnailUrl = thumbnailUri,
                liked = false,
                albumId = if (cleanRel.isNotBlank()) "smb:${profile.id}:dir:$cleanRel" else null,
                isExplicit = false,
            )
        }
        return SmbDirectoryListing(folders = folders, tracks = tracks)
    }

    private fun isSupportedAudioFile(filename: String): Boolean {
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in SUPPORTED_AUDIO_EXTS
    }

    private fun cleanTrackTitle(filename: String): String {
        val noExt = filename.substringBeforeLast('.')
        return noExt.replace(Regex("^\\d{1,3}\\s*[-.]\\s*"), "").trim().ifBlank { noExt }
    }

    /**
     * Infers `(Artist, Album)` from an SMB folder path while skipping generic share/root folders
     * (e.g. `Music/Eminem/MMLP` -> `("Eminem", "MMLP")`, never falling back to a server name).
     */
    internal fun inferArtistAndAlbum(
        relDir: String,
        strings: SonataStrings = SonataStringsResolver.current(),
    ): Pair<String, String> {
        val parts = relDir.split('/', '\\')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .dropWhile { it.lowercase(Locale.ROOT) in GENERIC_CONTAINER_SEGMENTS }
            .toMutableList()
        if (parts.size >= 3 && DISC_FOLDER_REGEX.matches(parts.last())) {
            parts.removeAt(parts.lastIndex)
        }
        return when {
            parts.size >= 2 -> parts[parts.size - 2] to parts.last()
            parts.size == 1 -> strings.unknownArtist to parts.first()
            else -> strings.unknownArtist to strings.unknownAlbum
        }
    }

    internal fun toSmbWinPath(baseSubpath: String, relPath: String): String {
        val parts = (baseSubpath.split('/', '\\') + relPath.split('/', '\\'))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        for (segment in parts) {
            require(segment != "." && segment != ".." && !segment.contains(':') && !segment.contains('\u0000')) {
                "Invalid SMB path segment: '$segment'"
            }
        }
        return parts.joinToString("\\")
    }

    /**
     * Opens an SMB file stream handle for Media3 [SmbDataSource].
     */
    internal fun openReadSession(profile: AndroidServerProfile, relativePath: String): OpenSmbFileHandle {
        val (endpoint, conn) = connectDiskShare(profile)
        var smbFile: SmbFile? = null
        try {
            val winPath = toSmbWinPath(endpoint.baseSubpath, relativePath)
            smbFile = conn.share.openFile(
                winPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            )
            val totalBytes = smbFile.fileInformation.standardInformation.endOfFile
            return OpenSmbFileHandle(
                client = conn.client,
                connection = conn.connection,
                session = conn.session,
                share = conn.share,
                file = smbFile,
                length = totalBytes,
            )
        } catch (err: Throwable) {
            dev.sonata.android.data.runCatchingUnit { smbFile?.close() }
            conn.closeQuietly()
            throw err
        }
    }

    private const val MAX_SUMMARY_CACHE_ENTRIES = 64
    private const val MAX_ARTIST_META_SERVERS = 32
    private const val MAX_ARTIST_META_PER_SERVER = 256
    private const val MAX_MEASURED_BADGE_ENTRIES = 2_048

    internal data class OpenSmbFileHandle(
        val client: SMBClient,
        val connection: Connection,
        val session: Session,
        val share: DiskShare,
        val file: SmbFile,
        val length: Long,
    ) : AutoCloseable {
        override fun close() {
            dev.sonata.android.data.runCatchingUnit { file.close() }
            dev.sonata.android.data.runCatchingUnit { share.close() }
            dev.sonata.android.data.runCatchingUnit { session.close() }
            dev.sonata.android.data.runCatchingUnit { connection.close() }
            dev.sonata.android.data.runCatchingUnit { client.close() }
        }
    }
}

/**
 * Seekable Media3 [DataSource] streaming audio directly from SMB2/SMB3 shares via `sonata-smb://`.
 */
@OptIn(UnstableApi::class)
class SmbDataSource : BaseDataSource(/* isNetwork = */ true) {
    private var currentUri: Uri? = null
    private var handle: SmbClient.OpenSmbFileHandle? = null
    private var totalLength: Long = C.LENGTH_UNSET.toLong()
    private var position: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()
    private var opened: Boolean = false

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        currentUri = uri
        val (serverId, relPath) = SmbClient.parseStreamUri(uri)
            ?: throw IOException("Invalid SMB stream URI: $uri")
        val profile = SmbProfileRegistry.get(serverId)
            ?: throw IOException("SMB server '$serverId' is not configured")

        transferInitializing(dataSpec)
        val openHandle = try {
            SmbClient.openReadSession(profile, relPath)
        } catch (err: IOException) {
            throw err
        } catch (err: Throwable) {
            throw IOException("Failed to open SMB file: ${err.message}", err)
        }

        handle = openHandle
        val totalLen = openHandle.length
        totalLength = totalLen
        if (totalLen > 0L) {
            PlaybackService.recordMeasuredContentBytes(uri.toString(), totalLen)
        }
        if (dataSpec.position > totalLen) {
            close()
            throw EOFException("Requested offset ${dataSpec.position} beyond EOF $totalLen")
        }
        position = dataSpec.position
        bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            dataSpec.length
        } else {
            (totalLen - position).coerceAtLeast(0L)
        }
        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val activeFile = handle?.file ?: return C.RESULT_END_OF_INPUT

        val toRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            min(length.toLong(), bytesRemaining).toInt()
        }
        if (toRead <= 0) return C.RESULT_END_OF_INPUT

        val readBytes = try {
            activeFile.read(buffer, position, offset, toRead)
        } catch (err: Throwable) {
            throw IOException("SMB read error at $position: ${err.message}", err)
        }
        if (readBytes <= 0) {
            return C.RESULT_END_OF_INPUT
        }
        position += readBytes
        if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
            bytesRemaining = (bytesRemaining - readBytes).coerceAtLeast(0L)
        }
        bytesTransferred(readBytes)
        return readBytes
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (totalLength > 0L) mapOf("Content-Length" to listOf(totalLength.toString())) else emptyMap()

    override fun close() {
        currentUri = null
        totalLength = C.LENGTH_UNSET.toLong()
        try {
            handle?.close()
        } finally {
            handle = null
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }
}

/**
 * [DataSource.Factory] creating [SmbDataSource] instances for `sonata-smb://` URIs.
 */
@OptIn(UnstableApi::class)
class SmbDataSourceFactory : DataSource.Factory {
    override fun createDataSource(): DataSource = SmbDataSource()
}

/**
 * Dispatcher [DataSource.Factory] routing `sonata-smb://` URIs to [smbFactory] and all other URIs
 * (HTTP/HTTPS/file/content) to [fallbackFactory] so EXO/Media3 caches HTTP streams without interfering with SMB.
 */
@OptIn(UnstableApi::class)
class SmbAwareDataSourceFactory(
    private val smbFactory: DataSource.Factory,
    private val fallbackFactory: DataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = object : DataSource {
        private var activeDelegate: DataSource? = null

        override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
            smbFactory.also { /* listeners attached per open below if needed */ }
            listeners.add(transferListener)
        }

        private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()

        override fun open(dataSpec: DataSpec): Long {
            val isSmb = dataSpec.uri.scheme.equals(SmbClient.STREAM_SCHEME, ignoreCase = true)
            val chosen = if (isSmb) smbFactory.createDataSource() else fallbackFactory.createDataSource()
            listeners.forEach { chosen.addTransferListener(it) }
            activeDelegate = chosen
            return chosen.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            activeDelegate?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

        override fun getUri(): Uri? = activeDelegate?.uri

        override fun getResponseHeaders(): Map<String, List<String>> =
            activeDelegate?.responseHeaders ?: emptyMap()

        override fun close() {
            try {
                activeDelegate?.close()
            } finally {
                activeDelegate = null
            }
        }
    }
}
