package dev.sonata.android

import dev.sonata.android.data.DownloadQualityPolicy
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.ui.components.isExtensionGrantCallbackUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExtensionSessionAndDownloadPolicyTest {
    @Test
    fun losslessDownloadsRejectPlaybackFallbacksAndMisleadingLabels() {
        val lossless = DownloadQualityTier.LOSSLESS_FLAC
        listOf("OPUS 256kbps · Hi-Fi", "HQ · Tidal", "Hi-Res · Provider", "AAC · Lossless Radio", "EXT · Provider")
            .forEach { assertFalse(it, DownloadQualityPolicy.accepts(lossless, it)) }
        listOf("FLAC · Tidal", "FLAC 900kbps · Lossless", "ALAC · Library", "Lossless")
            .forEach { assertTrue(it, DownloadQualityPolicy.accepts(lossless, it)) }
        assertTrue(DownloadQualityPolicy.accepts(DownloadQualityTier.HIGH, "OPUS · YT Music"))
    }

    @Test
    fun challengeUrlAndArbitrarySchemesAreNotCompletedGrants() {
        assertFalse(isExtensionGrantCallbackUrl("https://gateway.example/challenge?cb=sonata%3A%2F%2Fsession-grant%3Fgrant%3Dgr_not_a_completed_grant&cb_version=v2grant"))
        assertFalse(isExtensionGrantCallbackUrl("intent://other-app"))
        assertFalse(isExtensionGrantCallbackUrl("sonata://session-grant?state=test"))
        assertFalse(isExtensionGrantCallbackUrl("https://gateway.example/?code=challenge"))
        assertTrue(isExtensionGrantCallbackUrl("sonata://session-grant?state=test&grant=gr_test_grant_123"))
        assertTrue(isExtensionGrantCallbackUrl("mornye://session-grant?state=test&grant=gr_test_grant_123"))
        assertTrue(isExtensionGrantCallbackUrl("grant=gr_test_grant_123"))
    }
    @Test
    fun resolverRejectsCachedOpusAndRetriesAnExtensionBeforeAcceptingFlac() = kotlinx.coroutines.test.runTest {
        val gateway = FakeSonataEngineGateway()
        val track = uniffi.sonata_android.AndroidTrack("video-id", "Song", "Artist", "Album", null, null, false)
        val settings = dev.sonata.android.data.SonataSettingsState(
            downloadQuality = DownloadQualityTier.LOSSLESS_FLAC,
            downloadIncludeExtensions = false,
        )
        val opus = uniffi.sonata_android.AndroidResolvedStream("https://audio.test/opus", "OPUS · YT Music", emptyList())
        org.junit.Assert.assertNull(dev.sonata.android.data.resolveDownloadStream(gateway, track, settings, false, opus))
        var upgrades = 0
        gateway.resolveLosslessDownloadHandler = { _, _ ->
            upgrades++
            uniffi.sonata_android.AndroidResolvedStream("https://audio.test/flac", "FLAC · Provider", emptyList())
        }
        val resolved = dev.sonata.android.data.resolveDownloadStream(gateway, track, settings, false, opus)
        org.junit.Assert.assertEquals("FLAC · Provider", resolved?.badge)
        org.junit.Assert.assertEquals(1, upgrades)
    }

    @Test
    fun onlyConfirmedMissesAllowYoutubeOpusAndRepairsNeverRedownloadIt() = kotlinx.coroutines.test.runTest {
        val gateway = FakeSonataEngineGateway()
        val track = uniffi.sonata_android.AndroidTrack("video-id", "Song", "Artist", "Album", null, null, false)
        val settings = dev.sonata.android.data.SonataSettingsState(downloadQuality = DownloadQualityTier.LOSSLESS_FLAC)
        val opus = uniffi.sonata_android.AndroidResolvedStream("https://audio.test/opus", "OPUS 137kbps · HQ", emptyList())
        suspend fun resolve(allow: Boolean) =
            dev.sonata.android.data.resolveDownloadStream(gateway, track, settings, false, opus, allow)
        gateway.resolveLosslessDownloadHandler = { _, _ -> throw java.io.IOException("timeout") }
        org.junit.Assert.assertNull(resolve(true))
        gateway.resolveLosslessDownloadHandler = { _, allow -> assertTrue(allow); opus }
        org.junit.Assert.assertEquals(opus, resolve(true))
        gateway.resolveLosslessDownloadHandler = { _, allow -> assertFalse(allow); opus }
        org.junit.Assert.assertNull(resolve(false))
        val flac = opus.copy(badge = "FLAC · Provider")
        org.junit.Assert.assertNull(
            dev.sonata.android.data.recoverDownloadStream(gateway, track, settings, false, flac),
        )
        gateway.resolveLosslessDownloadHandler = { _, _ -> opus.copy(badge = "FLAC · Provider") }
        org.junit.Assert.assertEquals("FLAC · Provider", resolve(false)?.badge)
    }

    @Test
    fun resolverPreservesCancellationAndExplicitLossyPreference() = kotlinx.coroutines.test.runTest {
        val gateway = FakeSonataEngineGateway()
        val track = uniffi.sonata_android.AndroidTrack("video-id", "Song", "Artist", "Album", null, null, false)
        val settings = dev.sonata.android.data.SonataSettingsState(downloadQuality = DownloadQualityTier.HIGH)
        assertTrue(dev.sonata.android.data.resolveDownloadStream(gateway, track, settings, false)!!.badge.contains("OPUS"))
        gateway.resolveLosslessDownloadHandler = { _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") }
        try {
            dev.sonata.android.data.resolveDownloadStream(gateway, track, settings.copy(downloadQuality = DownloadQualityTier.LOSSLESS_FLAC), false)
            org.junit.Assert.fail("Cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
    }

    @Test
    fun browserCallbackMustMatchTheActiveChallengeState() {
        val challenge = "https://gateway.example/challenge?id=one&cb=sonata%3A%2F%2Fsession-grant%3Fstate%3Dexpected"
        assertTrue(dev.sonata.android.ui.components.extensionCallbackMatchesChallenge(
            "sonata://session-grant?grant=gr_test_grant_123&state=expected", challenge))
        assertFalse(dev.sonata.android.ui.components.extensionCallbackMatchesChallenge(
            "sonata://session-grant?grant=gr_test_grant_123&state=wrong", challenge))
        assertFalse(dev.sonata.android.ui.components.extensionCallbackMatchesChallenge(
            "sonata://session-grant?grant=gr_test_grant_123", challenge))
        assertTrue(dev.sonata.android.ui.components.isActiveExtensionWebCallback(
            "mornye://session-grant?grant=gr_test_grant_123&state=expected", challenge))
        assertFalse(dev.sonata.android.ui.components.isActiveExtensionWebCallback(
            "mornye://session-grant?grant=gr_test_grant_123&state=wrong", challenge))
    }

    @Test
    fun extensionWebSessionSharesPersistentProfilePerAuthOrigin() {
        val urlA = "https://gateway.example/challenge?id=1"
        val urlB = "https://gateway.example:443/challenge?id=2"
        val urlOther = "https://other.example/challenge?id=3"
        val p1 = dev.sonata.android.ui.components.ExtensionWebSession.profileName("amazon", urlA)
        val p2 = dev.sonata.android.ui.components.ExtensionWebSession.profileName("tidal-web", urlB)
        val p3 = dev.sonata.android.ui.components.ExtensionWebSession.profileName("qobuz-web", urlOther)
        org.junit.Assert.assertEquals(p1, p2)
        org.junit.Assert.assertNotEquals(p1, p3)
    }

    @Test
    fun dspAudioProcessorConverts24BitAnd32BitFlacPcmToAudibleFloat() {
        val dsp = dev.sonata.android.playback.SonataDspAudioProcessor()
        val out24 = dsp.configure(
            androidx.media3.common.audio.AudioProcessor.AudioFormat(
                96_000,
                2,
                androidx.media3.common.C.ENCODING_PCM_24BIT,
            ),
        )
        org.junit.Assert.assertEquals(androidx.media3.common.C.ENCODING_PCM_FLOAT, out24.encoding)
        dsp.flush()
        // 1 stereo frame: +0.5 full scale on L (0x400000), -0.5 full scale on R (0xC00000) in LE 24-bit
        val in24 = java.nio.ByteBuffer.allocateDirect(6).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put(0x00.toByte()); put(0x00.toByte()); put(0x40.toByte())
            put(0x00.toByte()); put(0x00.toByte()); put(0xC0.toByte())
            flip()
        }
        dsp.queueInput(in24)
        val buf24 = dsp.output.order(java.nio.ByteOrder.nativeOrder())
        org.junit.Assert.assertEquals(8, buf24.remaining())
        org.junit.Assert.assertEquals(0.5f, buf24.float, 1e-4f)
        org.junit.Assert.assertEquals(-0.5f, buf24.float, 1e-4f)

        val out32 = dsp.configure(
            androidx.media3.common.audio.AudioProcessor.AudioFormat(
                192_000,
                2,
                androidx.media3.common.C.ENCODING_PCM_32BIT,
            ),
        )
        org.junit.Assert.assertEquals(androidx.media3.common.C.ENCODING_PCM_FLOAT, out32.encoding)
        dsp.flush()
        val in32 = java.nio.ByteBuffer.allocateDirect(8).order(java.nio.ByteOrder.nativeOrder()).apply {
            putInt(1 shl 30)
            putInt(-(1 shl 30))
            flip()
        }
        dsp.queueInput(in32)
        val buf32 = dsp.output.order(java.nio.ByteOrder.nativeOrder())
        org.junit.Assert.assertEquals(8, buf32.remaining())
        org.junit.Assert.assertEquals(0.5f, buf32.float, 1e-4f)
        org.junit.Assert.assertEquals(-0.5f, buf32.float, 1e-4f)
    }

}
