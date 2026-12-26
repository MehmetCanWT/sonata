/*
 * Bounded ConcurrentHashMap and TTL cache utilities for SonataViewModel domain controllers.
 */
package dev.sonata.android.viewmodel

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

internal const val MAX_STREAM_CACHE_ENTRIES = 64
internal const val MAX_ARTIST_PAGE_CACHE_ENTRIES = 40
internal const val MAX_ARTIST_CARD_CACHE_ENTRIES = 256
internal const val MAX_JIO_TO_YTM_CACHE_ENTRIES = 256
internal const val MAX_VIDEO_CANDIDATE_CACHE_ENTRIES = 128
internal const val MAX_RESOLVED_VIDEO_CACHE_ENTRIES = 64
internal const val MAX_BASE_STREAM_BADGE_ENTRIES = 256
internal const val MAX_ACTIVE_CACHE_KEY_ENTRIES = 256
internal const val MAX_TRACK_COLLECTION_CONTEXT_ENTRIES = 512
internal const val MAX_AUTO_PLAYLIST_CACHE_ENTRIES = 48
internal const val MAX_PENDING_OVERRIDE_ENTRIES = 256
internal const val MAX_LOCAL_TRACK_CACHE_ENTRIES = 10_000

internal const val STREAM_CACHE_TTL_MS = 4L * 60L * 60L * 1000L
internal const val ARTIST_CACHE_TTL_MS = 15L * 60L * 1000L

/**
 * Inserts [key] -> [value] into [map] while keeping [map] bounded at [maxSize].
 * When [map] is at capacity for a new key, evicts a bounded batch of existing keys
 * (preserving insertion/FIFO order where [accessOrder] is tracked or hash-evicting safely).
 */
internal fun <K : Any, V : Any> putBounded(
    map: ConcurrentHashMap<K, V>,
    key: K,
    value: V,
    maxSize: Int,
): V? {
    if (maxSize <= 0) return null
    if (map.size >= maxSize && !map.containsKey(key)) {
        val targetEvict = ((map.size - maxSize) + (maxSize / 8).coerceAtLeast(1))
            .coerceAtLeast(1)
        val it = map.keys.iterator()
        var removed = 0
        while (it.hasNext() && removed < targetEvict) {
            val _ = it.next()
            it.remove()
            removed++
        }
    }
    return map.put(key, value)
}

/**
 * Thread-safe bounded TTL + oldest-access cache backed by [ConcurrentHashMap].
 * Expired entries are evicted lazily on read and eagerly on write, and capacity
 * overflows evict the oldest-accessed entries.
 */
internal class TimedBoundedCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val ttlMs: Long,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    internal data class Entry<V>(
        val value: V,
        val cachedAtMs: Long,
        @Volatile var lastAccessMs: Long,
    )

    private val entries = ConcurrentHashMap<K, Entry<V>>()

    fun get(key: K): V? {
        val entry = entries[key] ?: return null
        val now = clockMs()
        if (now - entry.cachedAtMs >= ttlMs) {
            entries.remove(key, entry)
            return null
        }
        entry.lastAccessMs = now
        return entry.value
    }

    fun put(key: K, value: V) {
        if (maxEntries <= 0) return
        val now = clockMs()
        entries.entries.removeIf { (_, existing) -> now - existing.cachedAtMs >= ttlMs }
        entries[key] = Entry(value = value, cachedAtMs = now, lastAccessMs = now)
        if (entries.size > maxEntries) {
            val overflow = entries.size - maxEntries
            entries.entries
                .sortedBy { it.value.lastAccessMs }
                .take(overflow)
                .forEach { entries.remove(it.key, it.value) }
        }
    }

    fun remove(key: K): V? = entries.remove(key)?.value

    fun removeKeysIf(predicate: (K) -> Boolean) {
        entries.keys.removeIf(predicate)
    }

    fun updateValuesInPlace(transform: (K, V) -> V?) {
        entries.entries.forEach { (k, entry) ->
            val updated = transform(k, entry.value)
            if (updated != null && updated !== entry.value) {
                entries[k] = entry.copy(value = updated)
            }
        }
    }

    fun clear() {
        entries.clear()
    }

    val size: Int
        get() = entries.size
}
