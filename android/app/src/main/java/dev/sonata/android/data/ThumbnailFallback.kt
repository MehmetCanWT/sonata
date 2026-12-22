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
    private const val NEGATIVE_TTL_MS = 90_000L

    @Volatile
    internal var rustFallbackResolver: (suspend (TrackArtHint) -> String?)? = null

    private val itunesHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .build()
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

    /**
     * Returns the track's URL when usable, or a synthetic `sonata-itunes://` URI
     * so tracks with missing or placeholder metadata covers still resolve via iTunes.
     */
    fun effectiveCoverUrl(track: AndroidTrack): String? {
        val raw = track.thumbnailUrl?.trim()?.takeIf(::isUsableArtworkUrl)
        if (raw != null) {
            registerTrackHint(track)
            return raw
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
        putBounded(trackHints, rawUrl, hint)
        putBounded(trackHints, canonicalHintKey(rawUrl), hint)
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
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        map[key] = value
    }

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val originalData = chain.request.data as? String ?: return chain.proceed()
        val normalized = normalizeCoverUrl(originalData) ?: return chain.proceed()

        val memoized = failedFallbacks[normalized]
        val initialUrl = memoized ?: normalized
        val isSyntheticItunes = initialUrl.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
        val isKnownPlaceholderUrl = isSyntheticItunes || !isUsableArtworkUrl(initialUrl)

        var initialResult: ImageResult? = null
        if (!isKnownPlaceholderUrl) {
            val initialReq = if (initialUrl != originalData) {
                chain.request.newBuilder().data(initialUrl).build()
            } else {
                chain.request
            }
            initialResult = chain.withRequest(initialReq).proceed()

            // Reject null/tiny bitmaps, YouTube 120x90 deleted stubs, and Deezer gray placeholders
            // on both DISK and NETWORK responses.
            if (initialResult is SuccessResult) {
                val isDzcdn = initialUrl.contains("dzcdn.net/images/cover/", ignoreCase = true)
                val checkDeezerPixels = isDzcdn && !verifiedHealthyDzcdn.containsKey(initialUrl)
                val badReason = isPlaceholderSuccess(initialUrl, initialResult, checkDeezerPixels)
                if (badReason != null) {
                    val diskHit = initialResult.dataSource == DataSource.DISK
                    val isDeezerStub = badReason == DEEZER_PLACEHOLDER_REASON
                    if (diskHit) {
                        evictCachedEntry(chain, initialUrl, originalData)
                        if (isDeezerStub) {
                            val networkVerifyReq = chain.request.newBuilder()
                                .data(initialUrl)
                                .diskCachePolicy(CachePolicy.DISABLED)
                                .memoryCachePolicy(CachePolicy.DISABLED)
                                .build()
                            val verifiedResult = chain.withRequest(networkVerifyReq).proceed()
                            if (verifiedResult is SuccessResult &&
                                isPlaceholderSuccess(initialUrl, verifiedResult, checkDeezerPixels = true) == null
                            ) {
                                putBounded(verifiedHealthyDzcdn, initialUrl, true)
                                return verifiedResult
                            }
                        }
                    }
                    initialResult = ErrorResult(
                        image = null,
                        request = initialReq,
                        throwable = IllegalStateException(badReason),
                    )
                } else {
                    if (isDzcdn) {
                        putBounded(verifiedHealthyDzcdn, initialUrl, true)
                    }
                    return initialResult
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
                putBounded(failedFallbacks, normalized, fallbackUrl)
                return nextResult
            }
        }

        // 2. Multi-API fallback (Rust core / Deezer <-> iTunes) only on missing/failed cover
        val hint = findHint(originalData) ?: findHint(normalized)
        if (hint != null) {
            val failedFromDeezer = initialUrl.contains("dzcdn.net", ignoreCase = true)
            val fallbackUrl = resolveFallbackCoverCached(hint, failedFromDeezer = failedFromDeezer)
            if (fallbackUrl != null && fallbackUrl != initialUrl) {
                val fallbackReq = chain.request.newBuilder().data(fallbackUrl).build()
                val nextResult = chain.withRequest(fallbackReq).proceed()
                if (nextResult is SuccessResult) {
                    putBounded(failedFallbacks, normalized, fallbackUrl)
                    return nextResult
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
        runCatching {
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
            val samples = intArrayOf(
                target.getPixel(3, 3),
                target.getPixel(w - 4, 3),
                target.getPixel(3, h - 4),
                target.getPixel(w - 4, h - 4),
                target.getPixel(w / 2, h / 2),
            )
            // Deezer empty disc placeholder background & center are solid ~RGB(234, 231, 238).
            val bgMatches = samples.all { px ->
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                abs(r - 234) <= 14 && abs(g - 231) <= 14 && abs(b - 238) <= 14
            }
            if (!bgMatches) return@runCatching false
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

    private suspend fun resolveFallbackCoverCached(
        hint: TrackArtHint,
        failedFromDeezer: Boolean = false,
    ): String? {
        val cacheKey = buildString {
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
                    val rustUrl = if (!failedFromDeezer) {
                        rustFallbackResolver?.let { resolver ->
                            try {
                                resolver(hint)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                if (err is IOException) sawTransient.set(true)
                                null
                            }
                        }
                    } else {
                        null
                    }
                    rustUrl?.trim()?.takeIf {
                        isUsableArtworkUrl(it) &&
                            !it.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
                    } ?: run {
                        val onTransient = { sawTransient.set(true) }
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

    internal fun stripModifiers(title: String): String =
        PAREN_MODIFIER_REGEX.replace(title, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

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
