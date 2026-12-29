package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import coil3.Image
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.size.Size
import dev.sonata.android.data.SonataThumbnailInterceptor
import dev.sonata.android.ui.artworkAt
import dev.sonata.android.ui.effectiveArtworkAt
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

    @Test
    fun findHintDecodesSyntheticUriOnCacheMiss() {
        val trackHint = SonataThumbnailInterceptor.findHint("sonata-itunes://track/daft+punk/instant+crush")
        assertNotNull(trackHint)
        assertEquals("daft punk", trackHint?.artist)
        assertEquals("instant crush", trackHint?.title)
        assertEquals(false, trackHint?.isAlbumCard)
        assertEquals("", trackHint?.album)

        val albumHint = SonataThumbnailInterceptor.findHint(
            "sonata-itunes://album/pink+floyd/the+dark+side+of+the+moon",
        )
        assertNotNull(albumHint)
        assertEquals("pink floyd", albumHint?.artist)
        assertEquals("the dark side of the moon", albumHint?.title)
        assertEquals(true, albumHint?.isAlbumCard)
        assertEquals("the dark side of the moon", albumHint?.album)

        assertNull(SonataThumbnailInterceptor.findHint("sonata-itunes://track/missing-title"))
        assertNull(SonataThumbnailInterceptor.findHint("sonata-itunes://playlist/artist/title"))
    }

    @Test
    fun stripModifiersRemovesYearRemastersAndEditionTags() {
        assertEquals(
            "Instant Crush",
            SonataThumbnailInterceptor.stripModifiers("Instant Crush (2013 Remaster)"),
        )
        assertEquals(
            "Time",
            SonataThumbnailInterceptor.stripModifiers("Time (2013 Remastered)"),
        )
        assertEquals(
            "Thriller",
            SonataThumbnailInterceptor.stripModifiers("Thriller (40th Anniversary Expanded Edition)"),
        )
        assertEquals(
            "Discovery",
            SonataThumbnailInterceptor.stripModifiers("Discovery (Special Edition)"),
        )
        assertEquals(
            "Homework",
            SonataThumbnailInterceptor.stripModifiers("Homework (Expanded Edition)"),
        )
        assertEquals(
            "Random Access Memories",
            SonataThumbnailInterceptor.stripModifiers("Random Access Memories (Bonus Track Version)"),
        )
        assertEquals(
            "Song (1999)",
            SonataThumbnailInterceptor.stripModifiers("Song (1999)"),
        )
    }

    @Test
    fun trackArtHintPreservesRealTrackId() {
        val missingArtTrack = sampleTrack(id = "deezer:track:123456", thumbnailUrl = null)
        val synthUrl = SonataThumbnailInterceptor.effectiveCoverUrl(missingArtTrack)
        assertNotNull(synthUrl)
        assertEquals("deezer:track:123456", SonataThumbnailInterceptor.findHint(synthUrl!!)?.trackId)

        val realArtUrl = "https://cdn-images.dzcdn.net/images/cover/real1234/500x500-000000-80-0-0.jpg"
        val withArtTrack = sampleTrack(id = "deezer:track:789012", thumbnailUrl = realArtUrl)
        SonataThumbnailInterceptor.registerTrackHint(withArtTrack)
        assertEquals("deezer:track:789012", SonataThumbnailInterceptor.findHint(realArtUrl)?.trackId)

        val albumCard = AndroidHomeCard(
            kind = AndroidHomeCardKind.ALBUM,
            id = "deezer:album:555",
            title = "Discovery",
            subtitle = "Daft Punk • 2001",
            thumbnailUrl = null,
            track = null,
        )
        val albumSynth = SonataThumbnailInterceptor.effectiveCardCoverUrl(albumCard)
        assertNotNull(albumSynth)
        assertEquals("deezer:album:555", SonataThumbnailInterceptor.findHint(albumSynth!!)?.trackId)

        val embeddedTrack = sampleTrack(id = "deezer:track:444", thumbnailUrl = null)
        val songCard = AndroidHomeCard(
            kind = AndroidHomeCardKind.SONG,
            id = "card:999",
            title = embeddedTrack.title,
            subtitle = embeddedTrack.artist,
            thumbnailUrl = null,
            track = embeddedTrack,
        )
        val songSynth = SonataThumbnailInterceptor.effectiveCardCoverUrl(songCard)
        assertNotNull(songSynth)
        assertEquals("deezer:track:444", SonataThumbnailInterceptor.findHint(songSynth!!)?.trackId)
    }

    @Test
    fun interceptInvokesRustFallbackResolverWithRealTrackId() = runTest {
        val track = sampleTrack(
            id = "deezer:track:987654321",
            title = "Intercept Probe Track",
            artist = "Probe Artist",
            album = "Probe Album",
            thumbnailUrl = null,
        )
        val synthUrl = SonataThumbnailInterceptor.effectiveCoverUrl(track)!!
        val resolvedUrl = "https://cdn-images.dzcdn.net/images/cover/probe987/1000x1000-000000-80-0-0.jpg"
        var capturedTrackId: String? = null
        val previousResolver = SonataThumbnailInterceptor.rustFallbackResolver
        SonataThumbnailInterceptor.rustFallbackResolver = { hint ->
            capturedTrackId = hint.trackId
            resolvedUrl
        }
        try {
            val fakeContext: Context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
            val initialRequest = ImageRequest.Builder(fakeContext).data(synthUrl).build()
            val fakeImage = object : Image {
                override val size: Long = 100L * 100L
                override val width: Int = 100
                override val height: Int = 100
                override val shareable: Boolean = true
                override fun draw(canvas: Canvas) {}
            }
            val chain = object : Interceptor.Chain {
                override val request: ImageRequest = initialRequest
                override val size: Size = Size.ORIGINAL
                override fun withRequest(request: ImageRequest): Interceptor.Chain =
                    createChain(request, size)
                override fun withSize(size: Size): Interceptor.Chain =
                    createChain(request, size)
                override suspend fun proceed(): ImageResult =
                    if (request.data == resolvedUrl) {
                        SuccessResult(fakeImage, request, DataSource.NETWORK)
                    } else {
                        ErrorResult(null, request, IllegalStateException("Unexpected URL: ${request.data}"))
                    }

                private fun createChain(req: ImageRequest, sz: Size): Interceptor.Chain =
                    object : Interceptor.Chain {
                        override val request: ImageRequest = req
                        override val size: Size = sz
                        override fun withRequest(request: ImageRequest): Interceptor.Chain =
                            createChain(request, size)
                        override fun withSize(size: Size): Interceptor.Chain =
                            createChain(request, size)
                        override suspend fun proceed(): ImageResult =
                            if (request.data == resolvedUrl) {
                                SuccessResult(fakeImage, request, DataSource.NETWORK)
                            } else {
                                ErrorResult(null, request, IllegalStateException("Unexpected URL: ${request.data}"))
                            }
                    }
            }

            val result = SonataThumbnailInterceptor.intercept(chain)
            assertEquals("deezer:track:987654321", capturedTrackId)
            assertTrue(result is SuccessResult)
            assertEquals(resolvedUrl, (result as SuccessResult).request.data)
        } finally {
            SonataThumbnailInterceptor.rustFallbackResolver = previousResolver
        }
    }

    @Test
    fun rejects_none_and_junk() {
        val bad = listOf(
            null,
            "",
            "   ",
            "none",
            "NONE",
            "null",
            "n/a",
            "undefined",
            "about:blank",
            "cover.jpg",
            "ftp://example.com/a.jpg",
            "https://",
            "https://e-cdns-images.dzcdn.net/images/cover/d41d8cd98f00b204e9800998ecf8427e/500x500.jpg",
            "https://cdn-images.dzcdn.net/images/cover//500x500-000000-80-0-0.jpg",
        )
        for (url in bad) {
            assertTrue("Expected unusable: $url", !SonataThumbnailInterceptor.isUsableArtworkUrl(url))
        }
    }

    @Test
    fun allows_valid_urls() {
        val good = listOf(
            "http://example.com/cover.jpg",
            "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/600x600bb.jpg",
            "content://media/external/audio/albumart/1",
            "file:///storage/emulated/0/cover.jpg",
            "android.resource://dev.sonata.android/drawable/cover",
            "sonata-itunes://track/daft+punk/instant+crush",
        )
        for (url in good) {
            assertTrue("Expected usable: $url", SonataThumbnailInterceptor.isUsableArtworkUrl(url))
        }
    }

    @Test
    fun synthetic_forces_itunes() {
        val existingUrl = "https://cdn-images.dzcdn.net/images/cover/abc123/500x500-000000-80-0-0.jpg"
        val withArt = sampleTrack(
            id = "deezer:track:1",
            title = "One More Time",
            artist = "Daft Punk",
            thumbnailUrl = existingUrl,
        )
        val synth = SonataThumbnailInterceptor.syntheticFallbackUrlFor(withArt)
        assertNotNull(synth)
        assertTrue(synth!!.startsWith("sonata-itunes://track/"))
        assertEquals("deezer:track:1", SonataThumbnailInterceptor.findHint(synth)?.trackId)

        val junkArt = sampleTrack(
            id = "local:2",
            title = "One More Time",
            artist = "Daft Punk",
            thumbnailUrl = "none",
        )
        assertEquals(synth, SonataThumbnailInterceptor.effectiveCoverUrl(junkArt))

        val noMeta = sampleTrack(
            id = "local:3",
            title = " ",
            artist = "Daft Punk",
            thumbnailUrl = existingUrl,
        )
        assertNull(SonataThumbnailInterceptor.syntheticFallbackUrlFor(noMeta))
    }

    @Test
    fun effectiveCoverUrlReturnsYtimgForValidYtmIdAndSynthesizesForOthers() {
        val ytmNoArt = sampleTrack(id = "testVidId01", thumbnailUrl = null)
        val ytmBlankArt = sampleTrack(id = "testVidId02", thumbnailUrl = "  ")
        assertEquals(
            "https://i.ytimg.com/vi/testVidId01/hqdefault.jpg",
            SonataThumbnailInterceptor.effectiveCoverUrl(ytmNoArt),
        )
        assertEquals(
            "https://i.ytimg.com/vi/testVidId02/hqdefault.jpg",
            SonataThumbnailInterceptor.effectiveCoverUrl(ytmBlankArt),
        )
        val smbNoArt = sampleTrack(id = "smb:track:99", thumbnailUrl = null)
        assertTrue(SonataThumbnailInterceptor.effectiveCoverUrl(smbNoArt)?.startsWith("sonata-itunes://track/") == true)
    }

    @Test
    fun interceptFallsBackToYtimgWhenGoogleUserContentFails() = runTest {
        val badUrl = "https://lh3.googleusercontent.com/testMissingCover01=w544-h544-l90-rj"
        val expectedYt = "https://i.ytimg.com/vi/testVidId03/hqdefault.jpg"
        val track = sampleTrack(id = "testVidId03", title = "Test Track", artist = "Test Artist", thumbnailUrl = badUrl)
        SonataThumbnailInterceptor.registerTrackHint(track)

        val fakeContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val fakeImage = object : Image {
            override val size: Long = 120L * 90L
            override val width: Int = 480
            override val height: Int = 360
            override val shareable: Boolean = true
            override fun draw(canvas: Canvas) {}
        }
        fun makeChain(req: ImageRequest, sz: Size): Interceptor.Chain = object : Interceptor.Chain {
            override val request: ImageRequest = req
            override val size: Size = sz
            override fun withRequest(request: ImageRequest): Interceptor.Chain = makeChain(request, size)
            override fun withSize(size: Size): Interceptor.Chain = makeChain(request, size)
            override suspend fun proceed(): ImageResult =
                if (request.data == expectedYt) {
                    SuccessResult(fakeImage, request, DataSource.NETWORK)
                } else {
                    ErrorResult(null, request, IllegalStateException("HTTP 404: ${request.data}"))
                }
        }
        val result = SonataThumbnailInterceptor.intercept(
            makeChain(ImageRequest.Builder(fakeContext).data(badUrl).build(), Size.ORIGINAL),
        )
        assertTrue(result is SuccessResult)
        assertEquals(expectedYt, (result as SuccessResult).request.data)
    }

    @Test
    fun interceptRetriesOnceOnTransientIoException() = runTest {
        val url = "https://example.test/transient-cover-retry.jpg"
        var attempts = 0
        val fakeContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val fakeImage = object : Image {
            override val size: Long = 100L * 100L
            override val width: Int = 100
            override val height: Int = 100
            override val shareable: Boolean = true
            override fun draw(canvas: Canvas) {}
        }
        fun makeChain(req: ImageRequest, sz: Size): Interceptor.Chain = object : Interceptor.Chain {
            override val request: ImageRequest = req
            override val size: Size = sz
            override fun withRequest(request: ImageRequest): Interceptor.Chain = makeChain(request, size)
            override fun withSize(size: Size): Interceptor.Chain = makeChain(request, size)
            override suspend fun proceed(): ImageResult {
                attempts++
                return if (attempts == 1) {
                    ErrorResult(null, request, java.io.IOException("simulated timeout"))
                } else {
                    SuccessResult(fakeImage, request, DataSource.NETWORK)
                }
            }
        }
        val result = SonataThumbnailInterceptor.intercept(
            makeChain(ImageRequest.Builder(fakeContext).data(url).build(), Size.ORIGINAL),
        )
        assertEquals(2, attempts)
        assertTrue(result is SuccessResult)
    }

    @Test
    fun interceptRejectsTinyFallbackImage() = runTest {
        val track = sampleTrack(
            id = "deezer:track:555111222",
            title = "Tiny Fallback Probe",
            artist = "Test Artist",
            album = "Test Album",
            thumbnailUrl = null,
        )
        val synthUrl = SonataThumbnailInterceptor.effectiveCoverUrl(track)!!
        val badFallbackUrl = "https://example.test/tiny-1x1.jpg"
        val previousResolver = SonataThumbnailInterceptor.rustFallbackResolver
        val previousItunesOverride = SonataThumbnailInterceptor.itunesLookupOverride
        SonataThumbnailInterceptor.rustFallbackResolver = { badFallbackUrl }
        SonataThumbnailInterceptor.itunesLookupOverride = { _, _ -> null }
        try {
            val fakeContext: Context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
            val tinyImage = object : Image {
                override val size: Long = 1L
                override val width: Int = 1
                override val height: Int = 1
                override val shareable: Boolean = true
                override fun draw(canvas: Canvas) {}
            }
            fun makeChain(req: ImageRequest, sz: Size): Interceptor.Chain = object : Interceptor.Chain {
                override val request: ImageRequest = req
                override val size: Size = sz
                override fun withRequest(request: ImageRequest): Interceptor.Chain = makeChain(request, size)
                override fun withSize(size: Size): Interceptor.Chain = makeChain(request, size)
                override suspend fun proceed(): ImageResult =
                    if (request.data == badFallbackUrl) {
                        SuccessResult(tinyImage, request, DataSource.NETWORK)
                    } else {
                        ErrorResult(null, request, IllegalStateException("Unexpected: ${request.data}"))
                    }
            }
            val result = SonataThumbnailInterceptor.intercept(
                makeChain(ImageRequest.Builder(fakeContext).data(synthUrl).build(), Size.ORIGINAL),
            )
            assertTrue(result is ErrorResult)
        } finally {
            SonataThumbnailInterceptor.rustFallbackResolver = previousResolver
            SonataThumbnailInterceptor.itunesLookupOverride = previousItunesOverride
        }
    }

    @Test
    fun stripModifiersRemovesDashModifiersAndPreservesYear() {
        assertEquals("Terranova", SonataThumbnailInterceptor.stripModifiers("Terranova - Slowed Down"))
        assertEquals("Pulse", SonataThumbnailInterceptor.stripModifiers("Pulse - Sped Up"))
        assertEquals("Night Drive", SonataThumbnailInterceptor.stripModifiers("Night Drive (Slowed + Reverb)"))
        assertEquals("Song (1999)", SonataThumbnailInterceptor.stripModifiers("Song (1999)"))
    }

    @Test
    fun publishResolvedCoverPropagatesAcrossSizesAndTrackId() {
        val smallUrl = "https://lh3.googleusercontent.com/testSyncCover01=w160-h160-l90-rj"
        val largeUrl = "https://lh3.googleusercontent.com/testSyncCover01=w1200-h1200-l90-rj"
        val resolved = "https://is1-ssl.mzstatic.com/image/thumb/Music/v4/aa/bb/cc/1200x1200bb.jpg"
        val track = sampleTrack(id = "testSyncVid1", title = "Sync Song", artist = "Test Artist", thumbnailUrl = smallUrl)
        SonataThumbnailInterceptor.registerTrackHint(track)
        val beforeRev = SonataThumbnailInterceptor.resolvedCoverRevision.intValue

        SonataThumbnailInterceptor.publishResolvedCover(largeUrl, track.id, resolved)

        assertTrue(SonataThumbnailInterceptor.resolvedCoverRevision.intValue > beforeRev)
        assertEquals(resolved, SonataThumbnailInterceptor.resolvedOverrideFor(smallUrl))
        assertEquals(resolved, SonataThumbnailInterceptor.resolvedOverrideFor(null, track.id))
        assertEquals(resolved, SonataThumbnailInterceptor.effectiveCoverUrl(track))
    }

    @Test
    fun interceptTransientEngineNotReadyDoesNotPoisonNegativeCache() = runTest {
        val track = sampleTrack(
            id = "deezer:track:888999000",
            title = "Engine Warmup Probe",
            artist = "Test Artist",
            album = "Test Album",
            thumbnailUrl = null,
        )
        val synthUrl = SonataThumbnailInterceptor.effectiveCoverUrl(track)!!
        val previousResolver = SonataThumbnailInterceptor.rustFallbackResolver
        val previousItunesOverride = SonataThumbnailInterceptor.itunesLookupOverride
        var calls = 0
        val resolved = "https://cdn-images.dzcdn.net/images/cover/warmup888/1000x1000-000000-80-0-0.jpg"
        SonataThumbnailInterceptor.rustFallbackResolver = {
            calls++
            if (calls == 1) throw java.io.IOException("Engine not ready")
            resolved
        }
        SonataThumbnailInterceptor.itunesLookupOverride = { _, _ -> null }
        try {
            val fakeContext: Context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
            val fakeImage = object : Image {
                override val size: Long = 100L * 100L
                override val width: Int = 100
                override val height: Int = 100
                override val shareable: Boolean = true
                override fun draw(canvas: Canvas) {}
            }
            fun makeChain(req: ImageRequest, sz: Size): Interceptor.Chain = object : Interceptor.Chain {
                override val request: ImageRequest = req
                override val size: Size = sz
                override fun withRequest(request: ImageRequest): Interceptor.Chain = makeChain(request, size)
                override fun withSize(size: Size): Interceptor.Chain = makeChain(request, size)
                override suspend fun proceed(): ImageResult =
                    if (request.data == resolved) {
                        SuccessResult(fakeImage, request, DataSource.NETWORK)
                    } else {
                        ErrorResult(null, request, IllegalStateException("Unexpected: ${request.data}"))
                    }
            }
            val first = SonataThumbnailInterceptor.intercept(
                makeChain(ImageRequest.Builder(fakeContext).data(synthUrl).build(), Size.ORIGINAL),
            )
            assertTrue(first is ErrorResult)
            val second = SonataThumbnailInterceptor.intercept(
                makeChain(ImageRequest.Builder(fakeContext).data(synthUrl).build(), Size.ORIGINAL),
            )
            assertTrue(second is SuccessResult)
            assertEquals(2, calls)
        } finally {
            SonataThumbnailInterceptor.rustFallbackResolver = previousResolver
            SonataThumbnailInterceptor.itunesLookupOverride = previousItunesOverride
        }
    }
}
