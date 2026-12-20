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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Coil 3 interceptor that normalizes artwork URLs, rejects Deezer's empty placeholder
 * redirects (`d41d8cd98f00b204e9800998ecf8427e`), recovers from broken `i.ytimg.com`
 * thumbnails, and resolves missing track covers via iTunes / Apple Music (`mzstatic.com`).
 */
object SonataThumbnailInterceptor : Interceptor {

    private const val MAX_MEMO_ENTRIES = 512
    private const val DEEZER_EMPTY_MD5 = "d41d8cd98f00b204e9800998ecf8427e"
    private const val ITUNES_SYNTHETIC_SCHEME = "sonata-itunes://"

    internal data class TrackArtHint(
        val title: String,
        val artist: String,
        val album: String,
        val durationSecs: Long?,
        val isAlbumCard: Boolean = false,
    )

    private val failedFallbacks = ConcurrentHashMap<String, String>()
    private val normalizedUrlCache = ConcurrentHashMap<String, String>()
    private val trackHints = ConcurrentHashMap<String, TrackArtHint>()
    @Volatile
    var catalogArtworkEnabled = false

    private val appleCovers = ConcurrentHashMap<String, String>()
    private val appleRequests = Semaphore(3)
    private val negativeItunesLookups = ConcurrentHashMap<String, Boolean>()
    private val verifiedHealthyDzcdn = ConcurrentHashMap<String, Boolean>()
    private val inFlightItunes = ConcurrentHashMap<String, CompletableDeferred<String?>>()

    private val itunesHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    private val LH3_SIZE_REGEX = Regex("=w(\\d+)-h(\\d+)[^&\\s]*|=s(\\d+)[^&\\s]*")
    private val PAREN_MODIFIER_REGEX = Regex("\\s*[(\\[](?:feat\\.?|ft\\.?|featuring|slowed|ultra slowed|super slowed|sped up|nightcore|remix|edit|live|acoustic|instrumental|explicit|deluxe|remaster(?:ed)?|version)[^)\\]]*[)\\]]", RegexOption.IGNORE_CASE)
    private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{N}\\s]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val YT_TIERS = listOf(
        "maxresdefault.jpg",
        "sddefault.jpg",
        "hqdefault.jpg",
        "mqdefault.jpg",
    )

    fun registerTrackHint(track: AndroidTrack) {
        val rawUrl = track.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val hint = buildTrackHint(track) ?: return
        registerUrlHint(rawUrl, hint)
    }

    fun registerTrackHints(tracks: Iterable<AndroidTrack>) {
        for (t in tracks) {
            registerTrackHint(t)
        }
    }

    fun registerCardHint(card: AndroidHomeCard) {
        val rawUrl = card.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val hint = buildCardHint(card) ?: return
        registerUrlHint(rawUrl, hint)
    }

    fun registerCardHints(cards: Iterable<AndroidHomeCard>) {
        for (c in cards) {
            registerCardHint(c)
        }
    }

    /**
     * Returns the track's URL when present, or a synthetic `sonata-itunes://` URI
     * so tracks with missing metadata covers on any platform still resolve via iTunes.
     */
    fun effectiveCoverUrl(track: AndroidTrack): String? {
        val raw = track.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (raw != null) {
            registerTrackHint(track)
            return raw
        }
        val hint = buildTrackHint(track) ?: return null
        val synth = buildSyntheticUrl(artist = hint.artist, title = hint.title, isAlbum = false)
        putBounded(trackHints, synth, hint)
        return synth
    }

    /**
     * Returns the home/catalog card's URL when present, or a synthetic `sonata-itunes://` URI
     * when its underlying track/album metadata allows resolving an iTunes cover.
     */
    fun effectiveCardCoverUrl(card: AndroidHomeCard): String? {
        val raw = card.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() }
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
        putBounded(trackHints, synth, hint)
        return synth
    }

    private fun registerUrlHint(rawUrl: String, hint: TrackArtHint) {
        putBounded(trackHints, rawUrl, hint)
        normalizeCoverUrl(rawUrl)?.let { norm ->
            if (norm != rawUrl) putBounded(trackHints, norm, hint)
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
                val width = match.groupValues[1].toIntOrNull()
                    ?: match.groupValues[3].toIntOrNull()
                    ?: 0
                if (width in 1 until 480) {
                    httpsUrl.replaceRange(match.range, "=w544-h544-l90-rj")
                } else {
                    httpsUrl
                }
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

        val preferred = preferredArtwork(originalData)
        if (preferred != null && preferred != originalData) {
            val apple = chain.withRequest(chain.request.newBuilder().data(preferred).build()).proceed()
            if (apple is SuccessResult) return apple
        }
        val memoized = failedFallbacks[normalized]
        val initialUrl = memoized ?: normalized
        val isSyntheticItunes = initialUrl.startsWith(ITUNES_SYNTHETIC_SCHEME, ignoreCase = true)
        val isKnownPlaceholderUrl = isSyntheticItunes ||
            initialUrl.contains(DEEZER_EMPTY_MD5, ignoreCase = true)

        var initialResult: ImageResult? = null
        if (!isKnownPlaceholderUrl) {
            val initialReq = if (initialUrl != originalData) {
                chain.request.newBuilder().data(initialUrl).build()
            } else {
                chain.request
            }
            initialResult = chain.withRequest(initialReq).proceed()

            // Self-heal stale disk cache entries if Deezer previously stored its empty gray icon.
            if (initialResult is SuccessResult &&
                initialUrl.contains("dzcdn.net/images/cover/", ignoreCase = true) &&
                !verifiedHealthyDzcdn.containsKey(initialUrl)
            ) {
                val diskHit = initialResult.dataSource == DataSource.DISK
                val bmp = (initialResult.image as? BitmapImage)?.bitmap
                if (diskHit && bmp != null && isDeezerPlaceholderBitmap(bmp)) {
                    runCatching {
                        val loader = SingletonImageLoader.get(chain.request.context)
                        loader.diskCache?.remove(initialUrl)
                        loader.diskCache?.remove(originalData)
                        chain.request.memoryCacheKey?.let { key ->
                            loader.memoryCache?.remove(coil3.memory.MemoryCache.Key(key))
                        }
                    }
                    val networkVerifyReq = chain.request.newBuilder()
                        .data(initialUrl)
                        .diskCachePolicy(CachePolicy.DISABLED)
                        .memoryCachePolicy(CachePolicy.DISABLED)
                        .build()
                    val verifiedResult = chain.withRequest(networkVerifyReq).proceed()
                    if (verifiedResult is SuccessResult) {
                        putBounded(verifiedHealthyDzcdn, initialUrl, true)
                        return verifiedResult
                    }
                    initialResult = verifiedResult
                } else {
                    putBounded(verifiedHealthyDzcdn, initialUrl, true)
                }
            }

            if (initialResult is SuccessResult) {
                return initialResult
            }
        }

        // 1. YouTube thumbnail resolution fallback
        val candidates = ytFallbackCandidates(initialUrl)
        for (fallbackUrl in candidates) {
            val fallbackReq = chain.request.newBuilder().data(fallbackUrl).build()
            val nextResult = chain.withRequest(fallbackReq).proceed()
            if (nextResult is SuccessResult) {
                putBounded(failedFallbacks, normalized, fallbackUrl)
                return nextResult
            }
        }

        return initialResult ?: if (isKnownPlaceholderUrl) {
            ErrorResult(
                image = null,
                request = chain.request,
                throwable = IllegalStateException("Artwork placeholder or unresolved iTunes cover: $initialUrl"),
            )
        } else {
            chain.proceed()
        }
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
        val hint = trackHints[url] ?: normalizeCoverUrl(url)?.let { trackHints[it] } ?: return null
        return resolveItunesCoverCached(hint)
    }

    private suspend fun resolveItunesCoverCached(hint: TrackArtHint): String? {
        val cacheKey = buildString {
            append(if (hint.isAlbumCard) "a|" else "s|")
            append(hint.artist.lowercase(Locale.ROOT))
            append('|')
            append(hint.title.lowercase(Locale.ROOT))
            append('|')
            append(hint.durationSecs ?: 0L)
            if (!hint.isAlbumCard && hint.album.isNotBlank()) {
                append('|')
                append(stripModifiers(hint.album).lowercase(Locale.ROOT))
            }
        }
        appleCovers[cacheKey]?.let { return it }
        if (negativeItunesLookups.containsKey(cacheKey)) return null

        val existing = inFlightItunes[cacheKey]
        if (existing != null) return existing.await()

        val created = CompletableDeferred<String?>()
        val prev = inFlightItunes.putIfAbsent(cacheKey, created)
        if (prev != null) return prev.await()

        return try {
            val resolved = appleRequests.withPermit {
                if (!catalogArtworkEnabled) null else withContext(Dispatchers.IO) { queryItunesCover(hint) }
            }
            if (resolved != null) putBounded(appleCovers, cacheKey, resolved)
            if (resolved == null) {
                putBounded(negativeItunesLookups, cacheKey, true)
            }
            created.complete(resolved)
            resolved
        } catch (cancelled: CancellationException) {
            created.complete(null)
            throw cancelled
        } catch (t: Exception) {
            created.complete(null)
            null
        } finally {
            inFlightItunes.remove(cacheKey, created)
        }
    }

    private fun queryItunesCover(hint: TrackArtHint): String? {
        if (hint.isAlbumCard) {
            return queryItunesEntity(
                artist = hint.artist,
                queryTitle = hint.title,
                durationSecs = null,
                entity = "album",
            )
        }
        val songMatch = queryItunesEntity(
            artist = hint.artist,
            queryTitle = hint.title,
            durationSecs = hint.durationSecs,
            entity = "song",
        )
        if (songMatch != null) return songMatch
        if (hint.album.isNotBlank()) {
            return queryItunesEntity(
                artist = hint.artist,
                queryTitle = hint.album,
                durationSecs = null,
                entity = "album",
            )
        }
        return null
    }

    private fun queryItunesEntity(
        artist: String,
        queryTitle: String,
        durationSecs: Long?,
        entity: String,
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
        val body = itunesHttp.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return null
            res.body?.string() ?: return null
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
                    durationSecs, item.optLong("trackTimeMillis", 0L))) continue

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
        return uri.scheme == "https" && uri.userInfo == null &&
            uri.host?.endsWith(".mzstatic.com", ignoreCase = true) == true
    }

    internal fun matchesAppleCandidate(
        artist: String,
        primaryArtist: String,
        title: String,
        candidateArtist: String,
        candidateTitle: String,
        durationSecs: Long?,
        candidateMs: Long,
    ): Boolean {
        if (title.isBlank() || title != candidateTitle || candidateArtist.isBlank()) return false
        if (candidateArtist != artist && candidateArtist != primaryArtist) return false
        return durationSecs == null || durationSecs <= 0L || candidateMs <= 0L ||
            abs(durationSecs * 1000L - candidateMs) <= 5_000L
    }

    private fun upscaleItunesArtwork(url: String): String {
        val https = if (url.startsWith("http://")) url.replaceFirst("http://", "https://") else url
        return https.replace("100x100bb", "1200x1200bb")
    }

    private fun stripModifiers(title: String): String =
        PAREN_MODIFIER_REGEX.replace(title, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    private fun normWords(text: String): String =
        NON_WORD_REGEX.replace(text.lowercase(Locale.ROOT), " ")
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
