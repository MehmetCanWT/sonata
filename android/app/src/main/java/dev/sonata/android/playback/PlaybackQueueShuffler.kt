package dev.sonata.android.playback

import androidx.media3.common.Player
import uniffi.sonata_android.AndroidTrack
import kotlin.random.Random

/**
 * Snapshot produced by [PlaybackQueueShuffler] queue mutations.
 */
data class ShuffledQueueState(
    val queue: List<AndroidTrack>,
    val originalQueue: List<AndroidTrack>,
    val queueIndex: Int,
    val shuffleEnabled: Boolean,
)

/**
 * Pure, deterministic single-shuffle and LIFO play-next queue shuffler.
 *
 * Shuffling happens ONCE when shuffle is enabled or a shuffled collection is started;
 * subsequent [nextIndex] and [prevIndex] transitions are strictly linear (`+1` / `-1`)
 * so pressing Previous always returns to the exact track that just played.
 */
object PlaybackQueueShuffler {

    fun fisherYatesShuffle(
        items: List<AndroidTrack>,
        random: Random = Random.Default,
    ): List<AndroidTrack> {
        if (items.size <= 1) return items.toList()
        val out = items.toMutableList()
        for (i in out.lastIndex downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = out[i]
            out[i] = out[j]
            out[j] = tmp
        }
        return out
    }

    fun enableShuffle(
        queue: List<AndroidTrack>,
        queueIndex: Int,
        random: Random = Random.Default,
    ): ShuffledQueueState = enableShuffle(
        queue = queue,
        originalQueue = queue,
        queueIndex = queueIndex,
        random = random,
    )

    fun enableShuffle(
        queue: List<AndroidTrack>,
        originalQueue: List<AndroidTrack>,
        queueIndex: Int,
        random: Random = Random.Default,
    ): ShuffledQueueState {
        if (queue.isEmpty()) {
            return ShuffledQueueState(
                queue = emptyList(),
                originalQueue = emptyList(),
                queueIndex = -1,
                shuffleEnabled = true,
            )
        }
        val savedOriginal = originalQueue.ifEmpty { queue }.toList()
        return if (queueIndex in queue.indices) {
            val current = queue[queueIndex]
            val remaining = queue.filterIndexed { idx, _ -> idx != queueIndex }
            val shuffled = listOf(current) + fisherYatesShuffle(remaining, random)
            ShuffledQueueState(
                queue = shuffled,
                originalQueue = savedOriginal,
                queueIndex = 0,
                shuffleEnabled = true,
            )
        } else {
            val shuffled = fisherYatesShuffle(queue, random)
            ShuffledQueueState(
                queue = shuffled,
                originalQueue = savedOriginal,
                queueIndex = 0,
                shuffleEnabled = true,
            )
        }
    }

    fun shuffleForPlay(
        tracks: List<AndroidTrack>,
        startIndex: Int? = null,
        random: Random = Random.Default,
    ): ShuffledQueueState {
        if (tracks.isEmpty()) {
            return ShuffledQueueState(
                queue = emptyList(),
                originalQueue = emptyList(),
                queueIndex = -1,
                shuffleEnabled = true,
            )
        }
        val original = tracks.toList()
        val shuffled = if (startIndex != null && startIndex in tracks.indices) {
            val pinned = tracks[startIndex]
            val remaining = tracks.filterIndexed { idx, _ -> idx != startIndex }
            listOf(pinned) + fisherYatesShuffle(remaining, random)
        } else {
            fisherYatesShuffle(tracks, random)
        }
        return ShuffledQueueState(
            queue = shuffled,
            originalQueue = original,
            queueIndex = 0,
            shuffleEnabled = true,
        )
    }

    fun disableShuffle(
        currentQueue: List<AndroidTrack>,
        originalQueue: List<AndroidTrack>,
        queueIndex: Int,
    ): ShuffledQueueState {
        if (currentQueue.isEmpty() && originalQueue.isEmpty()) {
            return ShuffledQueueState(
                queue = emptyList(),
                originalQueue = emptyList(),
                queueIndex = -1,
                shuffleEnabled = false,
            )
        }
        if (originalQueue.isEmpty()) {
            val clamped = if (currentQueue.isEmpty()) -1 else queueIndex.coerceIn(0, currentQueue.lastIndex)
            val copy = currentQueue.toList()
            return ShuffledQueueState(
                queue = copy,
                originalQueue = copy,
                queueIndex = clamped,
                shuffleEnabled = false,
            )
        }
        val currentTrack = currentQueue.getOrNull(queueIndex)
        val originalIds = originalQueue.mapTo(HashSet(originalQueue.size)) { it.id }
        val extraAfterCurrent = if (queueIndex in currentQueue.indices && queueIndex + 1 < currentQueue.size) {
            currentQueue.subList(queueIndex + 1, currentQueue.size).filter { it.id !in originalIds }
        } else {
            emptyList()
        }

        val restored = originalQueue.toMutableList()
        if (currentTrack != null && restored.none { it.id == currentTrack.id }) {
            restored.add(0, currentTrack)
        }
        if (extraAfterCurrent.isNotEmpty()) {
            val anchorIdx = if (currentTrack != null) {
                restored.indexOfFirst { it.id == currentTrack.id }
            } else {
                -1
            }
            val insertAt = if (anchorIdx >= 0) (anchorIdx + 1).coerceIn(0, restored.size) else restored.size
            restored.addAll(insertAt, extraAfterCurrent)
        }
        val restoredIndex = if (currentTrack != null) {
            restored.indexOfFirst { it.id == currentTrack.id }.coerceAtLeast(0)
        } else {
            queueIndex.coerceIn(0, restored.lastIndex)
        }
        val finalQueue = restored.toList()
        return ShuffledQueueState(
            queue = finalQueue,
            originalQueue = finalQueue,
            queueIndex = restoredIndex,
            shuffleEnabled = false,
        )
    }

    fun nextIndex(
        queueSize: Int,
        queueIndex: Int,
        repeatMode: Int = Player.REPEAT_MODE_OFF,
        isAutoAdvance: Boolean = false,
    ): Int? {
        if (queueSize <= 0) return null
        return when {
            isAutoAdvance && repeatMode == Player.REPEAT_MODE_ONE ->
                if (queueIndex in 0 until queueSize) queueIndex else 0
            queueIndex + 1 in 0 until queueSize -> queueIndex + 1
            repeatMode == Player.REPEAT_MODE_ALL -> 0
            else -> null
        }
    }

    fun prevIndex(
        queueSize: Int,
        queueIndex: Int,
        repeatMode: Int = Player.REPEAT_MODE_OFF,
    ): Int? {
        if (queueSize <= 0) return null
        return when {
            queueIndex - 1 in 0 until queueSize -> queueIndex - 1
            repeatMode == Player.REPEAT_MODE_ALL -> queueSize - 1
            else -> null
        }
    }

    fun insertPlayNext(
        queue: List<AndroidTrack>,
        originalQueue: List<AndroidTrack> = queue,
        queueIndex: Int,
        track: AndroidTrack,
        shuffleEnabled: Boolean = false,
    ): ShuffledQueueState {
        if (queue.isEmpty()) {
            val single = listOf(track)
            return ShuffledQueueState(
                queue = single,
                originalQueue = single,
                queueIndex = 0,
                shuffleEnabled = shuffleEnabled,
            )
        }
        val effectiveIdx = if (queueIndex in queue.indices) queueIndex else 0
        val insertIndex = (effectiveIdx + 1).coerceIn(0, queue.size)
        val updatedQueue = queue.toMutableList().apply {
            add(insertIndex, track)
        }
        val currentTrack = queue.getOrNull(effectiveIdx)
        val baseOriginal = originalQueue.ifEmpty { queue }.toMutableList()
        val origAnchorIdx = if (currentTrack != null) {
            baseOriginal.indexOfFirst { it.id == currentTrack.id }
        } else {
            -1
        }
        val origInsertIdx = if (origAnchorIdx >= 0) {
            (origAnchorIdx + 1).coerceIn(0, baseOriginal.size)
        } else {
            insertIndex.coerceIn(0, baseOriginal.size)
        }
        baseOriginal.add(origInsertIdx, track)
        return ShuffledQueueState(
            queue = updatedQueue,
            originalQueue = baseOriginal,
            queueIndex = effectiveIdx,
            shuffleEnabled = shuffleEnabled,
        )
    }
}
