package dev.sonata.android.playback

import kotlin.math.cos
import kotlin.math.sin

/**
 * Typed reasons why crossfade is bypassed for an upcoming track transition.
 */
enum class CrossfadeBypassReason {
    DISABLED,
    VIDEO_MODE,
    EXCLUSIVE_MODE,
    REPEAT_ONE,
    CONSECUTIVE_SAME_ALBUM,
    TRACK_TOO_SHORT,
    NO_NEXT_TRACK,
}

/**
 * Pure policy evaluation outcome determining whether an overlap crossfade should run
 * (and for how long) or be bypassed cleanly.
 */
sealed class CrossfadeDecision {
    data class Apply(val durationMs: Long) : CrossfadeDecision()
    data class Bypass(val reason: CrossfadeBypassReason) : CrossfadeDecision()
}

/**
 * Pure JVM-testable crossfade eligibility, album-continuity detection, and equal-power
 * overlap math shared by [dev.sonata.android.SonataViewModel] and [dev.sonata.android.PlaybackService].
 */
object CrossfadePolicy {
    const val MIN_CROSSFADE_TRACK_MS: Long = 4_000L
    const val MIN_OVERLAP_DURATION_MS: Long = 500L
    const val MAX_TRACK_OVERLAP_FRACTION: Double = 0.4
    const val MAX_CROSSFADE_SECONDS: Int = 12

    fun isConsecutiveSameAlbum(
        currentTrackId: String?,
        currentAlbum: String?,
        currentAlbumId: String?,
        nextTrackId: String?,
        nextAlbum: String?,
        nextAlbumId: String?,
        currentIndex: Int,
        nextIndex: Int,
        shuffleEnabled: Boolean,
    ): Boolean {
        if (shuffleEnabled) return false
        if (currentIndex < 0 || nextIndex != currentIndex + 1) return false
        if (currentTrackId.isNullOrBlank() || nextTrackId.isNullOrBlank()) return false
        if (currentTrackId == nextTrackId) return false

        val cleanCurrentAlbumId = currentAlbumId?.trim().orEmpty()
        val cleanNextAlbumId = nextAlbumId?.trim().orEmpty()
        if (cleanCurrentAlbumId.isNotEmpty() && cleanCurrentAlbumId == cleanNextAlbumId) {
            return true
        }

        val cleanCurrentAlbum = currentAlbum?.trim().orEmpty()
        val cleanNextAlbum = nextAlbum?.trim().orEmpty()
        return cleanCurrentAlbum.isNotEmpty() && cleanCurrentAlbum.equals(cleanNextAlbum, ignoreCase = true)
    }

    fun evaluateCrossfadePolicy(
        configuredEnabled: Boolean,
        configuredSeconds: Int,
        videoModeActive: Boolean,
        exclusiveModeActive: Boolean,
        repeatModeOne: Boolean,
        shuffleEnabled: Boolean,
        currentIndex: Int,
        nextIndex: Int,
        currentTrackId: String?,
        currentAlbum: String?,
        currentAlbumId: String?,
        nextTrackId: String?,
        nextAlbum: String?,
        nextAlbumId: String?,
        durationMs: Long,
    ): CrossfadeDecision {
        val clampedSecs = configuredSeconds.coerceIn(0, MAX_CROSSFADE_SECONDS)
        if (!configuredEnabled || clampedSecs <= 0) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.DISABLED)
        }
        if (videoModeActive) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.VIDEO_MODE)
        }
        if (exclusiveModeActive) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.EXCLUSIVE_MODE)
        }
        if (repeatModeOne) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.REPEAT_ONE)
        }
        if (nextTrackId.isNullOrBlank() || nextIndex < 0) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.NO_NEXT_TRACK)
        }
        if (isConsecutiveSameAlbum(
                currentTrackId = currentTrackId,
                currentAlbum = currentAlbum,
                currentAlbumId = currentAlbumId,
                nextTrackId = nextTrackId,
                nextAlbum = nextAlbum,
                nextAlbumId = nextAlbumId,
                currentIndex = currentIndex,
                nextIndex = nextIndex,
                shuffleEnabled = shuffleEnabled,
            )
        ) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.CONSECUTIVE_SAME_ALBUM)
        }
        if (durationMs < MIN_CROSSFADE_TRACK_MS) {
            return CrossfadeDecision.Bypass(CrossfadeBypassReason.TRACK_TOO_SHORT)
        }
        val effectiveMs = (clampedSecs * 1_000L)
            .coerceAtMost((durationMs * MAX_TRACK_OVERLAP_FRACTION).toLong())
            .coerceAtLeast(MIN_OVERLAP_DURATION_MS)
        return CrossfadeDecision.Apply(durationMs = effectiveMs)
    }

    fun computeEqualPowerPair(elapsedMs: Long, durationMs: Long): Pair<Float, Float> {
        if (durationMs <= 0L) {
            return 0f to 1f
        }
        val progress = (elapsedMs.coerceAtLeast(0L).toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0)
        val angle = progress * (Math.PI / 2.0)
        val outGain = cos(angle).toFloat().coerceIn(0f, 1f)
        val inGain = sin(angle).toFloat().coerceIn(0f, 1f)
        return outGain to inGain
    }
}

fun isConsecutiveSameAlbum(
    currentTrackId: String?,
    currentAlbum: String?,
    currentAlbumId: String?,
    nextTrackId: String?,
    nextAlbum: String?,
    nextAlbumId: String?,
    currentIndex: Int,
    nextIndex: Int,
    shuffleEnabled: Boolean,
): Boolean = CrossfadePolicy.isConsecutiveSameAlbum(
    currentTrackId = currentTrackId,
    currentAlbum = currentAlbum,
    currentAlbumId = currentAlbumId,
    nextTrackId = nextTrackId,
    nextAlbum = nextAlbum,
    nextAlbumId = nextAlbumId,
    currentIndex = currentIndex,
    nextIndex = nextIndex,
    shuffleEnabled = shuffleEnabled,
)

fun evaluateCrossfadePolicy(
    configuredEnabled: Boolean,
    configuredSeconds: Int,
    videoModeActive: Boolean,
    exclusiveModeActive: Boolean,
    repeatModeOne: Boolean,
    shuffleEnabled: Boolean,
    currentIndex: Int,
    nextIndex: Int,
    currentTrackId: String?,
    currentAlbum: String?,
    currentAlbumId: String?,
    nextTrackId: String?,
    nextAlbum: String?,
    nextAlbumId: String?,
    durationMs: Long,
): CrossfadeDecision = CrossfadePolicy.evaluateCrossfadePolicy(
    configuredEnabled = configuredEnabled,
    configuredSeconds = configuredSeconds,
    videoModeActive = videoModeActive,
    exclusiveModeActive = exclusiveModeActive,
    repeatModeOne = repeatModeOne,
    shuffleEnabled = shuffleEnabled,
    currentIndex = currentIndex,
    nextIndex = nextIndex,
    currentTrackId = currentTrackId,
    currentAlbum = currentAlbum,
    currentAlbumId = currentAlbumId,
    nextTrackId = nextTrackId,
    nextAlbum = nextAlbum,
    nextAlbumId = nextAlbumId,
    durationMs = durationMs,
)

fun computeEqualPowerPair(elapsedMs: Long, durationMs: Long): Pair<Float, Float> =
    CrossfadePolicy.computeEqualPowerPair(elapsedMs = elapsedMs, durationMs = durationMs)
