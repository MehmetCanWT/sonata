package dev.sonata.android

import android.content.Context
import android.net.Uri
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.AutomixPcmDecoder
import dev.sonata.android.playback.DecodedAutomixPcmWindow
import dev.sonata.android.playback.OrtAutomixRunner
import dev.sonata.android.playback.asLittleEndianFloatBuffer
import dev.sonata.android.playback.toLittleEndianBytes
import dev.sonata.android.ui.i18n.resolveSonataStrings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidAutomixModelsStatus
import uniffi.sonata_android.AndroidBeatThisMel
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import uniffi.sonata_android.AndroidUmxhqStft
import java.io.File
import java.nio.file.Files

class AutomixPreferencesAndFallbackTest {

    private fun testTrack(id: String, album: String) = AndroidTrack(
        id = id,
        title = "Track $id",
        artist = "Test Artist",
        album = album,
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = false,
    )

    @Test
    fun automixEnabledDefaultsToFalseAndSurvivesSecretFreeBackupRoundTrip() {
        val defaults = SonataSettingsState()
        assertFalse(defaults.automixEnabled)

        val enabledState = defaults.copy(
            automixEnabled = true,
            crossfadeEnabled = true,
            crossfadeSeconds = 8,
        )
        val backupJson = SonataPreferences.formatBackupJson(
            current = enabledState,
            offsets = emptyMap(),
            exportedAtMs = 1_700_000_000_000L,
        )
        assertTrue(backupJson.contains("\"automix_enabled\": true"))
        assertFalse(backupJson.contains("discord_session_credential"))
        assertFalse(backupJson.contains("ytm_session"))

        val parsed = SonataPreferences.parseBackupJson(backupJson)
        assertNotNull(parsed)
        assertTrue(parsed!!.first.automixEnabled)
        assertTrue(parsed.first.crossfadeEnabled)
        assertEquals(8, parsed.first.crossfadeSeconds)

        val disabledJson = SonataPreferences.formatBackupJson(
            current = defaults,
            offsets = emptyMap(),
            exportedAtMs = 1_700_000_000_000L,
        )
        val parsedDisabled = SonataPreferences.parseBackupJson(disabledJson)
        assertNotNull(parsedDisabled)
        assertFalse(parsedDisabled!!.first.automixEnabled)
    }

    @Test
    fun automixEngineFallsBackWhenDisabled() = runTest {
        val gateway = FakeAutomixGateway()
        val engine = AndroidAutomixEngine(gateway = gateway)

        val plan = engine.planTransition(
            context = null,
            automixEnabled = false,
            configuredCrossfadeSecs = 6,
            videoMode = false,
            repeatMode = 0,
            shuffle = false,
            currentIndex = 0,
            nextIndex = 1,
            currentTrack = testTrack("test-track-1", "Album A"),
            nextTrack = testTrack("test-track-2", "Album B"),
            outgoingDurationSecs = 180.0,
            incomingDurationSecs = 180.0,
            outgoingLocalUri = null,
            incomingLocalUri = null,
        )

        assertEquals(AndroidAutomixEngine.KIND_PLAIN_CROSSFADE_FALLBACK, plan.kind)
        assertEquals(6.0, plan.overlapSecs, 1e-6)
        assertEquals(174.0, plan.outCueSecs, 1e-6)
        assertEquals(1, gateway.planCalls.size)
        assertFalse(gateway.planCalls.single().automixEnabled)
    }

    @Test
    fun automixEngineFallsBackWhenModelsNotDownloaded() = runTest {
        val gateway = FakeAutomixGateway().apply {
            modelsStatus = AndroidAutomixModelsStatus(
                ready = false,
                downloading = false,
                modelsDir = "/tmp/missing-models",
                totalBytes = 0uL,
                presentFiles = emptyList(),
                lastError = null,
            )
            planTransitionHandler = { call ->
                assertNull(call.outgoingAnalysis)
                assertNull(call.incomingAnalysis)
                uniffi.sonata_android.AndroidTransitionPlan(
                    kind = AndroidAutomixEngine.KIND_PLAIN_CROSSFADE_FALLBACK,
                    outCueSecs = call.outgoingDurationSecs - call.configuredCrossfadeSecs.toDouble(),
                    inCueSecs = 0.0,
                    overlapSecs = call.configuredCrossfadeSecs.toDouble(),
                    tempoRatio = 1.0,
                    tempoRampStartRatio = 1.0,
                    vocalClashAvoided = false,
                    outBpm = null,
                    inBpm = null,
                    loopMixBars = null,
                    loopStartSecs = null,
                    loopEndSecs = null,
                    reason = "missing_track_analysis",
                )
            }
        }
        val engine = AndroidAutomixEngine(gateway = gateway)

        val plan = engine.planTransition(
            context = null,
            automixEnabled = true,
            configuredCrossfadeSecs = 8,
            videoMode = false,
            repeatMode = 0,
            shuffle = false,
            currentIndex = 0,
            nextIndex = 1,
            currentTrack = testTrack("test-track-1", "Album A"),
            nextTrack = testTrack("test-track-2", "Album B"),
            outgoingDurationSecs = 180.0,
            incomingDurationSecs = 180.0,
            outgoingLocalUri = null,
            incomingLocalUri = null,
            outgoingLocalPath = "/tmp/test-1.flac",
            incomingLocalPath = "/tmp/test-2.flac",
        )

        assertEquals(AndroidAutomixEngine.KIND_PLAIN_CROSSFADE_FALLBACK, plan.kind)
        assertEquals("missing_track_analysis", plan.reason)
        assertEquals(8.0, plan.overlapSecs, 1e-6)
    }

    @Test
    fun automixEngineFallsBackWhenGatewayOrInferenceThrows() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_automix_test_models").toFile()
        try {
            File(modelsDir, "beat_this_final0_q8.onnx").writeBytes(byteArrayOf(1, 2, 3))
            File(modelsDir, "vocals_umxhq_int8.onnx").writeBytes(byteArrayOf(4, 5, 6))

            val failingRunner = object : OrtAutomixRunner {
                override fun runBeatThis(
                    modelFile: File,
                    mel: AndroidBeatThisMel,
                ): Pair<List<Float>, List<Float>> {
                    error("synthetic ORT inference failure")
                }

                override fun runUmxhqVocals(modelFile: File, stft: AndroidUmxhqStft): ByteArray {
                    error("synthetic ORT inference failure")
                }
            }
            val fakeDecoder = object : AutomixPcmDecoder {
                override suspend fun decodeWindow(
                    context: Context?,
                    mediaUri: Uri?,
                    mediaPath: String?,
                    isOutro: Boolean,
                    knownDurationSecs: Double?,
                ): DecodedAutomixPcmWindow = DecodedAutomixPcmWindow(
                    mono22050 = FloatArray(22_050) { 0.1f },
                    stereo44100 = FloatArray(44_100 * 2) { 0.1f },
                    windowStartSecs = if (isOutro) 135.0 else 0.0,
                    windowDurationSecs = 45.0,
                    fullDurationSecs = 180.0,
                )
            }

            val gateway = FakeAutomixGateway().apply {
                modelsStatus = AndroidAutomixModelsStatus(
                    ready = true,
                    downloading = false,
                    modelsDir = modelsDir.absolutePath,
                    totalBytes = 6uL,
                    presentFiles = listOf("beat_this_final0_q8.onnx", "vocals_umxhq_int8.onnx"),
                    lastError = null,
                )
            }
            val inferenceFailEngine = AndroidAutomixEngine(
                gateway = gateway,
                ortRunner = failingRunner,
                pcmDecoder = fakeDecoder,
            )
            val inferenceFallback = inferenceFailEngine.planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 6,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("test-track-1", "Album A"),
                nextTrack = testTrack("test-track-2", "Album B"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/test-1.flac",
                incomingLocalPath = "/tmp/test-2.flac",
            )
            assertEquals(AndroidAutomixEngine.KIND_PLAIN_CROSSFADE_FALLBACK, inferenceFallback.kind)

            // Also verify gateway failure during cache/planning falls back cleanly without throwing.
            gateway.automixStatusHandler = { error("gateway unavailable") }
            gateway.getCachedTrackAnalysisHandler = { error("cache unavailable") }
            gateway.planTransitionHandler = { error("planner unavailable") }
            val gatewayFallback = inferenceFailEngine.planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 6,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("test-track-1", "Album A"),
                nextTrack = testTrack("test-track-2", "Album B"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
            )
            assertEquals(AndroidAutomixEngine.KIND_PLAIN_CROSSFADE_FALLBACK, gatewayFallback.kind)
            assertEquals("gateway_unavailable_fallback", gatewayFallback.reason)
            assertEquals(6.0, gatewayFallback.overlapSecs, 1e-6)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun automixEngineAnalyzesLocalTracksCachesAndPlansBeatAlignedCrossfade() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_automix_ready_models").toFile()
        try {
            File(modelsDir, "beat_this_final0_q8.onnx").writeBytes(byteArrayOf(1, 2, 3))
            File(modelsDir, "vocals_umxhq_int8.onnx").writeBytes(byteArrayOf(4, 5, 6))

            var ortCalls = 0
            val fakeRunner = object : OrtAutomixRunner {
                override fun runBeatThis(
                    modelFile: File,
                    mel: AndroidBeatThisMel,
                ): Pair<List<Float>, List<Float>> {
                    ortCalls += 1
                    val frames = mel.frames.toInt().coerceAtLeast(1)
                    return List(frames) { 0f } to List(frames) { 0f }
                }

                override fun runUmxhqVocals(modelFile: File, stft: AndroidUmxhqStft): ByteArray {
                    ortCalls += 1
                    val count = stft.data.size / 4
                    val out = FloatArray(count) { 0.05f }
                    val encoded = out.toLittleEndianBytes()
                    val decoded = encoded.asLittleEndianFloatBuffer()
                    assertEquals(count, decoded.remaining())
                    return encoded
                }
            }
            val fakeDecoder = object : AutomixPcmDecoder {
                override suspend fun decodeWindow(
                    context: Context?,
                    mediaUri: Uri?,
                    mediaPath: String?,
                    isOutro: Boolean,
                    knownDurationSecs: Double?,
                ): DecodedAutomixPcmWindow = DecodedAutomixPcmWindow(
                    mono22050 = FloatArray(22_050) { 0.1f },
                    stereo44100 = FloatArray(44_100 * 2) { 0.1f },
                    windowStartSecs = if (isOutro) 135.0 else 0.0,
                    windowDurationSecs = 45.0,
                    fullDurationSecs = 180.0,
                )
            }

            val gateway = FakeAutomixGateway().apply {
                modelsStatus = AndroidAutomixModelsStatus(
                    ready = true,
                    downloading = false,
                    modelsDir = modelsDir.absolutePath,
                    totalBytes = 6uL,
                    presentFiles = listOf("beat_this_final0_q8.onnx", "vocals_umxhq_int8.onnx"),
                    lastError = null,
                )
                decodeBeatsHandler = { _, _ ->
                    uniffi.sonata_android.AndroidDecodedBeats(
                        bpm = 120.0,
                        beatsSecs = (0..80).map { it * 0.5 },
                        downbeatsSecs = (0..20).map { it * 2.0 },
                    )
                }
                beatThisMelHandler = {
                    AndroidBeatThisMel(frames = 10u, nMels = 128u, data = ByteArray(10 * 128 * 4))
                }
                umxhqStftHandler = {
                    AndroidUmxhqStft(frames = 10u, channels = 2u, freqBins = 2049u, data = ByteArray(10 * 2 * 2049 * 4))
                }
                planTransitionHandler = { call ->
                    assertNotNull(call.outgoingAnalysis)
                    assertNotNull(call.incomingAnalysis)
                    uniffi.sonata_android.AndroidTransitionPlan(
                        kind = AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE,
                        outCueSecs = 172.0,
                        inCueSecs = 0.0,
                        overlapSecs = 8.0,
                        tempoRatio = 1.0,
                        tempoRampStartRatio = 1.0,
                        vocalClashAvoided = false,
                        outBpm = 120.0,
                        inBpm = 120.0,
                        loopMixBars = null,
                        loopStartSecs = null,
                        loopEndSecs = null,
                        reason = "beat_aligned",
                    )
                }
            }

            val engine = AndroidAutomixEngine(
                gateway = gateway,
                ortRunner = fakeRunner,
                pcmDecoder = fakeDecoder,
            )
            val plan = engine.planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 8,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("test-track-1", "Album A"),
                nextTrack = testTrack("test-track-2", "Album B"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/test-1.flac",
                incomingLocalPath = "/tmp/test-2.flac",
            )

            assertEquals(AndroidAutomixEngine.KIND_BEAT_ALIGNED_CROSSFADE, plan.kind)
            assertEquals(4, ortCalls) // 2 models x 2 tracks
            assertNotNull(gateway.savedAnalyses["test-track-1"])
            assertNotNull(gateway.savedAnalyses["test-track-2"])
            assertTrue(gateway.savedAnalyses["test-track-1"]!!.beatsSecs.last() >= 135.0)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun automixEnabledWithZeroCrossfadeUsesDefaultOverlapAndUnknownDurationReturnsTransientBypass() = runTest {
        val gateway = FakeAutomixGateway()
        val engine = AndroidAutomixEngine(gateway = gateway)

        val defaultOverlapPlan = engine.planTransition(
            context = null,
            automixEnabled = true,
            configuredCrossfadeSecs = 0,
            videoMode = false,
            repeatMode = 0,
            shuffle = false,
            currentIndex = 0,
            nextIndex = 1,
            currentTrack = testTrack("test-track-1", "Album A"),
            nextTrack = testTrack("test-track-2", "Album B"),
            outgoingDurationSecs = 180.0,
            incomingDurationSecs = 180.0,
            outgoingLocalUri = null,
            incomingLocalUri = null,
        )
        assertEquals(AndroidAutomixEngine.KIND_PLAIN_CROSSFADE_FALLBACK, defaultOverlapPlan.kind)
        assertEquals(AndroidAutomixEngine.DEFAULT_AUTOMIX_OVERLAP_SECS.toDouble(), defaultOverlapPlan.overlapSecs, 1e-6)
        assertEquals(180.0 - AndroidAutomixEngine.DEFAULT_AUTOMIX_OVERLAP_SECS, defaultOverlapPlan.outCueSecs, 1e-6)

        val unknownDurationPlan = engine.planTransition(
            context = null,
            automixEnabled = true,
            configuredCrossfadeSecs = 0,
            videoMode = false,
            repeatMode = 0,
            shuffle = false,
            currentIndex = 0,
            nextIndex = 1,
            currentTrack = testTrack("test-track-1", "Album A"),
            nextTrack = testTrack("test-track-2", "Album B"),
            outgoingDurationSecs = 0.0,
            incomingDurationSecs = 180.0,
            outgoingLocalUri = null,
            incomingLocalUri = null,
        )
        assertEquals(AndroidAutomixEngine.KIND_BYPASS, unknownDurationPlan.kind)
        assertEquals(AndroidAutomixEngine.REASON_AWAITING_DURATION, unknownDurationPlan.reason)
    }

    @Test
    fun automixLocalizationProvidesNonEmptyEnTrRuStrings() {
        listOf(AppLanguage.ENGLISH, AppLanguage.TURKISH, AppLanguage.RUSSIAN).forEach { lang ->
            val strings = resolveSonataStrings(lang)
            assertTrue(strings.automixTitle.isNotBlank())
            assertTrue(strings.automixDesc.isNotBlank())
            assertTrue(strings.automixModelsLabel.isNotBlank())
            assertTrue(strings.automixModelsReady.isNotBlank())
            assertTrue(strings.automixModelsMissing.isNotBlank())
            assertTrue(strings.automixModelsDownloading.isNotBlank())
            assertTrue(strings.automixDownloadModels.isNotBlank())
            assertTrue(strings.automixDeleteModels.isNotBlank())
            assertTrue(strings.automixModelsFallbackHint.isNotBlank())
        }
    }

    @Test
    fun mergeTrackAnalysesSplicesOutroVocalsWhenIncomingSizeDoesNotExceedExisting() {
        val existing = AndroidTrackAnalysis(
            trackId = "test-track-1",
            analysisVersion = 1u,
            durationSecs = 180.0,
            bpm = 120.0,
            beatsSecs = listOf(1.0, 2.0, 3.0, 140.0, 141.0),
            downbeatsSecs = listOf(1.0, 140.0),
            vocalActivity = List(180) { 0.1f },
            introEndSecs = 15.0,
            outroStartSecs = null,
            loudnessRmsDb = -12.0,
            analyzedAt = 100L,
        )
        val incoming = AndroidTrackAnalysis(
            trackId = "test-track-1",
            analysisVersion = 1u,
            durationSecs = 180.0,
            bpm = 120.0,
            beatsSecs = listOf(135.0, 136.0, 179.0),
            downbeatsSecs = listOf(135.0),
            vocalActivity = List(135) { 0f } + List(45) { 0.85f },
            introEndSecs = null,
            outroStartSecs = 165.0,
            loudnessRmsDb = -12.0,
            analyzedAt = 200L,
        )

        val merged = AndroidAutomixEngine.mergeTrackAnalyses(
            existing = existing,
            incoming = incoming,
            isOutro = true,
        )

        assertEquals(180, merged.vocalActivity.size)
        for (i in 0 until 135) {
            assertEquals(0.1f, merged.vocalActivity[i], 1e-6f)
        }
        for (i in 135 until 180) {
            assertEquals(0.85f, merged.vocalActivity[i], 1e-6f)
        }
        assertEquals(listOf(1.0, 2.0, 3.0, 135.0, 136.0, 179.0), merged.beatsSecs)
        assertEquals(listOf(1.0, 135.0), merged.downbeatsSecs)
        assertEquals(165.0, merged.outroStartSecs ?: -1.0, 1e-6)
    }
}
