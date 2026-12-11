package dev.sonata.android.widget

import dev.sonata.android.data.WidgetTheme
import java.util.Locale
import kotlin.math.ceil

/**
 * Per-widget color polarity override.
 */
enum class WidgetAppearanceMode {
    SYSTEM,
    LIGHT,
    DARK,
}

/**
 * Responsive layout class chosen from widget host dimensions.
 */
enum class WidgetSizeClass {
    COMPACT,
    STANDARD,
}

/**
 * Directly selectable visual compositions. Each style is a separate launcher picker entry.
 */
enum class WidgetStyle {
    APPLE_CONTROL,
    PORTRAIT_COVER,
    STACKED_AMBER,
}

/**
 * Per-instance configuration stored for each pinned widget ID.
 */
data class WidgetInstanceConfig(
    val theme: WidgetTheme,
    val style: WidgetStyle = WidgetStyle.APPLE_CONTROL,
    val appearanceMode: WidgetAppearanceMode = WidgetAppearanceMode.SYSTEM,
    val artworkTintEnabled: Boolean = true,
)

/**
 * Immutable playback snapshot displayed across all active Sonata widgets.
 */
data class WidgetPlaybackSnapshot(
    val trackId: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artworkUrl: String? = null,
    val isPlaying: Boolean = false,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
    val lyricLine: String = "",
    val previousLyric: String = "",
    val nextLyric: String = "",
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val sampledAtElapsedMs: Long = 0L,
    val speed: Float = 1f,
    val isLiked: Boolean = false,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = 0,
) {
    internal fun atTime(nowElapsedMs: Long): WidgetPlaybackSnapshot {
        if (!isPlaying || sampledAtElapsedMs <= 0L || nowElapsedMs < sampledAtElapsedMs) return this
        val elapsed = nowElapsedMs - sampledAtElapsedMs
        val position = positionMs + (elapsed * speed).toLong()
        return copy(positionMs = if (durationMs > 0) position.coerceAtMost(durationMs) else position)
    }

    /**
     * Keep the last projected position through a clock correction. If the player is slightly behind,
     * hold the widget clock while the player catches up instead of jumping backward. Larger backward
     * jumps (> 2s) pass straight through so real seeks reset immediately.
     */
    internal fun reconcileClock(previous: WidgetPlaybackSnapshot, reset: Boolean): WidgetPlaybackSnapshot {
        if (reset || trackId != previous.trackId || sampledAtElapsedMs <= 0L ||
            previous.sampledAtElapsedMs <= 0L) return this

        val projected = previous.atTime(sampledAtElapsedMs).positionMs
        val floor = if (durationMs > 0) projected.coerceAtMost(durationMs) else projected
        if (positionMs >= floor || floor - positionMs > MAX_CLOCK_HOLD_MS) return this

        val holdMs = if (isPlaying && speed.isFinite() && speed > 0f) {
            ceil((floor - positionMs).toDouble() / speed).toLong()
        } else 0L
        return copy(positionMs = floor, sampledAtElapsedMs = sampledAtElapsedMs + holdMs)
    }

    private companion object {
        const val MAX_CLOCK_HOLD_MS = 2_000L
    }

    val isEmpty: Boolean
        get() = trackId.isBlank() && title.isBlank()
}

internal fun resolveWidgetSizeClass(minWidthDp: Int, minHeightDp: Int): WidgetSizeClass {
    if (minHeightDp in 1..109) {
        return WidgetSizeClass.COMPACT
    }
    return WidgetSizeClass.STANDARD
}

internal fun resolveWidgetIsDark(
    mode: WidgetAppearanceMode,
    systemDark: Boolean,
): Boolean = when (mode) {
    WidgetAppearanceMode.SYSTEM -> systemDark
    WidgetAppearanceMode.LIGHT -> false
    WidgetAppearanceMode.DARK -> true
}

internal fun parseWidgetTheme(raw: String?, fallback: WidgetTheme): WidgetTheme {
    val clean = raw?.trim()?.uppercase(Locale.ROOT) ?: return fallback
    return WidgetTheme.entries.firstOrNull { it.name == clean } ?: fallback
}

internal fun parseWidgetStyle(raw: String?, fallback: WidgetStyle): WidgetStyle {
    val clean = raw?.trim()?.uppercase(Locale.ROOT) ?: return fallback
    return WidgetStyle.entries.firstOrNull { it.name == clean } ?: fallback
}

internal fun parseWidgetAppearanceMode(
    raw: String?,
    fallback: WidgetAppearanceMode = WidgetAppearanceMode.SYSTEM,
): WidgetAppearanceMode {
    val clean = raw?.trim()?.uppercase(Locale.ROOT) ?: return fallback
    return WidgetAppearanceMode.entries.firstOrNull { it.name == clean } ?: fallback
}
