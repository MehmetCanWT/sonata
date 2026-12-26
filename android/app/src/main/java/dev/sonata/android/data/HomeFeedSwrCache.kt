/*
 * Lightweight stale-while-revalidate (SWR) disk cache for Home, Explore, Moods, and Artist pages.
 * Keeps cold opens near-instant by rendering the last fetched shelves/artists immediately while
 * background refreshes update silently.
 */
package dev.sonata.android.data

import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.io.FileOutputStream

internal data class HomeSwrSnapshot(
    val providerKey: String = "ytm",
    val signedIn: Boolean,
    val langCode: String,
    val savedAtMs: Long,
    val shelves: List<AndroidHomeShelf>,
    val exploreShelves: List<AndroidHomeShelf>,
    val moodCategories: List<AndroidMoodCategory>,
    val homeMoodChips: List<AndroidMoodChip>,
)

internal object HomeFeedSwrCache {
    private const val HOME_CACHE_FILE_PREFIX = "sonata_home_swr"
    private const val ARTIST_CACHE_FILE = "sonata_artists_swr.json"
    private const val MAX_AGE_HOME_MS = 24L * 60L * 60L * 1000L
    private const val MAX_ARTIST_DISK_ENTRIES = 24
    private val fileLock = Any()

    @Volatile
    private var pageCacheStore: PageCacheStore? = null

    fun attachStore(store: PageCacheStore?) {
        pageCacheStore = store
    }

    fun storeOrNull(): PageCacheStore? = pageCacheStore

    fun clearLegacySwrFiles(cacheDir: File?) {
        val dir = cacheDir ?: return
        synchronized(fileLock) {
            for (key in listOf("ytm", "tidal", "qobuz", "deezer")) {
                dev.sonata.android.data.runCatchingUnit { homeCacheFile(dir, key).delete() }
                dev.sonata.android.data.runCatchingUnit { File(dir, "${HOME_CACHE_FILE_PREFIX}_$key.json.tmp").delete() }
            }
            dev.sonata.android.data.runCatchingUnit { File(dir, "sonata_home_swr.json").delete() }
            dev.sonata.android.data.runCatchingUnit { File(dir, "sonata_home_swr.json.tmp").delete() }
            dev.sonata.android.data.runCatchingUnit { File(dir, ARTIST_CACHE_FILE).delete() }
            dev.sonata.android.data.runCatchingUnit { File(dir, "$ARTIST_CACHE_FILE.tmp").delete() }
        }
    }

    private fun normalizeProviderKey(providerKey: String): String =
        when (providerKey.trim().lowercase()) {
            "tidal" -> "tidal"
            "qobuz" -> "qobuz"
            "deezer" -> "deezer"
            else -> "ytm"
        }

    private fun homeCacheFile(dir: File, providerKey: String): File =
        File(dir, "${HOME_CACHE_FILE_PREFIX}_${normalizeProviderKey(providerKey)}.json")

    fun loadHomeExploreSwr(
        cacheDir: File?,
        signedIn: Boolean,
        langCode: String,
        providerKey: String = "ytm",
    ): HomeSwrSnapshot? {
        pageCacheStore?.let { store ->
            val key = PageCacheStore.buildKey(providerKey, signedIn, langCode, PageCacheKind.HOME)
            val entry = store.get(key, PageCacheKind.HOME) ?: return null
            val decoded = PageCacheCodecs.decodeHomeSwrSnapshot(entry.payload) ?: return null
            if (decoded.shelves.isEmpty() && decoded.exploreShelves.isEmpty()) return null
            return if (decoded.savedAtMs > 0L) decoded else decoded.copy(savedAtMs = entry.fetchedAtMs)
        }
        val dir = cacheDir ?: return null
        val normProvider = normalizeProviderKey(providerKey)
        val file = homeCacheFile(dir, normProvider)
        if (!file.exists()) return null
        val raw = synchronized(fileLock) {
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        } ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val cachedProvider = normalizeProviderKey(obj.optString("providerKey", "ytm"))
            val cachedSignedIn = obj.optBoolean("signedIn", false)
            val cachedLang = obj.optString("langCode", "")
            val savedAt = obj.optLong("savedAtMs", 0L)
            if (cachedProvider != normProvider || cachedSignedIn != signedIn || cachedLang != langCode) {
                return@runCatching null
            }
            if (savedAt <= 0L || (System.currentTimeMillis() - savedAt) > MAX_AGE_HOME_MS) {
                return@runCatching null
            }
            val shelves = decodeShelves(obj.optJSONArray("shelves"))
            val explore = decodeShelves(obj.optJSONArray("exploreShelves"))
            val moods = decodeMoodCategories(obj.optJSONArray("moodCategories"))
            val chips = decodeMoodChips(obj.optJSONArray("homeMoodChips"))
            if (shelves.isEmpty() && explore.isEmpty()) return@runCatching null
            HomeSwrSnapshot(
                providerKey = cachedProvider,
                signedIn = cachedSignedIn,
                langCode = cachedLang,
                savedAtMs = savedAt,
                shelves = shelves,
                exploreShelves = explore,
                moodCategories = moods,
                homeMoodChips = chips,
            )
        }.getOrNull()
    }

    fun saveHomeExploreSwr(
        cacheDir: File?,
        signedIn: Boolean,
        langCode: String,
        shelves: List<AndroidHomeShelf>,
        exploreShelves: List<AndroidHomeShelf>,
        moodCategories: List<AndroidMoodCategory>,
        homeMoodChips: List<AndroidMoodChip>,
        providerKey: String = "ytm",
    ) {
        if (shelves.isEmpty() && exploreShelves.isEmpty()) return
        pageCacheStore?.let { store ->
            val normProvider = PageCacheStore.normalizeProvider(providerKey)
            val snapshot = HomeSwrSnapshot(
                providerKey = normProvider,
                signedIn = signedIn,
                langCode = langCode,
                savedAtMs = System.currentTimeMillis(),
                shelves = shelves,
                exploreShelves = exploreShelves,
                moodCategories = moodCategories,
                homeMoodChips = homeMoodChips,
            )
            val key = PageCacheStore.buildKey(normProvider, signedIn, langCode, PageCacheKind.HOME)
            store.put(key, PageCacheKind.HOME, normProvider, PageCacheCodecs.encodeHomeSwrSnapshot(snapshot))
            return
        }
        val dir = cacheDir ?: return
        val normProvider = normalizeProviderKey(providerKey)
        val payload = runCatching {
            JSONObject().apply {
                put("providerKey", normProvider)
                put("signedIn", signedIn)
                put("langCode", langCode)
                put("savedAtMs", System.currentTimeMillis())
                put("shelves", encodeShelves(shelves))
                put("exploreShelves", encodeShelves(exploreShelves))
                put("moodCategories", encodeMoodCategories(moodCategories))
                put("homeMoodChips", encodeMoodChips(homeMoodChips))
            }.toString()
        }.getOrNull() ?: return
        writeRestrictedJson(homeCacheFile(dir, normProvider), payload)
    }

    fun clearHomeExploreSwr(cacheDir: File?, providerKey: String? = null) {
        pageCacheStore?.let { store ->
            store.invalidateKind(PageCacheKind.HOME, providerKey)
        }
        val dir = cacheDir ?: return
        synchronized(fileLock) {
            if (providerKey != null) {
                dev.sonata.android.data.runCatchingUnit { homeCacheFile(dir, providerKey).delete() }
            } else {
                for (key in listOf("ytm", "tidal", "qobuz", "deezer")) {
                    dev.sonata.android.data.runCatchingUnit { homeCacheFile(dir, key).delete() }
                }
                dev.sonata.android.data.runCatchingUnit { File(dir, "sonata_home_swr.json").delete() }
            }
        }
    }

    fun loadArtistPageSwr(
        cacheDir: File?,
        key: String,
        providerKey: String = "ytm",
    ): Pair<Long, AndroidArtistPage>? {
        val normKey = key.trim().lowercase()
        if (normKey.isBlank()) return null
        pageCacheStore?.let { store ->
            val cacheKey = PageCacheStore.buildKey(providerKey, signedIn = false, langCode = "", kind = PageCacheKind.ARTIST, id = normKey)
            val entry = store.get(cacheKey, PageCacheKind.ARTIST) ?: return null
            val page = PageCacheCodecs.decodeArtistPage(entry.payload) ?: return null
            return entry.fetchedAtMs to page
        }
        val dir = cacheDir ?: return null
        val normProvider = normalizeProviderKey(providerKey)
        val namespacedKey = "$normProvider:$normKey"
        val file = File(dir, ARTIST_CACHE_FILE)
        if (!file.exists()) return null
        val raw = synchronized(fileLock) {
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        } ?: return null
        return runCatching {
            val root = JSONObject(raw)
            val entries = root.optJSONObject("entries") ?: return@runCatching null
            val entry = entries.optJSONObject(namespacedKey) ?: return@runCatching null
            val savedAt = entry.optLong("savedAtMs", 0L)
            val pageObj = entry.optJSONObject("page") ?: return@runCatching null
            savedAt to decodeArtistPage(pageObj)
        }.getOrNull()
    }

    fun saveArtistPageSwr(
        cacheDir: File?,
        page: AndroidArtistPage,
        queryName: String = "",
        providerKey: String = "ytm",
    ) {
        if (page.id.isBlank() && page.name.isBlank()) return
        pageCacheStore?.let { store ->
            val normProvider = PageCacheStore.normalizeProvider(providerKey)
            val payload = PageCacheCodecs.encodeArtistPage(page)
            val ids = buildList {
                page.id.trim().lowercase().takeIf { it.isNotBlank() }?.let { add(it) }
                page.channelId?.trim()?.lowercase()?.takeIf { it.isNotBlank() }?.let { add(it) }
                page.name.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("name:$it") }
                queryName.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("name:$it") }
            }.distinct()
            for (id in ids) {
                val cacheKey = PageCacheStore.buildKey(normProvider, signedIn = false, langCode = "", kind = PageCacheKind.ARTIST, id = id)
                store.put(cacheKey, PageCacheKind.ARTIST, normProvider, payload)
            }
            return
        }
        val dir = cacheDir ?: return
        val normProvider = normalizeProviderKey(providerKey)
        val now = System.currentTimeMillis()
        val encodedPage = encodeArtistPage(page)
        synchronized(fileLock) {
            dev.sonata.android.data.runCatchingUnit {
                val file = File(dir, ARTIST_CACHE_FILE)
                val root = if (file.exists()) {
                    runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: JSONObject()
                } else {
                    JSONObject()
                }
                val entries = root.optJSONObject("entries") ?: JSONObject()
                val keys = buildList {
                    page.id.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("$normProvider:$it") }
                    page.channelId?.trim()?.lowercase()?.takeIf { it.isNotBlank() }?.let { add("$normProvider:$it") }
                    page.name.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("$normProvider:name:$it") }
                    queryName.trim().lowercase().takeIf { it.isNotBlank() }?.let { add("$normProvider:name:$it") }
                }.distinct()
                val entryObj = JSONObject().apply {
                    put("savedAtMs", now)
                    put("page", encodedPage)
                }
                for (k in keys) {
                    entries.put(k, entryObj)
                }
                while (entries.length() > MAX_ARTIST_DISK_ENTRIES) {
                    var oldestKey: String? = null
                    var oldestTs = Long.MAX_VALUE
                    val it = entries.keys()
                    while (it.hasNext()) {
                        val k = it.next()
                        val ts = entries.optJSONObject(k)?.optLong("savedAtMs", 0L) ?: 0L
                        if (ts < oldestTs) {
                            oldestTs = ts
                            oldestKey = k
                        }
                    }
                    if (oldestKey != null) entries.remove(oldestKey) else break
                }
                root.put("entries", entries)
                writeRestrictedJsonLocked(file, root.toString())
            }
        }
    }

    fun clearArtistsSwr(cacheDir: File?) {
        pageCacheStore?.invalidateKind(PageCacheKind.ARTIST)
        val dir = cacheDir ?: return
        synchronized(fileLock) {
            dev.sonata.android.data.runCatchingUnit { File(dir, ARTIST_CACHE_FILE).delete() }
        }
    }

    private fun writeRestrictedJson(file: File, payload: String) {
        synchronized(fileLock) {
            writeRestrictedJsonLocked(file, payload)
        }
    }

    private fun writeRestrictedJsonLocked(file: File, payload: String) {
        dev.sonata.android.data.runCatchingUnit {
            file.parentFile?.let { parent ->
                if (!parent.exists()) {
                    parent.mkdirs()
                    dev.sonata.android.data.runCatchingUnit { Os.chmod(parent.absolutePath, 448) } // 0o700
                }
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val fd = runCatching {
                Os.open(
                    tmp.absolutePath,
                    android.system.OsConstants.O_WRONLY or
                        android.system.OsConstants.O_CREAT or
                        android.system.OsConstants.O_TRUNC,
                    384, // 0o600
                )
            }.getOrNull()
            if (fd != null) {
                FileOutputStream(fd).use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                }
            } else {
                tmp.writeText(payload, Charsets.UTF_8)
                dev.sonata.android.data.runCatchingUnit { Os.chmod(tmp.absolutePath, 384) }
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun encodeTrack(t: AndroidTrack): JSONObject = JSONObject().apply {
        put("id", t.id)
        put("title", t.title)
        put("artist", t.artist)
        put("album", t.album)
        t.durationSecs?.let { put("durationSecs", it.toLong()) }
        t.thumbnailUrl?.let { put("thumbnailUrl", it) }
        put("liked", t.liked)
        t.albumId?.let { put("albumId", it) }
        put("isExplicit", t.isExplicit)
    }

    private fun decodeTrack(o: JSONObject): AndroidTrack = AndroidTrack(
        id = o.optString("id", ""),
        title = o.optString("title", ""),
        artist = o.optString("artist", ""),
        album = o.optString("album", ""),
        durationSecs = if (o.has("durationSecs")) o.optLong("durationSecs").takeIf { it >= 0L }?.toULong() else null,
        thumbnailUrl = o.optString("thumbnailUrl", "").takeIf { it.isNotBlank() },
        liked = o.optBoolean("liked", false),
        albumId = o.optString("albumId", "").takeIf { it.isNotBlank() },
        isExplicit = o.optBoolean("isExplicit", false),
    )

    private fun encodeCard(c: AndroidHomeCard): JSONObject = JSONObject().apply {
        put("kind", c.kind.name)
        put("id", c.id)
        put("title", c.title)
        put("subtitle", c.subtitle)
        c.thumbnailUrl?.let { put("thumbnailUrl", it) }
        c.track?.let { put("track", encodeTrack(it)) }
    }

    private fun decodeCard(o: JSONObject): AndroidHomeCard {
        val kindName = o.optString("kind", AndroidHomeCardKind.SONG.name)
        val kind = AndroidHomeCardKind.entries.firstOrNull { it.name == kindName } ?: AndroidHomeCardKind.SONG
        return AndroidHomeCard(
            kind = kind,
            id = o.optString("id", ""),
            title = o.optString("title", ""),
            subtitle = o.optString("subtitle", ""),
            thumbnailUrl = o.optString("thumbnailUrl", "").takeIf { it.isNotBlank() },
            track = o.optJSONObject("track")?.let(::decodeTrack),
        )
    }

    private fun encodeShelves(shelves: List<AndroidHomeShelf>): JSONArray = JSONArray().apply {
        shelves.forEach { shelf ->
            put(
                JSONObject().apply {
                    put("title", shelf.title)
                    put("tracks", JSONArray().apply { shelf.tracks.forEach { put(encodeTrack(it)) } })
                    put("cards", JSONArray().apply { shelf.cards.forEach { put(encodeCard(it)) } })
                },
            )
        }
    }

    private fun decodeShelves(arr: JSONArray?): List<AndroidHomeShelf> {
        if (arr == null) return emptyList()
        val out = ArrayList<AndroidHomeShelf>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val tArr = o.optJSONArray("tracks")
            val tracks = if (tArr == null) emptyList() else List(tArr.length()) { idx ->
                tArr.optJSONObject(idx)?.let(::decodeTrack)
            }.filterNotNull()
            val cArr = o.optJSONArray("cards")
            val cards = if (cArr == null) emptyList() else List(cArr.length()) { idx ->
                cArr.optJSONObject(idx)?.let(::decodeCard)
            }.filterNotNull()
            out.add(
                AndroidHomeShelf(
                    title = o.optString("title", ""),
                    tracks = tracks,
                    cards = cards,
                ),
            )
        }
        return out
    }

    private fun encodeMoodCategories(cats: List<AndroidMoodCategory>): JSONArray = JSONArray().apply {
        cats.forEach { cat ->
            put(
                JSONObject().apply {
                    put("title", cat.title)
                    put("browseId", cat.browseId)
                    put("params", cat.params)
                    put("accentColor", cat.accentColor.toLong())
                    put("thumbnailUrl", cat.thumbnailUrl ?: JSONObject.NULL)
                },
            )
        }
    }

    private fun decodeMoodCategories(arr: JSONArray?): List<AndroidMoodCategory> {
        if (arr == null) return emptyList()
        val out = ArrayList<AndroidMoodCategory>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val thumb = o.optString("thumbnailUrl", "").takeIf { it.isNotBlank() && it != "null" }
            out.add(
                AndroidMoodCategory(
                    title = o.optString("title", ""),
                    browseId = o.optString("browseId", ""),
                    params = o.optString("params", ""),
                    accentColor = o.optLong("accentColor", 0L).toUInt(),
                    thumbnailUrl = thumb,
                ),
            )
        }
        return out
    }

    private fun encodeMoodChips(chips: List<AndroidMoodChip>): JSONArray = JSONArray().apply {
        chips.forEach { chip ->
            put(
                JSONObject().apply {
                    put("label", chip.label)
                    put("params", chip.params)
                },
            )
        }
    }

    private fun decodeMoodChips(arr: JSONArray?): List<AndroidMoodChip> {
        if (arr == null) return emptyList()
        val out = ArrayList<AndroidMoodChip>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                AndroidMoodChip(
                    label = o.optString("label", ""),
                    params = o.optString("params", ""),
                ),
            )
        }
        return out
    }

    private fun encodeArtistPage(p: AndroidArtistPage): JSONObject = JSONObject().apply {
        put("id", p.id)
        p.channelId?.let { put("channelId", it) }
        put("isSubscribed", p.isSubscribed)
        put("name", p.name)
        put("subtitle", p.subtitle)
        p.description?.let { put("description", it) }
        p.subscribers?.let { put("subscribers", it) }
        p.monthlyListeners?.let { put("monthlyListeners", it) }
        p.thumbnailUrl?.let { put("thumbnailUrl", it) }
        p.shufflePlaylistId?.let { put("shufflePlaylistId", it) }
        p.radioPlaylistId?.let { put("radioPlaylistId", it) }
        p.latestRelease?.let { put("latestRelease", encodeCard(it)) }
        put("popularTracks", JSONArray().apply { p.popularTracks.forEach { put(encodeTrack(it)) } })
        put("releases", JSONArray().apply { p.releases.forEach { put(encodeCard(it)) } })
        put("relatedArtists", JSONArray().apply { p.relatedArtists.forEach { put(encodeCard(it)) } })
    }

    private fun decodeArtistPage(o: JSONObject): AndroidArtistPage {
        fun decodeCardArray(arr: JSONArray?): List<AndroidHomeCard> =
            if (arr == null) emptyList() else List(arr.length()) { i -> arr.optJSONObject(i)?.let(::decodeCard) }.filterNotNull()
        val tArr = o.optJSONArray("popularTracks")
        val tracks = if (tArr == null) emptyList() else List(tArr.length()) { i -> tArr.optJSONObject(i)?.let(::decodeTrack) }.filterNotNull()
        return AndroidArtistPage(
            id = o.optString("id", ""),
            channelId = o.optString("channelId", "").takeIf { it.isNotBlank() },
            isSubscribed = o.optBoolean("isSubscribed", false),
            name = o.optString("name", ""),
            subtitle = o.optString("subtitle", ""),
            description = o.optString("description", "").takeIf { it.isNotBlank() },
            subscribers = o.optString("subscribers", "").takeIf { it.isNotBlank() },
            monthlyListeners = o.optString("monthlyListeners", "").takeIf { it.isNotBlank() },
            thumbnailUrl = o.optString("thumbnailUrl", "").takeIf { it.isNotBlank() },
            shufflePlaylistId = o.optString("shufflePlaylistId", "").takeIf { it.isNotBlank() },
            radioPlaylistId = o.optString("radioPlaylistId", "").takeIf { it.isNotBlank() },
            latestRelease = o.optJSONObject("latestRelease")?.let(::decodeCard),
            popularTracks = tracks,
            releases = decodeCardArray(o.optJSONArray("releases")),
            relatedArtists = decodeCardArray(o.optJSONArray("relatedArtists")),
        )
    }
}
