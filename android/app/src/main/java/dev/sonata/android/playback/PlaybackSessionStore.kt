package dev.sonata.android.playback

import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.viewmodel.jsonToTrack
import dev.sonata.android.viewmodel.trackToJson
import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidTrack
import java.io.File
import java.nio.charset.StandardCharsets

internal data class RestoredPlaybackSession(
    val queue: List<AndroidTrack>,
    val originalQueue: List<AndroidTrack>,
    val queueIndex: Int,
    val positionMs: Long,
    val activeQueuePlaylistId: String?,
    val playedTrackIds: Set<String>,
    val streamBadge: String,
    val shuffleEnabled: Boolean,
)

internal data class WindowedQueueSlice(
    val queue: List<AndroidTrack>,
    val index: Int,
)

/**
 * Atomic JSON store for the active Android playback queue and resume position.
 * Never persists resolved stream URLs, HTTP headers, or auth credentials.
 */
internal object PlaybackSessionStore {
    const val SESSION_RELATIVE_PATH = "sonata/playback_session.json"
    const val SCHEMA_VERSION = 1
    const val MAX_PERSISTED_QUEUE_TRACKS = 500
    const val MAX_PERSISTED_PLAYED_IDS = 200
    private const val NEAR_END_GUARD_MS = 3_000L

    private val ioLock = Any()

    fun sessionFile(filesDir: File): File = File(filesDir, SESSION_RELATIVE_PATH)

    fun sanitizeResumePositionMs(positionMs: Long, durationMs: Long): Long {
        if (positionMs <= 0L) return 0L
        if (durationMs > NEAR_END_GUARD_MS && positionMs >= durationMs - NEAR_END_GUARD_MS) {
            return 0L
        }
        return if (durationMs > 0L) positionMs.coerceAtMost(durationMs) else positionMs
    }

    fun windowQueueForPersistence(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        maxTracks: Int = MAX_PERSISTED_QUEUE_TRACKS,
    ): WindowedQueueSlice {
        if (queue.isEmpty() || maxTracks <= 0) {
            return WindowedQueueSlice(emptyList(), -1)
        }
        val safeIndex = currentIndex.coerceIn(0, queue.lastIndex)
        if (queue.size <= maxTracks) {
            return WindowedQueueSlice(queue, safeIndex)
        }
        val half = maxTracks / 2
        var start = (safeIndex - half).coerceAtLeast(0)
        var end = start + maxTracks
        if (end > queue.size) {
            end = queue.size
            start = (end - maxTracks).coerceAtLeast(0)
        }
        return WindowedQueueSlice(
            queue = queue.subList(start, end).toList(),
            index = safeIndex - start,
        )
    }

    fun encodeToJson(
        queue: List<AndroidTrack>,
        originalQueue: List<AndroidTrack>,
        queueIndex: Int,
        positionMs: Long,
        activeQueuePlaylistId: String?,
        playedTrackIds: Set<String>,
        streamBadge: String,
        shuffleEnabled: Boolean,
    ): String {
        val windowed = windowQueueForPersistence(queue, queueIndex)
        val activeTrack = windowed.queue.getOrNull(windowed.index)
        val activeDurationMs = (activeTrack?.durationSecs?.toLong() ?: 0L) * 1_000L
        val sanitizedPositionMs = sanitizeResumePositionMs(positionMs, activeDurationMs)

        val root = JSONObject()
        root.put("version", SCHEMA_VERSION)
        root.put("queueIndex", windowed.index)
        root.put("positionMs", sanitizedPositionMs)
        root.put("shuffleEnabled", shuffleEnabled)
        if (!activeQueuePlaylistId.isNullOrBlank()) {
            root.put("activeQueuePlaylistId", activeQueuePlaylistId)
        }
        if (streamBadge.isNotBlank()) {
            root.put("streamBadge", streamBadge)
        }

        val queueArray = JSONArray()
        for (track in windowed.queue) {
            queueArray.put(trackToJson(track))
        }
        root.put("queue", queueArray)

        if (shuffleEnabled && originalQueue.isNotEmpty() && originalQueue != windowed.queue) {
            val anchorIdx = activeTrack?.id?.let { id ->
                originalQueue.indexOfFirst { it.id == id }
            }?.takeIf { it >= 0 } ?: queueIndex.coerceIn(0, originalQueue.lastIndex)
            val windowedOriginal = windowQueueForPersistence(originalQueue, anchorIdx).queue
            if (windowedOriginal != windowed.queue) {
                val origArray = JSONArray()
                for (track in windowedOriginal) {
                    origArray.put(trackToJson(track))
                }
                root.put("originalQueue", origArray)
            }
        }

        if (playedTrackIds.isNotEmpty()) {
            val validIds = windowed.queue.mapTo(HashSet(windowed.queue.size)) { it.id }
            val filteredPlayed = playedTrackIds
                .filter { it in validIds }
                .takeLast(MAX_PERSISTED_PLAYED_IDS)
            if (filteredPlayed.isNotEmpty()) {
                val playedArray = JSONArray()
                for (id in filteredPlayed) {
                    playedArray.put(id)
                }
                root.put("playedTrackIds", playedArray)
            }
        }

        return root.toString()
    }

    fun decodeFromJson(raw: String, personalOnly: Boolean = false): RestoredPlaybackSession? {
        if (raw.isBlank()) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("version", 0) != SCHEMA_VERSION) return null

        val queueArray = root.optJSONArray("queue") ?: return null
        if (queueArray.length() == 0) return null

        val rawIndex = root.optInt("queueIndex", 0)
        var targetActiveTrackId: String? = null
        val decodedQueue = ArrayList<AndroidTrack>(queueArray.length())
        for (i in 0 until queueArray.length()) {
            val track = jsonToTrack(queueArray.optJSONObject(i)) ?: continue
            if (i == rawIndex) {
                targetActiveTrackId = track.id
            }
            if (!personalOnly || isPersonalTrackId(track.id)) {
                decodedQueue.add(track)
            }
        }
        if (decodedQueue.isEmpty()) return null

        val resolvedIndex = if (targetActiveTrackId != null) {
            val matchIndex = decodedQueue.indexOfFirst { it.id == targetActiveTrackId }
            if (matchIndex >= 0) matchIndex else 0
        } else {
            rawIndex.coerceIn(0, decodedQueue.lastIndex)
        }
        val activeTrackSurvived = targetActiveTrackId != null &&
            decodedQueue[resolvedIndex].id == targetActiveTrackId

        val shuffleEnabled = root.optBoolean("shuffleEnabled", false)
        val origArray = root.optJSONArray("originalQueue")
        val decodedOriginal = ArrayList<AndroidTrack>(origArray?.length() ?: 0)
        if (origArray != null) {
            for (i in 0 until origArray.length()) {
                val track = jsonToTrack(origArray.optJSONObject(i)) ?: continue
                if (!personalOnly || isPersonalTrackId(track.id)) {
                    decodedOriginal.add(track)
                }
            }
        }
        val effectiveOriginal = if (decodedOriginal.isNotEmpty()) decodedOriginal else decodedQueue

        val rawPositionMs = if (activeTrackSurvived) {
            root.optLong("positionMs", 0L).coerceAtLeast(0L)
        } else {
            0L
        }
        val activeDurationMs = (decodedQueue[resolvedIndex].durationSecs?.toLong() ?: 0L) * 1_000L
        val sanitizedPositionMs = sanitizeResumePositionMs(rawPositionMs, activeDurationMs)

        val playlistId = root.optString("activeQueuePlaylistId", "").takeIf { it.isNotBlank() }
        val badge = if (activeTrackSurvived) root.optString("streamBadge", "") else ""

        val playedSet = LinkedHashSet<String>()
        val playedArray = root.optJSONArray("playedTrackIds")
        if (playedArray != null) {
            val validIds = decodedQueue.mapTo(HashSet(decodedQueue.size)) { it.id }
            for (i in 0 until playedArray.length()) {
                val id = playedArray.optString(i, "")
                if (id.isNotBlank() && id in validIds) {
                    playedSet.add(id)
                }
            }
        }

        return RestoredPlaybackSession(
            queue = decodedQueue,
            originalQueue = effectiveOriginal,
            queueIndex = resolvedIndex,
            positionMs = sanitizedPositionMs,
            activeQueuePlaylistId = playlistId,
            playedTrackIds = playedSet,
            streamBadge = badge,
            shuffleEnabled = shuffleEnabled,
        )
    }

    fun save(
        file: File,
        queue: List<AndroidTrack>,
        originalQueue: List<AndroidTrack>,
        queueIndex: Int,
        positionMs: Long,
        activeQueuePlaylistId: String?,
        playedTrackIds: Set<String>,
        streamBadge: String,
        shuffleEnabled: Boolean,
    ) {
        if (queue.isEmpty()) {
            clear(file)
            return
        }
        val encoded = encodeToJson(
            queue = queue,
            originalQueue = originalQueue,
            queueIndex = queueIndex,
            positionMs = positionMs,
            activeQueuePlaylistId = activeQueuePlaylistId,
            playedTrackIds = playedTrackIds,
            streamBadge = streamBadge,
            shuffleEnabled = shuffleEnabled,
        )
        synchronized(ioLock) {
            writeAtomic(file, encoded)
        }
    }

    fun load(file: File, personalOnly: Boolean = false): RestoredPlaybackSession? {
        val raw = synchronized(ioLock) {
            if (!file.isFile) return null
            runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        }
        return decodeFromJson(raw, personalOnly = personalOnly)
    }

    fun updateSavedPosition(file: File, activeTrackId: String, positionMs: Long) {
        if (activeTrackId.isBlank()) return
        synchronized(ioLock) {
            if (!file.isFile) return
            val raw = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
            if (root.optInt("version", 0) != SCHEMA_VERSION) return
            val queueArray = root.optJSONArray("queue") ?: return
            val idx = root.optInt("queueIndex", -1)
            if (idx !in 0 until queueArray.length()) return
            val activeObj = queueArray.optJSONObject(idx) ?: return
            val decodedActive = jsonToTrack(activeObj) ?: return
            if (decodedActive.id != activeTrackId) return
            val durationMs = (decodedActive.durationSecs?.toLong() ?: 0L) * 1_000L
            root.put("positionMs", sanitizeResumePositionMs(positionMs, durationMs))
            writeAtomic(file, root.toString())
        }
    }

    fun clear(file: File) {
        synchronized(ioLock) {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            dev.sonata.android.data.runCatchingUnit { tmp.delete() }
            dev.sonata.android.data.runCatchingUnit { file.delete() }
        }
    }

    private fun writeAtomic(file: File, content: String) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent, "${file.name}.tmp")
        runCatching {
            tmp.writeText(content, StandardCharsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, StandardCharsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            dev.sonata.android.data.runCatchingUnit { tmp.delete() }
        }
    }
}
