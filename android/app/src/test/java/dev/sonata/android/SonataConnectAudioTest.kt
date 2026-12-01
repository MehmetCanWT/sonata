package dev.sonata.android

import dev.sonata.android.connect.ConnectAudioDevice
import dev.sonata.android.connect.ConnectAudioPipeline
import dev.sonata.android.connect.ConnectAudioSettings
import dev.sonata.android.connect.ConnectClientException
import dev.sonata.android.connect.ConnectCommand
import dev.sonata.android.connect.ConnectError
import dev.sonata.android.connect.ConnectStateSnapshot
import dev.sonata.android.connect.ConnectTrackSnapshot
import dev.sonata.android.connect.SonataConnectClient
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianSonataStrings
import dev.sonata.android.ui.i18n.TurkishSonataStrings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SonataConnectAudioTest {

    @Test
    fun `new remote audio ConnectCommands roundtrip JSON with exact wire keys`() {
        val setEqFull = ConnectCommand.SetEqualizer(
            enabled = true,
            preset = "Bass Boost",
            bandsDb = listOf(4.5f, 2.5f, 0f, 0.5f, 1.0f),
        )
        val eqJson = JSONObject(setEqFull.toJson())
        assertEquals("set_equalizer", eqJson.getString("command"))
        assertTrue(eqJson.getBoolean("enabled"))
        assertEquals("Bass Boost", eqJson.getString("preset"))
        assertEquals(5, eqJson.getJSONArray("bands_db").length())
        assertEquals(setEqFull, ConnectCommand.fromJson(setEqFull.toJson()))

        val setEqToggleOnly = ConnectCommand.SetEqualizer(enabled = false)
        val eqToggleJson = JSONObject(setEqToggleOnly.toJson())
        assertEquals("set_equalizer", eqToggleJson.getString("command"))
        assertFalse(eqToggleJson.getBoolean("enabled"))
        assertFalse(eqToggleJson.has("preset"))
        assertFalse(eqToggleJson.has("bands_db"))
        assertEquals(setEqToggleOnly, ConnectCommand.fromJson(setEqToggleOnly.toJson()))

        val eqWithExplicitNulls = ConnectCommand.fromJson(
            """{"command":"set_equalizer","enabled":true,"preset":null,"bands_db":null}""",
        )
        assertEquals(ConnectCommand.SetEqualizer(enabled = true, preset = null, bandsDb = null), eqWithExplicitNulls)

        val setNorm = ConnectCommand.SetNormalization("replaygain_track")
        val normJson = JSONObject(setNorm.toJson())
        assertEquals("set_normalization", normJson.getString("command"))
        assertEquals("replaygain_track", normJson.getString("mode"))
        assertEquals(setNorm, ConnectCommand.fromJson(setNorm.toJson()))

        val setDevice = ConnectCommand.SetAudioDevice("alsa_output.usb-Test_DAC-00.analog-stereo")
        val devJson = JSONObject(setDevice.toJson())
        assertEquals("set_audio_device", devJson.getString("command"))
        assertEquals("alsa_output.usb-Test_DAC-00.analog-stereo", devJson.getString("device"))
        assertEquals(setDevice, ConnectCommand.fromJson(setDevice.toJson()))

        val setExclusive = ConnectCommand.SetAudioExclusive(enabled = true)
        val exclJson = JSONObject(setExclusive.toJson())
        assertEquals("set_audio_exclusive", exclJson.getString("command"))
        assertTrue(exclJson.getBoolean("enabled"))
        assertEquals(setExclusive, ConnectCommand.fromJson(setExclusive.toJson()))
    }

    @Test
    fun `ConnectStateSnapshot parses audio_settings and audio_pipeline from Rust wire JSON and roundtrips`() {
        val rustWireJson = """
            {
              "device_id": "test-desktop-1",
              "device_name": "Sonata Linux",
              "playing": true,
              "paused": false,
              "track_id": "test-track-1",
              "title": "Test Track",
              "artist": "Test Artist",
              "album": "Test Album",
              "thumbnail_url": null,
              "position_secs": 31.25,
              "duration_secs": 210.0,
              "volume": 85,
              "shuffle": false,
              "repeat_mode": "Off",
              "queue": [],
              "current_index": 0,
              "updated_at_unix": 1700000500,
              "audio_settings": {
                "eq_enabled": true,
                "eq_preset": "Warm Desk",
                "eq_bands_db": [3.0, 1.5, 0.0, -0.5, 1.0],
                "custom_eq_presets": ["Warm Desk", "Studio Flat"],
                "normalization_mode": "replaygain_album",
                "audio_device": "alsa_output.usb-Test_DAC-00",
                "audio_exclusive": true,
                "audio_devices": [
                  {"name": "auto", "description": "Default"},
                  {"name": "alsa_output.usb-Test_DAC-00", "description": "USB Reference DAC"}
                ]
              },
              "audio_pipeline": {
                "source_label": "YouTube Music",
                "delivery": "stream",
                "codec": "opus",
                "bitrate_kbps": 251,
                "input_sample_rate_hz": 48000,
                "input_bit_depth": 24,
                "input_channels": 2,
                "output_sample_rate_hz": 48000,
                "output_bit_depth": 24,
                "output_channels": 2,
                "resampled": false,
                "active_ao": "pipewire",
                "active_device": "alsa_output.usb-Test_DAC-00",
                "audio_exclusive": true,
                "exclusive_supported": true,
                "bit_transparent_dsp": false,
                "dsp_stages": ["Equalizer (Warm Desk)", "ReplayGain (Album)"]
              }
            }
        """.trimIndent()

        val parsed = ConnectStateSnapshot.fromJson(rustWireJson)
        assertNotNull(parsed)
        val settings = parsed!!.audioSettings
        assertNotNull(settings)
        assertTrue(settings!!.eqEnabled)
        assertEquals("Warm Desk", settings.eqPreset)
        assertEquals(listOf(3.0f, 1.5f, 0.0f, -0.5f, 1.0f), settings.eqBandsDb)
        assertEquals(listOf("Warm Desk", "Studio Flat"), settings.customEqPresets)
        assertEquals("replaygain_album", settings.normalizationMode)
        assertEquals("alsa_output.usb-Test_DAC-00", settings.audioDevice)
        assertTrue(settings.audioExclusive)
        assertEquals(
            listOf(
                ConnectAudioDevice("auto", "Default"),
                ConnectAudioDevice("alsa_output.usb-Test_DAC-00", "USB Reference DAC"),
            ),
            settings.audioDevices,
        )

        val pipeline = parsed.audioPipeline
        assertNotNull(pipeline)
        assertEquals("YouTube Music", pipeline!!.sourceLabel)
        assertEquals("stream", pipeline.delivery)
        assertEquals("opus", pipeline.codec)
        assertEquals(251, pipeline.bitrateKbps)
        assertEquals(48_000, pipeline.inputSampleRateHz)
        assertEquals(24, pipeline.inputBitDepth)
        assertEquals(2, pipeline.inputChannels)
        assertEquals(48_000, pipeline.outputSampleRateHz)
        assertEquals(24, pipeline.outputBitDepth)
        assertEquals(2, pipeline.outputChannels)
        assertFalse(pipeline.resampled)
        assertEquals("pipewire", pipeline.activeAo)
        assertEquals("alsa_output.usb-Test_DAC-00", pipeline.activeDevice)
        assertTrue(pipeline.audioExclusive)
        assertTrue(pipeline.exclusiveSupported)
        assertFalse(pipeline.bitTransparentDsp)
        assertEquals(listOf("Equalizer (Warm Desk)", "ReplayGain (Album)"), pipeline.dspStages)

        val roundtripped = ConnectStateSnapshot.fromJson(parsed.toJson())
        assertNotNull(roundtripped)
        assertEquals(settings, roundtripped!!.audioSettings)
        assertEquals(pipeline, roundtripped.audioPipeline)
    }

    @Test
    fun `ConnectStateSnapshot handles legacy snapshots without audio fields and nullable pipeline metrics`() {
        val legacyJson = """
            {
              "device_id": "test-legacy-1",
              "device_name": "Legacy Host",
              "playing": false,
              "paused": true,
              "position_secs": 10.0,
              "duration_secs": 120.0,
              "volume": 50,
              "queue": [],
              "updated_at_unix": 1700000100
            }
        """.trimIndent()
        val legacy = ConnectStateSnapshot.fromJson(legacyJson)
        assertNotNull(legacy)
        assertNull(legacy!!.audioSettings)
        assertNull(legacy.audioPipeline)

        val explicitNullJson = """
            {
              "device_id": "test-legacy-2",
              "device_name": "Null Fields Host",
              "is_playing": true,
              "position_ms": 5000,
              "duration_ms": 90000,
              "volume": 0.6,
              "queue": [],
              "audio_settings": null,
              "audio_pipeline": {
                "source_label": "Offline Download",
                "delivery": "offline",
                "codec": "flac",
                "bitrate_kbps": null,
                "input_sample_rate_hz": 96000,
                "input_bit_depth": null,
                "input_channels": 2,
                "output_sample_rate_hz": 48000,
                "output_bit_depth": null,
                "output_channels": 2,
                "resampled": true,
                "active_ao": "alsa",
                "active_device": "auto",
                "audio_exclusive": false,
                "exclusive_supported": false,
                "bit_transparent_dsp": true,
                "dsp_stages": []
              }
            }
        """.trimIndent()
        val withNullMetrics = ConnectStateSnapshot.fromJson(explicitNullJson)
        assertNotNull(withNullMetrics)
        assertNull(withNullMetrics!!.audioSettings)
        val pipe = withNullMetrics.audioPipeline
        assertNotNull(pipe)
        assertNull(pipe!!.bitrateKbps)
        assertNull(pipe.inputBitDepth)
        assertNull(pipe.outputBitDepth)
        assertTrue(pipe.resampled)
        assertTrue(pipe.bitTransparentDsp)
        assertTrue(pipe.dspStages.isEmpty())

        val snapshotWithTrack = ConnectStateSnapshot(
            deviceId = "test-desktop-2",
            deviceName = "Test Desktop",
            isPlaying = true,
            positionMs = 1_000L,
            durationMs = 10_000L,
            volume = 0.5f,
            activeTrack = ConnectTrackSnapshot("test-track-2", "Track Two", "Test Artist"),
            audioSettings = ConnectAudioSettings(),
            audioPipeline = ConnectAudioPipeline(),
        )
        val decoded = ConnectStateSnapshot.fromJson(snapshotWithTrack.toJson())
        assertEquals(snapshotWithTrack.audioSettings, decoded?.audioSettings)
        assertEquals(snapshotWithTrack.audioPipeline, decoded?.audioPipeline)
    }

    @Test
    fun `remote audio pipeline and control strings are complete across English, Turkish, and Russian`() {
        val en = EnglishSonataStrings
        val tr = TurkishSonataStrings
        val ru = RussianSonataStrings

        listOf(en, tr, ru).forEach { s ->
            assertTrue(s.connectRemoteAudioPipeline.isNotBlank())
            assertTrue(s.connectRemoteAudioControls.isNotBlank())
            assertTrue(s.connectRemoteRateNative.isNotBlank())
            assertTrue(s.connectRemoteRateResampled.isNotBlank())
            assertTrue(s.connectRemoteDspLabel.isNotBlank())
            assertTrue(s.connectRemoteBitTransparent.isNotBlank())
            assertTrue(s.connectRemoteOutputDevice.isNotBlank())
            assertTrue(s.connectRemoteAudioDriver.isNotBlank())
            assertTrue(s.connectRemoteDeviceAuto.isNotBlank())
            assertTrue(s.connectRemoteExclusiveMode.isNotBlank())
            assertTrue(s.connectRemoteExclusiveModeDesc.isNotBlank())
            assertTrue(s.connectRemoteExclusiveActive.isNotBlank())
            assertTrue(s.connectRemoteExclusiveShared.isNotBlank())
            assertTrue(s.connectRemoteExclusiveUnsupported.isNotBlank())
            assertTrue(s.connectRemoteUnknownValue.isNotBlank())
            assertTrue(s.connectRemoteChannelsMono.isNotBlank())
            assertTrue(s.connectRemoteChannelsStereo.isNotBlank())
            assertTrue(s.connectRemoteChannelsMulti(6).contains("6"))
        }

        assertNotEquals(en.connectRemoteAudioPipeline, tr.connectRemoteAudioPipeline)
        assertNotEquals(en.connectRemoteAudioPipeline, ru.connectRemoteAudioPipeline)
        assertNotEquals(en.connectRemoteAudioControls, tr.connectRemoteAudioControls)
        assertNotEquals(en.connectRemoteAudioControls, ru.connectRemoteAudioControls)
    }

    @Test
    fun `SonataConnectClient validateBaseUrl restricts HTTP requests to safe LAN IP literals`() {
        assertEquals(
            "http://192.168.1.42:45389",
            SonataConnectClient.validateBaseUrl("http://192.168.1.42:45389/"),
        )
        assertEquals(
            "http://127.0.0.1:45389",
            SonataConnectClient.validateBaseUrl("http://127.0.0.1:45389"),
        )
        assertEquals(
            "http://[::1]:45389",
            SonataConnectClient.validateBaseUrl("http://[::1]:45389"),
        )

        val rejectedUrls = listOf(
            "http://8.8.8.8:45389",
            "http://169.254.169.254:80",
            "http://example.com:45389",
            "http://user@192.168.1.42:45389",
            "ftp://192.168.1.42:45389",
        )
        rejectedUrls.forEach { badUrl ->
            var caught: ConnectClientException? = null
            try {
                SonataConnectClient.validateBaseUrl(badUrl)
            } catch (e: ConnectClientException) {
                caught = e
            }
            assertEquals("Expected CONNECTION_FAILED for $badUrl", ConnectError.CONNECTION_FAILED, caught?.error)
        }
    }
}
