/*
 * Pure org.json codecs for PageCacheStore snapshots.
 * Kept free of Android framework dependencies so all round-trip tests run directly on the JVM.
 */
package dev.sonata.android.data

import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidTrack

internal data class CollectionDetailCacheSnapshot(
    val id: String,
    val title: String,
    val subtitle: String,
    val coverUrl: String?,
    val kindLabel: String,
    val year: String?,
    val tracks: List<AndroidTrack>,
)

internal data class ShelvesCacheSnapshot(
    val shelves: List<AndroidHomeShelf>,
)

internal data class SearchCacheSnapshot(
    val query: String,
    val tracks: List<AndroidTrack>,
    val catalogCards: List<AndroidHomeCard> = emptyList(),
    val listTitle: String = "",
)

internal object PageCacheCodecs {

    fun encodeHomeSwrSnapshot(snapshot: HomeSwrSnapshot): String = JSONObject().apply {
        put("providerKey", PageCacheStore.normalizeProvider(snapshot.providerKey))
        put("signedIn", snapshot.signedIn)
        put("langCode", snapshot.langCode)
        put("savedAtMs", snapshot.savedAtMs)
        put("shelves", encodeShelves(snapshot.shelves))
        put("exploreShelves", encodeShelves(snapshot.exploreShelves))
        put("moodCategories", encodeMoodCategories(snapshot.moodCategories))
        put("homeMoodChips", encodeMoodChips(snapshot.homeMoodChips))
    }.toString()

    fun decodeHomeSwrSnapshot(payload: String): HomeSwrSnapshot? = runCatching {
        val obj = JSONObject(payload)
        HomeSwrSnapshot(
            providerKey = PageCacheStore.normalizeProvider(obj.optString("providerKey", "ytm")),
            signedIn = obj.optBoolean("signedIn", false),
            langCode = obj.optString("langCode", ""),
            savedAtMs = obj.optLong("savedAtMs", 0L),
            shelves = decodeShelves(obj.optJSONArray("shelves")),
            exploreShelves = decodeShelves(obj.optJSONArray("exploreShelves")),
            moodCategories = decodeMoodCategories(obj.optJSONArray("moodCategories")),
            homeMoodChips = decodeMoodChips(obj.optJSONArray("homeMoodChips")),
        )
    }.getOrNull()

    fun encodeArtistPage(page: AndroidArtistPage): String = encodeArtistPageJson(page).toString()

    fun decodeArtistPage(payload: String): AndroidArtistPage? = runCatching {
        decodeArtistPageJson(JSONObject(payload))
    }.getOrNull()

    fun encodeCollectionDetail(snapshot: CollectionDetailCacheSnapshot): String = JSONObject().apply {
        put("id", snapshot.id)
        put("title", snapshot.title)
        put("subtitle", snapshot.subtitle)
        putNullableString("coverUrl", snapshot.coverUrl)
        put("kindLabel", snapshot.kindLabel)
        putNullableString("year", snapshot.year)
        put("tracks", encodeTracks(snapshot.tracks))
    }.toString()

    fun decodeCollectionDetail(payload: String): CollectionDetailCacheSnapshot? = runCatching {
        val obj = JSONObject(payload)
        CollectionDetailCacheSnapshot(
            id = obj.optString("id", ""),
            title = obj.optString("title", ""),
            subtitle = obj.optString("subtitle", ""),
            coverUrl = obj.optNullableString("coverUrl"),
            kindLabel = obj.optString("kindLabel", ""),
            year = obj.optNullableString("year"),
            tracks = decodeTracks(obj.optJSONArray("tracks")),
        )
    }.getOrNull()

    fun encodeShelvesSnapshot(snapshot: ShelvesCacheSnapshot): String = JSONObject().apply {
        put("shelves", encodeShelves(snapshot.shelves))
    }.toString()

    fun decodeShelvesSnapshot(payload: String): ShelvesCacheSnapshot? = runCatching {
        val obj = JSONObject(payload)
        ShelvesCacheSnapshot(
            shelves = decodeShelves(obj.optJSONArray("shelves")),
        )
    }.getOrNull()

    fun encodeSearchSnapshot(snapshot: SearchCacheSnapshot): String = JSONObject().apply {
        put("query", snapshot.query)
        put("tracks", encodeTracks(snapshot.tracks))
        put("catalogCards", encodeCards(snapshot.catalogCards))
        put("listTitle", snapshot.listTitle)
    }.toString()

    fun decodeSearchSnapshot(payload: String): SearchCacheSnapshot? = runCatching {
        val obj = JSONObject(payload)
        SearchCacheSnapshot(
            query = obj.optString("query", ""),
            tracks = decodeTracks(obj.optJSONArray("tracks")),
            catalogCards = decodeCards(obj.optJSONArray("catalogCards")),
            listTitle = obj.optString("listTitle", ""),
        )
    }.getOrNull()

    internal fun encodeTrack(track: AndroidTrack): JSONObject = JSONObject().apply {
        put("id", track.id)
        put("title", track.title)
        put("artist", track.artist)
        put("album", track.album)
        if (track.durationSecs != null) put("durationSecs", track.durationSecs!!.toLong())
        putNullableString("thumbnailUrl", track.thumbnailUrl)
        put("liked", track.liked)
        putNullableString("albumId", track.albumId)
        put("isExplicit", track.isExplicit)
    }

    internal fun decodeTrack(obj: JSONObject): AndroidTrack = AndroidTrack(
        id = obj.optString("id", ""),
        title = obj.optString("title", ""),
        artist = obj.optString("artist", ""),
        album = obj.optString("album", ""),
        durationSecs = if (obj.has("durationSecs") && !obj.isNull("durationSecs")) {
            obj.optLong("durationSecs", -1L).takeIf { it >= 0L }?.toULong()
        } else {
            null
        },
        thumbnailUrl = obj.optNullableString("thumbnailUrl"),
        liked = obj.optBoolean("liked", false),
        albumId = obj.optNullableString("albumId"),
        isExplicit = obj.optBoolean("isExplicit", false),
    )

    internal fun encodeCard(card: AndroidHomeCard): JSONObject = JSONObject().apply {
        put("kind", card.kind.name)
        put("id", card.id)
        put("title", card.title)
        put("subtitle", card.subtitle)
        putNullableString("thumbnailUrl", card.thumbnailUrl)
        card.track?.let { put("track", encodeTrack(it)) }
    }

    internal fun decodeCard(obj: JSONObject): AndroidHomeCard {
        val kindName = obj.optString("kind", AndroidHomeCardKind.SONG.name)
        val kind = AndroidHomeCardKind.entries.firstOrNull { it.name == kindName }
            ?: AndroidHomeCardKind.SONG
        return AndroidHomeCard(
            kind = kind,
            id = obj.optString("id", ""),
            title = obj.optString("title", ""),
            subtitle = obj.optString("subtitle", ""),
            thumbnailUrl = obj.optNullableString("thumbnailUrl"),
            track = obj.optJSONObject("track")?.let(::decodeTrack),
        )
    }

    internal fun encodeShelf(shelf: AndroidHomeShelf): JSONObject = JSONObject().apply {
        put("title", shelf.title)
        put("tracks", encodeTracks(shelf.tracks))
        put("cards", encodeCards(shelf.cards))
    }

    internal fun decodeShelf(obj: JSONObject): AndroidHomeShelf = AndroidHomeShelf(
        title = obj.optString("title", ""),
        tracks = decodeTracks(obj.optJSONArray("tracks")),
        cards = decodeCards(obj.optJSONArray("cards")),
    )

    private fun encodeTracks(tracks: List<AndroidTrack>): JSONArray = JSONArray().apply {
        tracks.forEach { put(encodeTrack(it)) }
    }

    private fun decodeTracks(arr: JSONArray?): List<AndroidTrack> {
        if (arr == null) return emptyList()
        val out = ArrayList<AndroidTrack>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(decodeTrack(it)) }
        }
        return out
    }

    private fun encodeCards(cards: List<AndroidHomeCard>): JSONArray = JSONArray().apply {
        cards.forEach { put(encodeCard(it)) }
    }

    private fun decodeCards(arr: JSONArray?): List<AndroidHomeCard> {
        if (arr == null) return emptyList()
        val out = ArrayList<AndroidHomeCard>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(decodeCard(it)) }
        }
        return out
    }

    private fun encodeShelves(shelves: List<AndroidHomeShelf>): JSONArray = JSONArray().apply {
        shelves.forEach { put(encodeShelf(it)) }
    }

    private fun decodeShelves(arr: JSONArray?): List<AndroidHomeShelf> {
        if (arr == null) return emptyList()
        val out = ArrayList<AndroidHomeShelf>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(decodeShelf(it)) }
        }
        return out
    }

    private fun encodeMoodCategories(categories: List<AndroidMoodCategory>): JSONArray = JSONArray().apply {
        categories.forEach { cat ->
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
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                AndroidMoodCategory(
                    title = obj.optString("title", ""),
                    browseId = obj.optString("browseId", ""),
                    params = obj.optString("params", ""),
                    accentColor = obj.optLong("accentColor", 0L).toUInt(),
                    thumbnailUrl = obj.optNullableString("thumbnailUrl"),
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
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                AndroidMoodChip(
                    label = obj.optString("label", ""),
                    params = obj.optString("params", ""),
                ),
            )
        }
        return out
    }

    private fun encodeArtistPageJson(page: AndroidArtistPage): JSONObject = JSONObject().apply {
        put("id", page.id)
        putNullableString("channelId", page.channelId)
        put("isSubscribed", page.isSubscribed)
        put("name", page.name)
        put("subtitle", page.subtitle)
        putNullableString("description", page.description)
        putNullableString("subscribers", page.subscribers)
        putNullableString("monthlyListeners", page.monthlyListeners)
        putNullableString("thumbnailUrl", page.thumbnailUrl)
        putNullableString("shufflePlaylistId", page.shufflePlaylistId)
        putNullableString("radioPlaylistId", page.radioPlaylistId)
        page.latestRelease?.let { put("latestRelease", encodeCard(it)) }
        put("popularTracks", encodeTracks(page.popularTracks))
        put("releases", encodeCards(page.releases))
        put("relatedArtists", encodeCards(page.relatedArtists))
    }

    private fun decodeArtistPageJson(obj: JSONObject): AndroidArtistPage = AndroidArtistPage(
        id = obj.optString("id", ""),
        channelId = obj.optNullableString("channelId"),
        isSubscribed = obj.optBoolean("isSubscribed", false),
        name = obj.optString("name", ""),
        subtitle = obj.optString("subtitle", ""),
        description = obj.optNullableString("description"),
        subscribers = obj.optNullableString("subscribers"),
        monthlyListeners = obj.optNullableString("monthlyListeners"),
        thumbnailUrl = obj.optNullableString("thumbnailUrl"),
        shufflePlaylistId = obj.optNullableString("shufflePlaylistId"),
        radioPlaylistId = obj.optNullableString("radioPlaylistId"),
        latestRelease = obj.optJSONObject("latestRelease")?.let(::decodeCard),
        popularTracks = decodeTracks(obj.optJSONArray("popularTracks")),
        releases = decodeCards(obj.optJSONArray("releases")),
        relatedArtists = decodeCards(obj.optJSONArray("relatedArtists")),
    )

    private fun JSONObject.putNullableString(key: String, value: String?) {
        if (value != null) {
            put(key, value)
        }
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key, "").takeIf { it.isNotBlank() }
    }
}
