package dev.sonata.android

import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.formatDspSummaryText
import dev.sonata.android.data.formatMixerSummaryText
import dev.sonata.android.data.formatPipelineHeroHeadline
import dev.sonata.android.playback.AndroidBitPerfectState
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.AudioPipelineEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioPipelineSummaryTest {

    @Test
    fun formatPipelineHeroHeadlineHandlesLosslessLossyAndIdle() {
        assertEquals(
            "FLAC · 24-bit / 88.2 kHz",
            formatPipelineHeroHeadline(
                AudioPipelineInfo(
                    codec = "FLAC",
                    bitDepthBits = 24,
                    sampleRateHz = 88_200,
                    bitrateKbps = 2480,
                ),
            ),
        )
        assertEquals(
            "FLAC · 16-bit / 44.1 kHz",
            formatPipelineHeroHeadline(
                AudioPipelineInfo(
                    codec = "flac",
                    bitDepthBits = 16,
                    sampleRateHz = 44_100,
                ),
            ),
        )
        assertEquals(
            "FLAC · 48 kHz",
            formatPipelineHeroHeadline(
                AudioPipelineInfo(
                    codec = "FLAC",
                    bitDepthBits = 0,
                    sampleRateHz = 48_000,
                ),
            ),
        )
        assertEquals(
            "OPUS · 160 kbps",
            formatPipelineHeroHeadline(
                AudioPipelineInfo(
                    codec = "OPUS",
                    bitrateKbps = 160,
                    sampleRateHz = 48_000,
                ),
            ),
        )
        assertEquals(
            "AAC · 256 kbps",
            formatPipelineHeroHeadline(
                AudioPipelineInfo(
                    codec = "aac",
                    bitrateKbps = 256,
                    sampleRateHz = 44_100,
                ),
            ),
        )
        assertEquals("—", formatPipelineHeroHeadline(AudioPipelineInfo()))
        assertEquals("—", formatPipelineHeroHeadline(AudioPipelineInfo(codec = "")))
    }

    @Test
    fun formatDspSummaryTextHandlesBypassCleanEqAndEffects() {
        fun summarize(info: AudioPipelineInfo): String = formatDspSummaryText(
            info = info,
            bypassedLabel = "Bypassed (Bit-Perfect)",
            cleanLabel = "Off (Bit-Transparent)",
            eqLabel = "EQ",
            bandsSuffix = { count -> if (count == 1) "1 band" else "$count bands" },
            loudnessNormLabel = "ReplayGain",
            crossfadeLabel = "Crossfade",
            skipSilenceLabel = "Skip Silence",
        )

        assertEquals(
            "Bypassed (Bit-Perfect)",
            summarize(
                AudioPipelineInfo(
                    usbBitPerfectRequested = true,
                    usbDacConnected = true,
                    eqActive = true,
                    dspActiveBandCount = 5,
                    dspPreampDb = -3.0f,
                    bitPerfectState = AndroidBitPerfectState.ACTIVE,
                ),
            ),
        )
        assertEquals(
            "Off (Bit-Transparent)",
            summarize(AudioPipelineInfo()),
        )
        assertEquals(
            "EQ (4 bands, -2.5 dB)",
            summarize(
                AudioPipelineInfo(
                    eqActive = true,
                    dspActiveBandCount = 4,
                    dspPreampDb = -2.5f,
                ),
            ),
        )
        assertEquals(
            "EQ (1 band)",
            summarize(
                AudioPipelineInfo(
                    eqActive = true,
                    dspActiveBandCount = 1,
                    dspPreampDb = 0f,
                ),
            ),
        )
        assertEquals(
            "ReplayGain (-4.2 dB) · Crossfade (6s) · Skip Silence · 1.25x",
            summarize(
                AudioPipelineInfo(
                    normalizationMode = NormalizationMode.REPLAYGAIN_TRACK,
                    loudnessNormActive = true,
                    normalizationGainDb = -4.2f,
                    crossfadeSeconds = 6,
                    skipSilenceActive = true,
                    playbackSpeed = 1.25f,
                ),
            ),
        )
    }

    @Test
    fun formatMixerSummaryTextCoversCustomAndDefaultStates() {
        fun summarize(info: AudioPipelineInfo): String = formatMixerSummaryText(
            info = info,
            noUsbLabel = "Shared mixer (no USB DAC)",
            bitPerfectReadyLabel = "UAC 2.0 Bit-Perfect ready",
            bitPerfectActiveLabel = "Bit-Perfect Active",
            rateMatchedLabel = "Rate Matched (Shared)",
            halLimitLabel = "Bit-Perfect unsupported (HAL limit)",
        )

        assertEquals(
            "Shared mixer (no USB DAC)",
            summarize(AudioPipelineInfo(usbDacConnected = false)),
        )
        assertEquals(
            "Shared mixer (no USB DAC)",
            summarize(
                AudioPipelineInfo(
                    usbDacConnected = false,
                    bitPerfectState = AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS,
                ),
            ),
        )
        assertEquals(
            "Bit-Perfect unsupported (HAL limit)",
            summarize(
                AudioPipelineInfo(
                    usbDacConnected = true,
                    bitPerfectState = AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS,
                ),
            ),
        )
        assertEquals(
            "Rate Matched (Shared)",
            summarize(
                AudioPipelineInfo(
                    usbDacConnected = true,
                    bitPerfectState = AndroidBitPerfectState.RATE_MATCHED_SHARED,
                ),
            ),
        )
        assertEquals(
            "Bit-Perfect Active",
            summarize(
                AudioPipelineInfo(
                    usbDacConnected = true,
                    usbBitPerfectActive = true,
                    bitPerfectState = AndroidBitPerfectState.ACTIVE,
                ),
            ),
        )
        assertEquals(
            "UAC 2.0 Bit-Perfect ready",
            summarize(
                AudioPipelineInfo(
                    usbDacConnected = true,
                    negotiatedMixerBitPerfect = true,
                    bitPerfectState = AndroidBitPerfectState.BYPASSED_BY_DSP,
                ),
            ),
        )
        assertEquals(
            "FiiO KA17 · Direct PCM 384 kHz",
            summarize(
                AudioPipelineInfo(
                    usbDacConnected = false,
                    mixerCapabilityLabel = "  FiiO KA17 · Direct PCM 384 kHz  ",
                ),
            ),
        )
    }

    @Test
    fun coordinatorDiagnosticsUpdatedPreservesAndUpdatesFields() {
        val coordinator = AudioPipelineCoordinator(apiLevel = 34)
        val updated = coordinator.updateDiagnostics(
            mixerCapabilityLabel = "  UAC 2.0 · 24-bit / 192 kHz  ",
            dspActiveBandCount = 6,
            dspPreampDb = -1.5f,
        )
        assertEquals("UAC 2.0 · 24-bit / 192 kHz", updated.mixerCapabilityLabel)
        assertEquals(6, updated.dspActiveBandCount)
        assertEquals(-1.5f, updated.dspPreampDb, 0.001f)

        val partial = coordinator.dispatch(AudioPipelineEvent.DiagnosticsUpdated(dspActiveBandCount = -3))
        assertEquals("UAC 2.0 · 24-bit / 192 kHz", partial.mixerCapabilityLabel)
        assertEquals(0, partial.dspActiveBandCount)
        assertEquals(-1.5f, partial.dspPreampDb, 0.001f)

        val reset = coordinator.dispatch(AudioPipelineEvent.Reset)
        assertEquals("UAC 2.0 · 24-bit / 192 kHz", reset.mixerCapabilityLabel)
        assertEquals(0, reset.dspActiveBandCount)
        assertEquals(0f, reset.dspPreampDb, 0.001f)
    }
}
