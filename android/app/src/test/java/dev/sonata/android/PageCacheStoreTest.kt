package dev.sonata.android

import dev.sonata.android.data.CacheFreshness
import dev.sonata.android.data.CollectionDetailCacheSnapshot
import dev.sonata.android.data.HomeSwrSnapshot
import dev.sonata.android.data.InFlightCoalescer
import dev.sonata.android.data.InMemoryPageCacheBackend
import dev.sonata.android.data.PageCacheBackend
import dev.sonata.android.data.PageCacheCodecs
import dev.sonata.android.data.PageCacheKind
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.SearchCacheSnapshot
import dev.sonata.android.data.ShelvesCacheSnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidArtistPage
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidMoodCategory
import uniffi.sonata_android.AndroidMoodChip
import uniffi.sonata_android.AndroidTrack
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PageCacheStoreTest {

    private fun sampleTrack(id: String, title: String = "Track $id") = AndroidTrack(
        id = id,
        title = title,
        artist = "Artist $id",
        album = "Album $id",
        durationSecs = 215uL,
        thumbnailUrl = "https://example.com/$id.jpg",
        liked = true,
        albumId = "alb_$id",
        isExplicit = true,
    )

    private fun sampleCard(
        id: String,
        kind: AndroidHomeCardKind = AndroidHomeCardKind.ALBUM,
        track: AndroidTrack? = null,
    ) = AndroidHomeCard(
        kind = kind,
        id = id,
        title = "Card $id",
        subtitle = "Sub $id",
        thumbnailUrl = "https://example.com/card_$id.jpg",
        track = track,
    )

    @Test
    fun `fresh to stale to expired transitions honor per-kind TTLs`() {
        val clock = AtomicLong(1_000_000L)
        val backend = InMemoryPageCacheBackend()
        val store = PageCacheStore(backend = backend, clockMs = { clock.get() })

        val kinds = listOf(
            PageCacheKind.HOME,
            PageCacheKind.PLAYLIST,
            PageCacheKind.ARTIST,
            PageCacheKind.SEARCH,
        )
        for (kind in kinds) {
            val key = PageCacheStore.buildKey("ytm", signedIn = true, langCode = "en", kind = kind, id = "item-${kind.name}")
            store.put(key, kind, "ytm", """{"kind":"${kind.name}"}""")

            // Exactly at fresh boundary -> FRESH.
            val start = clock.get()
            assertEquals(CacheFreshness.FRESH, store.get(key, kind)?.freshness)

            clock.set(start + kind.freshTtlMs)
            assertEquals(CacheFreshness.FRESH, store.get(key, kind)?.freshness)

            // Just past fresh TTL -> STALE.
            clock.set(start + kind.freshTtlMs + 1L)
            assertEquals(CacheFreshness.STALE, store.get(key, kind)?.freshness)

            // At staleMaxMs -> still STALE.
            clock.set(start + kind.staleMaxMs)
            assertEquals(CacheFreshness.STALE, store.get(key, kind)?.freshness)

            // Past staleMaxMs -> null and removed from backend.
            clock.set(start + kind.staleMaxMs + 1L)
            assertNull(store.get(key, kind))
            assertNull(backend.get(key))
        }
    }

    @Test
    fun `provider signedIn and langCode keys are strictly isolated and selectively invalidated`() {
        val clock = AtomicLong(5_000L)
        val backend = InMemoryPageCacheBackend()
        val store = PageCacheStore(backend = backend, clockMs = { clock.get() })

        val ytmSignedInEn = PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME)
        val ytmSignedOutEn = PageCacheStore.buildKey("ytm", false, "en", PageCacheKind.HOME)
        val ytmSignedInTr = PageCacheStore.buildKey("ytm", true, "tr", PageCacheKind.HOME)
        val deezerHome = PageCacheStore.buildKey("deezer", true, "en", PageCacheKind.HOME)
        val tidalArtist = PageCacheStore.buildKey("tidal", true, "en", PageCacheKind.ARTIST, "UC123AbC")
        val tidalArtistLower = PageCacheStore.buildKey("tidal", true, "en", PageCacheKind.ARTIST, "uc123abc")
        val qobuzHome = PageCacheStore.buildKey("qobuz", true, "en", PageCacheKind.HOME)

        // IDs preserve case so YTM/Tidal IDs do not collide.
        assertTrue(tidalArtist != tidalArtistLower)

        store.put(ytmSignedInEn, PageCacheKind.HOME, "ytm", "ytm-in-en")
        store.put(ytmSignedOutEn, PageCacheKind.HOME, "ytm", "ytm-out-en")
        store.put(ytmSignedInTr, PageCacheKind.HOME, "ytm", "ytm-in-tr")
        store.put(deezerHome, PageCacheKind.HOME, "deezer", "deezer-home")
        store.put(tidalArtist, PageCacheKind.ARTIST, "tidal", "tidal-artist")
        store.put(qobuzHome, PageCacheKind.HOME, "qobuz", "qobuz-home")

        // Invalidate only HOME for ytm.
        store.invalidateKind(PageCacheKind.HOME, provider = "ytm")
        assertNull(store.get(ytmSignedInEn, PageCacheKind.HOME))
        assertNull(store.get(ytmSignedOutEn, PageCacheKind.HOME))
        assertNull(store.get(ytmSignedInTr, PageCacheKind.HOME))
        assertEquals("deezer-home", store.get(deezerHome, PageCacheKind.HOME)?.payload)
        assertEquals("tidal-artist", store.get(tidalArtist, PageCacheKind.ARTIST)?.payload)
        assertEquals("qobuz-home", store.get(qobuzHome, PageCacheKind.HOME)?.payload)

        // Invalidate all entries for tidal.
        store.invalidateProvider("tidal")
        assertNull(store.get(tidalArtist, PageCacheKind.ARTIST))
        assertEquals("deezer-home", store.get(deezerHome, PageCacheKind.HOME)?.payload)
        assertEquals("qobuz-home", store.get(qobuzHome, PageCacheKind.HOME)?.payload)

        // Invalidate HOME across all remaining providers.
        store.invalidateKind(PageCacheKind.HOME)
        assertNull(store.get(deezerHome, PageCacheKind.HOME))
        assertNull(store.get(qobuzHome, PageCacheKind.HOME))
    }

    @Test
    fun `put reports unchanged hash on identical payload and changed on diff`() {
        val store = PageCacheStore(backend = InMemoryPageCacheBackend(), clockMs = { 10_000L })
        val key = PageCacheStore.buildKey("deezer", true, "en", PageCacheKind.PLAYLIST, "pl-42")

        val first = store.put(key, PageCacheKind.PLAYLIST, "deezer", """{"v":1}""")
        assertTrue(first.changed)
        assertEquals(PageCacheStore.sha256Hex("""{"v":1}"""), first.payloadHash)

        val identical = store.put(key, PageCacheKind.PLAYLIST, "deezer", """{"v":1}""")
        assertFalse(identical.changed)
        assertEquals(first.payloadHash, identical.payloadHash)

        val updated = store.put(key, PageCacheKind.PLAYLIST, "deezer", """{"v":2}""")
        assertTrue(updated.changed)
        assertTrue(updated.payloadHash != first.payloadHash)
    }

    @Test
    fun `per-kind maxEntries cap and global maxTotalBytes LRU eviction work`() {
        val clock = AtomicLong(1_000L)
        val backend = InMemoryPageCacheBackend()
        val store = PageCacheStore(
            backend = backend,
            clockMs = { clock.get() },
            l1MaxEntries = 4,
            maxTotalBytes = 10_000L,
            touchThrottleMs = 0L,
        )

        // HOME maxEntries is 12: insert 15 entries while touching k1 so k2 is evicted first.
        for (i in 1..12) {
            clock.set(1_000L + i * 10L)
            val key = PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h$i")
            store.put(key, PageCacheKind.HOME, "ytm", "payload-$i")
        }
        clock.set(2_000L)
        val touchedKey = PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h1")
        assertNotNull(store.get(touchedKey, PageCacheKind.HOME))

        for (i in 13..15) {
            clock.set(2_000L + i * 10L)
            val key = PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h$i")
            store.put(key, PageCacheKind.HOME, "ytm", "payload-$i")
        }
        assertNotNull(backend.get(touchedKey))
        assertNull(backend.get(PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h2")))
        assertNull(backend.get(PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h3")))
        assertNull(backend.get(PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h4")))
        assertNotNull(backend.get(PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h5")))
        assertNotNull(backend.get(PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME, "h15")))

        // Global byte cap LRU eviction test.
        val smallBackend = InMemoryPageCacheBackend()
        val smallStore = PageCacheStore(
            backend = smallBackend,
            clockMs = { clock.get() },
            l1MaxEntries = 8,
            maxTotalBytes = 100L,
            touchThrottleMs = 0L,
        )
        val payload40 = "a".repeat(40)
        clock.set(100L)
        smallStore.put("k1", PageCacheKind.ARTIST, "ytm", payload40)
        clock.set(200L)
        smallStore.put("k2", PageCacheKind.ALBUM, "tidal", payload40)
        clock.set(300L)
        // Touch k1 so k2 becomes oldest accessed.
        assertNotNull(smallStore.get("k1", PageCacheKind.ARTIST))
        clock.set(400L)
        smallStore.put("k3", PageCacheKind.PLAYLIST, "deezer", payload40)

        assertTrue(smallStore.totalDiskBytes() <= 100L)
        assertNotNull(smallBackend.get("k1"))
        assertNull(smallBackend.get("k2"))
        assertNotNull(smallBackend.get("k3"))
    }

    @Test
    fun `InFlightCoalescer executes loader once for concurrent callers and recovers after error`() = runTest {
        val coalescer = InFlightCoalescer<String, String>()
        val calls = AtomicInteger(0)

        val results = (1..8).map {
            async {
                coalescer.getOrAwait("same-key") {
                    calls.incrementAndGet()
                    delay(50L)
                    "shared-result"
                }
            }
        }.awaitAll()

        assertEquals(1, calls.get())
        assertTrue(results.all { it == "shared-result" })

        // First failure must not poison subsequent retries.
        val failingCalls = AtomicInteger(0)
        val firstFailure = runCatching {
            coalescer.getOrAwait("flaky-key") {
                failingCalls.incrementAndGet()
                throw IllegalStateException("boom")
            }
        }
        assertTrue(firstFailure.isFailure)
        assertEquals(1, failingCalls.get())

        val retry = coalescer.getOrAwait("flaky-key") {
            failingCalls.incrementAndGet()
            "recovered"
        }
        assertEquals("recovered", retry)
        assertEquals(2, failingCalls.get())
    }

    @Test
    fun `codecs round-trip all snapshot types faithfully`() {
        val track = sampleTrack("t1")
        val cardSong = sampleCard("c1", AndroidHomeCardKind.SONG, track = track)
        val cardAlbum = sampleCard("c2", AndroidHomeCardKind.ALBUM)
        val shelf = AndroidHomeShelf(
            title = "Top Picks",
            tracks = listOf(track),
            cards = listOf(cardSong, cardAlbum),
        )
        val mood = AndroidMoodCategory(
            title = "Focus",
            browseId = "FEmusic_moods",
            params = "p-focus",
            accentColor = 0xFF336699u,
            thumbnailUrl = "https://example.com/mood.jpg",
        )
        val chip = AndroidMoodChip(label = "Chill", params = "p-chill")

        val home = HomeSwrSnapshot(
            providerKey = "deezer",
            signedIn = true,
            langCode = "tr",
            savedAtMs = 123_456_789L,
            shelves = listOf(shelf),
            exploreShelves = listOf(shelf.copy(title = "Explore")),
            moodCategories = listOf(mood),
            homeMoodChips = listOf(chip),
        )
        assertEquals(home, PageCacheCodecs.decodeHomeSwrSnapshot(PageCacheCodecs.encodeHomeSwrSnapshot(home)))

        val artist = AndroidArtistPage(
            id = "ar1",
            channelId = "ch1",
            isSubscribed = true,
            name = "Artist Name",
            subtitle = "Electronic",
            description = "Bio text",
            subscribers = "1.2M",
            monthlyListeners = "4.5M",
            thumbnailUrl = "https://example.com/artist.jpg",
            shufflePlaylistId = "sh1",
            radioPlaylistId = "rd1",
            latestRelease = cardAlbum,
            popularTracks = listOf(track),
            releases = listOf(cardAlbum),
            relatedArtists = listOf(sampleCard("ra1", AndroidHomeCardKind.ARTIST)),
        )
        assertEquals(artist, PageCacheCodecs.decodeArtistPage(PageCacheCodecs.encodeArtistPage(artist)))

        val detail = CollectionDetailCacheSnapshot(
            id = "alb1",
            title = "Night Drive",
            subtitle = "Artist Name",
            coverUrl = "https://example.com/cover.jpg",
            kindLabel = "Album",
            year = "2026",
            tracks = listOf(track),
        )
        assertEquals(detail, PageCacheCodecs.decodeCollectionDetail(PageCacheCodecs.encodeCollectionDetail(detail)))

        val shelves = ShelvesCacheSnapshot(shelves = listOf(shelf))
        assertEquals(shelves, PageCacheCodecs.decodeShelvesSnapshot(PageCacheCodecs.encodeShelvesSnapshot(shelves)))

        val search = SearchCacheSnapshot(
            query = "synthwave",
            tracks = listOf(track),
            catalogCards = listOf(cardAlbum, sampleCard("ar2", AndroidHomeCardKind.ARTIST)),
            listTitle = "Results for synthwave",
        )
        assertEquals(search, PageCacheCodecs.decodeSearchSnapshot(PageCacheCodecs.encodeSearchSnapshot(search)))
    }

    @Test
    fun `touch updates are throttled within touchThrottleMs window`() {
        val touchCount = AtomicInteger(0)
        val inner = InMemoryPageCacheBackend()
        val countingBackend = object : PageCacheBackend by inner {
            override fun touch(key: String, nowMs: Long) {
                touchCount.incrementAndGet()
                inner.touch(key, nowMs)
            }
        }
        val clock = AtomicLong(1_000L)
        val store = PageCacheStore(
            backend = countingBackend,
            clockMs = { clock.get() },
            touchThrottleMs = 60_000L,
        )
        val key = PageCacheStore.buildKey("ytm", true, "en", PageCacheKind.HOME)
        store.put(key, PageCacheKind.HOME, "ytm", "payload")

        clock.set(5_000L)
        assertNotNull(store.get(key, PageCacheKind.HOME))
        assertEquals(0, touchCount.get())

        clock.set(61_000L)
        assertNotNull(store.get(key, PageCacheKind.HOME))
        assertEquals(1, touchCount.get())

        clock.set(70_000L)
        assertNotNull(store.get(key, PageCacheKind.HOME))
        assertEquals(1, touchCount.get())
    }
}
