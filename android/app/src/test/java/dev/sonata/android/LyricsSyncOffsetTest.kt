package dev.sonata.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.ui.lyrics.effectiveLyricsPositionMs
import dev.sonata.android.ui.lyrics.instrumentalDotAlphas
import dev.sonata.android.ui.lyrics.lyricSeekTargetMs
import dev.sonata.android.ui.lyrics.nextLyricsControlsVisibility
import dev.sonata.android.ui.player.MAX_TRACK_LYRIC_OFFSET_MS
import dev.sonata.android.ui.player.MIN_TRACK_LYRIC_OFFSET_MS
import dev.sonata.android.ui.player.TRACK_LYRIC_OFFSET_STEP_MS
import dev.sonata.android.ui.player.formatLyricOffsetLabel
import dev.sonata.android.ui.player.stepTrackLyricOffsetMs
import dev.sonata.android.ui.player.trackLyricOffsetStorageKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsSyncOffsetTest {

    private class InMemorySharedPreferences(
        initial: Map<String, Any?> = emptyMap(),
    ) : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = values?.toSet()
                }
            }

            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) {
                    removals.remove(key)
                    pending[key] = value
                }
            }

            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    pending.remove(key)
                    removals.add(key)
                }
            }

            override fun clear(): SharedPreferences.Editor = apply {
                pending.clear()
                removals.clear()
                clearAll = true
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private class FakePreferencesContext(
        private val prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun hundredMsSteppingAndFormattingNeverRoundSubSecondOffsetsToZero() {
        assertEquals(100L, TRACK_LYRIC_OFFSET_STEP_MS)
        assertEquals(-5_000L, MIN_TRACK_LYRIC_OFFSET_MS)
        assertEquals(5_000L, MAX_TRACK_LYRIC_OFFSET_MS)

        var offset = 0L
        assertEquals("0.0s", formatLyricOffsetLabel(offset))

        offset = stepTrackLyricOffsetMs(offset, TRACK_LYRIC_OFFSET_STEP_MS)
        assertEquals(100L, offset)
        assertEquals("+0.1s", formatLyricOffsetLabel(offset))

        offset = stepTrackLyricOffsetMs(offset, TRACK_LYRIC_OFFSET_STEP_MS)
        assertEquals(200L, offset)
        assertEquals("+0.2s", formatLyricOffsetLabel(offset))

        offset = stepTrackLyricOffsetMs(0L, -TRACK_LYRIC_OFFSET_STEP_MS)
        assertEquals(-100L, offset)
        assertEquals("-0.1s", formatLyricOffsetLabel(offset))

        // Legacy non-100ms values retain hundredths precision rather than rounding.
        assertEquals("+0.25s", formatLyricOffsetLabel(250L))
        assertEquals("-0.05s", formatLyricOffsetLabel(-50L))
    }

    @Test
    fun steppingClampsCleanlyToFiveSecondBounds() {
        assertEquals(5_000L, stepTrackLyricOffsetMs(5_000L, TRACK_LYRIC_OFFSET_STEP_MS))
        assertEquals(5_000L, stepTrackLyricOffsetMs(4_950L, TRACK_LYRIC_OFFSET_STEP_MS))
        assertEquals(-5_000L, stepTrackLyricOffsetMs(-5_000L, -TRACK_LYRIC_OFFSET_STEP_MS))
        assertEquals(-5_000L, stepTrackLyricOffsetMs(-4_950L, -TRACK_LYRIC_OFFSET_STEP_MS))
        assertEquals("+5.0s", formatLyricOffsetLabel(MAX_TRACK_LYRIC_OFFSET_MS))
        assertEquals("-5.0s", formatLyricOffsetLabel(MIN_TRACK_LYRIC_OFFSET_MS))
    }

    @Test
    fun perTrackOffsetsPersistAcrossRestartsAndBackupWithIndependentVideoKeys() {
        val store = InMemorySharedPreferences()
        val prefs = SonataPreferences(FakePreferencesContext(store))

        val audioKey = trackLyricOffsetStorageKey("test-track-1", videoMode = false)
        val videoKey = trackLyricOffsetStorageKey("test-track-1", videoMode = true)
        assertEquals("test-track-1", audioKey)
        assertEquals("test-track-1:video", videoKey)

        prefs.setTrackLyricOffsetMs(audioKey, 300L)
        prefs.setTrackLyricOffsetMs(videoKey, -400L)

        // Simulate app restart against the same SharedPreferences backing store.
        val restarted = SonataPreferences(FakePreferencesContext(store))
        assertEquals(300L, restarted.getTrackLyricOffsetMs(audioKey))
        assertEquals(-400L, restarted.getTrackLyricOffsetMs(videoKey))

        // Backup export & restore into a fresh store remains secret-free and preserves both keys.
        val backupJson = restarted.exportBackupJson()
        val lowered = backupJson.lowercase()
        assertFalse(lowered.contains("cookie"))
        assertFalse(lowered.contains("token"))
        assertFalse(lowered.contains("secret"))

        val restored = SonataPreferences(FakePreferencesContext())
        assertTrue(restored.importBackupJson(backupJson))
        assertEquals(300L, restored.getTrackLyricOffsetMs(audioKey))
        assertEquals(-400L, restored.getTrackLyricOffsetMs(videoKey))

        // Resetting audio offset to 0L removes only the audio key, leaving the video key intact.
        restored.setTrackLyricOffsetMs(audioKey, 0L)
        assertEquals(0L, restored.getTrackLyricOffsetMs(audioKey))
        assertEquals(-400L, restored.getTrackLyricOffsetMs(videoKey))
    }

    @Test
    fun offsetSignMathMatchesEffectiveClockAndSeekTarget() {
        // Positive +100ms offset delays lyrics by 100ms: effective = pos - offset, seek = line + offset.
        assertEquals(9_900L, effectiveLyricsPositionMs(positionMs = 10_000L, offsetMs = 100L))
        assertEquals(10_100L, lyricSeekTargetMs(lineStartMs = 10_000L, offsetMs = 100L))

        // Negative -200ms offset advances lyrics by 200ms.
        assertEquals(10_200L, effectiveLyricsPositionMs(positionMs = 10_000L, offsetMs = -200L))
        assertEquals(9_800L, lyricSeekTargetMs(lineStartMs = 10_000L, offsetMs = -200L))

        // Both helpers clamp at 0ms rather than going negative.
        assertEquals(0L, effectiveLyricsPositionMs(positionMs = 50L, offsetMs = 300L))
        assertEquals(0L, lyricSeekTargetMs(lineStartMs = 100L, offsetMs = -500L))
    }

    @Test
    fun instrumentalDotAlphasProgressSequentiallyAcrossGap() {
        assertEquals(Triple(0f, 0f, 0f), instrumentalDotAlphas(posMs = 900L, gapStartMs = 1_000L, gapEndMs = 7_000L))
        assertEquals(Triple(0f, 0f, 0f), instrumentalDotAlphas(posMs = 7_000L, gapStartMs = 1_000L, gapEndMs = 7_000L))
        assertEquals(Triple(0f, 0f, 0f), instrumentalDotAlphas(posMs = 2_000L, gapStartMs = 5_000L, gapEndMs = 5_000L))

        val early = instrumentalDotAlphas(posMs = 2_200L, gapStartMs = 1_000L, gapEndMs = 7_000L)
        assertTrue(early.first > 0f)
        assertEquals(0f, early.third)

        val late = instrumentalDotAlphas(posMs = 5_800L, gapStartMs = 1_000L, gapEndMs = 7_000L)
        assertEquals(1f, late.first)
        assertEquals(1f, late.second)
        assertTrue(late.third > 0f)
    }

    @Test
    fun lyricsScrollDirectionControlsVisibilityWithThresholdAndJitterGuard() {
        val threshold = 24f

        // Sub-pixel jitter (< 0.5f) leaves accumulated delta untouched and emits null.
        assertEquals(Pair(-10f, null), nextLyricsControlsVisibility(-10f, -0.3f, threshold))
        assertEquals(Pair(10f, null), nextLyricsControlsVisibility(10f, 0.4f, threshold))

        // Scrolling down (negative available.y) below threshold accumulates without toggling yet.
        val step1 = nextLyricsControlsVisibility(0f, -15f, threshold)
        assertEquals(-15f, step1.first, 0.001f)
        assertEquals(null, step1.second)

        // Crossing -threshold hides controls and resets accumulator to 0f.
        val step2 = nextLyricsControlsVisibility(step1.first, -12f, threshold)
        assertEquals(0f, step2.first, 0.001f)
        assertEquals(false, step2.second)

        // Scrolling up (positive available.y) past +threshold shows controls and resets accumulator.
        val up1 = nextLyricsControlsVisibility(0f, 14f, threshold)
        assertEquals(14f, up1.first, 0.001f)
        assertEquals(null, up1.second)
        val up2 = nextLyricsControlsVisibility(up1.first, 12f, threshold)
        assertEquals(0f, up2.first, 0.001f)
        assertEquals(true, up2.second)

        // Reversing direction resets prior accumulation before adding new delta.
        val reversed = nextLyricsControlsVisibility(-18f, 10f, threshold)
        assertEquals(10f, reversed.first, 0.001f)
        assertEquals(null, reversed.second)
    }
}
