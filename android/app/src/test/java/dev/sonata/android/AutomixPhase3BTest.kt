package dev.sonata.android

import androidx.media3.common.MediaItem
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.ui.i18n.resolveSonataStrings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomixPhase3BTest {

    @Test
    fun raisedCosineTempoRatioMatchesEndpointsMidpointAndMonotonicGlide() {
        val start = 0.94f
        val end = 1.0f

        assertEquals(start, computeRaisedCosineTempoRatio(start, end, 0f), 1e-5f)
        assertEquals(end, computeRaisedCosineTempoRatio(start, end, 1f), 1e-5f)
        assertEquals((start + end) / 2f, computeRaisedCosineTempoRatio(start, end, 0.5f), 1e-5f)

        var prevUp = start
        for (step in 1..20) {
            val p = step / 20f
            val ratio = computeRaisedCosineTempoRatio(start, end, p)
            assertTrue("expected monotonic upward glide at p=$p", ratio >= prevUp - 1e-6f)
            prevUp = ratio
        }

        val highStart = 1.06f
        var prevDown = highStart
        for (step in 1..20) {
            val p = step / 20f
            val ratio = computeRaisedCosineTempoRatio(highStart, end, p)
            assertTrue("expected monotonic downward glide at p=$p", ratio <= prevDown + 1e-6f)
            prevDown = ratio
        }
    }

    @Test
    fun raisedCosineTempoRatioClampsExtremeAndNonFiniteInputs() {
        assertEquals(0.92f, computeRaisedCosineTempoRatio(0.75f, 1.0f, 0f), 1e-5f)
        assertEquals(1.08f, computeRaisedCosineTempoRatio(1.25f, 1.0f, 0f), 1e-5f)
        assertEquals(0.92f, computeRaisedCosineTempoRatio(0.95f, 0.80f, 1f), 1e-5f)
        assertEquals(1.08f, computeRaisedCosineTempoRatio(0.95f, 1.30f, 1f), 1e-5f)
        assertEquals(0.95f, computeRaisedCosineTempoRatio(0.95f, 1.0f, -0.5f), 1e-5f)
        assertEquals(1.0f, computeRaisedCosineTempoRatio(0.95f, 1.0f, 2.0f), 1e-5f)
        assertEquals(0.95f, computeRaisedCosineTempoRatio(0.95f, 1.0f, Float.NaN), 1e-5f)
        assertEquals(1.0f, computeRaisedCosineTempoRatio(Float.NaN, Float.POSITIVE_INFINITY, 0.5f), 1e-5f)
    }

    @Test
    fun mixingVisualStateDefaultsAndPreservesLoopMixMetadata() {
        val defaults = MixingVisualState()
        assertFalse(defaults.active)
        assertEquals("", defaults.kind)
        assertEquals("", defaults.outgoingTitle)
        assertEquals("", defaults.incomingTitle)
        assertEquals(0f, defaults.progress, 1e-6f)
        assertNull(defaults.outBpm)
        assertNull(defaults.inBpm)
        assertEquals(1f, defaults.tempoRatio, 1e-6f)
        assertNull(defaults.loopBars)

        val activeLoopMix = MixingVisualState(
            active = true,
            kind = AndroidAutomixEngine.KIND_LOOP_MIX,
            outgoingTitle = "Test Track One",
            incomingTitle = "Test Track Two",
            progress = 0.45f,
            outBpm = 122f,
            inBpm = 126f,
            tempoRatio = 0.985f,
            loopBars = 2,
        )
        assertTrue(activeLoopMix.active)
        assertEquals(AndroidAutomixEngine.KIND_LOOP_MIX, activeLoopMix.kind)
        assertEquals("Test Track One", activeLoopMix.outgoingTitle)
        assertEquals("Test Track Two", activeLoopMix.incomingTitle)
        assertEquals(0.45f, activeLoopMix.progress, 1e-6f)
        assertEquals(122f, activeLoopMix.outBpm)
        assertEquals(126f, activeLoopMix.inBpm)
        assertEquals(0.985f, activeLoopMix.tempoRatio, 1e-6f)
        assertEquals(2, activeLoopMix.loopBars)
    }

    @Test
    fun stageCrossfadeNextPreservesAndSanitizesLoopMixMetadata() {
        val mediaItem = MediaItem.Builder().setMediaId("test-track-2").build()
        try {
            PlaybackAudioBridge.stageCrossfadeNext(
                trackId = "test-track-2",
                mediaItem = mediaItem,
                bypassed = false,
                outCueMs = 164_000L,
                inCueMs = 4_000L,
                overlapMs = 8_000L,
                tempoRatio = 1.03f,
                beatAligned = true,
                kind = AndroidAutomixEngine.KIND_LOOP_MIX,
                outgoingTitle = "Test Track One",
                incomingTitle = "Test Track Two",
                outBpm = 120f,
                inBpm = 124f,
                tempoRampStartRatio = 1.15f,
                loopBars = 4,
                loopStartMs = 164_000L,
                loopEndMs = 172_000L,
            )

            val staged = PlaybackAudioBridge.currentStagedCrossfadeNext()
            assertEquals("test-track-2", staged?.trackId)
            assertEquals(AndroidAutomixEngine.KIND_LOOP_MIX, staged?.kind)
            assertEquals("Test Track One", staged?.outgoingTitle)
            assertEquals("Test Track Two", staged?.incomingTitle)
            assertEquals(120f, staged?.outBpm)
            assertEquals(124f, staged?.inBpm)
            assertEquals(1.08f, staged?.tempoRampStartRatio ?: 0f, 1e-5f)
            assertEquals(4, staged?.loopBars)
            assertEquals(164_000L, staged?.loopStartMs)
            assertEquals(172_000L, staged?.loopEndMs)

            // Invalid loop bounds (end <= start) must be discarded.
            PlaybackAudioBridge.stageCrossfadeNext(
                trackId = "test-track-2",
                mediaItem = mediaItem,
                bypassed = false,
                loopStartMs = 170_000L,
                loopEndMs = 160_000L,
            )
            val sanitized = PlaybackAudioBridge.currentStagedCrossfadeNext()
            assertNull(sanitized?.loopStartMs)
            assertNull(sanitized?.loopEndMs)
        } finally {
            PlaybackAudioBridge.stageCrossfadeNext(null, null, false)
            PlaybackAudioBridge.clearMixingState()
        }
    }

    @Test
    fun mixingStringsAreLocalizedAcrossEnTrRuAndGatewayPhase3BMethodsRespond() = runTest {
        for (lang in listOf(AppLanguage.ENGLISH, AppLanguage.TURKISH, AppLanguage.RUSSIAN)) {
            val s = resolveSonataStrings(lang)
            assertTrue(s.mixingLabel.isNotBlank())
            assertTrue(s.mixingLoopBars(2).contains("2"))
            assertTrue(s.mixingBpmGlide(120, 124).contains("120"))
            assertTrue(s.mixingBpmGlide(120, 124).contains("124"))
            assertTrue(s.mixingBeatSync.isNotBlank())
        }

        val gateway = FakeSonataEngineGateway()
        val pcm = listOf(0.1f, -0.1f, 0.2f, -0.2f)
        assertEquals(pcm, gateway.signalsmithTempoRampPcm(pcm, 2u, 44_100u, 0.96, 1.0))
        assertEquals(pcm, gateway.synthesizeLoopmixTailPcm(pcm, 2u, 44_100u, 0uL, 2uL, 2u))
    }
}
