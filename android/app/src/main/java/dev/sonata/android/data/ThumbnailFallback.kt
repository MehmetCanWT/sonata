package dev.sonata.android.data

import android.graphics.Bitmap
import android.os.Build
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Coil 3 interceptor that normalizes artwork URLs, rejects Deezer's empty placeholder
 * redirects (`d41d8cd98f00b204e9800998ecf8427e`), recovers from broken `i.ytimg.com`
 * thumbnails, and resolves missing track covers via iTunes / Apple Music (`mzstatic.com`).
 */
object SonataThumbnailInterceptor : Interceptor {

    private const val MAX_MEMO_ENTRIES = 4096
    private const val DEEZER_EMPTY_MD5 = "d41d8cd98f00b204e9800998ecf8427e"
    private const val ITUNES_SYNTHETIC_SCHEME = "sonata-itunes://"
    private val VALID_ARTWORK_SCHEMES = arrayOf(
        "http://",
        "https://",
        "content://",
        "file://",
        "android.resource://",
        ITUNES_SYNTHETIC_SCHEME,
    )
    private val fallbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal data class TrackArtHint(
        val title: String,
        val artist: String,
        val album: String,
        val durationSecs: Long?,
        val isAlbumCard: Boolean = false,
        val trackId: String = "",
    )

    private val failedFallbacks = ConcurrentHashMap<String, String>()
    private val resolvedCoverByTrackId = ConcurrentHashMap<String, String>()
    private val resolvedCoverByCanonicalUrl = ConcurrentHashMap<String, String>()
    private val trackIdToRawUrls = ConcurrentHashMap<String, String>()
    internal val resolvedCoverRevision = androidx.compose.runtime.mutableIntStateOf(0)
    private val normalizedUrlCache = ConcurrentHashMap<String, String>()
    private val trackHints = ConcurrentHashMap<String, TrackArtHint>()
    private val syntheticHints = ConcurrentHashMap<String, TrackArtHint>()
    @Volatile
    var catalogArtworkEnabled = false

    private val appleCovers = ConcurrentHashMap<String, String>()
    private val appleRequests = Semaphore(4)
    private val negativeLookups = ConcurrentHashMap<String, Long>()
    private val verifiedHealthyDzcdn = ConcurrentHashMap<String, Boolean>()
    private val inFlightFallbacks = ConcurrentHashMap<String, CompletableDeferred<String?>>()
    private const val NEGATIVE_TTL_MS = 30_000L
    private val YTM_VIDEO_ID_PATTERN = Regex("^[A-Za-z0-9_-]{11}$")

    internal fun isValidYtmVideoId(id: String): Boolean = YTM_VIDEO_ID_PATTERN.matches(id.trim())

    internal fun ytmDefaultThumbUrl(videoId: String): String =
        "https://i.ytimg.com/vi/${videoId.trim()}/hqdefault.jpg"

    @Volatile
    internal var rustFallbackResolver: (suspend (TrackArtHint) -> String?)? = null

    @Volatile
    internal var itunesLookupOverride: ((TrackArtHint, () -> Unit) -> String?)? = null

    private val itunesHttp: OkHttpClient by lazy {
        SonataHttpClient.derived(httpsOnly = true) {
            connectTimeout(4, TimeUnit.SECONDS)
            readTimeout(5, TimeUnit.SECONDS)
            callTimeout(7, TimeUnit.SECONDS)
        }
    }

    private val LH3_SIZE_REGEX = Regex("=w(\\d+)-h(\\d+)[^&\\s]*|=s(\\d+)[^&\\s]*")
    private val PAREN_MODIFIER_REGEX = Regex(
        "\\s*[(\\[](?:" +
            "feat\\.?|ft\\.?|featuring|slowed|ultra slowed|super slowed|sped up|nightcore|" +
            "remix|edit|live|acoustic|instrumental|explicit|deluxe|remaster(?:ed)?|version|" +
            "(?:19|20)\\d{2}\\s+remaster(?:ed)?|" +
            "\\d+(?:st|nd|rd|th)\\s+anniversary(?:\\s+[^)\\]]*)?|" +
            "special\\s+edition|expanded\\s+edition|bonus\\s+track(?:s|\\s+edition|\\s+version)?|" +
            "anniversary\\s+edition|collector'?s?\\s+edition|limited\\s+edition|mono|stereo" +
            ")[^)\\]]*[)\\]]",
        RegexOption.IGNORE_CASE,
    )
    private val DASH_MODIFIER_REGEX = Regex(
        "\\s+-\\s+(?:(?:ultra\\s+|super\\s+)?slowed|sped\\s+up|nightcore|remix|edit|live|" +
            "acoustic|instrumental|explicit|deluxe|remaster(?:ed)?|radio\\s+edit|clean).*$",
        RegexOption.IGNORE_CASE,
    )
    private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{N}\\s]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val YT_TIERS = listOf(
        "maxresdefault.jpg",
        "sddefault.jpg",
        "hqdefault.jpg",
        "mqdefault.jpg",
    )

    private val ITUNES_SIZE_REGEX = Regex(
        "/\\d+x\\d+(bb|cc)(?=\\.[a-zA-Z0-9]+(?:[?#]|$))",
        RegexOption.IGNORE_CASE,
    )

    fun isUsableArtworkUrl(raw: String?): Boolean {
        val trimmed = raw?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "none" ||
            lower == "null" ||
            lower == "n/a" ||
            lower == "undefined" ||
            lower == "about:blank"
        ) {
            return false
        }
        if (lower.contains(DEEZER_EMPTY_MD5) || lower.contains("/images/cover//")) {
            return false
        }
        return VALID_ARTWORK_SCHEMES.any { scheme ->
            lower.startsWith(scheme) && lower.length > scheme.length
        }
    }

    fun registerTrackHint(track: AndroidTrack) {
        val rawUrl = track.thumbnailUrl?.trim()?.takeIf(::isUsableArtworkUrl) ?: return
        val hint = buildTrackHint(track) ?: return
        registerUrlHint(rawUrl, hint)
    }

    fun registerTrackHints(tracks: Iterable<AndroidTrack>) {
        for (t in tracks) {
            registerTrackHint(t)
        }
    }

    fun registerCardHint(card: AndroidHomeCard) {
        val rawUrl = card.thumbnailUrl?.trim()?.takeIf(::isUsableArtworkUrl) ?: return
        val hint = buildCardHint(card) ?: return
        registerUrlHint(rawUrl, hint)
    }

    fun registerCardHints(cards: Iterable<AndroidHomeCard>) {
        for (c in cards) {
            registerCardHint(c)
        }
    }

    /**
     * Builds and caches a synthetic `sonata-itunes://track/...` URI even when [track.thumbnailUrl]
     * is non-empty, allowing screens such as Now Playing to force Apple Music / iTunes fallback.
     */
    fun syntheticFallbackUrlFor(track: AndroidTrack): String? {
        val hint = buildTrackHint(track) ?: return null
        val synth = buildSyntheticUrl(artist = hint.artist, title = hint.title, isAlbum = false)
        putBounded(syntheticHints, synth, hint)
        return synth
    }

    internal fun publishResolvedCover(sourceUrl: String?, trackId: String?, resolvedUrl: String) {
        val cleanResolved = resolvedUrl.trim()
        if (!isUsableArtworkUrl(cleanResolved) ||
            cleanResolved.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
        ) {
            return
        }
        var changed = false
        if (!sourceUrl.isNullOrBlank()) {
            val norm = normalizeCoverUrl(sourceUrl) ?: sourceUrl.trim()
            val canon = canonicalHintKey(norm)
            if (failedFallbacks[norm] != cleanResolved) {
                putBounded(failedFallbacks, norm, cleanResolved)
                changed = true
            }
            if (canon.isNotBlank()) {
                if (failedFallbacks[canon] != cleanResolved) {
                    putBounded(failedFallbacks, canon, cleanResolved)
                    changed = true
                }
                if (resolvedCoverByCanonicalUrl[canon] != cleanResolved) {
                    putBounded(resolvedCoverByCanonicalUrl, canon, cleanResolved)
                    changed = true
                }
            }
        }
        val cleanTrackId = trackId?.trim().orEmpty()
        if (cleanTrackId.isNotEmpty()) {
            if (resolvedCoverByTrackId[cleanTrackId] != cleanResolved) {
                putBounded(resolvedCoverByTrackId, cleanTrackId, cleanResolved)
                changed = true
            }
            trackIdToRawUrls[cleanTrackId]?.let { rawCanon ->
                if (rawCanon.isNotBlank() && resolvedCoverByCanonicalUrl[rawCanon] != cleanResolved) {
                    putBounded(resolvedCoverByCanonicalUrl, rawCanon, cleanResolved)
                    changed = true
                }
            }
        }
        if (changed) {
            resolvedCoverRevision.intValue += 1
        }
    }

    internal fun resolvedOverrideFor(url: String?, trackId: String? = null): String? {
        val cleanTrackId = trackId?.trim().orEmpty()
        if (cleanTrackId.isNotEmpty()) {
            resolvedCoverByTrackId[cleanTrackId]?.let { return it }
        }
        val norm = url?.let(::normalizeCoverUrl) ?: return null
        val canon = canonicalHintKey(norm)
        return resolvedCoverByCanonicalUrl[canon]
            ?: failedFallbacks[norm]
            ?: failedFallbacks[canon]
    }

    internal fun onEngineReady() {
        val hadNegatives = negativeLookups.isNotEmpty()
        negativeLookups.clear()
        if (hadNegatives) {
            resolvedCoverRevision.intValue += 1
        }
    }

    /**
     * Returns the track's URL when usable, a direct `i.ytimg.com` URL for valid 11-char YTM IDs,
     * or a synthetic `sonata-itunes://` URI so tracks with missing/placeholder covers still resolve.
     */
    fun effectiveCoverUrl(track: AndroidTrack): String? {
        resolvedCoverByTrackId[track.id]?.let { return it }
        val raw = track.thumbnailUrl?.trim()?.takeIf(::isUsableArtworkUrl)
        if (raw != null) {
            registerTrackHint(track)
            resolvedCoverByCanonicalUrl[canonicalHintKey(raw)]?.let { return it }
            return raw
        }
        if (isValidYtmVideoId(track.id)) {
            val ytUrl = ytmDefaultThumbUrl(track.id)
            buildTrackHint(track)?.let { registerUrlHint(ytUrl, it) }
            return ytUrl
        }
        return syntheticFallbackUrlFor(track)
    }

    /**
     * Returns the home/catalog card's URL when usable, or a synthetic `sonata-itunes://` URI
     * when its underlying track/album metadata allows resolving an iTunes cover.
     */
    fun effectiveCardCoverUrl(card: AndroidHomeCard): String? {
        val raw = card.thumbnailUrl?.trim()?.takeIf(::isUsableArtworkUrl)
        if (raw != null) {
            registerCardHint(card)
            return raw
        }
        val hint = buildCardHint(card) ?: return null
        val synth = buildSyntheticUrl(
            artist = hint.artist,
            title = hint.title,
            isAlbum = hint.isAlbumCard,
        )
        putBounded(syntheticHints, synth, hint)
        return synth
    }

    private fun canonicalHintKey(url: String): String {
        val base = url.substringBefore('?')
        return when {
            base.contains("googleusercontent.com") || base.contains("ggpht.com") ->
                base.substringBefore("=w").substringBefore("=s")
            base.contains("i.ytimg.com/vi") || base.contains("img.youtube.com/vi") ->
                base.substringBeforeLast('/')
            base.contains("mzstatic.com/image/thumb/") ->
                base.substringBeforeLast('/')
            else -> base
        }
    }

    private fun registerUrlHint(rawUrl: String, hint: TrackArtHint) {
        val rawCanon = canonicalHintKey(rawUrl)
        putBounded(trackHints, rawUrl, hint)
        putBounded(trackHints, rawCanon, hint)
        if (hint.trackId.isNotBlank() && rawCanon.isNotBlank()) {
            putBounded(trackIdToRawUrls, hint.trackId, rawCanon)
        }
        normalizeCoverUrl(rawUrl)?.let { norm ->
            if (norm != rawUrl) {
                putBounded(trackHints, norm, hint)
                putBounded(trackHints, canonicalHintKey(norm), hint)
            }
        }
    }

    private fun buildTrackHint(track: AndroidTrack): TrackArtHint? {
        val title = track.title.trim()
        val artist = track.artist.trim()
        if (title.isEmpty() || artist.isEmpty()) return null
        return TrackArtHint(
            title = title,
            artist = artist,
            album = track.album.trim(),
            durationSecs = track.durationSecs?.toLong(),
            isAlbumCard = false,
            trackId = track.id,
        )
    }

    private fun buildCardHint(card: AndroidHomeCard): TrackArtHint? {
        card.track?.let { tr ->
            buildTrackHint(tr)?.let { return it }
        }
        val title = card.title.trim()
        if (title.isEmpty()) return null
        if (card.kind != AndroidHomeCardKind.ALBUM &&
            card.kind != AndroidHomeCardKind.SONG &&
            card.kind != AndroidHomeCardKind.VIDEO
        ) {
            return null
        }
        val artist = parseCardArtist(card.subtitle) ?: return null
        val isAlbum = card.kind == AndroidHomeCardKind.ALBUM
        return TrackArtHint(
            title = title,
            artist = artist,
            album = if (isAlbum) title else "",
            durationSecs = null,
            isAlbumCard = isAlbum,
            trackId = card.track?.id ?: card.id,
        )
    }

    private fun parseCardArtist(subtitle: String): String? {
        val candidate = subtitle
            .split("•", "·", "—", " - ")
            .firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        if (candidate.all { it.isDigit() }) return null
        val lower = candidate.lowercase(Locale.ROOT)
        if (lower.endsWith(" tracks") ||
            lower.endsWith(" songs") ||
            lower.endsWith(" şarkı") ||
            lower.endsWith(" parça") ||
            lower.endsWith(" takipçi") ||
            lower.endsWith(" followers") ||
            lower == "playlist" ||
            lower == "album"
        ) {
            return null
        }
        return candidate
    }

    private fun buildSyntheticUrl(artist: String, title: String, isAlbum: Boolean): String {
        val kind = if (isAlbum) "album" else "track"
        val encArtist = URLEncoder.encode(artist.lowercase(Locale.ROOT), "UTF-8")
        val encTitle = URLEncoder.encode(title.lowercase(Locale.ROOT), "UTF-8")
        return "$ITUNES_SYNTHETIC_SCHEME$kind/$encArtist/$encTitle"
    }

    fun normalizeCoverUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.startsWith("https://") && trimmed.contains("=w544-h544-l90-rj")) {
            return trimmed
        }
        normalizedUrlCache[trimmed]?.let { return it }

        val httpsUrl = if (trimmed.startsWith("http://") &&
            (trimmed.contains("googleusercontent.com") ||
                trimmed.contains("ytimg.com") ||
                trimmed.contains("ggpht.com") ||
                trimmed.contains("dzcdn.net") ||
                trimmed.contains("mzstatic.com"))
        ) {
            "https://" + trimmed.removePrefix("http://")
        } else {
            trimmed
        }

        val normalized = if (httpsUrl.contains("googleusercontent.com") || httpsUrl.contains("ggpht.com")) {
            val match = LH3_SIZE_REGEX.find(httpsUrl)
            if (match != null) {
                httpsUrl
            } else {
                "$httpsUrl=w544-h544-l90-rj"
            }
        } else {
            httpsUrl
        }

        putBounded(normalizedUrlCache, trimmed, normalized)
        return normalized
    }

    private fun <V> putBounded(map: ConcurrentHashMap<String, V>, key: String, value: V) {
        if (map.size >= MAX_MEMO_ENTRIES) {
            val iterator = map.keys.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < 64) {
                val _ = iterator.next()
                iterator.remove()
                removed++
            }
        }
        map[key] = value
    }

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val originalData = chain.request.data as? String ?: return chain.proceed()
        val normalized = normalizeCoverUrl(originalData) ?: return chain.proceed()

        val normalizedCanon = canonicalHintKey(normalized)
        val initialHint = findHint(originalData) ?: findHint(normalized)
        val memoized = failedFallbacks[normalized]
            ?: failedFallbacks[normalizedCanon]
            ?: resolvedCoverByCanonicalUrl[normalizedCanon]
            ?: initialHint?.trackId?.takeIf { it.isNotBlank() }?.let { resolvedCoverByTrackId[it] }
        var initialUrl = memoized ?: normalized
        var isSyntheticItunes = initialUrl.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
        var isKnownPlaceholderUrl = isSyntheticItunes || !isUsableArtworkUrl(initialUrl)

        suspend fun attemptLoad(url: String, allowTransientRetry: Boolean): ImageResult {
            val req = if (url != originalData) {
                chain.request.newBuilder().data(url).build()
            } else {
                chain.request
            }
            var result = chain.withRequest(req).proceed()
            if (allowTransientRetry &&
                result is ErrorResult &&
                result.throwable is IOException
            ) {
                delay(250L)
                result = chain.withRequest(req).proceed()
            }
            if (result is SuccessResult) {
                val isDzcdn = url.contains("dzcdn.net/images/cover/", ignoreCase = true)
                val checkDeezerPixels = isDzcdn && !verifiedHealthyDzcdn.containsKey(url)
                val badReason = isPlaceholderSuccess(url, result, checkDeezerPixels)
                if (badReason != null) {
                    val diskHit = result.dataSource == DataSource.DISK
                    val isDeezerStub = badReason == DEEZER_PLACEHOLDER_REASON
                    if (diskHit) {
                        evictCachedEntry(chain, url, originalData)
                        if (isDeezerStub) {
                            val networkVerifyReq = chain.request.newBuilder()
                                .data(url)
                                .diskCachePolicy(CachePolicy.WRITE_ONLY)
                                .memoryCachePolicy(CachePolicy.WRITE_ONLY)
                                .build()
                            val verifiedResult = chain.withRequest(networkVerifyReq).proceed()
                            if (verifiedResult is SuccessResult &&
                                isPlaceholderSuccess(url, verifiedResult, checkDeezerPixels = true) == null
                            ) {
                                putBounded(verifiedHealthyDzcdn, url, true)
                                return verifiedResult
                            }
                        }
                    }
                    result = ErrorResult(
                        image = null,
                        request = req,
                        throwable = IllegalStateException(badReason),
                    )
                } else if (isDzcdn) {
                    putBounded(verifiedHealthyDzcdn, url, true)
                }
            }
            return result
        }

        var initialResult: ImageResult? = null
        if (!isKnownPlaceholderUrl) {
            initialResult = attemptLoad(initialUrl, allowTransientRetry = true)
            if (initialResult is SuccessResult) {
                return initialResult
            }
            // If a memoized fallback failed, evict it and retry the original normalized URL.
            if (memoized != null && normalized != memoized) {
                failedFallbacks.remove(normalized, memoized)
                failedFallbacks.remove(normalizedCanon, memoized)
                resolvedCoverByCanonicalUrl.remove(normalizedCanon, memoized)
                initialHint?.trackId?.takeIf { it.isNotBlank() }?.let { tid ->
                    resolvedCoverByTrackId.remove(tid, memoized)
                }
                initialUrl = normalized
                isSyntheticItunes = initialUrl.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
                isKnownPlaceholderUrl = isSyntheticItunes || !isUsableArtworkUrl(initialUrl)
                if (!isKnownPlaceholderUrl) {
                    initialResult = attemptLoad(initialUrl, allowTransientRetry = false)
                    if (initialResult is SuccessResult) {
                        return initialResult
                    }
                }
            }
        }

        // 1. YouTube thumbnail resolution fallback
        val candidates = ytFallbackCandidates(initialUrl)
        for (fallbackUrl in candidates) {
            val fallbackReq = chain.request.newBuilder().data(fallbackUrl).build()
            val nextResult = chain.withRequest(fallbackReq).proceed()
            if (nextResult is SuccessResult &&
                isPlaceholderSuccess(fallbackUrl, nextResult, checkDeezerPixels = false) == null
            ) {
                publishResolvedCover(normalized, initialHint?.trackId, fallbackUrl)
                return nextResult
            }
        }

        // 2. Direct YTM video-ID thumbnail fallback when googleusercontent.com / primary cover fails
        val hint = initialHint
        if (hint != null &&
            isValidYtmVideoId(hint.trackId) &&
            !initialUrl.contains("ytimg.com", ignoreCase = true)
        ) {
            val vid = hint.trackId.trim()
            val directYtCandidates = listOf(
                ytmDefaultThumbUrl(vid),
                "https://i.ytimg.com/vi/$vid/mqdefault.jpg",
            )
            for (ytUrl in directYtCandidates) {
                val ytReq = chain.request.newBuilder().data(ytUrl).build()
                val ytResult = chain.withRequest(ytReq).proceed()
                if (ytResult is SuccessResult &&
                    isPlaceholderSuccess(ytUrl, ytResult, checkDeezerPixels = false) == null
                ) {
                    publishResolvedCover(normalized, hint.trackId, ytUrl)
                    return ytResult
                }
            }
        }

        // 3. Multi-API fallback (Rust core / Deezer <-> iTunes) only on missing/failed cover
        if (hint != null) {
            val fallbackCacheKey = buildFallbackCacheKey(hint)
            val failedFromDeezer = initialUrl.contains("dzcdn.net", ignoreCase = true)
            val fallbackUrl = resolveFallbackCoverCached(hint, failedFromDeezer = failedFromDeezer)
            if (fallbackUrl != null && fallbackUrl != initialUrl) {
                val fallbackReq = chain.request.newBuilder().data(fallbackUrl).build()
                val nextResult = chain.withRequest(fallbackReq).proceed()
                val valid = nextResult is SuccessResult &&
                    isPlaceholderSuccess(fallbackUrl, nextResult, checkDeezerPixels = true) == null
                if (valid) {
                    publishResolvedCover(normalized, hint.trackId, fallbackUrl)
                    return nextResult
                }
                appleCovers.remove(fallbackCacheKey, fallbackUrl)
                if (fallbackUrl.contains("dzcdn.net", ignoreCase = true) && !failedFromDeezer) {
                    val altUrl = resolveFallbackCoverCached(hint, failedFromDeezer = true)
                    if (altUrl != null && altUrl != initialUrl && altUrl != fallbackUrl) {
                        val altReq = chain.request.newBuilder().data(altUrl).build()
                        val altResult = chain.withRequest(altReq).proceed()
                        if (altResult is SuccessResult &&
                            isPlaceholderSuccess(altUrl, altResult, checkDeezerPixels = true) == null
                        ) {
                            publishResolvedCover(normalized, hint.trackId, altUrl)
                            return altResult
                        }
                        appleCovers.remove(fallbackCacheKey, altUrl)
                    }
                }
            }
        }

        return initialResult ?: ErrorResult(
            image = null,
            request = chain.request,
            throwable = IllegalStateException("Artwork placeholder or unresolved fallback cover: $initialUrl"),
        )
    }

    private const val DEEZER_PLACEHOLDER_REASON = "Deezer empty placeholder bitmap"

    private fun evictCachedEntry(chain: Interceptor.Chain, initialUrl: String, originalData: String) {
        dev.sonata.android.data.runCatchingUnit {
            val loader = SingletonImageLoader.get(chain.request.context)
            loader.diskCache?.remove(initialUrl)
            loader.diskCache?.remove(originalData)
            chain.request.memoryCacheKey?.let { key ->
                loader.memoryCache?.remove(coil3.memory.MemoryCache.Key(key))
            }
        }
    }

    private fun isPlaceholderSuccess(
        url: String,
        result: SuccessResult,
        checkDeezerPixels: Boolean,
    ): String? {
        val img: coil3.Image? = result.image
        if (img == null) return "Null artwork image"
        val bmp = (img as? BitmapImage)?.bitmap
        val w = bmp?.width ?: img.width
        val h = bmp?.height ?: img.height
        if (w <= 4 || h <= 4) return "Tiny/blank artwork bitmap (${w}x${h})"
        val isYtHost = url.contains("ytimg.com", ignoreCase = true) ||
            url.contains("img.youtube.com", ignoreCase = true)
        if (isYtHost && w == 120 && h == 90) return "YouTube 120x90 placeholder stub"
        if (checkDeezerPixels &&
            url.contains("dzcdn.net/images/cover/", ignoreCase = true) &&
            bmp != null &&
            isDeezerPlaceholderBitmap(bmp)
        ) {
            return DEEZER_PLACEHOLDER_REASON
        }
        return null
    }

    internal fun findHint(url: String): TrackArtHint? =
        syntheticHints[url]
            ?: trackHints[url]
            ?: trackHints[canonicalHintKey(url)]
            ?: decodeSyntheticHint(url)

    private fun decodeSyntheticHint(url: String): TrackArtHint? {
        if (!url.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)) return null
        val path = url.substring(ITUNES_SYNTHETIC_SCHEME.length).substringBefore('?').substringBefore('#')
        val segments = path.split('/', limit = 3)
        if (segments.size < 3) return null
        val kind = segments[0].lowercase(Locale.ROOT)
        if (kind != "album" && kind != "track") return null
        val artist = runCatching { URLDecoder.decode(segments[1], "UTF-8") }.getOrNull()?.trim().orEmpty()
        val title = runCatching { URLDecoder.decode(segments[2], "UTF-8") }.getOrNull()?.trim().orEmpty()
        if (artist.isEmpty() || title.isEmpty()) return null
        val isAlbum = kind == "album"
        return TrackArtHint(
            title = title,
            artist = artist,
            album = if (isAlbum) title else "",
            durationSecs = null,
            isAlbumCard = isAlbum,
        )
    }

    private fun isDeezerPlaceholderBitmap(bitmap: Bitmap): Boolean = runCatching {
        if (bitmap.width < 24 || bitmap.height < 24) return@runCatching false
        val swBitmap: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            bitmap
        }
        val target = swBitmap ?: return@runCatching false
        try {
            val w = target.width
            val h = target.height
            val c0 = target.getPixel(3, 3)
            val c1 = target.getPixel(w - 4, 3)
            val c2 = target.getPixel(3, h - 4)
            val c3 = target.getPixel(w - 4, h - 4)
            val corners = intArrayOf(c0, c1, c2, c3)
            val samples = intArrayOf(c0, c1, c2, c3, target.getPixel(w / 2, h / 2))
            // Deezer empty disc placeholder background & center are solid ~RGB(234, 231, 238).
            val bgMatches = samples.all { px ->
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                abs(r - 234) <= 10 && abs(g - 231) <= 10 && abs(b - 238) <= 10
            }
            if (!bgMatches) return@runCatching false
            // Verify all 4 outer corners are nearly identical so pale/white art isn't falsely rejected.
            val cornerRs = corners.map { (it ushr 16) and 0xFF }
            val cornerGs = corners.map { (it ushr 8) and 0xFF }
            val cornerBs = corners.map { it and 0xFF }
            if ((cornerRs.max() - cornerRs.min()) > 6 ||
                (cornerGs.max() - cornerGs.min()) > 6 ||
                (cornerBs.max() - cornerBs.min()) > 6
            ) {
                return@runCatching false
            }
            // Verify ring stroke (~18% down from top center) is gray (not saturated).
            val ringPx = target.getPixel(w / 2, (h * 0.18f).toInt().coerceIn(4, h - 5))
            val rr = (ringPx ushr 16) and 0xFF
            val rg = (ringPx ushr 8) and 0xFF
            val rb = ringPx and 0xFF
            val chroma = maxOf(rr, rg, rb) - minOf(rr, rg, rb)
            chroma <= 18
        } finally {
            if (swBitmap !== bitmap) {
                swBitmap.recycle()
            }
        }
    }.getOrDefault(false)

        // 2. iTunes / Apple Music cover fallback for dead/missing Deezer or catalog covers
    internal suspend fun preferredArtwork(url: String): String? {
        if (!catalogArtworkEnabled) return null
        val hint = findHint(url) ?: normalizeCoverUrl(url)?.let { findHint(it) } ?: return null
        return resolveFallbackCoverCached(hint)
    }

    private fun buildFallbackCacheKey(hint: TrackArtHint): String = buildString {
        append(if (hint.isAlbumCard) "a|" else "s|")
        append(normWords(hint.artist))
        append('|')
        append(normWords(hint.title))
        append('|')
        append(hint.durationSecs ?: 0L)
        if (!hint.isAlbumCard && hint.album.isNotBlank()) {
            append('|')
            append(normWords(stripModifiers(hint.album)))
        }
    }

    private suspend fun resolveFallbackCoverCached(
        hint: TrackArtHint,
        failedFromDeezer: Boolean = false,
    ): String? {
        val cacheKey = buildFallbackCacheKey(hint)
        val cached = appleCovers[cacheKey]
        if (cached != null && !(failedFromDeezer && cached.contains("dzcdn.net", ignoreCase = true))) {
            return cached
        }
        val negUntil = negativeLookups[cacheKey]
        if (!failedFromDeezer && negUntil != null && System.currentTimeMillis() < negUntil) return null

        val existing = inFlightFallbacks[cacheKey]
        if (existing != null) return existing.await()

        val created = CompletableDeferred<String?>()
        val prev = inFlightFallbacks.putIfAbsent(cacheKey, created)
        if (prev != null) return prev.await()

        // Decouple network lookup from caller scope so fast-scroll cancellations do not poison shared waiters.
        fallbackScope.launch {
            try {
                val sawTransient = AtomicBoolean(false)
                val resolved = appleRequests.withPermit {
                    val resolver = rustFallbackResolver
                    val onTransient = { sawTransient.set(true) }
                    if (resolver != null && !failedFromDeezer) {
                        val rustUrl = try {
                            resolver(hint)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Exception) {
                            if (err is IOException) sawTransient.set(true)
                            null
                        }
                        rustUrl?.trim()?.takeIf {
                            isUsableArtworkUrl(it) &&
                                !it.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
                        } ?: queryItunesCover(hint, onTransient)
                    } else {
                        if (failedFromDeezer) {
                            queryItunesCover(hint, onTransient) ?: queryDeezerCover(hint, onTransient)
                        } else {
                            queryDeezerCover(hint, onTransient) ?: queryItunesCover(hint, onTransient)
                        }
                    }
                }
                if (resolved != null) {
                    putBounded(appleCovers, cacheKey, resolved)
                    negativeLookups.remove(cacheKey)
                } else if (!sawTransient.get()) {
                    putBounded(negativeLookups, cacheKey, System.currentTimeMillis() + NEGATIVE_TTL_MS)
                }
                created.complete(resolved)
            } catch (cancelled: CancellationException) {
                created.complete(null)
                throw cancelled
            } catch (_: Exception) {
                created.complete(null)
            } finally {
                inFlightFallbacks.remove(cacheKey, created)
            }
        }
        return created.await()
    }

    private fun extractDeezerTrackId(trackId: String): String? {
        if (!trackId.startsWith("deezer:track:", ignoreCase = true)) return null
        val rawId = trackId.substring("deezer:track:".length).trim()
        return rawId.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
    }

    private fun extractDeezerCoverUrl(artObj: JSONObject): String? {
        val rawCover = artObj.optString("cover_xl").ifBlank { artObj.optString("cover_big") }.trim()
        return if (rawCover.startsWith("https://", ignoreCase = true) && isUsableArtworkUrl(rawCover)) {
            rawCover.replace("e-cdns-images.dzcdn.net", "cdn-images.dzcdn.net")
        } else {
            null
        }
    }

    private fun queryDeezerCover(hint: TrackArtHint, onTransientError: () -> Unit): String? {
        val rawId = extractDeezerTrackId(hint.trackId)
        if (rawId != null) {
            val directCover = try {
                val req = Request.Builder().url("https://api.deezer.com/track/$rawId").get().build()
                val body = itunesHttp.newCall(req).execute().use { res ->
                    if (res.code == 429 || res.code >= 500) {
                        onTransientError()
                        return@use null
                    }
                    if (!res.isSuccessful) return@use null
                    res.body.string()
                }
                if (body != null) {
                    val root = JSONObject(body)
                    val errorObj = root.optJSONObject("error")
                    if (errorObj != null) {
                        if (errorObj.optInt("code", -1) == 4) onTransientError()
                        null
                    } else {
                        root.optJSONObject("album")?.let(::extractDeezerCoverUrl)
                    }
                } else {
                    null
                }
            } catch (_: IOException) {
                onTransientError()
                null
            } catch (_: Exception) {
                null
            }
            if (directCover != null) return directCover
        }

        val primaryArtist = hint.artist.split(',', '&', ';', limit = 2).firstOrNull()?.trim().orEmpty()
        val searchArtist = primaryArtist.ifEmpty { hint.artist.trim() }
        val cleanTitle = stripModifiers(hint.title)
        val term = "$searchArtist $cleanTitle".trim()
        if (term.isBlank()) return null

        val endpoint = if (hint.isAlbumCard) {
            "https://api.deezer.com/search/album"
        } else {
            "https://api.deezer.com/search/track"
        }
        val url = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("q", term)
            .addQueryParameter("limit", "8")
            .build()
        val req = Request.Builder().url(url).get().build()
        val body = try {
            itunesHttp.newCall(req).execute().use { res ->
                if (res.code == 429 || res.code >= 500) {
                    onTransientError()
                    return null
                }
                if (!res.isSuccessful) return null
                res.body.string()
            }
        } catch (_: IOException) {
            onTransientError()
            return null
        }
        val root = JSONObject(body)
        val errorObj = root.optJSONObject("error")
        if (errorObj != null) {
            if (errorObj.optInt("code", -1) == 4) onTransientError()
            return null
        }
        val data = root.optJSONArray("data") ?: return null
        val srcArtist = normWords(hint.artist)
        val srcPrimaryArtist = normWords(searchArtist)
        val srcTitle = normWords(cleanTitle)
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val candArtist = normWords(item.optJSONObject("artist")?.optString("name").orEmpty())
            val candTitle = normWords(stripModifiers(item.optString("title")))
            val artistOk = candArtist == srcArtist || candArtist == srcPrimaryArtist ||
                candArtist.contains(srcPrimaryArtist) || srcPrimaryArtist.contains(candArtist)
            val titleOk = candTitle == srcTitle ||
                (srcTitle.isNotEmpty() && (candTitle.contains(srcTitle) || srcTitle.contains(candTitle)))
            if (!artistOk || !titleOk) continue
            if (!hint.isAlbumCard && hint.durationSecs != null && hint.durationSecs > 0L) {
                val candDur = item.optLong("duration", 0L)
                if (candDur > 0L && abs(candDur - hint.durationSecs) > 10L) continue
            }
            val artObj = if (hint.isAlbumCard) item else item.optJSONObject("album") ?: continue
            extractDeezerCoverUrl(artObj)?.let { return it }
        }
        return null
    }

    private fun queryItunesCover(hint: TrackArtHint, onTransientError: () -> Unit): String? {
        itunesLookupOverride?.let { return it(hint, onTransientError) }
        if (hint.isAlbumCard) {
            return queryItunesEntity(
                artist = hint.artist,
                queryTitle = hint.title,
                durationSecs = null,
                entity = "album",
                onTransientError = onTransientError,
            )
        }
        val songMatch = queryItunesEntity(
            artist = hint.artist,
            queryTitle = hint.title,
            durationSecs = hint.durationSecs,
            entity = "song",
            onTransientError = onTransientError,
        )
        if (songMatch != null) return songMatch
        if (hint.album.isNotBlank()) {
            return queryItunesEntity(
                artist = hint.artist,
                queryTitle = hint.album,
                durationSecs = null,
                entity = "album",
                onTransientError = onTransientError,
            )
        }
        return null
    }

    private fun queryItunesEntity(
        artist: String,
        queryTitle: String,
        durationSecs: Long?,
        entity: String,
        onTransientError: () -> Unit,
    ): String? {
        val cleanTitle = stripModifiers(queryTitle)
        val primaryArtist = artist.split(',', '&', limit = 2).firstOrNull()?.trim().orEmpty()
        val searchArtist = primaryArtist.ifEmpty { artist.trim() }
        val term = "$searchArtist $cleanTitle".trim()
        if (term.isBlank()) return null

        val url = "https://itunes.apple.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("term", term)
            .addQueryParameter("entity", entity)
            .addQueryParameter("limit", "8")
            .build()

        val req = Request.Builder().url(url).get().build()
        val body = try {
            itunesHttp.newCall(req).execute().use { res ->
                if (res.code == 403 || res.code == 429 || res.code >= 500) {
                    onTransientError()
                    return null
                }
                if (!res.isSuccessful) return null
                res.body.string()
            }
        } catch (_: IOException) {
            onTransientError()
            return null
        }

        val results = JSONObject(body).optJSONArray("results") ?: return null
        val srcArtist = normWords(artist)
        val srcPrimaryArtist = normWords(searchArtist)
        val srcTitle = normWords(cleanTitle)
        val srcRawTitle = normWords(queryTitle)
        if ((srcArtist.isEmpty() && srcPrimaryArtist.isEmpty()) || srcTitle.isEmpty()) return null

        val isAlbumLookup = entity == "album"
        var bestUrl: String? = null
        var bestScore = Int.MIN_VALUE

        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val candArtist = normWords(item.optString("artistName"))
            val candTrack = normWords(item.optString("trackName"))
            val candBaseTitle = normWords(stripModifiers(item.optString("trackName")))
            val candAlbum = normWords(stripModifiers(item.optString("collectionName")))
            val rawArt = item.optString("artworkUrl100").trim()
            if (!isAppleArtwork(rawArt) || candArtist.isBlank()) continue

            val loweredCombined = "$candArtist $candTrack $candAlbum"
            if (listOf("karaoke", "tribute", "ringtone", "made famous", "lullaby")
                    .any { it in loweredCombined && it !in srcRawTitle }
            ) {
                continue
            }

            if (!matchesAppleCandidate(srcArtist, srcPrimaryArtist, srcTitle, candArtist,
                    if (isAlbumLookup) candAlbum else candBaseTitle,
                    durationSecs, item.optLong("trackTimeMillis", 0L),
                    item.optString("artistName"))) continue

            var score = 0
            if (candArtist == srcArtist || candArtist == srcPrimaryArtist) score += 20
            if (isAlbumLookup) {
                if (candAlbum == srcTitle) score += 30
            } else {
                if (candBaseTitle == srcTitle) score += 25
                if (candTrack == srcRawTitle) score += 20
                val expectedMs = durationSecs?.let { it * 1000L }
                val candMs = item.optLong("trackTimeMillis", 0L)
                if (expectedMs != null && candMs > 0L && abs(candMs - expectedMs) <= 5000L) {
                    score += 15
                }
            }
            val collectionName = item.optString("collectionName")
            if (!collectionName.endsWith(" - Single", ignoreCase = true)) {
                score += 5
            }

            if (score > bestScore) {
                bestScore = score
                bestUrl = upscaleItunesArtwork(rawArt)
            }
        }
        return bestUrl
    }

    internal fun isAppleArtwork(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        return uri.scheme.equals("https", ignoreCase = true) &&
            uri.userInfo == null &&
            (host.equals("mzstatic.com", ignoreCase = true) ||
                host.endsWith(".mzstatic.com", ignoreCase = true))
    }

    internal fun matchesAppleCandidate(
        artist: String,
        primaryArtist: String,
        title: String,
        candidateArtist: String,
        candidateTitle: String,
        durationSecs: Long?,
        candidateMs: Long,
        candidateArtistRaw: String = candidateArtist,
    ): Boolean {
        if (title.isBlank() || candidateArtist.isBlank()) return false
        if (title != candidateTitle) return false
        val splitArtists = Regex("\\s*(?:,|&|/|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b|\\bx\\b)\\s*", RegexOption.IGNORE_CASE)
        val candParts = candidateArtistRaw.split(splitArtists).map(::normWords).filter { it.isNotBlank() }
        val srcParts = listOf(artist, primaryArtist).filter { it.isNotBlank() }
        val artistOk = candidateArtist == artist ||
            candidateArtist == primaryArtist ||
            candParts.any { it in srcParts }
        if (!artistOk) return false
        return durationSecs == null || durationSecs <= 0L || candidateMs <= 0L ||
            abs(durationSecs * 1000L - candidateMs) <= 8_000L
    }

    private fun upscaleItunesArtwork(url: String): String {
        val https = if (url.startsWith("http://", ignoreCase = true)) {
            "https://" + url.substring("http://".length)
        } else {
            url
        }
        return if (https.contains("100x100bb", ignoreCase = true)) {
            https.replace("100x100bb", "1200x1200bb", ignoreCase = true)
        } else if (ITUNES_SIZE_REGEX.containsMatchIn(https)) {
            ITUNES_SIZE_REGEX.replaceFirst(https, "/1200x1200$1")
        } else {
            https
        }
    }

    internal fun stripModifiers(title: String): String {
        val withoutParen = PAREN_MODIFIER_REGEX.replace(title, " ")
        return DASH_MODIFIER_REGEX.replace(withoutParen, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun normWords(text: String): String =
        NON_WORD_REGEX.replace(
            text.lowercase(Locale.ROOT).replace('ё', 'е'),
            " ",
        )
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    private fun ytFallbackCandidates(url: String): List<String> {
        if (!url.contains("ytimg.com") && !url.contains("img.youtube.com")) {
            return emptyList()
        }
        val basePath = url.substringBefore('?')
        val query = url.substringAfter('?', "")
        val currentIdx = YT_TIERS.indexOfFirst { basePath.endsWith("/$it", ignoreCase = true) }
        if (currentIdx < 0) {
            return emptyList()
        }
        val prefix = basePath.substringBeforeLast('/')
        return YT_TIERS.drop(currentIdx + 1).map { tier ->
            val candidate = "$prefix/$tier"
            if (query.isNotEmpty()) "$candidate?$query" else candidate
        }
    }
}
