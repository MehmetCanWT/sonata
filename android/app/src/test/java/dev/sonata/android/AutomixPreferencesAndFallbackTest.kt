package dev.sonata.android

import android.content.Context
import android.net.Uri
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.computeSettingsReactions
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.AutomixPcmDecoder
import dev.sonata.android.playback.CADENCE_MODEL_FILENAME
import dev.sonata.android.playback.CadenceInferenceResult
import dev.sonata.android.playback.DecodedAutomixPcmWindow
import dev.sonata.android.playback.MOTIF_MODEL_FILENAME
import dev.sonata.android.playback.MOTIF_MODEL_VERSION
import dev.sonata.android.playback.SonataModelsRunner
import dev.sonata.android.playback.SonataOnnxModelOwner
import dev.sonata.android.playback.VERSE_MODEL_FILENAME
import dev.sonata.android.playback.VerseInferenceResult
import dev.sonata.android.playback.asLittleEndianFloatBuffer
import dev.sonata.android.playback.toLittleEndianBytes
import dev.sonata.android.playback.verifiedFileFor
import dev.sonata.android.ui.i18n.resolveSonataStrings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidSonataMel
import uniffi.sonata_android.AndroidSonataModelEntryStatus
import uniffi.sonata_android.AndroidSonataModelKind
import uniffi.sonata_android.AndroidSonataModelsStatus
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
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
            modelsStatus = AndroidSonataModelsStatus(
                modelsDir = "/tmp/missing-models",
                allVerified = false,
                totalBytes = 0uL,
                models = emptyList(),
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
                    outCamelotKey = null,
                    inCamelotKey = null,
                    harmonicCompatible = null,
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
            File(modelsDir, CADENCE_MODEL_FILENAME).writeBytes(byteArrayOf(1, 2, 3))
            File(modelsDir, MOTIF_MODEL_FILENAME).writeBytes(byteArrayOf(4, 5, 6))

            val failingRunner = object : SonataModelsRunner {
                override suspend fun runMotif(
                    modelFile: File,
                    mel: AndroidSonataMel,
                ): uniffi.sonata_android.AndroidMotifAnalysis = error("synthetic Motif failure")

                override suspend fun runCadence(
                    modelFile: File,
                    mel: AndroidSonataMel,
                ): CadenceInferenceResult = error("synthetic Cadence failure")

                override suspend fun runVerse(
                    modelFile: File,
                    mel16k: uniffi.sonata_android.AndroidVerseMel,
                ): VerseInferenceResult = error("synthetic Verse failure")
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
                    windowStartSecs = if (isOutro) 135.0 else 0.0,
                    windowDurationSecs = 45.0,
                    fullDurationSecs = 180.0,
                )
            }

            val gateway = FakeAutomixGateway().apply {
                modelsStatus = AndroidSonataModelsStatus(
                    modelsDir = modelsDir.absolutePath,
                    allVerified = true,
                    totalBytes = 6uL,
                    models = listOf(
                        AndroidSonataModelEntryStatus(
                            kind = AndroidSonataModelKind.CADENCE,
                            filename = CADENCE_MODEL_FILENAME,
                            path = File(modelsDir, CADENCE_MODEL_FILENAME).absolutePath,
                            verified = true,
                            sizeBytes = 3uL,
                            error = null,
                        ),
                        AndroidSonataModelEntryStatus(
                            kind = AndroidSonataModelKind.MOTIF,
                            filename = MOTIF_MODEL_FILENAME,
                            path = File(modelsDir, MOTIF_MODEL_FILENAME).absolutePath,
                            verified = true,
                            sizeBytes = 3uL,
                            error = null,
                        ),
                    ),
                )
            }
            val inferenceFailEngine = AndroidAutomixEngine(
                gateway = gateway,
                modelsRunner = failingRunner,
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
            gateway.sonataModelsStatusHandler = { error("gateway unavailable") }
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
            File(modelsDir, CADENCE_MODEL_FILENAME).writeBytes(byteArrayOf(1, 2, 3))
            File(modelsDir, MOTIF_MODEL_FILENAME).writeBytes(byteArrayOf(4, 5, 6))

            var cadenceCalls = 0
            var motifCalls = 0
            val fakeRunner = object : SonataModelsRunner {
                override suspend fun runMotif(
                    modelFile: File,
                    mel: AndroidSonataMel,
                ): uniffi.sonata_android.AndroidMotifAnalysis {
                    motifCalls += 1
                    return uniffi.sonata_android.AndroidMotifAnalysis(
                        modelVersion = MOTIF_MODEL_VERSION,
                        embedding = List(64) { 0.1f },
                        moodScores = listOf(0.5f, 0.5f, 0.5f, 0.5f),
                        genreScores = List(20) { 0.05f },
                    )
                }

                override suspend fun runCadence(
                    modelFile: File,
                    mel: AndroidSonataMel,
                ): CadenceInferenceResult {
                    cadenceCalls += 1
                    val frames = mel.frames.toInt().coerceAtLeast(1)
                    return CadenceInferenceResult(
                        vocalActivity = List(frames) { 0.1f },
                        sectionEnergy = List(frames) { 0.5f },
                        camelotProbs = List(24) { if (it == 7) 0.9f else 0.01f },
                    )
                }

                override suspend fun runVerse(
                    modelFile: File,
                    mel16k: uniffi.sonata_android.AndroidVerseMel,
                ): VerseInferenceResult = VerseInferenceResult(emptyList(), 0)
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
                    windowStartSecs = if (isOutro) 135.0 else 0.0,
                    windowDurationSecs = 45.0,
                    fullDurationSecs = 180.0,
                )
            }

            val gateway = FakeAutomixGateway().apply {
                modelsStatus = AndroidSonataModelsStatus(
                    modelsDir = modelsDir.absolutePath,
                    allVerified = true,
                    totalBytes = 6uL,
                    models = listOf(
                        AndroidSonataModelEntryStatus(
                            kind = AndroidSonataModelKind.MOTIF,
                            filename = MOTIF_MODEL_FILENAME,
                            path = File(modelsDir, MOTIF_MODEL_FILENAME).absolutePath,
                            verified = true,
                            sizeBytes = 3uL,
                            error = null,
                        ),
                        AndroidSonataModelEntryStatus(
                            kind = AndroidSonataModelKind.CADENCE,
                            filename = CADENCE_MODEL_FILENAME,
                            path = File(modelsDir, CADENCE_MODEL_FILENAME).absolutePath,
                            verified = true,
                            sizeBytes = 3uL,
                            error = null,
                        ),
                    ),
                )
                decodeCadenceHandler = {
                    uniffi.sonata_android.AndroidCadenceDecoded(
                        bpm = 120.0,
                        beatsSecs = (0..80).map { it * 0.5 },
                        downbeatsSecs = (0..20).map { it * 2.0 },
                        vocalActivity = List(45) { 0.1f },
                        introEndSecs = 4.0,
                        outroStartSecs = 40.0,
                        loudnessRmsDb = -10.5,
                        camelotKey = "8A",
                    )
                }
                sonataMelHandler = {
                    AndroidSonataMel(frames = 10u, nMels = 128u, data = ByteArray(10 * 128 * 4))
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
                        outCamelotKey = "8A",
                        inCamelotKey = "8A",
                        harmonicCompatible = true,
                        reason = "beat_aligned_harmonic_vocal_clear",
                    )
                }
            }

            val engine = AndroidAutomixEngine(
                gateway = gateway,
                modelsRunner = fakeRunner,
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
            assertEquals(2, cadenceCalls)
            assertEquals(2, motifCalls)
            assertNotNull(gateway.savedAnalyses["test-track-1"])
            assertNotNull(gateway.savedAnalyses["test-track-2"])
            assertEquals("8A", gateway.savedAnalyses["test-track-1"]!!.camelotKey)
            assertEquals(2, gateway.savedMotifs.size)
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
            assertTrue(strings.aiModelsHeader.isNotBlank())
            assertTrue(strings.aiModelsFooter.isNotBlank())
            assertTrue(strings.aiModelsCadenceTitle.isNotBlank())
            assertTrue(strings.aiModelsCadenceDesc.isNotBlank())
            assertTrue(strings.aiModelsMotifTitle.isNotBlank())
            assertTrue(strings.aiModelsMotifDesc.isNotBlank())
            assertTrue(strings.aiModelsVerseTitle.isNotBlank())
            assertTrue(strings.aiModelsVerseDesc.isNotBlank())
            assertTrue(strings.aiModelsStatusVerified.isNotBlank())
            assertTrue(strings.aiModelsStatusMissing.isNotBlank())
            assertTrue(strings.mixingCadenceBadge.isNotBlank())
            assertTrue(strings.lyricsVerseBadge.isNotBlank())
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
            camelotKey = null,
            modelVersion = null,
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
            camelotKey = "8A",
            modelVersion = 1u,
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

    private fun readyDecoder() = object : AutomixPcmDecoder {
        override suspend fun decodeWindow(
            context: Context?,
            mediaUri: Uri?,
            mediaPath: String?,
            isOutro: Boolean,
            knownDurationSecs: Double?,
        ): DecodedAutomixPcmWindow = DecodedAutomixPcmWindow(
            mono22050 = FloatArray(22_050) { 0.1f },
            windowStartSecs = if (isOutro) 135.0 else 0.0,
            windowDurationSecs = 45.0,
            fullDurationSecs = 180.0,
        )
    }

    private fun readyGateway(
        modelsDir: File,
        entries: List<AndroidSonataModelEntryStatus>,
        allVerified: Boolean = false,
    ) = FakeAutomixGateway().apply {
        modelsStatus = AndroidSonataModelsStatus(
            modelsDir = modelsDir.absolutePath,
            allVerified = allVerified,
            totalBytes = entries.sumOf { it.sizeBytes },
            models = entries,
        )
        sonataMelHandler = {
            AndroidSonataMel(frames = 10u, nMels = 128u, data = ByteArray(10 * 128 * 4))
        }
        decodeCadenceHandler = {
            uniffi.sonata_android.AndroidCadenceDecoded(
                bpm = 120.0,
                beatsSecs = (0..80).map { it * 0.5 },
                downbeatsSecs = (0..20).map { it * 2.0 },
                vocalActivity = List(45) { 0.1f },
                introEndSecs = 4.0,
                outroStartSecs = 40.0,
                loudnessRmsDb = -10.5,
                camelotKey = "8A",
            )
        }
    }

    @Test
    fun perModelIsolationAllowsMotifAndCadenceIndependently() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_model_isolation").toFile()
        try {
            val motifFile = File(modelsDir, MOTIF_MODEL_FILENAME).apply { writeBytes(byteArrayOf(1, 2)) }
            val cadenceFile = File(modelsDir, CADENCE_MODEL_FILENAME).apply { writeBytes(byteArrayOf(3, 4)) }
            val motifEntry = AndroidSonataModelEntryStatus(
                kind = AndroidSonataModelKind.MOTIF,
                filename = MOTIF_MODEL_FILENAME,
                path = motifFile.absolutePath,
                verified = true,
                sizeBytes = 2uL,
                error = null,
            )
            val cadenceEntry = AndroidSonataModelEntryStatus(
                kind = AndroidSonataModelKind.CADENCE,
                filename = CADENCE_MODEL_FILENAME,
                path = cadenceFile.absolutePath,
                verified = true,
                sizeBytes = 2uL,
                error = null,
            )

            // 1. Verse missing (allVerified = false) -> Motif & Cadence BOTH still run.
            var cadenceCalls = 0
            var motifCalls = 0
            val savedKinds = mutableListOf<AndroidSonataModelKind>()
            val runner = object : SonataModelsRunner {
                override suspend fun runMotif(modelFile: File, mel: AndroidSonataMel): uniffi.sonata_android.AndroidMotifAnalysis {
                    motifCalls += 1
                    return uniffi.sonata_android.AndroidMotifAnalysis(
                        modelVersion = MOTIF_MODEL_VERSION,
                        embedding = List(64) { 0.1f },
                        moodScores = List(4) { 0.25f },
                        genreScores = List(20) { 0.05f },
                    )
                }

                override suspend fun runCadence(modelFile: File, mel: AndroidSonataMel): CadenceInferenceResult {
                    cadenceCalls += 1
                    return CadenceInferenceResult(
                        vocalActivity = List(10) { 0.1f },
                        sectionEnergy = List(10) { 0.5f },
                        camelotProbs = List(24) { 0.04f },
                    )
                }

                override suspend fun runVerse(modelFile: File, mel16k: uniffi.sonata_android.AndroidVerseMel): VerseInferenceResult =
                    VerseInferenceResult(emptyList(), 0)
            }

            val gwBoth = readyGateway(modelsDir, listOf(motifEntry, cadenceEntry), allVerified = false)
            assertNull(gwBoth.modelsStatus.verifiedFileFor(AndroidSonataModelKind.VERSE))
            assertNotNull(gwBoth.modelsStatus.verifiedFileFor(AndroidSonataModelKind.MOTIF))
            assertNotNull(gwBoth.modelsStatus.verifiedFileFor(AndroidSonataModelKind.CADENCE))

            AndroidAutomixEngine(gwBoth, runner, readyDecoder(), onAnalysisSaved = { savedKinds.add(it) }).planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 8,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("t1", "A"),
                nextTrack = testTrack("t2", "B"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/1.flac",
                incomingLocalPath = "/tmp/2.flac",
            )
            assertEquals(2, cadenceCalls)
            assertEquals(2, motifCalls)
            assertEquals(2, savedKinds.count { it == AndroidSonataModelKind.MOTIF })
            assertEquals(2, savedKinds.count { it == AndroidSonataModelKind.CADENCE })

            // 2. Motif missing -> Cadence still runs.
            cadenceCalls = 0
            motifCalls = 0
            val gwCadenceOnly = readyGateway(modelsDir, listOf(cadenceEntry), allVerified = false)
            AndroidAutomixEngine(gwCadenceOnly, runner, readyDecoder()).planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 8,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("t3", "C"),
                nextTrack = testTrack("t4", "D"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/3.flac",
                incomingLocalPath = "/tmp/4.flac",
            )
            assertEquals(2, cadenceCalls)
            assertEquals(0, motifCalls)

            // 3. Cadence missing -> Motif still runs.
            cadenceCalls = 0
            motifCalls = 0
            val gwMotifOnly = readyGateway(modelsDir, listOf(motifEntry), allVerified = false)
            AndroidAutomixEngine(gwMotifOnly, runner, readyDecoder()).planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 8,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("t5", "E"),
                nextTrack = testTrack("t6", "F"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/5.flac",
                incomingLocalPath = "/tmp/6.flac",
            )
            assertEquals(0, cadenceCalls)
            assertEquals(2, motifCalls)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun motifDisabledSkipsMotifInferenceDuringAutomixPlan() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_motif_off").toFile()
        try {
            val motifFile = File(modelsDir, MOTIF_MODEL_FILENAME).apply { writeBytes(byteArrayOf(1, 2)) }
            val cadenceFile = File(modelsDir, CADENCE_MODEL_FILENAME).apply { writeBytes(byteArrayOf(3, 4)) }
            var motifCalls = 0
            var cadenceCalls = 0
            val runner = object : SonataModelsRunner {
                override suspend fun runMotif(modelFile: File, mel: AndroidSonataMel): uniffi.sonata_android.AndroidMotifAnalysis {
                    motifCalls += 1
                    return uniffi.sonata_android.AndroidMotifAnalysis(MOTIF_MODEL_VERSION, List(64) { 0f }, List(4) { 0f }, List(20) { 0f })
                }

                override suspend fun runCadence(modelFile: File, mel: AndroidSonataMel): CadenceInferenceResult {
                    cadenceCalls += 1
                    return CadenceInferenceResult(List(10) { 0f }, List(10) { 0f }, List(24) { 0f })
                }

                override suspend fun runVerse(modelFile: File, mel16k: uniffi.sonata_android.AndroidVerseMel): VerseInferenceResult =
                    VerseInferenceResult(emptyList(), 0)
            }
            val gw = readyGateway(
                modelsDir,
                listOf(
                    AndroidSonataModelEntryStatus(AndroidSonataModelKind.MOTIF, MOTIF_MODEL_FILENAME, motifFile.absolutePath, true, 2uL, null),
                    AndroidSonataModelEntryStatus(AndroidSonataModelKind.CADENCE, CADENCE_MODEL_FILENAME, cadenceFile.absolutePath, true, 2uL, null),
                ),
                allVerified = true,
            )

            AndroidAutomixEngine(gw, runner, readyDecoder()).planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 8,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("t1", "A"),
                nextTrack = testTrack("t2", "B"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/1.flac",
                incomingLocalPath = "/tmp/2.flac",
                motifEnabled = false,
            )

            assertEquals(2, cadenceCalls)
            assertEquals(0, motifCalls)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun cachedCadenceStillRunsMissingMotifWithoutRerunningCadence() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_motif_backfill").toFile()
        try {
            val motifFile = File(modelsDir, MOTIF_MODEL_FILENAME).apply { writeBytes(byteArrayOf(1, 2)) }
            val cadenceFile = File(modelsDir, CADENCE_MODEL_FILENAME).apply { writeBytes(byteArrayOf(3, 4)) }
            var motifCalls = 0
            var cadenceCalls = 0
            val savedKinds = mutableListOf<AndroidSonataModelKind>()
            val runner = object : SonataModelsRunner {
                override suspend fun runMotif(modelFile: File, mel: AndroidSonataMel): uniffi.sonata_android.AndroidMotifAnalysis {
                    motifCalls += 1
                    return uniffi.sonata_android.AndroidMotifAnalysis(MOTIF_MODEL_VERSION, List(64) { 0.2f }, List(4) { 0.25f }, List(20) { 0.05f })
                }

                override suspend fun runCadence(modelFile: File, mel: AndroidSonataMel): CadenceInferenceResult {
                    cadenceCalls += 1
                    return CadenceInferenceResult(List(10) { 0f }, List(10) { 0f }, List(24) { 0f })
                }

                override suspend fun runVerse(modelFile: File, mel16k: uniffi.sonata_android.AndroidVerseMel): VerseInferenceResult =
                    VerseInferenceResult(emptyList(), 0)
            }
            val gw = readyGateway(
                modelsDir,
                listOf(
                    AndroidSonataModelEntryStatus(AndroidSonataModelKind.MOTIF, MOTIF_MODEL_FILENAME, motifFile.absolutePath, true, 2uL, null),
                    AndroidSonataModelEntryStatus(AndroidSonataModelKind.CADENCE, CADENCE_MODEL_FILENAME, cadenceFile.absolutePath, true, 2uL, null),
                ),
                allVerified = true,
            ).apply {
                cachedAnalyses["t1"] = AndroidTrackAnalysis(
                    trackId = "t1",
                    analysisVersion = 1u,
                    durationSecs = 180.0,
                    bpm = 120.0,
                    beatsSecs = listOf(140.0, 140.5, 175.0),
                    downbeatsSecs = listOf(140.0),
                    vocalActivity = List(180) { 0.1f },
                    introEndSecs = null,
                    outroStartSecs = 160.0,
                    loudnessRmsDb = -10.0,
                    camelotKey = "8A",
                    modelVersion = 1u,
                    analyzedAt = 100L,
                )
                cachedAnalyses["t2"] = AndroidTrackAnalysis(
                    trackId = "t2",
                    analysisVersion = 1u,
                    durationSecs = 180.0,
                    bpm = 120.0,
                    beatsSecs = listOf(1.0, 2.0, 3.0),
                    downbeatsSecs = listOf(1.0),
                    vocalActivity = List(45) { 0.1f },
                    introEndSecs = 4.0,
                    outroStartSecs = null,
                    loudnessRmsDb = -10.0,
                    camelotKey = "8A",
                    modelVersion = 1u,
                    analyzedAt = 100L,
                )
            }

            AndroidAutomixEngine(gw, runner, readyDecoder(), onAnalysisSaved = { savedKinds.add(it) }).planTransition(
                context = null,
                automixEnabled = true,
                configuredCrossfadeSecs = 8,
                videoMode = false,
                repeatMode = 0,
                shuffle = false,
                currentIndex = 0,
                nextIndex = 1,
                currentTrack = testTrack("t1", "A"),
                nextTrack = testTrack("t2", "B"),
                outgoingDurationSecs = 180.0,
                incomingDurationSecs = 180.0,
                outgoingLocalUri = null,
                incomingLocalUri = null,
                outgoingLocalPath = "/tmp/1.flac",
                incomingLocalPath = "/tmp/2.flac",
                motifEnabled = true,
            )

            assertEquals(0, cadenceCalls)
            assertEquals(2, motifCalls)
            assertEquals(listOf(AndroidSonataModelKind.MOTIF, AndroidSonataModelKind.MOTIF), savedKinds)
            assertNotNull(gw.savedMotifs["t1"])
            assertNotNull(gw.savedMotifs["t2"])
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun rebaseWindowAnalysisClearsIntroEndSecsWhenWindowStartsAfterZero() {
        val raw = AndroidTrackAnalysis(
            trackId = "t1",
            analysisVersion = 1u,
            durationSecs = 45.0,
            bpm = 120.0,
            beatsSecs = listOf(1.0, 2.0),
            downbeatsSecs = listOf(1.0),
            vocalActivity = List(45) { 0.2f },
            introEndSecs = 4.0,
            outroStartSecs = 40.0,
            loudnessRmsDb = -11.0,
            camelotKey = "8A",
            modelVersion = 1u,
            analyzedAt = 1L,
        )

        val rebasedOutro = AndroidAutomixEngine.rebaseWindowAnalysis(raw, windowStartSecs = 135.0, fullDurationSecs = 180.0)
        assertNull(rebasedOutro.introEndSecs)
        assertEquals(175.0, rebasedOutro.outroStartSecs ?: -1.0, 1e-6)
        assertEquals(listOf(136.0, 137.0), rebasedOutro.beatsSecs)

        val rebasedIntro = AndroidAutomixEngine.rebaseWindowAnalysis(raw, windowStartSecs = 0.0, fullDurationSecs = 180.0)
        assertEquals(4.0, rebasedIntro.introEndSecs ?: -1.0, 1e-6)
    }

    @Test
    fun verseChunkedMinimumFramesMatchesRustParity() {
        assertEquals(2, SonataOnnxModelOwner.VERSE_MIN_CHUNK_FRAMES)
    }

    @Test
    fun computeSettingsReactionsDetectsMotifAndVerseTurnedOnEdgesOnly() {
        val bothOff = SonataSettingsState(motifEnabled = false, verseEnabled = false)
        val bothOn = SonataSettingsState(motifEnabled = true, verseEnabled = true)
        val motifOnly = SonataSettingsState(motifEnabled = true, verseEnabled = false)

        val initial = computeSettingsReactions(previous = null, current = bothOn)
        assertFalse(initial.motifTurnedOn)
        assertFalse(initial.verseTurnedOn)

        val turnedBothOn = computeSettingsReactions(previous = bothOff, current = bothOn)
        assertTrue(turnedBothOn.motifTurnedOn)
        assertTrue(turnedBothOn.verseTurnedOn)

        val stayedOn = computeSettingsReactions(previous = bothOn, current = bothOn)
        assertFalse(stayedOn.motifTurnedOn)
        assertFalse(stayedOn.verseTurnedOn)

        val turnedVerseOff = computeSettingsReactions(previous = bothOn, current = motifOnly)
        assertFalse(turnedVerseOff.motifTurnedOn)
        assertFalse(turnedVerseOff.verseTurnedOn)

        val turnedVerseOn = computeSettingsReactions(previous = motifOnly, current = bothOn)
        assertFalse(turnedVerseOn.motifTurnedOn)
        assertTrue(turnedVerseOn.verseTurnedOn)
    }
}
