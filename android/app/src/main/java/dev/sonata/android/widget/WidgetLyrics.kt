package dev.sonata.android.widget

import dev.sonata.android.ui.LYRIC_SYNC_LEAD_MS
import uniffi.sonata_android.AndroidLyricLine
import kotlin.math.ceil

/** Line timestamps tied to a single track and to the player's media clock. */
internal data class WidgetLyrics(val trackId: String, val cues: List<WidgetLyricCue>) {
    fun frame(positionMs: Long): WidgetLyricFrame {
        val index = cues.indexOfLast { it.startMs <= positionMs }
        return WidgetLyricFrame(
            previous = cues.getOrNull(index - 1)?.text.orEmpty(),
            current = cues.getOrNull(index)?.text.orEmpty(),
            next = cues.getOrNull(index + 1)?.text.orEmpty(),
        )
    }

    fun delayUntilNextLine(positionMs: Long, speed: Float): Long? {
        if (!speed.isFinite() || speed <= 0f) return null
        val next = cues.firstOrNull { it.startMs > positionMs } ?: return null
        return ceil((next.startMs - positionMs).toDouble() / speed).toLong()
    }

    companion object {
        fun from(trackId: String, lines: List<AndroidLyricLine>, offsetMs: Long): WidgetLyrics {
            val visible = lines.filter { it.text.isNotBlank() }
            val valid = visible.all { it.timeSecs.isFinite() && it.timeSecs >= 0.0 }
            val timed = valid && (visible.any { it.timeSecs > 0.0 } || visible.any { it.words.isNotEmpty() })
            val starts = visible.map { (it.timeSecs * 1_000.0).toLong() }
            val cues = if (timed && (starts.size <= 1 || starts.distinct().size > 1)) {
                visible.zip(starts).map { (line, start) ->
                    WidgetLyricCue((start + offsetMs - LYRIC_SYNC_LEAD_MS).coerceAtLeast(0L), line.text.trim())
                }.sortedBy(WidgetLyricCue::startMs)
            } else {
                visible.firstOrNull()?.let { listOf(WidgetLyricCue(0, it.text.trim())) }.orEmpty()
            }
            return WidgetLyrics(trackId, cues)
        }
    }
}

internal data class WidgetLyricCue(val startMs: Long, val text: String)

internal data class WidgetLyricFrame(val previous: String, val current: String, val next: String)
