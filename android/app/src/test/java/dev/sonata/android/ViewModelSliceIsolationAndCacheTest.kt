package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.media3.common.Player
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.viewmodel.AuthAndEngineController
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.HomeExploreUiState
import dev.sonata.android.viewmodel.PlaybackUiState
import dev.sonata.android.viewmodel.SearchAndExploreController
import dev.sonata.android.viewmodel.SearchUiState
import dev.sonata.android.viewmodel.TimedBoundedCache
import dev.sonata.android.viewmodel.putBounded
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidHomeCardKind
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelSliceIsolationAndCacheTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) {
                    if (values == null) removals.add(key) else pending[key] = values.toSet()
                }
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private class FakePreferencesContext : ContextWrapper(null) {
        private val stores = HashMap<String, InMemorySharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            stores.getOrPut(name.orEmpty()) { InMemorySharedPreferences() }
    }

    private fun testTrack(id: String, title: String = "Test Track $id") = AndroidTrack(
        id = id,
        title = title,
        artist = "Test Artist",
        album = "Test Album",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun `putBounded caps ConcurrentHashMap size and updates existing keys in place`() {
        val map = ConcurrentHashMap<String, Int>()
        for (i in 1..200) {
            putBounded(map, "test-key-$i", i, maxSize = 64)
            assertTrue("Map exceeded bound: ${map.size}", map.size <= 64)
        }
        assertTrue(map.size <= 64)

        val survivingKey = map.keys.first()
        val sizeBeforeUpdate = map.size
        putBounded(map, survivingKey, 9_999, maxSize = 64)
        assertEquals(9_999, map[survivingKey])
        assertEquals(sizeBeforeUpdate, map.size)

        val zeroBound = ConcurrentHashMap<String, Int>()
        assertNull(putBounded(zeroBound, "k", 1, maxSize = 0))
        assertTrue(zeroBound.isEmpty())
    }

    @Test
    fun `TimedBoundedCache expires TTL entries and evicts oldest accessed on overflow`() {
        val clock = AtomicLong(1_000L)
        val cache = TimedBoundedCache<String, String>(
            maxEntries = 3,
            ttlMs = 500L,
            clockMs = { clock.get() },
        )

        cache.put("test-k1", "v1")
        clock.set(1_010L)
        cache.put("test-k2", "v2")
        clock.set(1_020L)
        cache.put("test-k3", "v3")
        assertEquals(3, cache.size)

        // Touch test-k1 so test-k2 becomes the oldest-accessed entry.
        clock.set(1_050L)
        assertEquals("v1", cache.get("test-k1"))

        clock.set(1_060L)
        cache.put("test-k4", "v4")
        assertEquals(3, cache.size)
        assertEquals("v1", cache.get("test-k1"))
        assertNull(cache.get("test-k2"))
        assertEquals("v3", cache.get("test-k3"))
        assertEquals("v4", cache.get("test-k4"))

        // Advance past TTL relative to test-k1 (cachedAt=1_000L, ttl=500L -> expired at 1_500L).
        clock.set(1_510L)
        assertNull(cache.get("test-k1"))
        assertEquals("v4", cache.get("test-k4"))

        cache.updateValuesInPlace { k, v -> if (k == "test-k4") "$v-updated" else v }
        assertEquals("v4-updated", cache.get("test-k4"))

        cache.removeKeysIf { it == "test-k4" }
        assertNull(cache.get("test-k4"))
    }

    @Test
    fun `SearchAndExploreController mutates searchState without invalidating homeExploreState`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = FakeSonataEngineGateway()
        val prefs = SonataPreferences(FakePreferencesContext())
        val controller = SearchAndExploreController(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            preferences = prefs,
            engineProvider = { gateway },
            engineUnavailableMessage = { "unavailable" },
            ensureEngineBootstrapIfFailed = {},
            engineInitFailedProvider = { false },
            stringsProvider = { EnglishSonataStrings },
            statusEmitter = {},
            serversProvider = { emptyList() },
            localTracksProvider = { emptyList() },
            downloadedTracksProvider = { emptyList() },
            dislikedTrackIdsProvider = { emptySet() },
            lastPlayedProvider = { emptyList() },
            onHomeProfileFetched = {},
            onHomeLibraryPlaylistsFetched = {},
            onHomeLikedTracksFetched = {},
            onHomeHistoryFetched = {},
            onHomeDisplayShelvesUpdated = {},
            onPersonalOnlyFeedCleared = {},
            onEnsureActiveTrackFromHome = { _, _ -> },
            onScheduleWarmupAndPrefetch = {},
            onPrefetchSearchResults = {},
            onCancelPrefetch = {},
            onPrepareSearchNavigation = {},
            onPrepareMoodNavigation = {},
            onScanLocalMusic = {},
        )

        val initialHomeSnapshot = controller.homeExploreState.value
        val searchEmissions = ArrayList<SearchUiState>()
        val homeEmissions = ArrayList<HomeExploreUiState>()

        val searchCollectJob = launch(dispatcher) { controller.searchState.toList(searchEmissions) }
        val homeCollectJob = launch(dispatcher) { controller.homeExploreState.toList(homeEmissions) }
        advanceUntilIdle()

        assertEquals(1, searchEmissions.size)
        assertEquals(1, homeEmissions.size)

        controller.searchDebounced("test query")
        advanceUntilIdle()

        assertTrue(searchEmissions.any { it.query == "test query" })
        assertSame(initialHomeSnapshot, controller.homeExploreState.value)
        assertEquals(1, homeEmissions.size)

        // Now mutate homeExploreState via filterDislikedShelves and verify searchState is untouched.
        val trackKept = testTrack("test-kept")
        val trackDisliked = testTrack("test-disliked")
        controller._homeExploreState.value = HomeExploreUiState(
            shelves = listOf(
                AndroidHomeShelf(
                    title = "Test Shelf",
                    cards = listOf(
                        AndroidHomeCard(
                            kind = AndroidHomeCardKind.SONG,
                            id = trackKept.id,
                            title = trackKept.title,
                            subtitle = trackKept.artist,
                            thumbnailUrl = null,
                            track = trackKept,
                        ),
                    ),
                    tracks = listOf(trackKept, trackDisliked),
                ),
            ),
        )
        advanceUntilIdle()
        val searchCountBeforeHomeMutation = searchEmissions.size

        controller.filterDislikedShelves(setOf("test-disliked"))
        advanceUntilIdle()

        assertEquals(listOf(trackKept), controller.homeExploreState.value.shelves.single().tracks)
        assertEquals(searchCountBeforeHomeMutation, searchEmissions.size)

        searchCollectJob.cancel()
        homeCollectJob.cancel()
    }

    @Test
    fun `AuthAndEngineController failure updates only authState and status emitter`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val statuses = ArrayList<String>()
        val controller = AuthAndEngineController(
            scope = backgroundScope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            stringsProvider = { EnglishSonataStrings },
            statusEmitter = { statuses.add(it) },
            onEnsureBootstrap = {},
            onSignedInClearedAndReady = { _, _ -> },
            onSignedOutClearedAndReady = {},
            onDismissLoginSheet = {},
        )

        val authEmissions = ArrayList<AuthUiState>()
        val collectJob = launch(dispatcher) { controller.authState.toList(authEmissions) }
        advanceUntilIdle()

        val deferred = controller.beginBootstrap()!!
        controller.markBootstrapFailed(deferred, IllegalStateException("test init failure"))
        advanceUntilIdle()

        assertTrue(controller.engineInitFailed)
        assertTrue(controller.authState.value.authInitialized)
        assertFalse(controller.authState.value.signedIn)
        assertFalse(controller.authState.value.loginSubmitting)
        assertTrue(statuses.isNotEmpty())
        assertTrue(authEmissions.size >= 2)
        collectJob.cancel()
    }

    @Test
    fun `PlaybackUiState queue navigation guards respect repeat mode and remote connect`() {
        val t1 = testTrack("test-track-1")
        val t2 = testTrack("test-track-2")

        val singleAtStart = PlaybackUiState(
            queue = listOf(t1),
            queueIndex = 0,
            activeTrack = t1,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertFalse(singleAtStart.hasNext)
        assertFalse(singleAtStart.hasPreviousInQueue)
        assertFalse(singleAtStart.hasPrevious(1_500L))
        assertTrue(singleAtStart.hasPrevious(4_000L))

        val singleRepeatAll = singleAtStart.copy(repeatMode = Player.REPEAT_MODE_ALL)
        assertTrue(singleRepeatAll.hasNext)
        assertTrue(singleRepeatAll.hasPreviousInQueue)

        val twoTracksSecond = PlaybackUiState(
            queue = listOf(t1, t2),
            queueIndex = 1,
            activeTrack = t2,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        assertFalse(twoTracksSecond.hasNext)
        assertTrue(twoTracksSecond.hasPreviousInQueue)

        val remoteConnect = PlaybackUiState(isRemoteConnectActive = true)
        assertTrue(remoteConnect.hasNext)
        assertTrue(remoteConnect.hasPrevious(0L))
    }
}
