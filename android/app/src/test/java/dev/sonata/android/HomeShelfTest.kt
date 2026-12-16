package dev.sonata.android

import dev.sonata.android.ui.components.filterEditablePlaylistsForTargets
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import dev.sonata.android.ui.i18n.localizeHomeSubtitle
import dev.sonata.android.ui.i18n.localizePlaylistName
import dev.sonata.android.ui.i18n.localizeShelfTitle
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidTrack

class HomeShelfTest {
    @Test
    fun providerHeadersFollowTheCurrentLanguageAndPreserveUnknownNames() {
        val cases = mapOf(
            "Top Tracks" to "Popüler Şarkılar",
            "Top Songs" to "Popüler Şarkılar",
            "Top Artists" to "Popüler Sanatçılar",
            "Your Top Artists" to "En Çok Dinlenen Sanatçılar",
            "Top Albums" to "Popüler Albümler",
            " Top Playlist " to "Popüler Çalma Listeleri",
            "TOP PLAYLISTS" to "Popüler Çalma Listeleri",
            "Your Mix" to "Miksin",
            "Your Mixes" to "Mikslerin",
            "Deezer Curated Playlists" to "Deezer Seçkileri",
            "Mixes & Stations" to "Miksler ve İstasyonlar",
            "Deezer Stations" to "Deezer İstasyonları",
            "Mood & Theme Mixes" to "Ruh Hali ve Tema Miksleri",
            "Qobuz Editorial Stations" to "Qobuz Editör İstasyonları",
            "Curated Mixes" to "Seçilmiş Miksler",
            "Daily Discovery" to "Günlük Keşif",
            "Suggested New Albums" to "Yeni Çıkanlar",
            "Recommended for You" to "Senin İçin Önerilenler",
            "Staff Picks" to "Editör Seçimleri",
            "Essential Albums" to "Temel Albümler",
            "Most Streamed" to "En Çok Dinlenenler",
            "Flow" to "Flow",
            "Your Mix by Ada" to "Your Mix by Ada",
        )
        cases.forEach { (raw, expected) ->
            assertEquals(raw, expected, localizeShelfTitle(raw, TurkishSonataStrings))
        }
        assertEquals("32 parça", localizeHomeSubtitle("32 tracks", AndroidHomeCardKind.PLAYLIST, TurkishSonataStrings))
        assertEquals("50 parça · 1 444 hayran", localizeHomeSubtitle("50 tracks - 1 444 fans", AndroidHomeCardKind.PLAYLIST, TurkishSonataStrings))
        assertEquals("Muse", localizeHomeSubtitle("by Muse", AndroidHomeCardKind.ALBUM, TurkishSonataStrings))
        assertEquals("1.2M hayran", localizeHomeSubtitle("1.2M fans", AndroidHomeCardKind.ARTIST, TurkishSonataStrings))
        assertEquals("Sınırsız kişisel miks", localizeHomeSubtitle("Infinite personalized mix", AndroidHomeCardKind.PLAYLIST, TurkishSonataStrings))
        assertEquals("Deezer Miksi", localizeHomeSubtitle("Deezer Mix", AndroidHomeCardKind.PLAYLIST, TurkishSonataStrings))
        assertEquals("For fans", localizeHomeSubtitle("For fans", AndroidHomeCardKind.ARTIST, TurkishSonataStrings))
        assertEquals("Beğenilen Şarkılar", localizePlaylistName("deezer:liked", "Liked Songs", TurkishSonataStrings))
        assertEquals("Beğenilen Şarkılar", localizePlaylistName("VLLM", "Liked Music", TurkishSonataStrings))
        assertEquals("My Mix", localizePlaylistName("deezer:playlist:123", "My Mix", TurkishSonataStrings))
        assertEquals("Your Mix", localizeShelfTitle("Your Mix", EnglishSonataStrings))
        assertEquals("Ваш микс", localizeShelfTitle("Your Mix", RussianSonataStrings))
    }

    @Test
    fun addToPlaylistPickerExcludesReadOnlyExternalPlaylists() {
        val target = AndroidTrack("deezer:track:1", "Track", "Artist", "Album", 180uL, null, false, null, false)
        val playlists = listOf(
            AndroidPlaylist("deezer:liked", "Liked Songs", null, isOwned = true),
            AndroidPlaylist("deezer:playlist:10", "My Playlist", null, isOwned = true),
            AndroidPlaylist("deezer:playlist:99", "Editorial Playlist", null, isOwned = false),
            AndroidPlaylist("personal:1", "Personal", null, isOwned = true),
            AndroidPlaylist(SonataViewModel.DOWNLOADS_PLAYLIST_ID, "Downloads", null, isOwned = false),
        )
        val filtered = filterEditablePlaylistsForTargets(playlists, listOf(target))
        assertEquals(
            listOf("deezer:liked", "deezer:playlist:10", "personal:1"),
            filtered.map { it.id },
        )
    }

    @Test
    fun chartsComeFirstWithoutReorderingTracksOrPersonalizedShelves() {
        val titles = listOf("Flow", "Top Albums", "Your Mix", "Top Artists", "Top Tracks", "Popular")
        val shelves = titles.map { title ->
            val tracks = listOf("B", "A").map { id ->
                AndroidTrack(id, id, "Artist", "Album", 200uL, null, false, null, false)
            }
            AndroidHomeShelf(title, tracks, emptyList())
        }
        val ordered = orderedHomeShelves(shelves)
        assertEquals(
            listOf("Top Tracks", "Top Artists", "Popular", "Top Albums", "Flow", "Your Mix"),
            ordered.map { it.title },
        )
        assertEquals(listOf("B", "A"), ordered.first().tracks.map { it.id })
    }
}
