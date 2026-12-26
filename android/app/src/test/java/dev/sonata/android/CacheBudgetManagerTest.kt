package dev.sonata.android

import dev.sonata.android.data.CacheBudgetManager
import dev.sonata.android.data.CacheUsageBreakdown
import dev.sonata.android.data.DEFAULT_CACHE_LIMIT_GB
import dev.sonata.android.data.sanitizeCacheLimitGb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheBudgetManagerTest {
    @Test
    fun allocatesBudgetProportionallyAndClampsBounds() {
        val low = CacheBudgetManager.allocate(0)
        val oneGb = CacheBudgetManager.allocate(1)
        assertEquals(oneGb, low)

        val twoGb = CacheBudgetManager.allocate(2)
        val sumTwo = twoGb.exoMediaBytes + twoGb.imageCacheBytes +
            twoGb.canvasVideoBytes + twoGb.canvasClipsBytes + twoGb.pageCacheBytes
        assertEquals(twoGb.totalBytes, sumTwo)
        assertTrue(twoGb.exoMediaBytes > twoGb.imageCacheBytes)
        assertTrue(twoGb.imageCacheBytes > twoGb.canvasVideoBytes)

        val huge = CacheBudgetManager.allocate(99)
        assertEquals(8L * 1024L * 1024L * 1024L, huge.totalBytes)
        assertEquals(256L * 1024L * 1024L, huge.pageCacheBytes)
    }

    @Test
    fun sanitizesCacheLimitToNearestOption() {
        assertEquals(1, sanitizeCacheLimitGb(0))
        assertEquals(2, sanitizeCacheLimitGb(DEFAULT_CACHE_LIMIT_GB))
        assertEquals(2, sanitizeCacheLimitGb(3))
        assertEquals(4, sanitizeCacheLimitGb(5))
        assertEquals(8, sanitizeCacheLimitGb(12))
    }

    @Test
    fun usageBreakdownSumsCategories() {
        val b = CacheUsageBreakdown(audioBytes = 100L, imageBytes = 50L, canvasBytes = 25L, pageBytes = 10L)
        assertEquals(185L, b.totalBytes)
    }
}
