package dev.sonata.android

import dev.sonata.android.data.SmbClient
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidFlacHeaderMetadata
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricWord
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import java.nio.charset.StandardCharsets

class SmbClientTest {

    private fun smbProfile(
        baseUrl: String,
        share: String? = null,
        username: String? = "alice",
        password: String? = "secret",
        domain: String? = "WORKGROUP",
    ): AndroidServerProfile = AndroidServerProfile(
        id = "srv-smb-1",
        name = "Home NAS",
        kind = AndroidServerKind.SMB,
        baseUrl = baseUrl,
        enabled = true,
        username = username,
        password = password,
        apiKey = null,
        accessToken = null,
        userId = null,
        bearerToken = null,
        libraryIds = emptyList(),
        share = share,
        domain = domain,
        localMountPath = null,
    )

    @Test
    fun parseEndpointSupportsSmbUrlUncAndHostPlusShare() {
        val urlRes = SmbClient.parseEndpoint(smbProfile("smb://192.168.1.20:1445/Music/FLAC"))
        assertTrue(urlRes.isSuccess)
        val urlEp = urlRes.getOrThrow()
        assertEquals("192.168.1.20", urlEp.host)
        assertEquals(1445, urlEp.port)
        assertEquals("Music", urlEp.share)
        assertEquals("FLAC", urlEp.baseSubpath)
        assertEquals("alice", urlEp.username)

        val uncRes = SmbClient.parseEndpoint(smbProfile("""\\nas.local\Lossless\Albums"""))
        assertTrue(uncRes.isSuccess)
        val uncEp = uncRes.getOrThrow()
        assertEquals("nas.local", uncEp.host)
        assertEquals(SmbClient.DEFAULT_SMB_PORT, uncEp.port)
        assertEquals("Lossless", uncEp.share)
        assertEquals("Albums", uncEp.baseSubpath)

        val hostOnlyRes = SmbClient.parseEndpoint(smbProfile("10.0.0.5", share = "Audio"))
        assertTrue(hostOnlyRes.isSuccess)
        val hostEp = hostOnlyRes.getOrThrow()
        assertEquals("10.0.0.5", hostEp.host)
        assertEquals("Audio", hostEp.share)
        assertEquals("", hostEp.baseSubpath)
    }

    @Test
    fun parseEndpointRejectsMissingHostOrShare() {
        assertTrue(SmbClient.parseEndpoint(smbProfile("")).isFailure)
        assertTrue(SmbClient.parseEndpoint(smbProfile("192.168.1.20", share = null)).isFailure)
    }

    @Test
    fun buildBaseUrlFormatsCanonicalSmbUri() {
        assertEquals(
            "smb://192.168.1.20/Music/FLAC",
            SmbClient.buildBaseUrl(host = "192.168.1.20", portText = "445", share = "Music", subpath = "/FLAC/"),
        )
        assertEquals(
            "smb://nas.home:1445/Media",
            SmbClient.buildBaseUrl(host = "smb://nas.home/", portText = "1445", share = "/Media/", subpath = ""),
        )
    }

    @Test
    fun streamUriRoundTripsUtf8AndSpacesSafely() {
        val rawPath = "Daft Punk/Random Access Memories/01 Give Life Back to Music (Şarkı).flac"
        val uri = SmbClient.buildStreamUri(serverId = "srv-smb-1", relativePath = rawPath)
        assertTrue(uri.startsWith("sonata-smb://srv-smb-1/"))
        val parsed = SmbClient.parseStreamUri(uri)
        assertNotNull(parsed)
        assertEquals("srv-smb-1", parsed?.first)
        assertEquals(rawPath, parsed?.second)
        assertNull(SmbClient.parseStreamUri("https://example.com/test.flac"))
    }

    @Test
    fun parseTrackIdAndBadgeExtractServerAndCleanFormatOnly() {
        val trackId = "smb:srv-smb-1:Albums/track.flac"
        assertEquals("srv-smb-1" to "Albums/track.flac", SmbClient.parseTrackId(trackId))
        assertNull(SmbClient.parseTrackId("jellyfin:srv-1:item-2"))
        assertEquals("FLAC", SmbClient.initialBadgeForPath("Albums/track.flac"))
        assertEquals("MP3", SmbClient.initialBadgeForPath("track.mp3"))
        assertEquals("", SmbClient.initialBadgeForPath("track"))
    }

    @Test
    fun inferArtistAndAlbumUsesFolderHierarchyNeverServerName() {
        assertEquals("Eminem" to "MMLP", SmbClient.inferArtistAndAlbum("Music/Eminem/MMLP"))
        assertEquals("Eminem" to "The Slim Shady LP", SmbClient.inferArtistAndAlbum("share/musix/Music/Eminem/The Slim Shady LP"))
        assertEquals("Eminem" to "MMLP", SmbClient.inferArtistAndAlbum("Music/Eminem/MMLP/CD1"))
        assertEquals("Unknown Artist" to "Lo-Fi Beats", SmbClient.inferArtistAndAlbum("Music/Lo-Fi Beats", EnglishSonataStrings))
        assertEquals("Unknown Artist" to "Unknown Album", SmbClient.inferArtistAndAlbum("Music", EnglishSonataStrings))
        assertEquals("Unknown Artist" to "Unknown Album", SmbClient.inferArtistAndAlbum("", EnglishSonataStrings))
        assertEquals(
            TurkishSonataStrings.unknownArtist to TurkishSonataStrings.unknownAlbum,
            SmbClient.inferArtistAndAlbum("", TurkishSonataStrings),
        )
        assertEquals(
            RussianSonataStrings.unknownArtist to "Lo-Fi Beats",
            SmbClient.inferArtistAndAlbum("Music/Lo-Fi Beats", RussianSonataStrings),
        )
    }

    @Test
    fun parseFlacHeaderAndLyricsDelegateToCoreParserBridge() {
        val originalBridge = SmbClient.coreParserBridge
        val recordedExtractPicture = ArrayList<Boolean>()
        val expectedLines = listOf(
            AndroidLyricLine(
                timeSecs = 2.0,
                text = "Hello world",
                words = listOf(
                    AndroidLyricWord(startSecs = 2.0, endSecs = 2.5, text = "Hello"),
                    AndroidLyricWord(startSecs = 2.5, endSecs = 3.0, text = "world"),
                ),
                isCounterVoice = false,
            ),
            AndroidLyricLine(
                timeSecs = 3.2,
                text = "(echo)",
                words = emptyList(),
                isCounterVoice = true,
            ),
        )
        SmbClient.coreParserBridge = object : SmbClient.CoreParserBridge {
            override fun parseFlacHeader(
                bytes: ByteArray,
                extractPicture: Boolean,
            ): AndroidFlacHeaderMetadata? {
                recordedExtractPicture += extractPicture
                return AndroidFlacHeaderMetadata(
                    title = "Test Song",
                    artist = "Test Artist",
                    albumArtist = "Test Album Artist",
                    album = "Test Album",
                    durationSecs = 200uL,
                    exactDurationSecs = 200.25,
                    sampleRateHz = 44_100u,
                    channels = 2u,
                    bitsPerSample = 16u,
                    lyrics = "[00:02.00] Hello world",
                    pictureMime = if (extractPicture) "image/png" else null,
                    pictureBytes = if (extractPicture) byteArrayOf(1, 2, 3, 4) else null,
                    hasPictureBlock = true,
                )
            }

            override fun parseTtmlLyrics(xml: String): List<AndroidLyricLine> = expectedLines

            override fun parseLyricsText(raw: String): List<AndroidLyricLine> = expectedLines
        }
        try {
            assertNull(SmbClient.parseFlacHeader(ByteArray(4)))

            val flacBytes = "fLaC1234".toByteArray(StandardCharsets.US_ASCII)
            val metaNoPic = SmbClient.parseFlacHeader(flacBytes, extractPicture = false)
            assertNotNull(metaNoPic)
            assertEquals("Test Song", metaNoPic?.title)
            assertEquals("Test Artist", metaNoPic?.artist)
            assertEquals("Test Album Artist", metaNoPic?.albumArtist)
            assertEquals("Test Album", metaNoPic?.album)
            assertEquals(200L, metaNoPic?.durationSecs)
            assertEquals(200.25, metaNoPic?.exactDurationSecs ?: 0.0, 0.001)
            assertEquals(44_100, metaNoPic?.sampleRateHz)
            assertEquals(2, metaNoPic?.channels)
            assertEquals(16, metaNoPic?.bitsPerSample)
            assertEquals("[00:02.00] Hello world", metaNoPic?.lyrics)
            assertTrue(metaNoPic?.hasPictureBlock == true)
            assertNull(metaNoPic?.pictureBytes)

            val metaWithPic = SmbClient.parseFlacHeader(flacBytes, extractPicture = true)
            assertEquals("image/png", metaWithPic?.pictureMime)
            assertEquals(4, metaWithPic?.pictureBytes?.size)
            assertEquals(listOf(false, true), recordedExtractPicture)

            assertEquals(expectedLines, SmbClient.parseLyricsText("[00:02.00] Hello world"))
            assertEquals(expectedLines, SmbClient.parseTtmlLyrics("<tt/>"))
        } finally {
            SmbClient.coreParserBridge = originalBridge
        }
    }

    @Test
    fun parseArtistMetadataTextSupportsJsonAndXmlNfo() {
        val jsonRaw = """
            {
              "name": "Eminem",
              "genre": "Hip-Hop / Rap",
              "origin": "Detroit, Michigan",
              "bio": "Marshall Bruce Mathers III is an American rapper."
            }
        """.trimIndent()
        val jsonMeta = SmbClient.parseArtistMetadataText(jsonRaw, isXml = false)
        assertEquals("Eminem", jsonMeta.name)
        assertEquals("Hip-Hop / Rap · Detroit, Michigan", jsonMeta.subtitle)
        assertEquals("Marshall Bruce Mathers III is an American rapper.", jsonMeta.bio)

        val nfoRaw = """
            <artist>
              <name>Daft Punk</name>
              <genre>Electronic</genre>
              <formed>Paris, France</formed>
              <biography><![CDATA[French electronic music duo formed in 1993.]]></biography>
            </artist>
        """.trimIndent()
        val nfoMeta = SmbClient.parseArtistMetadataText(nfoRaw, isXml = true)
        assertEquals("Daft Punk", nfoMeta.name)
        assertEquals("Electronic · Paris, France", nfoMeta.subtitle)
        assertEquals("French electronic music duo formed in 1993.", nfoMeta.bio)
    }

    @Test
    fun toSmbWinPathNormalizesBackslashesAndTrimsEdges() {
        assertEquals("Music\\Rock\\01 Intro.flac", SmbClient.toSmbWinPath("", "/Music//Rock/01 Intro.flac/"))
        assertEquals("FLAC\\Albums", SmbClient.toSmbWinPath("FLAC/", "/Albums/"))
        assertEquals("", SmbClient.toSmbWinPath("", "///"))
    }

    @Test
    fun toSmbWinPathRejectsTraversalAndDriveColonSegments() {
        val maliciousInputs = listOf(
            "" to "../etc/passwd",
            "Music" to "..\\secret.flac",
            "Music" to "./track.flac",
            "." to "track.flac",
            ".." to "track.flac",
            "" to "C:/Windows/win.ini",
            "Music" to "track.flac:hiddenStream",
            "Music" to "bad\u0000name.flac",
        )
        for ((base, rel) in maliciousInputs) {
            val threw = try {
                SmbClient.toSmbWinPath(base, rel)
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("Expected IllegalArgumentException for base='$base', rel='$rel'", threw)
        }
    }
}
