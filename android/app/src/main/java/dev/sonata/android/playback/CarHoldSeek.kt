package dev.sonata.android.playback

import android.view.KeyEvent

/**
 * Turns held steering-wheel / Bluetooth AVRCP / Android Auto next & previous presses into
 * seek steps instead of repeatedly skipping tracks.
 *
 * Handles:
 * - Android key repeat counts (`repeatCount > 0`)
 * - Bluetooth AVRCP repeated `ACTION_DOWN` while still down (`STILL_DOWN_MS = 1000 ms`)
 * - Rapid repeat presses or Android Auto repeated commands within `WINDOW_MS = 400 ms`
 */
class CarHoldSeek {

    data class Press(
        val hold: Boolean,
        val seekMs: Long?,
        val gapMs: Long?,
        val why: String,
    )

    private class KeySource {
        var code: Int = 0
        var at: Long = NEVER
        var down: Boolean = false
        var sendsUps: Boolean = false
    }

    private val keySources = HashMap<String, KeySource>()
    private var commandFrom: String? = null
    private var commandDirection: Int = 0
    private var commandAt: Long = NEVER

    fun key(
        from: String,
        keyCode: Int,
        down: Boolean,
        repeatCount: Int,
        nowMs: Long,
        on: Boolean,
        stepSeconds: Int,
    ): Press? {
        val source = keySources.getOrPut(from) { KeySource() }
        val direction = direction(keyCode)
        if (direction == 0) {
            source.code = 0
            source.at = NEVER
            source.down = false
            return null
        }
        if (!down) {
            source.sendsUps = true
            if (keyCode == source.code) source.down = false
            return null
        }
        val same = keyCode == source.code && source.at != NEVER
        val gap = if (same) nowMs - source.at else null
        val stillDown = same && source.down && source.sendsUps && gap != null && gap in 0..STILL_DOWN_MS
        val again = same && isCarHold(source.at, nowMs)
        source.code = keyCode
        source.at = nowMs
        source.down = true
        val repeated = holdSeekDelta(keyCode, repeatCount, on, stepSeconds)
        val why = when {
            repeatCount > 0 -> "repeat $repeatCount"
            stillDown -> "pressed again while still down"
            again -> "pressed again within $WINDOW_MS ms"
            else -> "single press"
        }
        val hold = repeatCount > 0 || stillDown || again
        val seek = when {
            !on || !hold -> null
            repeated != null -> repeated
            else -> direction * stepMs(stepSeconds)
        }
        return Press(hold, seek, gap, why)
    }

    fun command(
        from: String,
        forward: Boolean,
        nowMs: Long,
        on: Boolean,
        stepSeconds: Int,
    ): Press {
        val direction = if (forward) 1 else -1
        val same = from == commandFrom && direction == commandDirection && commandAt != NEVER
        val gap = if (same) nowMs - commandAt else null
        val hold = same && isCarHold(commandAt, nowMs)
        commandFrom = from
        commandDirection = direction
        commandAt = nowMs
        val why = if (hold) "again within $WINDOW_MS ms" else "single press"
        return Press(
            hold = hold,
            seekMs = if (on && hold) direction * stepMs(stepSeconds) else null,
            gapMs = gap,
            why = why,
        )
    }

    companion object {
        const val WINDOW_MS = 400L
        const val STILL_DOWN_MS = 1_000L
        const val DEFAULT_STEP_SECONDS = 10
        private const val NEVER = Long.MIN_VALUE

        fun isCarHold(lastAtMs: Long, nowMs: Long): Boolean =
            lastAtMs != NEVER && nowMs >= lastAtMs && nowMs - lastAtMs <= WINDOW_MS

        fun direction(keyCode: Int): Int = when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
            -> 1
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
            -> -1
            else -> 0
        }

        fun stepMs(stepSeconds: Int): Long =
            (if (stepSeconds > 0) stepSeconds else DEFAULT_STEP_SECONDS) * 1000L

        fun holdSeekDelta(keyCode: Int, repeatCount: Int, on: Boolean, stepSeconds: Int): Long? {
            val dir = direction(keyCode)
            if (!on || repeatCount <= 0 || dir == 0) return null
            return dir * stepMs(stepSeconds)
        }

        fun target(positionMs: Long, deltaMs: Long, durationMs: Long): Long {
            if (durationMs <= 0L && deltaMs > 0L) return positionMs.coerceAtLeast(0L)
            val end = if (durationMs > 0L) (durationMs - 1_000L).coerceAtLeast(0L) else Long.MAX_VALUE
            val landed = (positionMs + deltaMs).coerceIn(0L, end)
            return if (deltaMs > 0L && landed < positionMs) positionMs else landed
        }

        fun lengthMs(playerMs: Long, fallbackMs: Long): Long = when {
            playerMs > 0L -> playerMs
            fallbackMs > 0L -> fallbackMs
            else -> 0L
        }
    }
}
