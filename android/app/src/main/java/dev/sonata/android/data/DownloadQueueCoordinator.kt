/*
 * Thread-safe reference-counted download queue coordinator for Sonata Android.
 *
 * Deduplicates concurrent single-track and multi-playlist download requests by track ID,
 * tracks per-track ownership across manual downloads and synced collections, persists pending
 * items for background resume, and exposes reactive StateFlows for UI & service observers.
 */
package dev.sonata.android.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidTrack

internal const val MANUAL_DOWNLOAD_OWNER = "__manual__"

internal data class DownloadQueueItem(
    val track: AndroidTrack,
    val owners: Set<String>,
    val needsAudio: Boolean,
    val needsCompanionVideo: Boolean,
)

internal data class EnqueueResult(
    val newlyQueuedCount: Int,
    val mergedIntoExistingCount: Int,
)

internal data class CancelOwnerResult(
    val removedPendingCount: Int,
    val trackIdsToCancelActive: List<String>,
)

internal data class CancelTrackResult(
    val removedFromPending: Boolean,
    val shouldCancelActive: Boolean,
)

internal class DownloadQueueCoordinator(
    private val onQueueChanged: ((List<DownloadQueueItem>) -> Unit)? = null,
) {

    private class MutableQueueEntry(
        val track: AndroidTrack,
        val owners: LinkedHashSet<String>,
        var needsAudio: Boolean,
        var needsCompanionVideo: Boolean,
    ) {
        fun toImmutable(): DownloadQueueItem = DownloadQueueItem(
            track = track,
            owners = owners.toSet(),
            needsAudio = needsAudio,
            needsCompanionVideo = needsCompanionVideo,
        )
    }

    private val lock = Any()
    private val pendingQueue = LinkedHashMap<String, MutableQueueEntry>()
    private val activeEntries = LinkedHashMap<String, MutableQueueEntry>()

    private val _queuedTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val queuedTrackIds: StateFlow<Set<String>> = _queuedTrackIds.asStateFlow()

    private val _activeCollectionIds = MutableStateFlow<Set<String>>(emptySet())
    val activeCollectionIds: StateFlow<Set<String>> = _activeCollectionIds.asStateFlow()

    fun enqueueTracks(
        tracks: List<AndroidTrack>,
        owner: String,
        needsAudioPredicate: (String) -> Boolean,
        needsVideoPredicate: (AndroidTrack) -> Boolean,
    ): EnqueueResult {
        if (owner.isBlank() || tracks.isEmpty()) {
            return EnqueueResult(newlyQueuedCount = 0, mergedIntoExistingCount = 0)
        }
        val unique = tracks.distinctBy { it.id }
        var newlyQueuedCount = 0
        var mergedCount = 0
        val evaluated = ArrayList<Triple<AndroidTrack, Boolean, Boolean>>(unique.size)
        for (track in unique) {
            if (track.id.isBlank() || isLocalTrackId(track.id)) continue
            val needsAudio = needsAudioPredicate(track.id)
            val needsVideo = needsVideoPredicate(track)
            evaluated.add(Triple(track, needsAudio, needsVideo))
        }
        if (evaluated.isEmpty()) {
            return EnqueueResult(newlyQueuedCount = 0, mergedIntoExistingCount = 0)
        }
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            for ((track, needsAudio, needsVideo) in evaluated) {
                val active = activeEntries[track.id]
                if (active != null) {
                    active.owners.add(owner)
                    if (needsAudio) active.needsAudio = true
                    if (needsVideo) active.needsCompanionVideo = true
                    mergedCount++
                    continue
                }
                val pending = pendingQueue[track.id]
                if (pending != null) {
                    pending.owners.add(owner)
                    if (needsAudio) pending.needsAudio = true
                    if (needsVideo) pending.needsCompanionVideo = true
                    mergedCount++
                    continue
                }
                if (needsAudio || needsVideo) {
                    pendingQueue[track.id] = MutableQueueEntry(
                        track = track,
                        owners = linkedSetOf(owner),
                        needsAudio = needsAudio,
                        needsCompanionVideo = needsVideo,
                    )
                    newlyQueuedCount++
                }
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        onQueueChanged?.invoke(snapshot)
        return EnqueueResult(
            newlyQueuedCount = newlyQueuedCount,
            mergedIntoExistingCount = mergedCount,
        )
    }

    fun restorePersistedItems(items: List<DownloadQueueItem>): Int {
        if (items.isEmpty()) return 0
        var restored = 0
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            for (item in items) {
                val track = item.track
                if (track.id.isBlank() || isLocalTrackId(track.id)) continue
                if (item.owners.isEmpty()) continue
                if (!item.needsAudio && !item.needsCompanionVideo) continue
                if (track.id in activeEntries || track.id in pendingQueue) continue
                pendingQueue[track.id] = MutableQueueEntry(
                    track = track,
                    owners = LinkedHashSet(item.owners),
                    needsAudio = item.needsAudio,
                    needsCompanionVideo = item.needsCompanionVideo,
                )
                restored++
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        if (restored > 0) {
            onQueueChanged?.invoke(snapshot)
        }
        return restored
    }

    fun pollNext(): DownloadQueueItem? {
        val result: DownloadQueueItem?
        val snapshot: List<DownloadQueueItem>?
        synchronized(lock) {
            val iterator = pendingQueue.entries.iterator()
            if (!iterator.hasNext()) {
                result = null
                snapshot = null
            } else {
                val entry = iterator.next()
                iterator.remove()
                activeEntries[entry.key] = entry.value
                publishFlowsLocked()
                result = entry.value.toImmutable()
                snapshot = snapshotLocked()
            }
        }
        if (snapshot != null) {
            onQueueChanged?.invoke(snapshot)
        }
        return result
    }

    fun completeActive(trackId: String): Set<String> {
        val owners: Set<String>
        val snapshot: List<DownloadQueueItem>?
        synchronized(lock) {
            val removed = activeEntries.remove(trackId)
            publishFlowsLocked()
            owners = removed?.owners?.toSet() ?: emptySet()
            snapshot = if (removed != null) snapshotLocked() else null
        }
        if (snapshot != null) {
            onQueueChanged?.invoke(snapshot)
        }
        return owners
    }

    fun requeueActiveAtFront(trackId: String): Boolean {
        var requeued = false
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            val entry = activeEntries.remove(trackId)
            if (entry != null && entry.owners.isNotEmpty()) {
                val remaining = LinkedHashMap(pendingQueue)
                pendingQueue.clear()
                pendingQueue[trackId] = entry
                pendingQueue.putAll(remaining)
                requeued = true
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        onQueueChanged?.invoke(snapshot)
        return requeued
    }

    fun cancelOwner(owner: String): CancelOwnerResult {
        if (owner.isBlank()) {
            return CancelOwnerResult(removedPendingCount = 0, trackIdsToCancelActive = emptyList())
        }
        var removedPendingCount = 0
        val toCancelActive = ArrayList<String>()
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            val pendingIterator = pendingQueue.entries.iterator()
            while (pendingIterator.hasNext()) {
                val entry = pendingIterator.next().value
                if (entry.owners.remove(owner) && entry.owners.isEmpty()) {
                    pendingIterator.remove()
                    removedPendingCount++
                }
            }
            for ((trackId, entry) in activeEntries) {
                if (entry.owners.remove(owner) && entry.owners.isEmpty()) {
                    toCancelActive.add(trackId)
                }
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        onQueueChanged?.invoke(snapshot)
        return CancelOwnerResult(
            removedPendingCount = removedPendingCount,
            trackIdsToCancelActive = toCancelActive,
        )
    }

    fun removeOwnerFromTrack(trackId: String, owner: String): CancelTrackResult {
        if (trackId.isBlank() || owner.isBlank()) {
            return CancelTrackResult(removedFromPending = false, shouldCancelActive = false)
        }
        var removedFromPending = false
        var shouldCancelActive = false
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            val pending = pendingQueue[trackId]
            if (pending != null && pending.owners.remove(owner) && pending.owners.isEmpty()) {
                pendingQueue.remove(trackId)
                removedFromPending = true
            }
            val active = activeEntries[trackId]
            if (active != null && active.owners.remove(owner) && active.owners.isEmpty()) {
                shouldCancelActive = true
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        onQueueChanged?.invoke(snapshot)
        return CancelTrackResult(
            removedFromPending = removedFromPending,
            shouldCancelActive = shouldCancelActive,
        )
    }

    fun cancelTrack(trackId: String): CancelTrackResult {
        if (trackId.isBlank()) {
            return CancelTrackResult(removedFromPending = false, shouldCancelActive = false)
        }
        var removedFromPending = false
        var shouldCancelActive = false
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            if (pendingQueue.remove(trackId) != null) {
                removedFromPending = true
            }
            val active = activeEntries[trackId]
            if (active != null) {
                active.owners.clear()
                shouldCancelActive = true
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        onQueueChanged?.invoke(snapshot)
        return CancelTrackResult(
            removedFromPending = removedFromPending,
            shouldCancelActive = shouldCancelActive,
        )
    }

    fun cancelAll(): CancelOwnerResult {
        var removedPending = 0
        val toCancelActive = ArrayList<String>()
        val snapshot: List<DownloadQueueItem>
        synchronized(lock) {
            removedPending = pendingQueue.size
            pendingQueue.clear()
            for ((trackId, entry) in activeEntries) {
                entry.owners.clear()
                toCancelActive.add(trackId)
            }
            publishFlowsLocked()
            snapshot = snapshotLocked()
        }
        onQueueChanged?.invoke(snapshot)
        return CancelOwnerResult(
            removedPendingCount = removedPending,
            trackIdsToCancelActive = toCancelActive,
        )
    }

    fun hasOwner(owner: String): Boolean {
        if (owner.isBlank()) return false
        synchronized(lock) {
            return pendingQueue.values.any { owner in it.owners } ||
                activeEntries.values.any { owner in it.owners }
        }
    }

    fun totalQueuedCount(): Int = synchronized(lock) {
        activeEntries.size + pendingQueue.size
    }

    private fun snapshotLocked(): List<DownloadQueueItem> {
        val list = ArrayList<DownloadQueueItem>(activeEntries.size + pendingQueue.size)
        for (entry in activeEntries.values) {
            if (entry.owners.isNotEmpty()) {
                list.add(entry.toImmutable())
            }
        }
        for (entry in pendingQueue.values) {
            if (entry.owners.isNotEmpty()) {
                list.add(entry.toImmutable())
            }
        }
        return list
    }

    private fun publishFlowsLocked() {
        val queued = LinkedHashSet<String>(pendingQueue.size + activeEntries.size)
        queued.addAll(activeEntries.keys)
        queued.addAll(pendingQueue.keys)
        _queuedTrackIds.value = queued

        val collections = LinkedHashSet<String>()
        for (entry in activeEntries.values) {
            for (owner in entry.owners) {
                if (owner != MANUAL_DOWNLOAD_OWNER) {
                    collections.add(owner)
                }
            }
        }
        for (entry in pendingQueue.values) {
            for (owner in entry.owners) {
                if (owner != MANUAL_DOWNLOAD_OWNER) {
                    collections.add(owner)
                }
            }
        }
        _activeCollectionIds.value = collections
    }

    companion object {
        fun serializeQueue(items: List<DownloadQueueItem>): String {
            val array = JSONArray()
            for (item in items) {
                if (item.track.id.isBlank() || item.owners.isEmpty()) continue
                array.put(
                    JSONObject().apply {
                        put("videoId", item.track.id)
                        put("title", item.track.title)
                        put("artist", item.track.artist)
                        put("album", item.track.album)
                        item.track.durationSecs?.let { put("durationSecs", it.toLong()) }
                        item.track.thumbnailUrl?.let { put("coverUrl", it) }
                        put("liked", item.track.liked)
                        put("owners", JSONArray(item.owners.toList()))
                        put("needsAudio", item.needsAudio)
                        put("needsCompanionVideo", item.needsCompanionVideo)
                    },
                )
            }
            return array.toString()
        }

        fun deserializeQueue(raw: String?): List<DownloadQueueItem> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val array = JSONArray(raw)
                buildList(array.length()) {
                    for (i in 0 until array.length()) {
                        val obj = array.optJSONObject(i) ?: continue
                        val videoId = obj.optString("videoId").trim()
                        if (videoId.isEmpty() || isLocalTrackId(videoId)) continue
                        val ownersArr = obj.optJSONArray("owners") ?: continue
                        val owners = LinkedHashSet<String>(ownersArr.length())
                        for (j in 0 until ownersArr.length()) {
                            val owner = ownersArr.optString(j).trim()
                            if (owner.isNotEmpty()) owners.add(owner)
                        }
                        if (owners.isEmpty()) continue
                        val needsAudio = obj.optBoolean("needsAudio", true)
                        val needsVideo = obj.optBoolean("needsCompanionVideo", false)
                        if (!needsAudio && !needsVideo) continue
                        val dur = if (obj.has("durationSecs")) {
                            obj.optLong("durationSecs", 0L).takeIf { it > 0L }?.toULong()
                        } else {
                            null
                        }
                        val track = AndroidTrack(
                            id = videoId,
                            title = obj.optString("title"),
                            artist = obj.optString("artist"),
                            album = obj.optString("album"),
                            durationSecs = dur,
                            thumbnailUrl = obj.optString("coverUrl").takeIf { it.isNotBlank() },
                            liked = obj.optBoolean("liked", false),
                        )
                        add(
                            DownloadQueueItem(
                                track = track,
                                owners = owners,
                                needsAudio = needsAudio,
                                needsCompanionVideo = needsVideo,
                            ),
                        )
                    }
                }
            }.getOrDefault(emptyList())
        }
    }
}
