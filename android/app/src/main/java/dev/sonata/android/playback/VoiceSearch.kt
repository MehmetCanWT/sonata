@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.playback

import android.os.Bundle
import android.provider.MediaStore
import java.text.Normalizer
import java.util.Locale

/**
 * Parsed intent behind a spoken `"play ... on Sonata"` request from Android Auto or Assistant.
 */
sealed interface VoiceRequest {
    val shuffle: Boolean

    data object Resume : VoiceRequest {
        override val shuffle: Boolean = false
    }

    data class Liked(override val shuffle: Boolean = false) : VoiceRequest
    data class Downloads(override val shuffle: Boolean = false) : VoiceRequest
    data class Artist(val name: String, override val shuffle: Boolean = false) : VoiceRequest
    data class Album(val title: String, val artist: String?, override val shuffle: Boolean = false) : VoiceRequest
    data class Playlist(val name: String, override val shuffle: Boolean = false) : VoiceRequest
    data class Song(val text: String, override val shuffle: Boolean = false) : VoiceRequest
    data class Top(val text: String, override val shuffle: Boolean = false) : VoiceRequest
}

/**
 * Thrown/signalled when a voice request yields nothing to play so the existing queue stays intact.
 */
class VoiceNotFound(val request: VoiceRequest) : Exception("Nothing to play for $request")

sealed interface VoiceSearchOutcome {
    data class Found(val trackCount: Int) : VoiceSearchOutcome
    data object Resumed : VoiceSearchOutcome
    data class NotFound(val queryLabel: String) : VoiceSearchOutcome
    data object Offline : VoiceSearchOutcome
}

object VoiceSearch {
    const val FOCUS_ARTIST = MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE
    const val FOCUS_ALBUM = MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE
    const val FOCUS_SONG = MediaStore.Audio.Media.ENTRY_CONTENT_TYPE
    const val FOCUS_PLAYLIST = MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE
    const val FOCUS_GENRE = MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE
    const val FOCUS_ANY = "vnd.android.cursor.item/*"

    private val EXTRA_KEYS = listOf(
        MediaStore.EXTRA_MEDIA_FOCUS,
        MediaStore.EXTRA_MEDIA_TITLE,
        MediaStore.EXTRA_MEDIA_ARTIST,
        MediaStore.EXTRA_MEDIA_ALBUM,
        MediaStore.EXTRA_MEDIA_GENRE,
        MediaStore.EXTRA_MEDIA_PLAYLIST,
    )

    private val FILLER_WORDS = setOf("my", "the", "playlist", "a", "benim", "calma", "listem", "liste")
    private val DIACRITICS = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")
    private val SPACES = Regex("\\s+")
    private val ON_SONATA = Regex(
        "(^|\\s+)(on|in|from|with|using)\\s+sonata(\\s+music)?\\s*$|\\s+sonata(?:'da|'de|da|de)?\\s*$",
        RegexOption.IGNORE_CASE,
    )
    private val PLAY_PREFIX = Regex("^(play|cal|çal|oynat)\\s+|\\s+(cal|çal|oynat)$", RegexOption.IGNORE_CASE)
    private val SHUFFLE_REGEX = Regex(
        "^shuffle\\b\\s*|\\s*\\bon shuffle$|\\s*\\bshuffled$|^karisik\\b\\s*|\\s*\\bkarisik$",
        RegexOption.IGNORE_CASE,
    )
    private val LIKED_REGEX = Regex(
        "^(my\\s+)?((liked|favou?rite|loved)\\s+(songs|music|tracks)|likes|favou?rites|(songs|music)\\s+i\\s+(like|liked|love))$|" +
            "^(benim\\s+)?(begenilen(leri)?|favori(leri)?|sevdigim)\\s*(sarkilar(i|imi)?|muzikler(i)?|parcalar(i)?)?$",
        RegexOption.IGNORE_CASE,
    )
    private val DOWNLOADS_REGEX = Regex(
        "^(my\\s+)?(downloads|downloaded\\s+(songs|music)|offline\\s+(songs|music))$|" +
            "^(benim\\s+)?(indirilen(ler|leri)?|indirilen\\s+(sarkilar(i)?|muzikler(i)?)|cevrimdisi\\s+(sarkilar(i)?|muzikler(i)?))$",
        RegexOption.IGNORE_CASE,
    )

    fun parse(query: String?, extras: Bundle?): VoiceRequest = parse(
        query = query,
        focus = extras?.getString(MediaStore.EXTRA_MEDIA_FOCUS),
        title = extras?.getString(MediaStore.EXTRA_MEDIA_TITLE),
        artist = extras?.getString(MediaStore.EXTRA_MEDIA_ARTIST),
        album = extras?.getString(MediaStore.EXTRA_MEDIA_ALBUM),
        genre = extras?.getString(MediaStore.EXTRA_MEDIA_GENRE),
        playlist = extras?.getString(MediaStore.EXTRA_MEDIA_PLAYLIST),
    )

    fun extrasOf(from: Bundle?): Bundle? {
        if (from == null) return null
        val out = Bundle()
        for (key in EXTRA_KEYS) {
            from.getString(key)?.let { out.putString(key, it) }
        }
        return out.takeIf { !it.isEmpty }
    }

    fun parse(
        query: String?,
        focus: String? = null,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        genre: String? = null,
        playlist: String? = null,
    ): VoiceRequest {
        val cleanedQuery = stripDiacritics(clean(query))
        val shuffle = SHUFFLE_REGEX.containsMatchIn(cleanedQuery)
        val text = clean(query).replace(SHUFFLE_REGEX, "").trim().let { raw ->
            if (shuffle) {
                raw.replace(Regex("(?i)^karışık\\s+"), "").replace(Regex("(?i)\\s+karışık$"), "").trim()
            } else {
                raw
            }
        }
        val t = clean(title)
        val ar = clean(artist)
        val al = clean(album)
        val g = clean(genre)
        val pl = clean(playlist)

        val ownNormalized = stripDiacritics(pl.ifEmpty { text })
            .replace(Regex("\\s+(cal|oynat)$"), "")
            .trim()
        if (LIKED_REGEX.matches(ownNormalized)) return VoiceRequest.Liked(shuffle)
        if (DOWNLOADS_REGEX.matches(ownNormalized)) return VoiceRequest.Downloads(shuffle)

        val focused = when (focus) {
            FOCUS_ARTIST -> ar.ifEmpty { text }.takeIf { it.isNotEmpty() }?.let {
                VoiceRequest.Artist(it, shuffle)
            }
            FOCUS_ALBUM -> al.ifEmpty { text }.takeIf { it.isNotEmpty() }?.let {
                VoiceRequest.Album(it, ar.ifEmpty { null }, shuffle)
            }
            FOCUS_PLAYLIST -> pl.ifEmpty { text }.takeIf { it.isNotEmpty() }?.let {
                VoiceRequest.Playlist(it, shuffle)
            }
            FOCUS_SONG -> {
                val combined = if (t.isNotEmpty()) listOf(t, ar).filter { it.isNotEmpty() }.joinToString(" ") else text
                combined.takeIf { it.isNotEmpty() }?.let { VoiceRequest.Song(it, shuffle) }
            }
            FOCUS_GENRE -> g.ifEmpty { text }.takeIf { it.isNotEmpty() }?.let {
                VoiceRequest.Song(it, shuffle)
            }
            else -> null
        }
        if (focused != null) return focused

        return when {
            text.isNotEmpty() -> VoiceRequest.Top(text, shuffle)
            al.isNotEmpty() -> VoiceRequest.Album(al, ar.ifEmpty { null }, shuffle)
            t.isNotEmpty() -> VoiceRequest.Song(listOf(t, ar).filter { it.isNotEmpty() }.joinToString(" "), shuffle)
            ar.isNotEmpty() -> VoiceRequest.Artist(ar, shuffle)
            pl.isNotEmpty() -> VoiceRequest.Playlist(pl, shuffle)
            g.isNotEmpty() -> VoiceRequest.Song(g, shuffle)
            shuffle -> VoiceRequest.Liked(true)
            else -> VoiceRequest.Resume
        }
    }

    /**
     * Match score between candidate [name] and spoken [spoken]:
     * `3` exact normalized match, `2` all spoken words contained, `1` subset match, `0` no match.
     */
    fun names(name: String, spoken: String): Int {
        val a = words(name)
        val b = words(spoken)
        if (a.isEmpty() || b.isEmpty()) return 0
        return when {
            a == b -> 3
            a.joinToString("") == b.joinToString("") -> 3
            a.containsAll(b) -> 2
            b.containsAll(a) && a.size >= 2 -> 1
            else -> 0
        }
    }

    private fun clean(s: String?): String {
        val trimmed = s?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        return trimmed
            .replace(ON_SONATA, "")
            .replace(PLAY_PREFIX, "")
            .trim()
            .replace(SPACES, " ")
    }

    private fun stripDiacritics(s: String): String =
        Normalizer.normalize(s.lowercase(Locale.ROOT).replace('ı', 'i'), Normalizer.Form.NFD)
            .replace(DIACRITICS, "")

    private fun words(s: String): List<String> =
        stripDiacritics(s)
            .split(NOT_WORD)
            .filter { it.isNotEmpty() && it !in FILLER_WORDS }
}
