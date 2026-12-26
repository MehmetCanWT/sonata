package dev.sonata.android.data

import android.content.Context
import java.io.File

const val DEFAULT_CACHE_LIMIT_GB: Int = 2
const val MIN_CACHE_LIMIT_GB: Int = 1
const val MAX_CACHE_LIMIT_GB: Int = 8
val CACHE_LIMIT_OPTIONS_GB: List<Int> = listOf(1, 2, 4, 8)

fun sanitizeCacheLimitGb(gb: Int): Int =
    CACHE_LIMIT_OPTIONS_GB.minByOrNull { kotlin.math.abs(it - gb) } ?: DEFAULT_CACHE_LIMIT_GB

data class CacheBudgetAllocation(
    val totalBytes: Long,
    val exoMediaBytes: Long,
    val imageCacheBytes: Long,
    val canvasVideoBytes: Long,
    val canvasClipsBytes: Long,
    val pageCacheBytes: Long,
)

data class CacheUsageBreakdown(
    val audioBytes: Long,
    val imageBytes: Long,
    val canvasBytes: Long,
    val pageBytes: Long,
) {
    val totalBytes: Long
        get() = (audioBytes + imageBytes + canvasBytes + pageBytes).coerceAtLeast(0L)
}

/**
 * Splits Sonata's unified [cacheLimitGb] budget deterministically across audio stream cache,
 * Coil artwork cache, animated cover/Canvas caches, and SQLite page cache.
 */
object CacheBudgetManager {
    private const val BYTES_PER_GIB = 1024L * 1024L * 1024L

    fun allocate(limitGb: Int): CacheBudgetAllocation {
        val clampedGb = limitGb.coerceIn(MIN_CACHE_LIMIT_GB, MAX_CACHE_LIMIT_GB)
        val total = clampedGb.toLong() * BYTES_PER_GIB
        val imageCache = (total * 20L) / 100L
        val canvasVideo = (total * 10L) / 100L
        val canvasClips = (total * 5L) / 100L
        val pageCache = ((total * 5L) / 100L).coerceIn(16L * 1024L * 1024L, 256L * 1024L * 1024L)
        val exoMedia = (total - imageCache - canvasVideo - canvasClips - pageCache).coerceAtLeast(0L)
        return CacheBudgetAllocation(
            totalBytes = total,
            exoMediaBytes = exoMedia,
            imageCacheBytes = imageCache,
            canvasVideoBytes = canvasVideo,
            canvasClipsBytes = canvasClips,
            pageCacheBytes = pageCache,
        )
    }

    fun measureCacheUsage(context: Context): CacheUsageBreakdown {
        val cacheDir = context.applicationContext.cacheDir
        val audioBytes = directorySizeBytes(File(cacheDir, "exo_media"))
        val imageBytes = directorySizeBytes(File(cacheDir, "image_cache"))
        val canvasBytes = directorySizeBytes(File(cacheDir, "canvas_video")) +
            directorySizeBytes(File(cacheDir, "canvas_clips"))
        val pageBytes = runCatching { PageCacheStore.getInstance(context).totalDiskBytes() }.getOrDefault(0L)
        return CacheUsageBreakdown(
            audioBytes = audioBytes,
            imageBytes = imageBytes,
            canvasBytes = canvasBytes,
            pageBytes = pageBytes,
        )
    }

    private fun directorySizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        var sum = 0L
        val children = dir.listFiles() ?: return 0L
        for (child in children) {
            sum += if (child.isDirectory) directorySizeBytes(child) else child.length()
        }
        return sum
    }
}
