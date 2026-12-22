package dev.sonata.android

import android.content.Context
import android.net.Uri
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.BeatThisVadAnalysisResult
import dev.sonata.android.data.InMemoryPrefsStore
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.computeSettingsReactions
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.AutomixPcmDecoder
import dev.sonata.android.playback.BEAT_THIS_MODEL_FILENAME
import dev.sonata.android.playback.BEAT_THIS_MODEL_VERSION
import dev.sonata.android.playback.BeatThisLogits
import dev.sonata.android.playback.CLAP_ANCHORS_BIN_FILENAME
import dev.sonata.android.playback.CLAP_ANCHORS_JSON_FILENAME
import dev.sonata.android.playback.CLAP_EMBEDDING_DIM
import dev.sonata.android.playback.CLAP_MODEL_FILENAME
import dev.sonata.android.playback.CLAP_MODEL_VERSION
import dev.sonata.android.playback.DecodedAutomixPcmWindow
import dev.sonata.android.playback.HF_KIND_BEAT_THIS
import dev.sonata.android.playback.HF_KIND_CLAP_AUDIO
import dev.sonata.android.playback.HF_KIND_SILERO_VAD
import dev.sonata.android.playback.HF_STATUS_FAILED
import dev.sonata.android.playback.HF_STATUS_INSTALLED
import dev.sonata.android.playback.HF_STATUS_SKIPPED_COOLDOWN
import dev.sonata.android.playback.HF_STATUS_UPDATED
import dev.sonata.android.playback.HF_STATUS_UP_TO_DATE
import dev.sonata.android.playback.SILERO_VAD_MODEL_FILENAME
import dev.sonata.android.playback.SonataHfModelsManager
import dev.sonata.android.playback.SonataModelsRunner
import dev.sonata.android.playback.SonataOnnxModelOwner
import dev.sonata.android.playback.verifiedFileFor
import dev.sonata.android.ui.i18n.resolveSonataStrings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidHfUpdateResult
import uniffi.sonata_android.AndroidSonataMel
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.AndroidTrackAnalysis
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    private fun hfStatus(
        kind: String,
        filename: String,
        installed: Boolean = true,
        verified: Boolean = true,
    ) = AndroidHfModelStatus(
        kind = kind,
        displayName = kind,
        license = if (kind == HF_KIND_CLAP_AUDIO) "Apache-2.0" else "MIT",
        hfRepo = "example/$kind",
        hfFilePath = filename,
        filename = filename,
        installed = installed,
        verified = verified,
        revisionSha = "abc12345deadbeef",
        sizeBytes = 3uL,
        lastCheckedUnix = 1_700_000_000L,
        error = null,
    )

    @Test
    fun automixAndHfPrefsRoundTrip() {
        val defaults = SonataSettingsState()
        assertFalse(defaults.automixEnabled)
        assertTrue(defaults.clapEnabled)
        assertTrue(defaults.discoveryEnabled)
        assertTrue(defaults.hfAutoUpdateModels)

        val enabledState = defaults.copy(
            automixEnabled = true,
            clapEnabled = false,
            discoveryEnabled = false,
            hfAutoUpdateModels = false,
            crossfadeEnabled = true,
            crossfadeSeconds = 8,
        )
        val backupJson = SonataPreferences.formatBackupJson(
            current = enabledState,
            offsets = emptyMap(),
            exportedAtMs = 1_700_000_000_000L,
        )
        assertTrue(backupJson.contains("\"automix_enabled\": true"))
        assertTrue(backupJson.contains("\"clap_enabled\": false"))
        assertTrue(backupJson.contains("\"discovery_enabled\": false"))
        assertTrue(backupJson.contains("\"hf_auto_update_models\": false"))
        assertFalse(backupJson.contains("discord_session_credential"))

        val parsed = SonataPreferences.parseBackupJson(backupJson)
        assertNotNull(parsed)
        assertTrue(parsed!!.first.automixEnabled)
        assertFalse(parsed.first.clapEnabled)
        assertFalse(parsed.first.discoveryEnabled)
        assertFalse(parsed.first.hfAutoUpdateModels)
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
    fun automixEngineFallsBackWhenHfModelsNotDownloaded() = runTest {
        val gateway = FakeAutomixGateway().apply {
            hfModelsStatus = emptyList()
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
        val modelsDir = Files.createTempDirectory("sonata_hf_fail_models").toFile()
        try {
            File(modelsDir, BEAT_THIS_MODEL_FILENAME).writeBytes(byteArrayOf(1, 2, 3))
            File(modelsDir, CLAP_MODEL_FILENAME).writeBytes(byteArrayOf(4, 5, 6))
            File(modelsDir, SILERO_VAD_MODEL_FILENAME).writeBytes(byteArrayOf(7, 8, 9))

            val failingRunner = object : SonataModelsRunner {
                override suspend fun runClapAudio(
                    modelFile: File,
                    inputFeatures: FloatArray,
                    frames: Int,
                    nMels: Int,
                ): FloatArray = error("synthetic CLAP failure")

                override suspend fun runBeatThis(
                    modelFile: File,
                    mel: FloatArray,
                    frames: Int,
                    nMels: Int,
                ): BeatThisLogits = error("synthetic Beat This failure")

                override suspend fun runSileroVad(
                    modelFile: File,
                    mono16k: FloatArray,
                ): FloatArray = error("synthetic Silero VAD failure")
            }
            val gateway = FakeAutomixGateway().apply {
                hfModelsStatus = listOf(
                    hfStatus(HF_KIND_CLAP_AUDIO, CLAP_MODEL_FILENAME),
                    hfStatus(HF_KIND_BEAT_THIS, BEAT_THIS_MODEL_FILENAME),
                    hfStatus(HF_KIND_SILERO_VAD, SILERO_VAD_MODEL_FILENAME),
                )
            }
            val inferenceFailEngine = AndroidAutomixEngine(
                gateway = gateway,
                modelsRunner = failingRunner,
                pcmDecoder = readyDecoder(),
                modelsDirOverride = modelsDir,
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

            gateway.hfModelsStatusHandler = { error("gateway unavailable") }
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
    fun automixEngineRunsClapBeatThisAndSileroVadAndPlansCrossfade() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_hf_ready_models").toFile()
        try {
            File(modelsDir, BEAT_THIS_MODEL_FILENAME).writeBytes(byteArrayOf(1, 2, 3))
            File(modelsDir, CLAP_MODEL_FILENAME).writeBytes(byteArrayOf(4, 5, 6))
            File(modelsDir, SILERO_VAD_MODEL_FILENAME).writeBytes(byteArrayOf(7, 8, 9))

            var clapCalls = 0
            var beatThisCalls = 0
            var vadCalls = 0
            val fakeRunner = object : SonataModelsRunner {
                override suspend fun runClapAudio(
                    modelFile: File,
                    inputFeatures: FloatArray,
                    frames: Int,
                    nMels: Int,
                ): FloatArray {
                    clapCalls += 1
                    return FloatArray(CLAP_EMBEDDING_DIM) { if (it == 0) 1f else 0f }
                }

                override suspend fun runBeatThis(
                    modelFile: File,
                    mel: FloatArray,
                    frames: Int,
                    nMels: Int,
                ): BeatThisLogits {
                    beatThisCalls += 1
                    return BeatThisLogits(
                        beatLogits = List(frames) { 0.8f },
                        downbeatLogits = List(frames) { 0.2f },
                    )
                }

                override suspend fun runSileroVad(
                    modelFile: File,
                    mono16k: FloatArray,
                ): FloatArray {
                    vadCalls += 1
                    return FloatArray(10) { 0.3f }
                }
            }

            val gateway = readyGateway(
                listOf(
                    hfStatus(HF_KIND_CLAP_AUDIO, CLAP_MODEL_FILENAME),
                    hfStatus(HF_KIND_BEAT_THIS, BEAT_THIS_MODEL_FILENAME),
                    hfStatus(HF_KIND_SILERO_VAD, SILERO_VAD_MODEL_FILENAME),
                ),
            ).apply {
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
                pcmDecoder = readyDecoder(),
                modelsDirOverride = modelsDir,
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
            assertEquals(2, beatThisCalls)
            assertEquals(2, vadCalls)
            assertEquals(2, clapCalls)
            assertNotNull(gateway.savedAnalyses["test-track-1"])
            assertNotNull(gateway.savedAnalyses["test-track-2"])
            assertEquals("8A", gateway.savedAnalyses["test-track-1"]!!.camelotKey)
            assertEquals(2, gateway.savedClapEmbeddings.size)
            assertTrue(gateway.savedAnalyses["test-track-1"]!!.beatsSecs.last() >= 135.0)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun perModelIsolationAllowsClapAndBeatThisWithoutSileroVad() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_hf_isolation").toFile()
        try {
            File(modelsDir, CLAP_MODEL_FILENAME).writeBytes(byteArrayOf(1, 2))
            File(modelsDir, BEAT_THIS_MODEL_FILENAME).writeBytes(byteArrayOf(3, 4))

            var clapCalls = 0
            var beatThisCalls = 0
            var vadCalls = 0
            val savedKinds = mutableListOf<String>()
            val runner = object : SonataModelsRunner {
                override suspend fun runClapAudio(modelFile: File, inputFeatures: FloatArray, frames: Int, nMels: Int): FloatArray {
                    clapCalls += 1
                    return FloatArray(CLAP_EMBEDDING_DIM) { 0.01f }
                }

                override suspend fun runBeatThis(modelFile: File, mel: FloatArray, frames: Int, nMels: Int): BeatThisLogits {
                    beatThisCalls += 1
                    return BeatThisLogits(List(frames) { 0.1f }, List(frames) { 0.1f })
                }

                override suspend fun runSileroVad(modelFile: File, mono16k: FloatArray): FloatArray {
                    vadCalls += 1
                    return FloatArray(5) { 0.2f }
                }
            }

            val gw = readyGateway(
                listOf(
                    hfStatus(HF_KIND_CLAP_AUDIO, CLAP_MODEL_FILENAME),
                    hfStatus(HF_KIND_BEAT_THIS, BEAT_THIS_MODEL_FILENAME),
                ),
            )
            assertNull(gw.hfModelsStatus.verifiedFileFor(modelsDir, HF_KIND_SILERO_VAD))
            assertNotNull(gw.hfModelsStatus.verifiedFileFor(modelsDir, HF_KIND_CLAP_AUDIO))
            assertNotNull(gw.hfModelsStatus.verifiedFileFor(modelsDir, HF_KIND_BEAT_THIS))

            AndroidAutomixEngine(
                gateway = gw,
                modelsRunner = runner,
                pcmDecoder = readyDecoder(),
                onAnalysisSaved = { savedKinds.add(it) },
                modelsDirOverride = modelsDir,
            ).planTransition(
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
                clapEnabled = true,
            )

            assertEquals(2, beatThisCalls)
            assertEquals(2, clapCalls)
            assertEquals(0, vadCalls)
            assertEquals(2, savedKinds.count { it == HF_KIND_CLAP_AUDIO })
            assertEquals(2, savedKinds.count { it == HF_KIND_BEAT_THIS })
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun clapDisabledSkipsClapInferenceDuringAutomixPlan() = runTest {
        val modelsDir = Files.createTempDirectory("sonata_clap_off").toFile()
        try {
            File(modelsDir, CLAP_MODEL_FILENAME).writeBytes(byteArrayOf(1, 2))
            File(modelsDir, BEAT_THIS_MODEL_FILENAME).writeBytes(byteArrayOf(3, 4))
            var clapCalls = 0
            var beatThisCalls = 0
            val runner = object : SonataModelsRunner {
                override suspend fun runClapAudio(modelFile: File, inputFeatures: FloatArray, frames: Int, nMels: Int): FloatArray {
                    clapCalls += 1
                    return FloatArray(CLAP_EMBEDDING_DIM) { 0f }
                }

                override suspend fun runBeatThis(modelFile: File, mel: FloatArray, frames: Int, nMels: Int): BeatThisLogits {
                    beatThisCalls += 1
                    return BeatThisLogits(List(frames) { 0f }, List(frames) { 0f })
                }

                override suspend fun runSileroVad(modelFile: File, mono16k: FloatArray): FloatArray =
                    FloatArray(0)
            }
            val gw = readyGateway(
                listOf(
                    hfStatus(HF_KIND_CLAP_AUDIO, CLAP_MODEL_FILENAME),
                    hfStatus(HF_KIND_BEAT_THIS, BEAT_THIS_MODEL_FILENAME),
                ),
            )

            AndroidAutomixEngine(
                gateway = gw,
                modelsRunner = runner,
                pcmDecoder = readyDecoder(),
                modelsDirOverride = modelsDir,
            ).planTransition(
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
                clapEnabled = false,
            )

            assertEquals(2, beatThisCalls)
            assertEquals(0, clapCalls)
        } finally {
            modelsDir.deleteRecursively()
        }
    }

    @Test
    fun syncAndUnloadUpdatedDropsSessionsOnlyForUpdatedOrInstalledModels() = runTest {
        val unloaded = mutableListOf<String>()
        val runner = object : SonataModelsRunner {
            override suspend fun runClapAudio(modelFile: File, inputFeatures: FloatArray, frames: Int, nMels: Int) = FloatArray(0)
            override suspend fun runBeatThis(modelFile: File, mel: FloatArray, frames: Int, nMels: Int) = BeatThisLogits(emptyList(), emptyList())
            override suspend fun runSileroVad(modelFile: File, mono16k: FloatArray) = FloatArray(0)
            override suspend fun unloadModel(kind: String) {
                unloaded.add(kind)
            }
        }
        val gw = FakeAutomixGateway().apply {
            syncHfModelsHandler = {
                listOf(
                    AndroidHfUpdateResult(HF_KIND_CLAP_AUDIO, HF_STATUS_UPDATED, "a1", "b2", 34_000_000uL, "updated"),
                    AndroidHfUpdateResult(HF_KIND_BEAT_THIS, HF_STATUS_UP_TO_DATE, "c3", "c3", 10_000_000uL, "ok"),
                    AndroidHfUpdateResult(HF_KIND_SILERO_VAD, HF_STATUS_INSTALLED, null, "d4", 600_000uL, "installed"),
                    AndroidHfUpdateResult("other_1", HF_STATUS_SKIPPED_COOLDOWN, null, null, 0uL, "cooldown"),
                    AndroidHfUpdateResult("other_2", HF_STATUS_FAILED, null, null, 0uL, "err"),
                )
            }
        }

        SonataHfModelsManager.syncAndUnloadUpdated(gw, force = false, runner = runner)
        assertEquals(listOf(HF_KIND_CLAP_AUDIO, HF_KIND_SILERO_VAD), unloaded)
    }

    @Test
    fun scoreClapAnchorsReturnsEmptyWhenMissingAndRanksFp16VectorsWhenPresent() {
        val emptyDir = Files.createTempDirectory("sonata_no_anchors").toFile()
        try {
            val emb = FloatArray(4) { if (it == 0) 1f else 0f }
            assertTrue(SonataOnnxModelOwner.shared.scoreClapAnchors(emptyDir, emb).isEmpty())

            File(emptyDir, CLAP_ANCHORS_JSON_FILENAME).writeText("""["chill","rock","jazz"]""")
            val buf = ByteBuffer.allocate(3 * 4 * 2).order(ByteOrder.LITTLE_ENDIAN)
            // fp16 1.0 = 0x3C00, fp16 0.0 = 0x0000, fp16 0.5 = 0x3800
            val rows = arrayOf(
                shortArrayOf(0x3800, 0x3800, 0x0000, 0x0000), // chill: 0.5 / sqrt(0.5)
                shortArrayOf(0x0000, 0x3C00, 0x0000, 0x0000), // rock: 0.0
                shortArrayOf(0x3C00, 0x0000, 0x0000, 0x0000), // jazz: 1.0
            )
            rows.forEach { row -> row.forEach { buf.putShort(it) } }
            File(emptyDir, CLAP_ANCHORS_BIN_FILENAME).writeBytes(buf.array())

            val scored = SonataOnnxModelOwner.shared.scoreClapAnchors(emptyDir, emb, topK = 2)
            assertEquals(2, scored.size)
            assertEquals("jazz", scored[0].label)
            assertEquals("chill", scored[1].label)
            assertEquals(1.0f, scored[0].score, 1e-3f)
        } finally {
            emptyDir.deleteRecursively()
        }
    }

    @Test
    fun automixLocalizationProvidesNonEmptyEnTrRuStrings() {
        listOf(AppLanguage.ENGLISH, AppLanguage.TURKISH, AppLanguage.RUSSIAN).forEach { lang ->
            val strings = resolveSonataStrings(lang)
            assertTrue(strings.automixTitle.isNotBlank())
            assertTrue(strings.automixDesc.isNotBlank())
            assertTrue(strings.aiModelsHeader.isNotBlank())
            assertTrue(strings.aiModelsFooter.isNotBlank())
            assertTrue(strings.aiModelsClapTitle.isNotBlank())
            assertTrue(strings.aiModelsClapDesc.isNotBlank())
            assertTrue(strings.aiModelsBeatThisTitle.isNotBlank())
            assertTrue(strings.aiModelsBeatThisDesc.isNotBlank())
            assertTrue(strings.aiModelsSileroTitle.isNotBlank())
            assertTrue(strings.aiModelsSileroDesc.isNotBlank())
            assertTrue(strings.aiModelsAutoUpdateTitle.isNotBlank())
            assertTrue(strings.aiModelsCheckUpdates.isNotBlank())
            assertTrue(strings.mixingBeatThisBadge.isNotBlank())
        }
    }

    @Test
    fun computeSettingsReactionsDetectsClapDiscoveryAndHfAutoUpdateTurnedOnEdgesOnly() {
        val allOff = SonataSettingsState(clapEnabled = false, discoveryEnabled = false, hfAutoUpdateModels = false)
        val allOn = SonataSettingsState(clapEnabled = true, discoveryEnabled = true, hfAutoUpdateModels = true)
        val clapOnly = SonataSettingsState(clapEnabled = true, discoveryEnabled = false, hfAutoUpdateModels = false)

        val initial = computeSettingsReactions(previous = null, current = allOn)
        assertFalse(initial.clapTurnedOn)
        assertFalse(initial.discoveryTurnedOn)
        assertFalse(initial.hfAutoUpdateTurnedOn)

        val turnedOn = computeSettingsReactions(previous = allOff, current = allOn)
        assertTrue(turnedOn.clapTurnedOn)
        assertTrue(turnedOn.discoveryTurnedOn)
        assertTrue(turnedOn.hfAutoUpdateTurnedOn)

        val stayedOn = computeSettingsReactions(previous = allOn, current = allOn)
        assertFalse(stayedOn.clapTurnedOn)
        assertFalse(stayedOn.discoveryTurnedOn)
        assertFalse(stayedOn.hfAutoUpdateTurnedOn)

        val turnedDiscoveryOn = computeSettingsReactions(previous = clapOnly, current = allOn)
        assertFalse(turnedDiscoveryOn.clapTurnedOn)
        assertTrue(turnedDiscoveryOn.discoveryTurnedOn)
        assertTrue(turnedDiscoveryOn.hfAutoUpdateTurnedOn)
    }

    @Test
    fun mergeTrackAnalysesSplicesOutroVocalsAndRebasesWindow() {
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
            modelVersion = BEAT_THIS_MODEL_VERSION,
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
            modelVersion = BEAT_THIS_MODEL_VERSION,
            analyzedAt = 200L,
        )

        val merged = AndroidAutomixEngine.mergeTrackAnalyses(existing, incoming, isOutro = true)
        assertEquals(180, merged.vocalActivity.size)
        assertEquals(0.1f, merged.vocalActivity[100], 1e-6f)
        assertEquals(0.85f, merged.vocalActivity[150], 1e-6f)

        val rebasedOutro = AndroidAutomixEngine.rebaseWindowAnalysis(
            analysis = incoming.copy(introEndSecs = 4.0, outroStartSecs = 40.0, beatsSecs = listOf(1.0, 2.0)),
            windowStartSecs = 135.0,
            fullDurationSecs = 180.0,
        )
        assertNull(rebasedOutro.introEndSecs)
        assertEquals(175.0, rebasedOutro.outroStartSecs ?: -1.0, 1e-6)
        assertEquals(listOf(136.0, 137.0), rebasedOutro.beatsSecs)
    }

    @Test
    fun cachedCoversWindowRejectsStaleModelVersion() {
        val stale = AndroidTrackAnalysis(
            trackId = "stale-1",
            analysisVersion = 1u,
            durationSecs = 40.0,
            bpm = 120.0,
            beatsSecs = listOf(1.0, 1.5, 2.0),
            downbeatsSecs = listOf(1.0),
            vocalActivity = List(40) { 0.1f },
            introEndSecs = 3.0,
            outroStartSecs = 35.0,
            loudnessRmsDb = -12.0,
            camelotKey = "8A",
            modelVersion = 99u,
            analyzedAt = 100L,
        )
        assertFalse(AndroidAutomixEngine.cachedCoversWindow(stale, isOutro = false, durationSecs = 40.0))
        assertFalse(AndroidAutomixEngine.cachedCoversWindow(stale.copy(modelVersion = 1u), isOutro = false, durationSecs = 40.0))
        assertFalse(AndroidAutomixEngine.cachedCoversWindow(stale.copy(modelVersion = null), isOutro = false, durationSecs = 40.0))
        assertTrue(AndroidAutomixEngine.cachedCoversWindow(stale.copy(modelVersion = BEAT_THIS_MODEL_VERSION), isOutro = false, durationSecs = 40.0))
    }

    @Test
    fun modelVersionsMatchRustCatalog() {
        assertEquals(101u, CLAP_MODEL_VERSION)
        assertEquals(201u, BEAT_THIS_MODEL_VERSION)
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

    private fun readyGateway(statuses: List<AndroidHfModelStatus>) = FakeAutomixGateway().apply {
        hfModelsStatus = statuses
        sonataMelHandler = {
            AndroidSonataMel(frames = 10u, nMels = 128u, data = ByteArray(10 * 128 * 4))
        }
        clapMelHandler = { _, _ ->
            AndroidSonataMel(frames = 10u, nMels = 64u, data = ByteArray(10 * 64 * 4))
        }
        finishBeatThisVadHandler = {
            BeatThisVadAnalysisResult(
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
}
