package dev.sonata.android

import dev.sonata.android.ui.themes.SearchSection
import dev.sonata.android.ui.themes.searchCardsForSection
import dev.sonata.android.ui.themes.searchSections
import dev.sonata.android.viewmodel.nativePlaylistTrackId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind

class CatalogSearchAndPlaylistTest {
    @Test
    fun nativePlaylistIdsStayOnTheirOwnService() {
        for (provider in listOf("deezer", "tidal", "qobuz")) {
            val id = "$provider:track:123"
            assertEquals(id, nativePlaylistTrackId(provider, id))
            assertNull(nativePlaylistTrackId(provider, "$provider:album:123"))
            assertNull(nativePlaylistTrackId(provider, "$provider:track:"))
            assertNull(nativePlaylistTrackId(provider, "$provider:track:abc"))
            assertNull(nativePlaylistTrackId(provider, "dQw4w9WgXcQ"))
        }
        assertNull(nativePlaylistTrackId("deezer", "tidal:track:123"))
        assertNull(nativePlaylistTrackId("ytm", "deezer:track:123"))
    }

    @Test
    fun catalogPreviewsAndFiltersUseCardKindAndStableIds() {
        val artist = AndroidHomeCard(AndroidHomeCardKind.ARTIST, "deezer:artist:1", "A", "", null, null)
        val album = AndroidHomeCard(AndroidHomeCardKind.ALBUM, "deezer:album:2", "B", "", null, null)
        val mix = AndroidHomeCard(AndroidHomeCardKind.PLAYLIST, "deezer:playlist:3", "C", "", null, null)
        val other = mix.copy(id = "deezer:playlist:4")
        val cards = listOf(artist, album, mix, other, mix)
        assertEquals(listOf(artist, album, mix, other), searchCardsForSection(SearchSection.CATALOG, cards))
        assertEquals(listOf(artist), searchCardsForSection(SearchSection.ARTISTS, cards))
        assertEquals(listOf(album), searchCardsForSection(SearchSection.ALBUMS, cards))
        assertEquals(listOf(mix, other), searchCardsForSection(SearchSection.PLAYLISTS, cards))
        assertEquals(emptyList<AndroidHomeCard>(), searchCardsForSection(SearchSection.SONGS, cards))
        assertEquals(
            listOf(SearchSection.CATALOG, SearchSection.PLAYLISTS, SearchSection.LIBRARY, SearchSection.SERVERS),
            searchSections(personalOnly = true, servers = true),
        )
    }
}
