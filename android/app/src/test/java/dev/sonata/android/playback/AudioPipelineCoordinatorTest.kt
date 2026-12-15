package dev.sonata.android.playback

import android.media.AudioFormat
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.widget.WidgetControl
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioPipelineCoordinatorTest {

    @Test
    fun pureReducerFixesBitPerfectSplitBrainAcrossAudioTrackAndDacChanges() {
        val baseConfig = AudioEngineConfig(usbBitPerfectEnabled = true)
        var state = AudioPipelineInfo()

        state = AudioPipelineReducer.reduce(
            current = state,
            config = baseConfig,
            event = AudioPipelineEvent.FormatMeasured(
                mediaId = "track-96k",
                sourceLabel = "Qobuz",
                codec = "FLAC",
                bitrateKbps = 2900,
                sampleRateHz = 96_000,
                channelCount = 2,
                bitDepthBits = 24,
                fromCache = false,
                fromOfflineDownload = false,
            ),
            apiLevel = 34,
        )

        state = AudioPipelineReducer.reduce(
            current = state,
            config = baseConfig,
            event = AudioPipelineEvent.AudioTrackInitialized(
                mediaId = "track-96k",
                encoding = C.ENCODING_PCM_24BIT,
                sampleRateHz = 96_000,
            ),
            apiLevel = 34,
        )

        state = AudioPipelineReducer.reduce(
            current = state,
            config = baseConfig,
            event = AudioPipelineEvent.UsbBitPerfectTelemetryChanged(
                UsbBitPerfectTelemetry(
                    requested = true,
                    usbDacConnected = true,
                    negotiatedBitPerfect = true,
                    negotiatedSampleRateHz = 96_000,
                    negotiatedEncoding = AudioFormat.ENCODING_PCM_24BIT_PACKED,
                    usbDeviceName = "FiiO KA17",
                ),
            ),
            apiLevel = 34,
        )

        assertEquals(AndroidBitPerfectState.ACTIVE, state.bitPerfectState)
        assertTrue(state.usbBitPerfectActive)
        assertTrue(state.isBitTransparentDsp)

        // AudioTrack reconfigures to 48 kHz while mixer & source remain 96 kHz -> must report RESAMPLED, never ACTIVE.
        state = AudioPipelineReducer.reduce(
            current = state,
            config = baseConfig,
            event = AudioPipelineEvent.AudioTrackInitialized(
                mediaId = "track-96k",
                encoding = C.ENCODING_PCM_FLOAT,
                sampleRateHz = 48_000,
            ),
            apiLevel = 34,
        )
        assertEquals(AndroidBitPerfectState.RESAMPLED, state.bitPerfectState)
        assertFalse(state.usbBitPerfectActive)

        // AudioTrack reconfigures back to 96 kHz -> bit-perfect immediately recovers.
        state = AudioPipelineReducer.reduce(
            current = state,
            config = baseConfig,
            event = AudioPipelineEvent.AudioTrackInitialized(
                mediaId = "track-96k",
                encoding = C.ENCODING_PCM_24BIT,
                sampleRateHz = 96_000,
            ),
            apiLevel = 34,
        )
        assertEquals(AndroidBitPerfectState.ACTIVE, state.bitPerfectState)
        assertTrue(state.usbBitPerfectActive)

        // Next track has 44.1 kHz before USB mixer renegotiates -> immediate RESAMPLED.
        state = AudioPipelineReducer.reduce(
            current = state,
            config = baseConfig,
            event = AudioPipelineEvent.FormatMeasured(
                mediaId = "track-44k",
                sourceLabel = "Local Music",
                codec = "FLAC",
                bitrateKbps = 900,
                sampleRateHz = 44_100,
                channelCount = 2,
                bitDepthBits = 16,
                fromCache = false,
                fromOfflineDownload = true,
            ),
            apiLevel = 34,
        )
        assertEquals(AndroidBitPerfectState.RESAMPLED, state.bitPerfectState)
        assertFalse(state.usbBitPerfectActive)

        // USB DAC disconnects while EQ is enabled in config -> UNSUPPORTED and isBitTransparentDsp becomes false.
        val eqConfig = baseConfig.copy(equalizerState = EqualizerState(enabled = true))
        state = AudioPipelineReducer.reduce(
            current = state,
            config = eqConfig,
            event = AudioPipelineEvent.UsbBitPerfectTelemetryChanged(
                UsbBitPerfectTelemetry(
                    requested = true,
                    usbDacConnected = false,
                    negotiatedBitPerfect = false,
                ),
            ),
            apiLevel = 34,
        )
        assertEquals(AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS, state.bitPerfectState)
        assertFalse(state.usbBitPerfectActive)
        assertFalse(state.isBitTransparentDsp)

        // USB DAC reconnects and negotiates 44.1 kHz -> DSP is bypassed by hardware mode, back to ACTIVE.
        state = AudioPipelineReducer.reduce(
            current = state,
            config = eqConfig,
            event = AudioPipelineEvent.UsbBitPerfectTelemetryChanged(
                UsbBitPerfectTelemetry(
                    requested = true,
                    usbDacConnected = true,
                    negotiatedBitPerfect = true,
                    negotiatedSampleRateHz = 44_100,
                    negotiatedEncoding = AudioFormat.ENCODING_PCM_16BIT,
                    usbDeviceName = "FiiO KA17",
                ),
            ),
            apiLevel = 34,
        )
        assertEquals(AndroidBitPerfectState.ACTIVE, state.bitPerfectState)
        assertTrue(state.usbBitPerfectActive)
        assertTrue(state.isBitTransparentDsp)
    }

    @Test
    fun dspTogglesRecomputeBitPerfectStateImmediatelyWhenNotInUsbBitPerfectMode() {
        val coordinator = AudioPipelineCoordinator(apiLevel = 34)
        coordinator.dispatch(
            AudioPipelineEvent.FormatMeasured(
                mediaId = "t1",
                sourceLabel = "Tidal",
                codec = "FLAC",
                bitrateKbps = 1411,
                sampleRateHz = 48_000,
                channelCount = 2,
                bitDepthBits = 16,
                fromCache = false,
                fromOfflineDownload = false,
            ),
        )
        coordinator.dispatch(
            AudioPipelineEvent.AudioTrackInitialized(
                mediaId = "t1",
                encoding = C.ENCODING_PCM_16BIT,
                sampleRateHz = 48_000,
            ),
        )

        assertEquals(AndroidBitPerfectState.RATE_MATCHED_SHARED, coordinator.pipelineInfo.value.bitPerfectState)
        assertTrue(coordinator.pipelineInfo.value.isBitTransparentDsp)

        // EQ enabled -> BYPASSED_BY_DSP
        coordinator.applyEqualizer(enabled = true, bandsDb = List(EqDefaults.BAND_COUNT) { 0f })
        assertEquals(AndroidBitPerfectState.BYPASSED_BY_DSP, coordinator.pipelineInfo.value.bitPerfectState)
        assertFalse(coordinator.pipelineInfo.value.isBitTransparentDsp)
        coordinator.applyEqualizer(enabled = false, bandsDb = List(EqDefaults.BAND_COUNT) { 0f })
        assertEquals(AndroidBitPerfectState.RATE_MATCHED_SHARED, coordinator.pipelineInfo.value.bitPerfectState)

        // Playback speed != 1.0 -> BYPASSED_BY_DSP
        coordinator.applyPlaybackSpeed(1.25f)
        assertEquals(AndroidBitPerfectState.BYPASSED_BY_DSP, coordinator.pipelineInfo.value.bitPerfectState)
        assertFalse(coordinator.pipelineInfo.value.isBitTransparentDsp)
        coordinator.applyPlaybackSpeed(1.0f)
        assertEquals(AndroidBitPerfectState.RATE_MATCHED_SHARED, coordinator.pipelineInfo.value.bitPerfectState)

        // Crossfade > 0 -> BYPASSED_BY_DSP
        coordinator.applyCrossfade(6)
        assertEquals(AndroidBitPerfectState.BYPASSED_BY_DSP, coordinator.pipelineInfo.value.bitPerfectState)
        assertFalse(coordinator.pipelineInfo.value.isBitTransparentDsp)
        coordinator.applyCrossfade(0)
        assertEquals(AndroidBitPerfectState.RATE_MATCHED_SHARED, coordinator.pipelineInfo.value.bitPerfectState)

        // Skip silence -> BYPASSED_BY_DSP
        coordinator.applySkipSilence(true)
        assertEquals(AndroidBitPerfectState.BYPASSED_BY_DSP, coordinator.pipelineInfo.value.bitPerfectState)
        assertFalse(coordinator.pipelineInfo.value.isBitTransparentDsp)
        coordinator.applySkipSilence(false)
        assertEquals(AndroidBitPerfectState.RATE_MATCHED_SHARED, coordinator.pipelineInfo.value.bitPerfectState)

        // Normalization -> BYPASSED_BY_DSP
        coordinator.applyNormalizationMode(NormalizationMode.REPLAYGAIN_TRACK)
        assertEquals(AndroidBitPerfectState.BYPASSED_BY_DSP, coordinator.pipelineInfo.value.bitPerfectState)
        assertFalse(coordinator.pipelineInfo.value.isBitTransparentDsp)
        coordinator.applyNormalizationMode(NormalizationMode.OFF)
        assertEquals(AndroidBitPerfectState.RATE_MATCHED_SHARED, coordinator.pipelineInfo.value.bitPerfectState)
        assertTrue(coordinator.pipelineInfo.value.isBitTransparentDsp)

        // AudioTrack rate mismatch -> RESAMPLED
        coordinator.dispatch(
            AudioPipelineEvent.AudioTrackInitialized(
                mediaId = "t1",
                encoding = C.ENCODING_PCM_FLOAT,
                sampleRateHz = 44_100,
            ),
        )
        assertEquals(AndroidBitPerfectState.RESAMPLED, coordinator.pipelineInfo.value.bitPerfectState)
    }

    @Test
    fun apiBelow34MarksRequestedUsbBitPerfectUnsupported() {
        val coordinator = AudioPipelineCoordinator(apiLevel = 33)
        coordinator.applyUsbBitPerfect(true)
        coordinator.dispatch(
            AudioPipelineEvent.UsbBitPerfectTelemetryChanged(
                UsbBitPerfectTelemetry(
                    requested = true,
                    usbDacConnected = true,
                    negotiatedBitPerfect = true,
                    negotiatedSampleRateHz = 48_000,
                ),
            ),
        )
        assertEquals(AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS, coordinator.pipelineInfo.value.bitPerfectState)
        assertFalse(coordinator.pipelineInfo.value.usbBitPerfectActive)
    }

    @Test
    fun replayGainUpdatesAndClearsAcrossMediaItemTransitions() {
        val coordinator = AudioPipelineCoordinator(apiLevel = 34)
        coordinator.applyNormalizationMode(NormalizationMode.REPLAYGAIN_TRACK)
        coordinator.applyTrackReplayGain(
            trackGainDb = -6.0f,
            albumGainDb = -4.0f,
            trackPeak = 0.9f,
            albumPeak = 0.95f,
            mediaId = "m1",
        )

        val gainDb = coordinator.pipelineInfo.value.normalizationGainDb
        assertNotNull(gainDb)
        assertEquals(-6.0f, gainDb!!, 0.05f)
        assertTrue(coordinator.pipelineInfo.value.loudnessNormActive)

        // Same media item transition must preserve ReplayGain tags.
        coordinator.onMediaItemTransition(MediaItem.Builder().setMediaId("m1").build())
        assertEquals(-6.0f, coordinator.engineConfig.value.replayGain.trackGainDb!!, 0.01f)
        assertNotNull(coordinator.pipelineInfo.value.normalizationGainDb)

        // New media item transition clears stale ReplayGain tags & track telemetry.
        coordinator.onMediaItemTransition(MediaItem.Builder().setMediaId("m2").build())
        assertEquals("m2", coordinator.pipelineInfo.value.mediaId)
        assertNull(coordinator.engineConfig.value.replayGain.trackGainDb)
        assertNull(coordinator.pipelineInfo.value.normalizationGainDb)
    }

    @Test
    fun outputDeviceAndResetMaintainConsistentInvariants() {
        val coordinator = AudioPipelineCoordinator(apiLevel = 34)
        coordinator.applyEqualizer(enabled = true, bandsDb = List(EqDefaults.BAND_COUNT) { 0f })
        coordinator.updateOutputDevice(
            AudioOutputDeviceInfo(
                id = "usb:ka17",
                label = "FiiO KA17",
                kind = OutputDeviceKind.USB,
                transportLabel = "USB DAC",
                hardwareProfileLabel = "32-bit · 384 kHz",
            ),
        )
        coordinator.dispatch(
            AudioPipelineEvent.FormatMeasured(
                mediaId = "m1",
                sourceLabel = "Local Music",
                codec = "FLAC",
                bitrateKbps = 1100,
                sampleRateHz = 48_000,
                channelCount = 2,
                bitDepthBits = 24,
                fromCache = false,
                fromOfflineDownload = true,
            ),
        )

        val beforeReset = coordinator.pipelineInfo.value
        assertEquals("Media3 AudioTrack · FiiO KA17", beforeReset.outputPath)
        assertEquals("USB DAC · FiiO KA17", beforeReset.outputTransport)
        assertEquals("32-bit · 384 kHz", beforeReset.outputHardwareProfile)
        assertEquals("m1", beforeReset.mediaId)

        coordinator.resetPipeline()
        val afterReset = coordinator.pipelineInfo.value
        assertEquals("Idle", afterReset.sourceLabel)
        assertEquals("", afterReset.mediaId)
        assertEquals(0, afterReset.sampleRateHz)
        // Output device and active config invariants survive track reset.
        assertEquals("Media3 AudioTrack · FiiO KA17", afterReset.outputPath)
        assertTrue(afterReset.eqActive)
        assertEquals(AndroidBitPerfectState.BYPASSED_BY_DSP, afterReset.bitPerfectState)
    }

    @Test
    fun streamHeadersEnforceLruEvictionAt64Entries() {
        val coordinator = AudioPipelineCoordinator()
        for (i in 1..70) {
            coordinator.registerStreamHeaders("https://cdn.example/$i", mapOf("Authorization" to "Bearer $i"))
        }
        assertTrue(coordinator.headersForStreamUrl("https://cdn.example/1").isEmpty())
        assertTrue(coordinator.headersForStreamUrl("https://cdn.example/6").isEmpty())
        assertEquals("Bearer 7", coordinator.headersForStreamUrl("https://cdn.example/7")["Authorization"])
        assertEquals("Bearer 70", coordinator.headersForStreamUrl("https://cdn.example/70")["Authorization"])
    }

    @Test
    fun queueCallbacksSwapAndResetAtomically() {
        val coordinator = AudioPipelineCoordinator()
        assertFalse(coordinator.hasActiveQueueCallbacks())
        assertFalse(coordinator.queueCallbacks.canSkipNext())

        var actionPair: Pair<WidgetControl, String>? = null
        coordinator.setQueueCallbacks(
            QueueCallbacks(
                canSkipNext = { true },
                onWidgetTrackAction = { control, id -> actionPair = control to id },
            ),
        )
        assertTrue(coordinator.hasActiveQueueCallbacks())
        assertTrue(coordinator.queueCallbacks.canSkipNext())
        coordinator.queueCallbacks.onWidgetTrackAction?.invoke(WidgetControl.LIKE, "trk-1")
        assertEquals(WidgetControl.LIKE to "trk-1", actionPair)

        coordinator.clearQueueCallbacks()
        assertFalse(coordinator.hasActiveQueueCallbacks())
        assertFalse(coordinator.queueCallbacks.canSkipNext())
        assertNull(coordinator.queueCallbacks.onWidgetTrackAction)
    }

    @Test
    fun isolatedInstancesNeverShareMutableState() {
        val first = AudioPipelineCoordinator(apiLevel = 34)
        val second = AudioPipelineCoordinator(apiLevel = 34)

        first.applyPlaybackSpeed(1.5f)
        first.applyCrossfade(9)
        first.applyUsbBitPerfect(true)
        first.setQueueCallbacks(QueueCallbacks(canSkipNext = { true }))
        first.registerStreamHeaders("https://a.test/1", mapOf("X-Key" to "1"))

        assertEquals(1.5f, first.engineConfig.value.playbackSpeed)
        assertEquals(9, first.pipelineInfo.value.crossfadeSeconds)
        assertTrue(first.hasActiveQueueCallbacks())

        assertEquals(1.0f, second.engineConfig.value.playbackSpeed)
        assertEquals(0, second.pipelineInfo.value.crossfadeSeconds)
        assertFalse(second.pipelineInfo.value.usbBitPerfectRequested)
        assertFalse(second.hasActiveQueueCallbacks())
        assertTrue(second.headersForStreamUrl("https://a.test/1").isEmpty())
    }

    @Test
    fun serviceAttachmentSyncsConfigAndPreventsStaleDetach() = runBlocking {
        val coordinator = AudioPipelineCoordinator(apiLevel = 34)
        coordinator.applyPlaybackSpeed(1.25f)
        coordinator.applyCrossfade(7)

        val fake1 = FakeAudioServicePort()
        val fake2 = FakeAudioServicePort()

        coordinator.attachService(fake1)
        assertEquals(1.25f, fake1.lastSpeed)
        assertEquals(7, fake1.lastCrossfadeSeconds)

        // Attaching newer service and detaching older service must keep fake2 attached.
        coordinator.attachService(fake2)
        coordinator.detachService(fake1)
        coordinator.applyPlaybackSpeed(1.75f)
        assertEquals(1.75f, fake2.lastSpeed)
        assertEquals(1.25f, fake1.lastSpeed)

        coordinator.detachService(fake2)
        coordinator.applyPlaybackSpeed(1.0f)
        assertEquals(1.75f, fake2.lastSpeed)
    }

    private class FakeAudioServicePort : AudioServicePort {
        var lastSpeed: Float = 1.0f
        var lastCrossfadeSeconds: Int = 0

        override fun attachVideoTextureViewInternal(textureView: TextureView) = Unit
        override fun clearVideoTextureViewInternal(textureView: TextureView) = Unit
        override fun playVideoStreamInternal(
            videoUrl: String,
            audioUrl: String?,
            mediaItem: MediaItem,
            startPositionMs: Long,
            playWhenReady: Boolean,
        ): Boolean = false

        override fun setVideoModePlaybackInternal(active: Boolean) = Unit
        override fun applyPlaybackSpeedInternal(speed: Float) {
            lastSpeed = speed
        }

        override fun applySkipSilenceInternal(enabled: Boolean) = Unit
        override fun applyUsbBitPerfectInternal(enabled: Boolean) = Unit
        override fun applyEqualizerInternal(state: EqualizerState) = Unit
        override fun setEqSpectrumEnabledInternal(enabled: Boolean) = Unit
        override fun copyEqSpectrumInternal(outBands: FloatArray) = Unit
        override fun applyNormalizationInternal(mode: NormalizationMode, replayGainLinear: Float) = Unit
        override fun currentNormalizationGainDb(): Float? = null
        override fun applyGaplessInternal(enabled: Boolean) = Unit
        override fun applyCrossfadeInternal(enabled: Boolean, seconds: Int) {
            lastCrossfadeSeconds = if (enabled) seconds else 0
        }

        override fun applySleepFadeMultiplierInternal(multiplier: Float) = Unit
        override fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?) = Unit
        override fun cancelActiveCrossfadeInternal() = Unit
        override fun clearEndedTransitionSuppressionInternal() = Unit
        override fun syncSingleItemRepeatModeInternal() = Unit
        override fun handleWidgetActionInternal(action: String): Boolean = false
        override fun refreshOutputDeviceInternal() = Unit
        override fun refreshBitrateIfMissing() = Unit
        override suspend fun upgradePlayingItem(item: MediaItem, stillCurrent: () -> Boolean): Long? = null
    }
}
