package dev.sonata.android

import android.view.KeyEvent
import dev.sonata.android.data.CarLyricsLines
import dev.sonata.android.data.CarLyricsStyle
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.CarSessionButton
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.playback.CarHoldSeek
import dev.sonata.android.playback.CarLyricsCard
import dev.sonata.android.playback.PlayOrderTimeline
import dev.sonata.android.playback.PlaybackServices
import dev.sonata.android.playback.SonataAutoArtworkProvider
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.VoiceRequest
import dev.sonata.android.playback.VoiceSearch
import dev.sonata.android.playback.carLyricLines
import dev.sonata.android.playback.carLyricPageIndex
import dev.sonata.android.playback.carLyricPages
import dev.sonata.android.playback.cleanCarLyric
import dev.sonata.android.playback.carLyricsActive
import dev.sonata.android.playback.carLyricsButtonState
import dev.sonata.android.ui.carDeviceKeyFor
import dev.sonata.android.ui.carKeepsScreenOn
import dev.sonata.android.ui.i18n.EnglishEcosystemStrings
import dev.sonata.android.ui.i18n.TurkishEcosystemStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricWord
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidMixKind
import uniffi.sonata_android.AndroidMixReason
import uniffi.sonata_android.AndroidMixTrack
import uniffi.sonata_android.AndroidPersonalMix
import uniffi.sonata_android.AndroidPlaylist
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files

class AndroidAutoEnhancementsTest {

    @Test
    fun `voice search parses EN and TR requests, focus hints, shuffle, and playlist matching`() {
        assertEquals(VoiceRequest.Liked(false), VoiceSearch.parse("play my liked songs on Sonata"))
        assertEquals(VoiceRequest.Liked(true), VoiceSearch.parse("shuffle my favorite songs"))
        assertEquals(VoiceRequest.Liked(false), VoiceSearch.parse("beğenilen şarkıları çal"))
        assertEquals(VoiceRequest.Downloads(false), VoiceSearch.parse("play my offline music"))
        assertEquals(VoiceRequest.Downloads(true), VoiceSearch.parse("karışık indirilenleri çal"))
        assertEquals(VoiceRequest.Resume, VoiceSearch.parse(""))
        assertEquals(
            VoiceRequest.Artist("Tarkan", false),
            VoiceSearch.parse("Tarkan", focus = VoiceSearch.FOCUS_ARTIST, artist = "Tarkan"),
        )
        assertEquals(
            VoiceRequest.Album("Midnights", "Taylor Swift", false),
            VoiceSearch.parse("Midnights", focus = VoiceSearch.FOCUS_ALBUM, album = "Midnights", artist = "Taylor Swift"),
        )
        assertEquals(
            VoiceRequest.Playlist("Road Trip", true),
            VoiceSearch.parse("shuffle Road Trip", focus = VoiceSearch.FOCUS_PLAYLIST, playlist = "Road Trip"),
        )
        assertEquals(
            VoiceRequest.Song("Anti-Hero Taylor Swift", false),
            VoiceSearch.parse("Anti-Hero", focus = VoiceSearch.FOCUS_SONG, title = "Anti-Hero", artist = "Taylor Swift"),
        )
        assertEquals(3, VoiceSearch.names("Çalma Listem Gece", "gece"))
        assertEquals(3, VoiceSearch.names("Road Trip", "roadtrip"))
        assertEquals(2, VoiceSearch.names("Best Road Trip Mix", "road trip"))
        assertEquals(0, VoiceSearch.names("Jazz Classics", "metal"))
    }

    @Test
    fun `car hold seek handles repeat counts, rapid commands, still-down AVRCP, and clamping`() {
        val hold = CarHoldSeek()

        // Single press skips; rapid second command within 400ms seeks forward by 10s
        val first = hold.command("gearhead/1000", forward = true, nowMs = 1_000L, on = true, stepSeconds = 10)
        assertFalse(first.hold)
        assertNull(first.seekMs)

        val second = hold.command("gearhead/1000", forward = true, nowMs = 1_250L, on = true, stepSeconds = 10)
        assertTrue(second.hold)
        assertEquals(10_000L, second.seekMs)

        // When feature is disabled, hold is still detected but seekMs is null
        val disabled = hold.command("gearhead/1000", forward = true, nowMs = 1_450L, on = false, stepSeconds = 10)
        assertTrue(disabled.hold)
        assertNull(disabled.seekMs)

        // AVRCP key repeat count triggers hold immediately
        val keyHold = hold.key("bt/1001", KeyEvent.KEYCODE_MEDIA_PREVIOUS, down = true, repeatCount = 1, nowMs = 2_000L, on = true, stepSeconds = 15)
        assertNotNull(keyHold)
        assertTrue(keyHold!!.hold)
        assertEquals(-15_000L, keyHold.seekMs)

        // Target clamping stays inside [0, duration - 1000ms] and safe on unknown length
        assertEquals(0L, CarHoldSeek.target(5_000L, -10_000L, 180_000L))
        assertEquals(179_000L, CarHoldSeek.target(175_000L, 10_000L, 180_000L))
        assertEquals(30_000L, CarHoldSeek.target(30_000L, 10_000L, 0L))
        assertEquals(20_000L, CarHoldSeek.target(30_000L, -10_000L, 0L))
    }

    @Test
    fun `car defaults keep native title artist metadata and lyrics stay off`() {
        val settings = SonataSettingsState()
        assertFalse(settings.carLyricsEnabled)
        assertFalse(settings.carLyricsOnPhoneEnabled)
        assertEquals(CarLyricsStyle.OFF, settings.carLyricsStyle)
        assertFalse(carLyricsActive(true, false, true, true, settings.carLyricsStyle))
        val line = "Is there anyone who can make me see, help me breathe?"
        val text = carLyricPages(line, "Title", "Artist", keepTitle = false, linesMode = settings.carLyricsLines).single()
        assertEquals("Is there anyone who can make me", text.title)
        assertEquals("see, help me breathe?", text.subtitle)
        assertEquals(text.subtitle, text.artist)
    }

    @Test
    fun `explicit car lyric style remains opt in`() {
        assertTrue(carLyricsActive(true, false, true, true, CarLyricsStyle.TEXT))
        assertTrue(carLyricsActive(true, false, true, true, CarLyricsStyle.LINES))
        assertTrue(carLyricsActive(true, false, true, true, CarLyricsStyle.KARAOKE))
        assertFalse(carLyricsActive(true, false, true, true, CarLyricsStyle.OFF))
    }

    @Test
    fun `short lyrics never fall back to song metadata`() {
        for (mode in CarLyricsLines.entries) {
            val page = carLyricPages("All you gotta do is look", "Track", "Artist", false, mode).single()
            assertEquals("All you gotta do is look", page.title)
            assertEquals("", page.artist)
            assertEquals("", page.subtitle)
        }
    }

    @Test
    fun `backing voices and blank cues do not displace the active lyric`() {
        fun cue(time: Double, text: String) = AndroidLyricLine(time, text, emptyList(), false)
        val input = listOf(
            cue(1.0, "V1: ♪ I (hey) love you ♫"),
            cue(2.0, "BG: echo"),
            cue(2.2, "（echo）"),
            cue(2.3, "(yeah)"),
            cue(2.4, "♪"),
            cue(2.5, ""),
            cue(4.0, "v2: İyi geceler"),
        )
        val cleaned = carLyricLines(input)
        assertEquals(listOf("I love you", "İyi geceler"), cleaned.map { it.text })
        assertEquals(0, CarLyricsCard.lineAt(cleaned, 3100))
        assertEquals(listOf("echo", "yeah"), carLyricLines(input.subList(2, 4)).map { it.text })
        assertEquals("V1: ♪ I (hey) love you ♫", input.first().text)
        assertEquals("I’m here & now", cleanCarLyric("[01:00.21]<i>I’m here</i>   &amp; now�"))
    }

    @Test
    fun `long lyrics fit bounded pages and seeking restores the correct page`() {
        val line = (1..26).joinToString(" ") { "word$it" }
        val pages = carLyricPages(line, "Track", "Artist", false, CarLyricsLines.WRAP_TWO)
        val rows = pages.flatMap { listOf(it.title, it.artist) }.filter { it.isNotEmpty() }
        assertEquals(line, rows.joinToString(" "))
        assertTrue(rows.all { it.length <= CarLyricsCard.TITLE_CELLS })
        assertTrue(pages.size >= 3)
        val cue = AndroidLyricLine(10.0, line, emptyList(), false)
        assertEquals(pages.lastIndex, carLyricPageIndex(cue, 16.0, 15999, pages))
        assertEquals(0, carLyricPageIndex(cue, 16.0, 10000, pages))
        val family = "👩‍👩‍👧‍👦"
        assertEquals(listOf("ab", family, "cd"), CarLyricsCard.wrapLyric("ab${family}cd", 2))
    }

    @Test
    fun `karaoke uses canonical spaces even if timed tokens have none`() {
        val line = AndroidLyricLine(
            timeSecs = 0.0,
            text = "Blame it on me",
            words = listOf("Blame", "it", "on", "me").mapIndexed { i, word ->
                AndroidLyricWord(startSecs = i.toDouble(), endSecs = i + 0.9, text = word)
            },
            isCounterVoice = false,
        )
        assertEquals(0, CarLyricsCard.sungTextEnd(line, 0))
        assertEquals("Blame it", line.text.take(CarLyricsCard.sungTextEnd(line, 2)))
        assertEquals(line.text.length, CarLyricsCard.sungTextEnd(line, 4))
    }

    @Test
    fun `car lyrics activation, button toggle, line lookup, translation, and grapheme-safe split`() {
        // Activation logic separates idle phone connection from active driving
        assertFalse(carLyricsActive(inCar = true, onPhone = false, carConnected = true, driving = false))
        assertTrue(carLyricsActive(inCar = true, onPhone = false, carConnected = true, driving = true))
        assertTrue(carLyricsActive(inCar = false, onPhone = true, carConnected = false, driving = false))

        val inCarHide = carLyricsButtonState(inCar = true, onPhone = true, driving = true)
        assertTrue(inCarHide.showing)
        assertFalse(inCarHide.carEnabled)
        assertFalse(inCarHide.phoneEnabled)

        val phoneToggle = carLyricsButtonState(inCar = true, onPhone = false, driving = false)
        assertFalse(phoneToggle.showing)
        assertTrue(phoneToggle.carEnabled)
        assertTrue(phoneToggle.phoneEnabled)

        // Lyric text formatting
        val kept = carLyricPages("Active line", "Track", "Artist", keepTitle = true, linesMode = CarLyricsLines.WRAP_TWO).single()
        assertEquals("Track", kept.title)
        assertEquals("Artist", kept.artist)

        val translated = carLyricPages("Bonjour le monde", "Track", "Artist", keepTitle = false, linesMode = CarLyricsLines.ONE_LINE, translation = "Hello world").single()
        assertEquals("Bonjour le monde", translated.title)
        assertEquals("Hello world", translated.subtitle)

        // Line & word sync lookup
        val lines = listOf(
            AndroidLyricLine(
                timeSecs = 5.0,
                text = "Hello world now",
                words = listOf(
                    AndroidLyricWord(startSecs = 5.0, endSecs = 5.5, text = "Hello "),
                    AndroidLyricWord(startSecs = 5.6, endSecs = 6.2, text = "world "),
                    AndroidLyricWord(startSecs = 6.4, endSecs = 7.0, text = "now"),
                ),
                isCounterVoice = false,
            ),
            AndroidLyricLine(timeSecs = 10.0, text = "Next line", words = emptyList(), isCounterVoice = false),
        )
        assertEquals(0, CarLyricsCard.lineAt(lines, 6_000L, offsetMs = 0L))
        assertEquals(2, CarLyricsCard.sungWordCount(lines[0], 6_000L, offsetMs = 0L))
        assertEquals(1, CarLyricsCard.lineAt(lines, 11_000L, offsetMs = 0L))

        // Long lyric split respects word boundary and emoji surrogate pairs
        val (first, second) = CarLyricsCard.wrapLyric("When the midnight sky turns deep indigo", maxTitle = 24)
        assertTrue(first.isNotEmpty() && second.isNotEmpty())
        assertTrue(first.length <= 24)
        val (cjkFirst, cjkSecond) = CarLyricsCard.wrapLyric("これはとても長い日本語の歌詞テストです", maxTitle = 16)
        assertTrue(cjkFirst.isNotEmpty() && cjkSecond.isNotEmpty())
    }

    @Test
    fun `play order timeline, artwork allowlist, cache pruning, and car screen-on predicates`() {
        val remapped = PlayOrderTimeline.remapOrder(4, listOf(2, 0, 3, 1))
        assertNotNull(remapped)
        assertEquals(listOf(2, 0, 3, 1), remapped!!.toList())
        assertNull(PlayOrderTimeline.remapOrder(3, listOf(0, 0, 1)))

        assertTrue(SonataAutoArtworkProvider.isAllowedRemoteArtworkUrl("https://lh3.googleusercontent.com/abc=w544-h544"))
        assertTrue(SonataAutoArtworkProvider.isAllowedRemoteArtworkUrl("https://music.youtube.com/image/mixart?id=1"))
        assertFalse(SonataAutoArtworkProvider.isAllowedRemoteArtworkUrl("http://lh3.googleusercontent.com/insecure.jpg"))
        assertFalse(SonataAutoArtworkProvider.isAllowedRemoteArtworkUrl("https://evil.example.com/pixel.jpg"))
        assertTrue(SonataAutoArtworkProvider.isJpegBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertFalse(SonataAutoArtworkProvider.isJpegBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E)))

        val tmpDir = Files.createTempDirectory("sonata_auto_cache_test").toFile()
        try {
            val f1 = File(tmpDir, "old.png").apply { writeBytes(ByteArray(1024)); setLastModified(1_000L) }
            val f2 = File(tmpDir, "new.jpg").apply { writeBytes(ByteArray(1024)); setLastModified(5_000L) }
            SonataAutoArtworkProvider.pruneCacheIfNeeded(tmpDir, maxBytes = 1500L)
            assertFalse(f1.exists())
            assertTrue(f2.exists())
        } finally {
            tmpDir.deleteRecursively()
        }

        assertTrue(carKeepsScreenOn(true, "bt:my-car", "bt:my-car", playing = true, projectingToAuto = false))
        assertFalse(carKeepsScreenOn(true, "bt:my-car", "bt:my-car", playing = true, projectingToAuto = true))
        assertFalse(carKeepsScreenOn(true, "bt:my-car", "bt:headphones", playing = true, projectingToAuto = false))
        assertEquals("bt:car-stereo", carDeviceKeyFor("Car Stereo"))
        assertEquals("bt:aa:bb:cc", carDeviceKeyFor("Car Stereo", "AA:BB:CC"))

        val expectedDefaults = listOf(
            CarSessionButton.LIKE,
            CarSessionButton.SHUFFLE,
            CarSessionButton.REPEAT,
            CarSessionButton.CAR_LYRICS,
            CarSessionButton.RADIO,
            CarSessionButton.DISLIKE,
        )
        assertEquals(6, CarSessionButton.MAX_VISIBLE)
        assertEquals(expectedDefaults, CarSessionButton.DEFAULT_ORDER)
        assertEquals(expectedDefaults, CarSessionButton.parseCsv(""))
        assertEquals(listOf(CarSessionButton.LIKE, CarSessionButton.BACK_10), CarSessionButton.parseCsv("like, back_10, unknown"))
        assertEquals("", CarSessionButton.toCsv(CarSessionButton.DEFAULT_ORDER))
    }

    @Test
    fun `auto browser generates shuffle and dj action rows and paginates safely on large page numbers`() {
        val t1 = AndroidTrack("t1", "Song 1", "Artist", "Album", 180u, null, false, null, false)
        val t2 = AndroidTrack("t2", "Song 2", "Artist", "Album", 200u, null, false, null, false)
        val browser = SonataAutoBrowser(
            dataProvider = object : SonataAutoBrowser.AutoDataProvider {
                override fun getLikedTracks() = listOf(t1, t2)
            },
            stringsProvider = { EnglishEcosystemStrings },
            artworkUriProvider = { _, _ -> null },
        )

        val liked = browser.getChildren(SonataAutoBrowser.LIKED_ID).orEmpty()
        assertEquals(4, liked.size)
        assertTrue(liked[0].mediaId.startsWith(SonataAutoBrowser.SHUFFLE_PREFIX))
        assertTrue(liked[1].mediaId.startsWith(SonataAutoBrowser.DJ_PREFIX))
        for (action in liked.take(2)) {
            assertEquals(listOf(t1, t2), browser.resolveActionList(action.mediaId)?.second)
        }
        assertEquals(listOf(0, 1), liked.drop(2).map { browser.resolveSelection(it.mediaId)?.index })
        assertTrue(SonataAutoBrowser.paginate(listOf(t1, t2), page = 0, pageSize = Int.MAX_VALUE).size == 2)
        assertTrue(SonataAutoBrowser.paginate(listOf(t1, t2), page = 10_000, pageSize = Int.MAX_VALUE).isEmpty())
    }

    private fun song(id: String) = AndroidTrack(id, "Same title", "Artist", "Album", 180u, null, false, null, false)

    private fun browser(provider: SonataAutoBrowser.AutoDataProvider) = SonataAutoBrowser(
        dataProvider = provider,
        stringsProvider = { EnglishEcosystemStrings },
        artworkUriProvider = { _, _ -> null },
    )

    @Test
    fun `same track across folders and repeated rows retains exact queue and index after refresh`() {
        val shared = song("local:a:b")
        val before = listOf(shared, song("two"), shared)
        var liked = before
        val browser = browser(object : SonataAutoBrowser.AutoDataProvider {
            override fun getLikedTracks() = liked
            override fun getDownloadedTracks() = listOf(song("other"), shared)
        })
        val rows = browser.getChildren(SonataAutoBrowser.LIKED_ID).orEmpty()
        val lastId = rows.last().mediaId
        assertEquals(lastId, browser.getChildren(SonataAutoBrowser.LIKED_ID, 2, 2)?.single()?.mediaId)
        assertEquals(lastId, browser.getItem(lastId)?.mediaId)
        val other = browser.getChildren(SonataAutoBrowser.DOWNLOADS_ID).orEmpty().last()
        assertEquals(1, browser.resolveSelection(other.mediaId)?.index)
        liked = listOf(song("replacement"))
        browser.getChildren(SonataAutoBrowser.LIKED_ID)
        assertEquals(SonataAutoBrowser.Selection(before, 2), browser.resolveSelection(lastId))
        assertEquals(before, browser.resolveActionList(rows.first().mediaId)?.second)
        assertNull(browser.resolveSelection(lastId.substringBeforeLast(':') + ":33"))
        browser.clearProviders()
        assertNull(browser.resolveSelection(lastId))
        assertNull(browser.resolveActionList(rows.first().mediaId))
    }

    @Test
    fun `home cards and tracks do not repeat and an open shelf survives a feed reorder`() {
        val first = song("first")
        val card = AndroidHomeCard(AndroidHomeCardKind.SONG, first.id, first.title, "", null, first)
        val rock = AndroidHomeShelf("Rock", listOf(first, song("second")), listOf(card))
        val pop = AndroidHomeShelf("Pop", listOf(song("third")), emptyList())
        var shelves = listOf(rock, pop)
        val browser = browser(object : SonataAutoBrowser.AutoDataProvider {
            override fun getHomeShelves() = shelves
        })
        assertEquals(3, browser.countOfFolder(SonataAutoBrowser.HOME_ID))
        val grid = browser.getChildren(SonataAutoBrowser.HOME_ID).orEmpty()
        assertEquals(3, grid.size)
        assertEquals(rock.tracks, browser.resolveSelection(grid.first().mediaId)?.tracks)
        browser.gridEnabledProvider = { false }
        val folder = browser.getChildren(SonataAutoBrowser.HOME_ID).orEmpty().first().mediaId
        shelves = shelves.reversed()
        val rows = browser.getChildren(folder).orEmpty()
        assertEquals(2, rows.size)
        assertEquals(SonataAutoBrowser.Selection(rock.tracks, 1), browser.resolveSelection(rows.last().mediaId))
    }

    @Test
    fun `search queues remain separate and only include displayed results`() = runTest {
        val browser = browser(object : SonataAutoBrowser.AutoDataProvider {
            override fun searchTracks(query: String) = listOf(song("shared")) + (1..25).map { song("$query-$it") }
        })
        val a = browser.search("first")
        val b = browser.search("second")
        assertEquals(a.size, browser.resolveSelection(a.first().mediaId)?.tracks?.size)
        assertEquals("first-1", browser.resolveSelection(a.first().mediaId)?.tracks?.get(1)?.id)
        assertEquals("second-1", browser.resolveSelection(b.first().mediaId)?.tracks?.get(1)?.id)
    }

    @Test
    fun `unopened collections load on demand and custom tabs stay within the host limit`() = runTest {
        val browser = browser(object : SonataAutoBrowser.AutoDataProvider {
            override suspend fun loadCollection(id: String, artist: Boolean) = listOf(song("$id-$artist"))
        })
        for ((folder, expected) in listOf("playlist" to "p-false", "album" to "p-false", "artist" to "p-true")) {
            val row = browser.loadChildren("sonata:$folder:p", 0, 50).orEmpty().single()
            assertEquals(expected, browser.resolveSelection(row.mediaId)?.tracks?.single()?.id)
        }
        browser.rootFoldersCsvProvider = { "liked,liked,unknown,home,library,local,downloads" }
        assertEquals(4, browser.countOfFolder(SonataAutoBrowser.ROOT_ID))
        assertEquals(listOf("liked", "home", "library", "local"), browser.getChildren(SonataAutoBrowser.ROOT_ID)
            ?.map { it.mediaId.removePrefix("sonata:") })
    }

    @Test
    fun `artwork provider assigns distinct opaque tile colors for all 13 auto icons and uses icon-v4 path`() {
        val allIcons = listOf(
            SonataAutoBrowser.ICON_HOME,
            SonataAutoBrowser.ICON_FORYOU,
            SonataAutoBrowser.ICON_RECENT,
            SonataAutoBrowser.ICON_LIBRARY,
            SonataAutoBrowser.ICON_LIKED,
            SonataAutoBrowser.ICON_DOWNLOADS,
            SonataAutoBrowser.ICON_LOCAL,
            SonataAutoBrowser.ICON_ALBUMS,
            SonataAutoBrowser.ICON_ARTISTS,
            SonataAutoBrowser.ICON_PLAYLIST,
            SonataAutoBrowser.ICON_SEARCH,
            SonataAutoBrowser.ICON_SHUFFLE,
            SonataAutoBrowser.ICON_DJ,
        )
        val colors = allIcons.map { icon ->
            val color = SonataAutoArtworkProvider.tileColorFor(icon)
            val alpha = (color ushr 24) and 0xFF
            val red = (color ushr 16) and 0xFF
            val green = (color ushr 8) and 0xFF
            val blue = color and 0xFF
            assertEquals("icon $icon must be opaque", 0xFF, alpha)
            assertFalse("icon $icon must not be grey", red == green && green == blue)
            color
        }
        assertEquals(13, colors.distinct().size)

        val uriStr = SonataAutoArtworkProvider.contentUriString("res:ic_auto_home")
        assertTrue("expected icon-v4/ in $uriStr", uriStr.contains("icon-v4/"))
    }

    @Test
    fun `loadChildren awaits cold bootstrap and triggers loaders when initial snapshots are empty`() = runTest {
        val bootstrapCalls = mutableListOf<String>()
        var homeLoads = 0
        var mixLoads = 0
        var playlistLoads = 0
        val sampleTrack = song("boot-1")
        val sampleShelf = AndroidHomeShelf("Home Shelf", listOf(sampleTrack), emptyList())
        val sampleMix = AndroidPersonalMix(
            id = "on_repeat",
            kind = AndroidMixKind.ON_REPEAT,
            title = "On Repeat",
            subtitle = "Favorites",
            seed = 1uL,
            generatedAtUnix = 100uL,
            isPersonalized = true,
            skippedMissingCount = 0u,
            usedClapCount = 0u,
            usedListeningEvents = 0u,
            tracks = listOf(AndroidMixTrack(sampleTrack, 1.0f, AndroidMixReason.LikedFavorite, null)),
        )
        val samplePlaylist = AndroidPlaylist("pl-1", "Road Trip", null, isOwned = true)

        val browser = browser(object : SonataAutoBrowser.AutoDataProvider {
            override suspend fun awaitColdBootstrap() {
                bootstrapCalls += "bootstrap"
            }

            override suspend fun loadHomeShelves(): List<AndroidHomeShelf> {
                homeLoads++
                return listOf(sampleShelf)
            }

            override suspend fun loadPersonalMixes(): List<AndroidPersonalMix> {
                mixLoads++
                return listOf(sampleMix)
            }

            override suspend fun loadPlaylists(): List<AndroidPlaylist> {
                playlistLoads++
                return listOf(samplePlaylist)
            }
        })

        val homeItems = browser.loadChildren(SonataAutoBrowser.HOME_ID, 0, 50).orEmpty()
        assertEquals(1, homeItems.size)
        assertEquals(1, homeLoads)

        val mixItems = browser.loadChildren(SonataAutoBrowser.MADE_FOR_YOU_ID, 0, 50).orEmpty()
        assertEquals(1, mixItems.size)
        assertEquals(1, mixLoads)

        val playlistItems = browser.loadChildren(SonataAutoBrowser.PLAYLISTS_ID, 0, 50).orEmpty()
        assertEquals(1, playlistItems.size)
        assertEquals(1, playlistLoads)

        assertEquals(3, bootstrapCalls.size)
    }

    @Test
    fun `loadChildren for artist falls back to matching local downloaded liked and recent tracks offline`() = runTest {
        val artistCard = AndroidHomeCard(AndroidHomeCardKind.ARTIST, "a1", "Tarkan", "Artist", null, null)
        val localMatch = AndroidTrack("l1", "Simarik", "Tarkan", "Olurum Sana", 190u, null, false, null, false)
        val downloadedMatch = AndroidTrack("d1", "Kuzu Kuzu", "Tarkan", "Karma", 200u, null, false, null, false)
        val likedMatch = AndroidTrack("k1", "Dudu", "tarkan", "Dudu", 210u, null, true, null, false)
        val duplicateLiked = AndroidTrack("d1", "Kuzu Kuzu", "Tarkan", "Karma", 200u, null, true, null, false)
        val recentMatch = AndroidTrack("r1", "Yolla", "Tarkan feat. Guest", "10", 220u, null, false, null, false)
        val unrelated = AndroidTrack("u1", "Other", "Someone Else", "Album", 180u, null, false, null, false)

        val browser = browser(object : SonataAutoBrowser.AutoDataProvider {
            override fun getFollowedArtists() = listOf(artistCard)
            override fun getLocalTracks() = listOf(localMatch, unrelated)
            override fun getDownloadedTracks() = listOf(downloadedMatch)
            override fun getLikedTracks() = listOf(likedMatch, duplicateLiked)
            override fun getRecentlyPlayedTracks() = listOf(recentMatch)
            override suspend fun loadCollection(id: String, artist: Boolean) = emptyList<AndroidTrack>()
        })

        val rows = browser.loadChildren("sonata:artist:a1", 0, 50).orEmpty()
        // Multi-track list prepends shuffle and DJ action rows before the 4 unique matching tracks.
        val resolvedIds = rows.drop(2).mapNotNull { row ->
            browser.resolveSelection(row.mediaId)?.let { it.tracks[it.index].id }
        }
        assertEquals(listOf("l1", "d1", "k1", "r1"), resolvedIds)
    }

    @Test
    fun `library folder requests ic_auto_albums and ic_auto_artists artwork icons`() {
        val requestedIcons = mutableMapOf<String, String?>()
        var currentIcon: String? = null
        val browser = SonataAutoBrowser(
            dataProvider = object : SonataAutoBrowser.AutoDataProvider {
                override fun getSavedAlbums() = listOf(
                    AndroidHomeCard(AndroidHomeCardKind.ALBUM, "alb1", "Karma", "Tarkan", null, null),
                )

                override fun getFollowedArtists() = listOf(
                    AndroidHomeCard(AndroidHomeCardKind.ARTIST, "art1", "Tarkan", "Artist", null, null),
                )
            },
            stringsProvider = { EnglishEcosystemStrings },
            artworkUriProvider = { _, fallbackIcon ->
                if (fallbackIcon == SonataAutoBrowser.ICON_ALBUMS || fallbackIcon == SonataAutoBrowser.ICON_ARTISTS) {
                    requestedIcons[fallbackIcon] = fallbackIcon
                    currentIcon = fallbackIcon
                }
                null
            },
        )

        val items = browser.getChildren(SonataAutoBrowser.LIBRARY_ID).orEmpty()
        assertTrue(items.any { it.mediaId == SonataAutoBrowser.ALBUMS_ID })
        assertTrue(items.any { it.mediaId == SonataAutoBrowser.ARTISTS_ID })
        assertEquals(SonataAutoBrowser.ICON_ALBUMS, requestedIcons[SonataAutoBrowser.ICON_ALBUMS])
        assertEquals(SonataAutoBrowser.ICON_ARTISTS, requestedIcons[SonataAutoBrowser.ICON_ARTISTS])
        assertNotNull(currentIcon)
    }

    @Test
    fun `playback services classFor always resolves to canonical PlaybackService`() {
        for (theme in DesignTheme.entries) {
            assertEquals(PlaybackService::class.java, PlaybackServices.classFor(theme))
        }
    }

    @Test
    fun `auto browser localizes standard shelf titles in Turkish`() {
        assertEquals(
            TurkishEcosystemStrings.autoRecentlyPlayed,
            SonataAutoBrowser.localizedShelfTitle("Recently Played", TurkishEcosystemStrings),
        )
        assertEquals(
            TurkishEcosystemStrings.autoLikedMusic,
            SonataAutoBrowser.localizedShelfTitle("Liked Songs", TurkishEcosystemStrings),
        )
        assertEquals(
            TurkishEcosystemStrings.autoLikedMusic,
            SonataAutoBrowser.localizedShelfTitle("Liked Music", TurkishEcosystemStrings),
        )
        assertEquals(
            TurkishEcosystemStrings.autoDownloads,
            SonataAutoBrowser.localizedShelfTitle("Downloads", TurkishEcosystemStrings),
        )
        assertEquals(
            TurkishEcosystemStrings.autoPlaylists,
            SonataAutoBrowser.localizedShelfTitle("Playlists", TurkishEcosystemStrings),
        )
        assertEquals(
            "Custom Mix",
            SonataAutoBrowser.localizedShelfTitle("Custom Mix", TurkishEcosystemStrings),
        )

        val recentShelf = AndroidHomeShelf("Recently Played", listOf(song("r1")), emptyList())
        val browser = SonataAutoBrowser(
            dataProvider = object : SonataAutoBrowser.AutoDataProvider {
                override fun getHomeShelves() = listOf(recentShelf)
            },
            stringsProvider = { TurkishEcosystemStrings },
            gridEnabledProvider = { false },
            artworkUriProvider = { _, _ -> null },
        )
        val folder = browser.getChildren(SonataAutoBrowser.HOME_ID).orEmpty().single()
        assertEquals("Son Çalınanlar", folder.mediaMetadata.title?.toString())
    }
}
