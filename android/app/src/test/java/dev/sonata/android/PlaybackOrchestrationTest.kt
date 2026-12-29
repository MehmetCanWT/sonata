package dev.sonata.android

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.Player
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.EndedStateTransitionGuard
import dev.sonata.android.playback.PlaybackOrchestrationController
import dev.sonata.android.playback.PlaybackOrchestratorCallbacks
import dev.sonata.android.playback.PlaybackStreamDelegate
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.playback.RateLimitPolicy
import dev.sonata.android.playback.StreamSwapPlayer
import dev.sonata.android.playback.StreamSwapResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.SonataAndroidException

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackOrchestrationTest {

    private class FakeSwapPlayer : StreamSwapPlayer {
        data class SwapCall(
            val trackId: String,
            val url: String,
            val badge: String,
            val positionMs: Long,
        )

        override var currentPositionMs: Long = 0L
        override var isPlaying: Boolean = false
        override var playWhenReady: Boolean = false

        val swapHistory = mutableListOf<SwapCall>()
        var prepareCalls: Int = 0
        var playCalls: Int = 0
        var pauseCalls: Int = 0

        override fun replaceMediaItem(
            track: AndroidTrack,
            stream: AndroidResolvedStream,
            positionMs: Long,
        ) {
            currentPositionMs = positionMs
            swapHistory += SwapCall(track.id, stream.url, stream.badge, positionMs)
        }

        override fun prepare() {
            prepareCalls += 1
        }

        override fun play() {
            playCalls += 1
            isPlaying = true
            playWhenReady = true
        }

        override fun pause() {
            pauseCalls += 1
            isPlaying = false
            playWhenReady = false
        }
    }

    private fun track(id: String, title: String = "Track $id") = AndroidTrack(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        durationSecs = 180uL,
        thumbnailUrl = null,
        liked = false,
        albumId = null,
        isExplicit = true,
    )

    private fun stream(url: String, badge: String) = AndroidResolvedStream(
        url = url,
        badge = badge,
        headers = emptyList(),
    )

    @Test
    fun playA_requestBBeforeAResolves_AFinishesLast_neverOverwritesB() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")
        val trackB = track("B")

        val gateA = CompletableDeferred<AndroidResolvedStream>()
        val gateB = CompletableDeferred<AndroidResolvedStream>()
        gateway.media.resolveStreamHandler = { t ->
            when (t.id) {
                "A" -> gateA.await()
                "B" -> gateB.await()
                else -> stream("https://stream.test/${t.id}", "OPUS 137kbps · HQ")
            }
        }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(trackA, listOf(trackA, trackB), attemptHifiUpgrade = false)
        testScheduler.runCurrent()

        orchestrator.playTrack(trackB, listOf(trackA, trackB), attemptHifiUpgrade = false)
        testScheduler.runCurrent()

        gateB.complete(stream("https://stream.test/B_fast", "OPUS 160kbps · HQ"))
        advanceUntilIdle()

        // Complete stale A after B is already playing.
        gateA.complete(stream("https://stream.test/A_stale", "AAC 128kbps · Standard"))
        advanceUntilIdle()

        assertEquals("B", orchestrator.state.value.activeTrack?.id)
        assertEquals("https://stream.test/B_fast", orchestrator.state.value.activeStream?.url)
        assertEquals(listOf("B"), player.swapHistory.map { it.trackId })
    }

    @Test
    fun replayA_whileOldAUpgradeRunning_oldUpgradeIsRejected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        val oldUpgradeStarted = CompletableDeferred<Unit>()
        val oldUpgradeGate = CompletableDeferred<AndroidResolvedStream?>()
        var upgradeCalls = 0

        gateway.media.resolveStreamHandler = {
            stream("https://stream.test/A_base", "AAC 128kbps · Standard")
        }
        gateway.media.resolveHifiUpgradeHandler = { _, _ ->
            upgradeCalls += 1
            if (upgradeCalls == 1) {
                oldUpgradeStarted.complete(Unit)
                oldUpgradeGate.await()
            } else {
                null
            }
        }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        val gen1 = orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = true)
        oldUpgradeStarted.await()

        // Replay the exact same track A while gen1's upgrade is still in flight.
        val gen2 = orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = false)
        advanceUntilIdle()

        assertTrue(gen2 > gen1)

        // Complete gen1's upgrade late — must NOT overwrite gen2's stream or badge.
        oldUpgradeGate.complete(stream("https://stream.test/A_old_upgrade", "OPUS 256kbps · Extreme"))
        advanceUntilIdle()

        assertEquals(gen2, orchestrator.state.value.generation)
        assertEquals("https://stream.test/A_base", orchestrator.state.value.activeStream?.url)
        assertEquals("AAC 128kbps · Standard", orchestrator.state.value.streamBadge)
        assertEquals(1, gateway.media.cancelledUpgradeCount.get())
    }

    @Test
    fun cancelSearchAndLyricsDuringNativeWork_dropsWorkAndPreventsStaleWrites() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        val searchStarted = CompletableDeferred<Unit>()
        val searchGate = CompletableDeferred<List<AndroidTrack>>()
        val lyricsStarted = CompletableDeferred<Unit>()
        val lyricsGate = CompletableDeferred<List<AndroidLyricLine>>()

        gateway.catalogAuth.searchSongsHandler = {
            searchStarted.complete(Unit)
            searchGate.await()
        }
        gateway.media.fetchLyricsHandler = {
            lyricsStarted.complete(Unit)
            lyricsGate.await()
        }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = false)
        advanceUntilIdle()

        orchestrator.search("slow query")
        orchestrator.fetchLyrics(trackA)
        searchStarted.await()
        lyricsStarted.await()

        orchestrator.cancelSearch()
        orchestrator.cancelLyrics()
        advanceUntilIdle()

        searchGate.complete(listOf(track("stale_result")))
        lyricsGate.complete(
            listOf(AndroidLyricLine(1.0, "Stale lyric", emptyList(), isCounterVoice = false))
        )
        advanceUntilIdle()

        assertEquals(1, gateway.catalogAuth.cancelledSearchCount.get())
        assertEquals(1, gateway.media.cancelledLyricsCount.get())
        assertTrue(orchestrator.state.value.searchResults.isEmpty())
        assertTrue(orchestrator.state.value.lyrics.isEmpty())
    }

    @Test
    fun recoverySuccess_restoresExactSavedPositionAndPlayIntent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        gateway.media.resolveStreamHandler = { stream("https://stream.test/A_v1", "OPUS 137kbps · HQ") }
        gateway.media.resolveRecoveryHandler = { stream("https://stream.test/A_recovered", "OPUS 256kbps · Extreme") }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = false)
        advanceUntilIdle()

        // Advance playback to 42_750 ms while playing, then simulate a player error.
        player.currentPositionMs = 42_750L
        player.isPlaying = true
        player.playWhenReady = true

        assertTrue(orchestrator.onPlaybackError("HTTP 403 expired"))
        advanceUntilIdle()

        val lastSwap = player.swapHistory.last()
        assertEquals("https://stream.test/A_recovered", lastSwap.url)
        assertEquals(42_750L, lastSwap.positionMs)
        assertTrue(player.isPlaying)
        assertEquals("OPUS 256kbps · Extreme", orchestrator.state.value.streamBadge)
    }

    @Test
    fun recoveryExhaustion_stopsAfterMaxAttempts_andReplayGetsFreshBudget() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        gateway.media.resolveStreamHandler = { stream("https://stream.test/A_base", "OPUS 137kbps · HQ") }
        gateway.media.resolveRecoveryHandler = { throw SonataAndroidException.Offline("network lost") }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        val gen1 = orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = false)
        advanceUntilIdle()

        assertTrue(orchestrator.onPlaybackError("err1"))
        advanceUntilIdle()
        assertEquals(1, orchestrator.recoveryBudget.attemptsFor(gen1))

        assertTrue(orchestrator.onPlaybackError("err2"))
        advanceUntilIdle()
        assertEquals(2, orchestrator.recoveryBudget.attemptsFor(gen1))

        // 3rd attempt in the same generation must be rejected (exhausted).
        assertFalse(orchestrator.onPlaybackError("err3"))
        assertTrue(orchestrator.state.value.status.startsWith("Playback stopped:"))

        // Replaying the same track A creates a new generation with a fresh recovery budget!
        gateway.media.resolveRecoveryHandler = { stream("https://stream.test/A_fresh", "OPUS 256kbps · Extreme") }
        val gen2 = orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = false)
        advanceUntilIdle()

        assertEquals(0, orchestrator.recoveryBudget.attemptsFor(gen2))
        assertTrue(orchestrator.onPlaybackError("err_after_replay"))
        advanceUntilIdle()
        assertEquals(1, orchestrator.recoveryBudget.attemptsFor(gen2))
        assertEquals("https://stream.test/A_fresh", orchestrator.state.value.activeStream?.url)
    }

    @Test
    fun hifiUpgrade_preservesPausedState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        val upgradeGate = CompletableDeferred<AndroidResolvedStream?>()
        gateway.media.resolveStreamHandler = { stream("https://stream.test/A_base", "AAC 128kbps · Standard") }
        gateway.media.resolveHifiUpgradeHandler = { _, _ -> upgradeGate.await() }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = true)
        advanceUntilIdle()

        // User pauses playback at 18_500 ms before the Hi-Fi upgrade finishes.
        player.currentPositionMs = 18_500L
        player.pause()

        upgradeGate.complete(stream("https://stream.test/A_hifi", "OPUS 256kbps · Extreme"))
        advanceUntilIdle()

        val lastSwap = player.swapHistory.last()
        assertEquals("https://stream.test/A_hifi", lastSwap.url)
        assertEquals(18_500L, lastSwap.positionMs)
        assertFalse("Hi-Fi upgrade must NOT resume playback when user paused", player.isPlaying)
        assertFalse(orchestrator.state.value.isPlaying)
        assertEquals("OPUS 256kbps · Extreme", orchestrator.state.value.streamBadge)
    }

    @Test
    fun hifiUpgrade_preservesPlayingStateAndPosition() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        val upgradeGate = CompletableDeferred<AndroidResolvedStream?>()
        gateway.media.resolveStreamHandler = { stream("https://stream.test/A_base", "AAC 128kbps · Standard") }
        gateway.media.resolveHifiUpgradeHandler = { _, _ -> upgradeGate.await() }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = true)
        advanceUntilIdle()

        player.currentPositionMs = 31_200L
        player.isPlaying = true
        player.playWhenReady = true

        upgradeGate.complete(stream("https://stream.test/A_hifi", "OPUS 256kbps · Extreme"))
        advanceUntilIdle()

        val lastSwap = player.swapHistory.last()
        assertEquals("https://stream.test/A_hifi", lastSwap.url)
        assertEquals(31_200L, lastSwap.positionMs)
        assertTrue(player.isPlaying)
        assertTrue(orchestrator.state.value.isPlaying)
        assertEquals("OPUS 256kbps · Extreme", orchestrator.state.value.streamBadge)
    }

    @Test
    fun failedUpgrade_leavesBaseStreamRunningUntouched() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A")

        gateway.media.resolveStreamHandler = { stream("https://stream.test/A_base", "OPUS 137kbps · HQ") }
        gateway.media.resolveHifiUpgradeHandler = { _, _ -> throw SonataAndroidException.Timeout("timed out") }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(trackA, listOf(trackA), attemptHifiUpgrade = true)
        advanceUntilIdle()

        assertEquals(1, player.swapHistory.size)
        assertEquals("https://stream.test/A_base", orchestrator.state.value.activeStream?.url)
        assertEquals("OPUS 137kbps · HQ", orchestrator.state.value.streamBadge)
        assertTrue(player.isPlaying)
        assertFalse(orchestrator.state.value.isUpgradingQuality)
    }

    @Test
    fun endOfTrackWithNextItem_keepsForegroundAliveAcrossFourTrackBoundaries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val guard = EndedStateTransitionGuard()
        val queue = listOf(track("T1"), track("T2"), track("T3"), track("T4"), track("T5"))

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            endedGuard = guard,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(queue[0], queue, attemptHifiUpgrade = false)
        advanceUntilIdle()
        assertEquals("T1", orchestrator.state.value.activeTrack?.id)

        // Cross 4 consecutive track boundaries: T1->T2->T3->T4->T5.
        for (expectedIdx in 1..4) {
            val reportedState = orchestrator.onUnderlyingPlaybackEnded()
            assertEquals(
                "Pending next track must keep foreground service in STATE_BUFFERING, not STATE_ENDED",
                Player.STATE_BUFFERING,
                reportedState,
            )
            assertTrue(guard.isSuppressingEnded)
            advanceUntilIdle()
            assertEquals(queue[expectedIdx].id, orchestrator.state.value.activeTrack?.id)
            assertEquals(expectedIdx, orchestrator.state.value.queueIndex)
            assertFalse("Suppression clears once next track loads", guard.isSuppressingEnded)
            assertTrue(player.isPlaying)
        }
    }

    @Test
    fun genuineEndOfQueue_reachesStateEndedAndReleasesForegroundState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val guard = EndedStateTransitionGuard()
        val onlyTrack = track("FINAL")

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            endedGuard = guard,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )
        orchestrator.setQueueOptions(
            repeatMode = Player.REPEAT_MODE_OFF,
            shuffleEnabled = false,
            autoplayEnabled = false,
        )

        orchestrator.playTrack(onlyTrack, listOf(onlyTrack), attemptHifiUpgrade = false)
        advanceUntilIdle()

        val reportedState = orchestrator.onUnderlyingPlaybackEnded()
        assertEquals(Player.STATE_ENDED, reportedState)
        assertFalse(guard.isSuppressingEnded)
        assertFalse(orchestrator.state.value.isPlaying)

        // Also verify pause / stop / clear unconditionally drop suppression.
        guard.onUnderlyingPlaybackStateChanged(Player.STATE_ENDED, hasPendingNextTransition = true)
        assertTrue(guard.isSuppressingEnded)
        guard.onPlayWhenReadyChanged(false)
        assertFalse(guard.isSuppressingEnded)
    }

    @Test
    fun shuffleNextPrevious_keepQueueIndexCorrect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val queue = listOf(track("Q0"), track("Q1"), track("Q2"), track("Q3"))

        // Deterministic RNG: enabling shuffle shuffles ONCE with current track pinned at index 0;
        // subsequent next/prev transitions step strictly linearly (+1 / -1) so prev returns to exact prior track.
        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            random = kotlin.random.Random(42),
        )

        orchestrator.playTrack(queue[0], queue, attemptHifiUpgrade = false)
        advanceUntilIdle()
        assertEquals(0, orchestrator.state.value.queueIndex)

        // Sequential next: 0 -> 1.
        assertTrue(orchestrator.nextTrack())
        advanceUntilIdle()
        assertEquals(1, orchestrator.state.value.queueIndex)
        assertEquals("Q1", orchestrator.state.value.activeTrack?.id)

        // Previous at position 500 ms: 1 -> 0.
        player.currentPositionMs = 500L
        assertTrue(orchestrator.prevTrack())
        advanceUntilIdle()
        assertEquals(0, orchestrator.state.value.queueIndex)

        // Previous past 3s restarts current track (does not change index).
        player.currentPositionMs = 5_000L
        assertFalse(orchestrator.prevTrack())
        assertEquals(0, orchestrator.state.value.queueIndex)

        // Shuffle enabled: shuffles once keeping Q0 at index 0; next steps linearly (0 -> 1 -> 2) and prev returns 2 -> 1.
        orchestrator.setQueueOptions(shuffleEnabled = true)
        val shuffledOrder = orchestrator.state.value.queue.map { it.id }
        assertEquals("Q0", shuffledOrder[0])
        assertEquals(0, orchestrator.state.value.queueIndex)

        assertTrue(orchestrator.nextTrack())
        advanceUntilIdle()
        assertEquals(1, orchestrator.state.value.queueIndex)
        assertEquals(shuffledOrder[1], orchestrator.state.value.activeTrack?.id)

        assertTrue(orchestrator.nextTrack())
        advanceUntilIdle()
        assertEquals(2, orchestrator.state.value.queueIndex)
        assertEquals(shuffledOrder[2], orchestrator.state.value.activeTrack?.id)

        player.currentPositionMs = 500L
        assertTrue(orchestrator.prevTrack())
        advanceUntilIdle()
        assertEquals(1, orchestrator.state.value.queueIndex)
        assertEquals(shuffledOrder[1], orchestrator.state.value.activeTrack?.id)
    }

    @Test
    fun teardown_resetsStaticQueueBridgeWithNoRetainedCallbacks() {
        val coordinator = AudioPipelineCoordinator()
        assertFalse(coordinator.hasActiveQueueCallbacks())

        val sentinel = Any()
        coordinator.setQueueCallbacks(
            QueueCallbacks(
                canSkipNext = { sentinel.hashCode() != 0 },
                canSkipPrevious = { sentinel.hashCode() != 0 },
                shouldAutoAdvanceOnEnd = { sentinel.hashCode() != 0 },
                onSkipNext = { assertTrue(sentinel.hashCode() != 0) },
                onSkipPrevious = { assertTrue(sentinel.hashCode() != 0) },
                onPlayFromEmpty = { assertTrue(sentinel.hashCode() != 0) },
                onTrackEnded = { assertTrue(sentinel.hashCode() != 0) },
            ),
        )
        assertTrue(coordinator.hasActiveQueueCallbacks())

        coordinator.clearQueueCallbacks()
        assertFalse("Teardown must release every static QueueCallbacks closure", coordinator.hasActiveQueueCallbacks())
        assertFalse(coordinator.queueCallbacks.canSkipNext())
        assertFalse(coordinator.queueCallbacks.canSkipPrevious())
        assertFalse(coordinator.queueCallbacks.shouldAutoAdvanceOnEnd())
    }

    @Test
    fun rateLimitPolicy_dependsOnTypedFfiErrorNotMessageSubstrings() {
        val typedWithRetry = SonataAndroidException.RateLimited(
            retryAfterSecs = 90uL,
            reason = "slow down",
        )
        assertEquals(90_000L, RateLimitPolicy.backoffMsFor(typedWithRetry, defaultBackoffMs = 60_000L))

        val typedDefault = SonataAndroidException.RateLimited(
            retryAfterSecs = null,
            reason = "slow down",
        )
        assertEquals(60_000L, RateLimitPolicy.backoffMsFor(typedDefault, defaultBackoffMs = 60_000L))

        // Generic exception containing "429" substring must NOT trigger rate-limit backoff.
        val generic429 = RuntimeException("HTTP 429 too many requests")
        assertNull(RateLimitPolicy.backoffMsFor(generic429, defaultBackoffMs = 60_000L))
    }

    @Test
    fun gateway_endlessRadioQueue_receivesSeedPlaylistExcludeAndPreferredArtists() = runTest {
        val gateway = TestCompositeEngineGateway()
        var capturedSeeds: List<String> = emptyList()
        var capturedPlaylistId: String? = null
        var capturedExcludes: List<String> = emptyList()
        var capturedPreferredArtists: List<String> = emptyList()

        gateway.catalogAuth.fetchEndlessRadioQueueHandler = { seeds, playlistId, excludes, artists ->
            capturedSeeds = seeds
            capturedPlaylistId = playlistId
            capturedExcludes = excludes
            capturedPreferredArtists = artists
            listOf(track("R1"), track("R2"))
        }

        val result = gateway.fetchEndlessRadioQueue(
            seedVideoIds = listOf("S1", "S2"),
            playlistId = "PL123",
            excludeVideoIds = listOf("E1"),
            preferredArtists = listOf("Artist A", "Artist B"),
        )

        assertEquals(listOf("R1", "R2"), result.map { it.id })
        assertEquals(listOf("S1", "S2"), capturedSeeds)
        assertEquals("PL123", capturedPlaylistId)
        assertEquals(listOf("E1"), capturedExcludes)
        assertEquals(listOf("Artist A", "Artist B"), capturedPreferredArtists)
    }

    @Test
    fun explicitCounterpartMatch_cancelsBaseStreamDeferredWithoutStalling() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val cleanTrack = track("clean_1", "Clean Song").copy(isExplicit = false)
        val explicitTrack = track("explicit_1", "Explicit Song").copy(isExplicit = true)
        var baseCancelled = false

        gateway.media.resolveStreamHandler = { t ->
            if (t.id == cleanTrack.id) {
                try {
                    kotlinx.coroutines.awaitCancellation()
                } finally {
                    baseCancelled = true
                }
            } else {
                stream("https://stream.test/explicit_1", "OPUS 160kbps · HQ")
            }
        }
        gateway.catalogAuth.resolveExplicitCounterpartHandler = { explicitTrack }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )

        orchestrator.playTrack(cleanTrack, listOf(cleanTrack), attemptHifiUpgrade = false)
        advanceUntilIdle()

        assertTrue("Base stream resolution must be cancelled on explicit upgrade", baseCancelled)
        assertEquals(explicitTrack.id, orchestrator.state.value.activeTrack?.id)
        assertEquals("https://stream.test/explicit_1", player.swapHistory.last().url)
    }

    @Test
    fun playbackService_sessionActivityAndNotificationContract_usesImmutableLauncherAndMoonIcon() {
        assertEquals(R.drawable.ic_sonata_moon, PlaybackService.NOTIFICATION_SMALL_ICON_RES)
        assertEquals(
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
            PlaybackService.SESSION_ACTIVITY_INTENT_FLAGS,
        )
        assertTrue((PlaybackService.SESSION_ACTIVITY_INTENT_FLAGS and Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0)
        assertTrue((PlaybackService.SESSION_ACTIVITY_INTENT_FLAGS and Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0)
        assertEquals(
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            PlaybackService.SESSION_ACTIVITY_PENDING_INTENT_FLAGS,
        )
        assertTrue((PlaybackService.SESSION_ACTIVITY_PENDING_INTENT_FLAGS and PendingIntent.FLAG_IMMUTABLE) != 0)
    }

    @Test
    fun repeatAll_loopsThreeTrackPlaylistOnNaturalEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val tracks = listOf(track("t1"), track("t2"), track("t3"))

        gateway.media.resolveStreamHandler = { t ->
            stream("https://stream.test/${t.id}", "OPUS 160kbps · HQ")
        }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
        )
        orchestrator.setQueueOptions(
            repeatMode = Player.REPEAT_MODE_ALL,
            shuffleEnabled = false,
            autoplayEnabled = false,
        )

        orchestrator.playTrack(tracks[0], tracks, attemptHifiUpgrade = false)
        advanceUntilIdle()
        assertEquals("t1", orchestrator.state.value.activeTrack?.id)

        orchestrator.onUnderlyingPlaybackEnded()
        advanceUntilIdle()
        assertEquals("t2", orchestrator.state.value.activeTrack?.id)

        orchestrator.onUnderlyingPlaybackEnded()
        advanceUntilIdle()
        assertEquals("t3", orchestrator.state.value.activeTrack?.id)

        orchestrator.onUnderlyingPlaybackEnded()
        advanceUntilIdle()
        assertEquals("t1", orchestrator.state.value.activeTrack?.id)
        assertEquals(0, orchestrator.state.value.queueIndex)
    }

    @Test
    fun repeatAllWithShuffle_reshufflesOnCycleWrapAndNeverRepeatsLastTrack() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val tracks = (1..5).map { i -> track("t$i") }

        gateway.media.resolveStreamHandler = { t ->
            stream("https://stream.test/${t.id}", "OPUS 160kbps · HQ")
        }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuth = gateway.catalogAuth,
            media = gateway.media,
            player = player,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            random = kotlin.random.Random(11),
        )
        orchestrator.playTrack(tracks[0], tracks, attemptHifiUpgrade = false)
        advanceUntilIdle()
        orchestrator.setQueueOptions(
            repeatMode = Player.REPEAT_MODE_ALL,
            shuffleEnabled = true,
            autoplayEnabled = false,
        )
        val cycle1 = orchestrator.state.value.queue.map { it.id }
        val lastOfCycle1 = cycle1.last()

        repeat(tracks.size - 1) {
            orchestrator.onUnderlyingPlaybackEnded()
            advanceUntilIdle()
        }
        assertEquals(lastOfCycle1, orchestrator.state.value.activeTrack?.id)

        // Wrapping past the end of cycle 1 must reshuffle into a new cycle starting on a different track.
        orchestrator.onUnderlyingPlaybackEnded()
        advanceUntilIdle()
        val cycle2 = orchestrator.state.value.queue.map { it.id }
        assertEquals(0, orchestrator.state.value.queueIndex)
        assertEquals(cycle1.toSet(), cycle2.toSet())
        assertTrue(cycle2.first() != lastOfCycle1)
        assertTrue(cycle2 != cycle1)
    }

    @Test
    fun queueAwarePlayerLogicalRepeatListener_declaresExplicitForwardersForMedia3DefaultMethods() {
        val listenerClass = Class.forName("dev.sonata.android.playback.QueueAwarePlayer\$LogicalRepeatListener")
        val declaredNames = listenerClass.declaredMethods.map { it.name }.toSet()
        val required = listOf(
            "onEvents",
            "onPlaybackStateChanged",
            "onIsPlayingChanged",
            "onPositionDiscontinuity",
            "onTimelineChanged",
            "onMediaItemTransition",
            "onAvailableCommandsChanged",
            "onPlayerError",
            "onRepeatModeChanged",
        )
        for (method in required) {
            assertTrue(
                "LogicalRepeatListener must explicitly declare $method to avoid Kotlin Java-default delegation trap",
                method in declaredNames,
            )
        }
    }

    @Test
    fun productionDelegateAndUpgradeSwapper_driveCallbacksAndEnforceGenerationGuards() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val gateway = TestCompositeEngineGateway()
        val player = FakeSwapPlayer()
        val trackA = track("A", "Track A").copy(isExplicit = false)
        val explicitA = track("A_explicit", "Track A (Explicit)").copy(isExplicit = true)

        val events = mutableListOf<String>()
        val upgradeGate = CompletableDeferred<AndroidResolvedStream?>()

        val delegate = object : PlaybackStreamDelegate {
            override suspend fun resolveBaseStream(
                media: MediaStreamGateway,
                track: AndroidTrack,
                cachedStream: AndroidResolvedStream?,
            ): Result<AndroidResolvedStream> =
                Result.success(stream("https://stream.test/${track.id}_base", "AAC 128kbps · Standard"))

            override suspend fun resolveExplicitCounterpart(
                catalogAuth: CatalogAuthGateway,
                track: AndroidTrack,
            ): AndroidTrack = explicitA

            override suspend fun resolveUpgradeStream(
                media: MediaStreamGateway,
                track: AndroidTrack,
                currentStream: AndroidResolvedStream,
            ): AndroidResolvedStream? = upgradeGate.await()

            override suspend fun resolveRecoveryStream(
                media: MediaStreamGateway,
                track: AndroidTrack,
            ): Result<AndroidResolvedStream> =
                Result.success(stream("https://stream.test/${track.id}_recovered", "OPUS 256kbps · Extreme"))
        }

        val callbacks = object : PlaybackOrchestratorCallbacks {
            override fun onExplicitCounterpartMatched(
                generation: Long,
                originalTrack: AndroidTrack,
                explicitTrack: AndroidTrack,
                upgradedQueue: List<AndroidTrack>,
            ) {
                events += "explicit:${originalTrack.id}->${explicitTrack.id}@$generation"
            }

            override fun onStreamSwapCommitted(
                generation: Long,
                track: AndroidTrack,
                stream: AndroidResolvedStream,
                queue: List<AndroidTrack>,
                queueIndex: Int,
                positionMs: Long,
                playIntent: Boolean,
            ) {
                events += "commit:${track.id}:${stream.badge}@$generation"
            }

            override fun onUpgradeStateChanged(generation: Long, track: AndroidTrack, upgrading: Boolean) {
                events += "upgrading:${track.id}:$upgrading@$generation"
            }

            override fun onUpgradeSwapCommitted(
                generation: Long,
                track: AndroidTrack,
                upgradedStream: AndroidResolvedStream,
                positionMs: Long,
                playIntent: Boolean,
            ) {
                events += "upgradeCommit:${track.id}:${upgradedStream.badge}@$positionMs"
            }

            override fun onRecoveryAttemptStarted(generation: Long, track: AndroidTrack, attempt: Int) {
                events += "recStart:${track.id}:$attempt"
            }

            override fun onRecoverySwapCommitted(
                generation: Long,
                track: AndroidTrack,
                recoveredStream: AndroidResolvedStream,
                positionMs: Long,
                playIntent: Boolean,
            ) {
                events += "recCommit:${track.id}:${recoveredStream.badge}@$positionMs"
            }
        }

        val orchestrator = PlaybackOrchestrationController(
            scope = this,
            catalogAuthProvider = { gateway.catalogAuth },
            mediaProvider = { gateway.media },
            playerProvider = { player },
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            streamDelegate = delegate,
            callbacks = callbacks,
            upgradeSwapper = { track, upgraded, stillCurrent ->
                if (!stillCurrent()) null
                else {
                    player.replaceMediaItem(track, upgraded, 19_250L)
                    StreamSwapResult(applied = true, positionMs = 19_250L, playIntent = true)
                }
            },
        )

        val gen1 = orchestrator.prepareNewGeneration(trackA, listOf(trackA), 0, "Resolving")
        orchestrator.executeOnlineStreamPlayback(
            generation = gen1,
            track = trackA,
            queue = listOf(trackA),
            queueIndex = 0,
            initialPositionMs = 0L,
            attemptHifiUpgrade = true,
        )
        advanceUntilIdle()

        assertTrue("explicit:A->A_explicit@$gen1" in events)
        assertTrue("commit:A_explicit:AAC 128kbps · Standard@$gen1" in events)
        assertTrue("upgrading:A_explicit:true@$gen1" in events)

        upgradeGate.complete(stream("https://stream.test/A_explicit_flac", "FLAC 980kbps · Lossless"))
        advanceUntilIdle()

        assertTrue("upgradeCommit:A_explicit:FLAC 980kbps · Lossless@19250" in events)
        assertTrue("upgrading:A_explicit:false@$gen1" in events)

        player.currentPositionMs = 54_000L
        assertTrue(orchestrator.recoverActiveTrack(explicitA, gen1, reason = "403"))
        advanceUntilIdle()

        assertTrue("recStart:A_explicit:1" in events)
        assertTrue("recCommit:A_explicit:OPUS 256kbps · Extreme@54000" in events)
        assertEquals("https://stream.test/A_explicit_recovered", player.swapHistory.last().url)
    }
}
