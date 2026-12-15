package dev.sonata.android.playback

import android.media.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsbBitPerfectControllerTest {

    @Test
    fun selectsExactRateIntegerPcmBitPerfectCandidateWithoutResampling() {
        val candidates = listOf(
            MixerAttributeCandidate(48_000, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.CHANNEL_OUT_STEREO, false),
            MixerAttributeCandidate(44_100, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.CHANNEL_OUT_STEREO, true),
            MixerAttributeCandidate(44_100, AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.CHANNEL_OUT_STEREO, true),
            MixerAttributeCandidate(96_000, AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.CHANNEL_OUT_STEREO, true),
            MixerAttributeCandidate(96_000, AudioFormat.ENCODING_PCM_32BIT, AudioFormat.CHANNEL_OUT_STEREO, true),
            MixerAttributeCandidate(192_000, AudioFormat.ENCODING_PCM_32BIT, AudioFormat.CHANNEL_OUT_STEREO, true),
        )

        val picked16 = selectBestBitPerfectMixerCandidate(candidates, 44_100, 16, 2)
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, picked16?.encoding)
        assertEquals(44_100, picked16?.sampleRateHz)

        val picked24 = selectBestBitPerfectMixerCandidate(candidates, 96_000, 24, 2)
        assertEquals(AudioFormat.ENCODING_PCM_24BIT_PACKED, picked24?.encoding)
        assertEquals(96_000, picked24?.sampleRateHz)

        val picked192 = selectBestBitPerfectMixerCandidate(candidates, 192_000, 24, 2)
        assertEquals(AudioFormat.ENCODING_PCM_32BIT, picked192?.encoding)

        // Unsupported sample rate never falls back to a different rate
        assertNull(selectBestBitPerfectMixerCandidate(candidates, 88_200, 24, 2))
    }

    @Test
    fun neverDownConverts24BitSourceTo16Bit() {
        val only16Bit = listOf(
            MixerAttributeCandidate(96_000, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.CHANNEL_OUT_STEREO, true),
        )
        assertNull(selectBestBitPerfectMixerCandidate(only16Bit, 96_000, 24, 2))
    }

    @Test
    fun evaluatesTruthfulAndroidBitPerfectStates() {
        assertEquals(
            AndroidBitPerfectState.ACTIVE,
            evaluateAndroidBitPerfectState(
                bitPerfectRequested = true,
                apiLevel = 34,
                usbDacConnected = true,
                negotiatedBitPerfect = true,
                bitTransparentDsp = true,
                sourceSampleRateHz = 96_000,
                outputSampleRateHz = 96_000,
            ),
        )
        assertEquals(
            AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS,
            evaluateAndroidBitPerfectState(
                bitPerfectRequested = true,
                apiLevel = 33,
                usbDacConnected = true,
                negotiatedBitPerfect = false,
                bitTransparentDsp = true,
                sourceSampleRateHz = 96_000,
                outputSampleRateHz = 48_000,
            ),
        )
        assertEquals(
            AndroidBitPerfectState.BYPASSED_BY_DSP,
            evaluateAndroidBitPerfectState(
                bitPerfectRequested = true,
                apiLevel = 34,
                usbDacConnected = true,
                negotiatedBitPerfect = true,
                bitTransparentDsp = false,
                sourceSampleRateHz = 48_000,
                outputSampleRateHz = 48_000,
            ),
        )
        assertEquals(
            AndroidBitPerfectState.RESAMPLED,
            evaluateAndroidBitPerfectState(
                bitPerfectRequested = false,
                apiLevel = 34,
                usbDacConnected = false,
                negotiatedBitPerfect = false,
                bitTransparentDsp = true,
                sourceSampleRateHz = 44_100,
                outputSampleRateHz = 48_000,
            ),
        )
        assertEquals(
            AndroidBitPerfectState.RATE_MATCHED_SHARED,
            evaluateAndroidBitPerfectState(
                bitPerfectRequested = false,
                apiLevel = 34,
                usbDacConnected = false,
                negotiatedBitPerfect = false,
                bitTransparentDsp = true,
                sourceSampleRateHz = 48_000,
                outputSampleRateHz = 48_000,
            ),
        )
        assertEquals(
            AndroidBitPerfectState.DISABLED,
            evaluateAndroidBitPerfectState(
                bitPerfectRequested = false,
                apiLevel = 34,
                usbDacConnected = false,
                negotiatedBitPerfect = false,
                bitTransparentDsp = true,
                sourceSampleRateHz = 0,
                outputSampleRateHz = 0,
            ),
        )
    }
}
