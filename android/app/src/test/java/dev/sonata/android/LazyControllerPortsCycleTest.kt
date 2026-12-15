package dev.sonata.android

import dev.sonata.android.viewmodel.LazySearchExplorePort
import dev.sonata.android.viewmodel.LazySourcesPort
import dev.sonata.android.viewmodel.LazyStreamCachePort
import dev.sonata.android.viewmodel.SearchExplorePort
import dev.sonata.android.viewmodel.SourcesPort
import dev.sonata.android.viewmodel.StreamCachePort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.sonata_android.AndroidResolvedStream

class LazyControllerPortsCycleTest {
    private class NodeA(
        val sources: SourcesPort,
        val search: SearchExplorePort,
    ) : StreamCachePort {
        var cleared = false
        override fun getCachedStream(trackId: String): AndroidResolvedStream? = null
        override fun putCachedStream(trackId: String, stream: AndroidResolvedStream) {}
        override fun removeCachedStream(trackId: String): AndroidResolvedStream? = null
        override fun clearStreamCache() { cleared = true }
        override fun clearSelfHostedStreamCaches() {}
        override fun clearServerStreamCaches(serverId: String) {}
        override fun removeActiveCacheKey(trackId: String): String? = null
        override fun activeTrackBadge(trackId: String): String? = null
        override fun clearLyricsFetchedMarker() {}
    }

    private class NodeB(
        val cache: StreamCachePort,
    ) : SourcesPort, SearchExplorePort {
        var scanned = false
        var searchedQuery: String? = null
        override fun scanLocalMusic() { scanned = true }
        override fun resolveLocalContentUri(trackId: String): String? = null
        override fun resolveLocalInitialBadge(trackId: String): String = "LOCAL"
        override fun openMoodCategory(title: String, browseId: String, params: String) {}
        override fun clearMoodStateForOverlay() {}
        override fun search(overrideQuery: String?) { searchedQuery = overrideQuery }
        override fun filterDislikedShelves(dislikedIds: Set<String>) {}
        override fun handleRateLimitIfNeeded(err: Throwable) {}
    }

    @Test
    fun mutualByLazyNodesInitializeWithoutStackOverflow() {
        var nodeAInitCount = 0
        var nodeBInitCount = 0
        lateinit var getA: () -> NodeA
        lateinit var getB: () -> NodeB

        val lazyCache = LazyStreamCachePort { getA() }
        val lazySources = LazySourcesPort { getB() }
        val lazySearch = LazySearchExplorePort { getB() }

        val nodeA by lazy {
            nodeAInitCount += 1
            NodeA(sources = lazySources, search = lazySearch)
        }
        val nodeB by lazy {
            nodeBInitCount += 1
            NodeB(cache = lazyCache)
        }
        getA = { nodeA }
        getB = { nodeB }

        assertNull(nodeA.getCachedStream("track-1"))
        assertEquals(1, nodeAInitCount)
        assertEquals(0, nodeBInitCount)

        nodeA.sources.scanLocalMusic()
        nodeA.search.search("mozart")
        nodeB.cache.clearStreamCache()

        assertEquals(1, nodeAInitCount)
        assertEquals(1, nodeBInitCount)
        assertEquals(true, nodeB.scanned)
        assertEquals("mozart", nodeB.searchedQuery)
        assertEquals(true, nodeA.cleared)
    }
}
