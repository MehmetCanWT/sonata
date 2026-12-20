package dev.sonata.android

import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidTrack

class ThumbnailFallbackTest {
    @Test
    fun appleArtRejectsOtherRecordingsAndUntrustedHosts() {
        val resolver = SonataThumbnailInterceptor
        assertTrue(resolver.isAppleArtwork("https://is1-ssl.mzstatic.com/image/cover.jpg"))
        assertTrue(!resolver.isAppleArtwork("https://mzstatic.com.other.test/cover.jpg"))
        assertTrue(!resolver.isAppleArtwork("http://is1.mzstatic.com/cover.jpg"))
        fun matches(artist: String, title: String, millis: Long) =
            resolver.matchesAppleCandidate("artist", "artist", "track", artist, title, 180, millis)
        assertTrue(matches("artist", "track", 182_000))
        assertTrue(!matches("another artist", "track", 180_000))
        assertTrue(!matches("artist", "track two", 180_000))
        assertTrue(!matches("artist", "track", 218_000))
    }


    private fun sampleTrack(
        id: String = "local:1",
        title: String = "Её парень",
        artist: String = "Shluzov",
        album: String = "Single",
        thumbnailUrl: String? = null,
    ) = AndroidTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationSecs = 120u,
        thumbnailUrl = thumbnailUrl,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun effectiveCoverUrlSynthesizesItunesUriWhenArtworkIsMissingOnAnyPlatform() {
        val localNoArt = sampleTrack(id = "smb:track:42", thumbnailUrl = null)
        val blankArt = sampleTrack(id = "subsonic:99", thumbnailUrl = "   ")
        val urlNull = SonataThumbnailInterceptor.effectiveCoverUrl(localNoArt)
        val urlBlank = SonataThumbnailInterceptor.effectiveCoverUrl(blankArt)

        assertTrue(urlNull?.startsWith("sonata-itunes://track/") == true)
        assertEquals(urlNull, urlBlank)
        assertEquals(urlNull, localNoArt.effectiveArtworkAt(544))
    }

    @Test
    fun effectiveCoverUrlPreservesRealCoverAndSkipsMissingMetadata() {
        val existingUrl = "https://cdn-images.dzcdn.net/images/cover/abc123/500x500-000000-80-0-0.jpg"
        val withArt = sampleTrack(thumbnailUrl = existingUrl)
        assertEquals(existingUrl, SonataThumbnailInterceptor.effectiveCoverUrl(withArt))

        val noArtist = sampleTrack(artist = "  ", thumbnailUrl = null)
        assertNull(SonataThumbnailInterceptor.effectiveCoverUrl(noArtist))
    }

    @Test
    fun effectiveCardCoverUrlHandlesAlbumSubtitleAndRejectsTrackCountLabels() {
        val albumNoArt = AndroidHomeCard(
            kind = AndroidHomeCardKind.ALBUM,
            id = "jellyfin:album:1",
            title = "Random Access Memories",
            subtitle = "Daft Punk • 2013",
            thumbnailUrl = null,
            track = null,
        )
        val synth = SonataThumbnailInterceptor.effectiveCardCoverUrl(albumNoArt)
        assertTrue(synth?.startsWith("sonata-itunes://album/") == true)
        assertEquals(synth, albumNoArt.effectiveArtworkAt(600))

        val editorialCountOnly = AndroidHomeCard(
            kind = AndroidHomeCardKind.PLAYLIST,
            id = "deezer:pl:1",
            title = "100% Eminem",
            subtitle = "40 şarkı",
            thumbnailUrl = null,
            track = null,
        )
        assertNull(SonataThumbnailInterceptor.effectiveCardCoverUrl(editorialCountOnly))
    }

    @Test
    fun artworkAtResizesMzstaticUrlsCleanly() {
        val url = "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/100x100bb.jpg"
        assertEquals(
            "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/1024x1024bb.jpg",
            url.artworkAt(1024),
        )
    }
}
