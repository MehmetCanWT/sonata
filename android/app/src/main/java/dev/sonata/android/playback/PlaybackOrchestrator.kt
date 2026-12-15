package dev.sonata.android.playback

import androidx.media3.common.Player
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.SonataAndroidException
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Single monotonic playback generation counter shared across play, stream resolve,
 * explicit-track resolve, recovery, upgrade, lyrics, canvas, and prefetch flows.
 */
class PlaybackGenerationCounter(initial: Long = 0L) {
    private val counter = AtomicLong(initial)

    val current: Long
        get() = counter.get()

    fun next(): Long = counter.incrementAndGet()

    fun isCurrent(generation: Long): Boolean = generation > 0L && counter.get() == generation
}

/**
 * Recovery attempt budget keyed strictly by playback generation so same-track replays
 * always start with a fresh budget while stale generations cannot burn active attempts.
 */
class RecoveryBudget(
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
) {
    private val lock = Any()
    private var trackedGeneration: Long = 0L
    private var attempts: Int = 0

    fun consumeAttempt(generation: Long): Int? = synchronized(lock) {
        if (generation <= 0L) return null
        if (trackedGeneration != generation) {
            trackedGeneration = generation
            attempts = 0
        }
        if (attempts >= maxAttempts) {
            return null
        }
        attempts += 1
        attempts
    }

    fun attemptsFor(generation: Long): Int = synchronized(lock) {
        if (trackedGeneration == generation) attempts else 0
    }

    fun reset() = synchronized(lock) {
        trackedGeneration = 0L
        attempts = 0
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 2
    }
}

/**
 * Typed rate-limit classification driven by [SonataAndroidException.RateLimited] instead of
 * brittle error-message substring matching.
 */
object RateLimitPolicy {
    fun backoffMsFor(err: Throwable, defaultBackoffMs: Long): Long? {
        val rateLimited = err as? SonataAndroidException.RateLimited ?: return null
        val retryAfterMs = rateLimited.retryAfterSecs?.toLong()?.times(1_000L)
        return if (retryAfterMs != null && retryAfterMs > 0L) {
            maxOf(retryAfterMs, defaultBackoffMs)
        } else {
            defaultBackoffMs
        }
    }
}

/**
 * Clamps any arbitrary integer into one of Media3's supported repeat modes.
 */
fun sanitizeRepeatMode(repeatMode: Int): Int = when (repeatMode) {
    Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ONE
    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ALL
    else -> Player.REPEAT_MODE_OFF
}

/**
 * Maps Sonata's logical queue [logicalRepeatMode] onto the underlying single-item `ExoPlayer`.
 *
 * Sonata loads one `MediaItem` at a time into `ExoPlayer` and manages multi-track queues in
 * `PlaybackQueueController`. Passing `Player.REPEAT_MODE_ALL` to a 1-item `ExoPlayer` causes
 * `ExoPlayer` to loop item `0` forever without emitting `STATE_ENDED`, so `REPEAT_MODE_ALL`
 * must keep the underlying engine at `Player.REPEAT_MODE_OFF` and advance/loop on completion.
 */
fun resolveSingleItemEngineRepeatMode(
    logicalRepeatMode: Int,
    sleepAtEndOfTrack: Boolean = false,
): Int {
    if (sleepAtEndOfTrack) return Player.REPEAT_MODE_OFF
    return if (sanitizeRepeatMode(logicalRepeatMode) == Player.REPEAT_MODE_ONE) {
        Player.REPEAT_MODE_ONE
    } else {
        Player.REPEAT_MODE_OFF
    }
}

/**
 * Shared pure eligibility and queue navigation predicates used by both [dev.sonata.android.SonataViewModel]
 * and [dev.sonata.android.PlaybackService].
 */
object PlaybackEligibility {
    fun canAcceptGenerationResult(
        expectedGeneration: Long,
        currentGeneration: Long,
        expectedTrackId: String?,
        activeTrackId: String?,
    ): Boolean {
        if (expectedGeneration <= 0L || expectedGeneration != currentGeneration) return false
        if (expectedTrackId != null && activeTrackId != expectedTrackId) return false
        return true
    }

    fun hasNextInQueue(
        queueSize: Int,
        queueIndex: Int,
        repeatMode: Int,
        @Suppress("UNUSED_PARAMETER") shuffleEnabled: Boolean = false,
    ): Boolean {
        if (queueSize <= 0) return false
        return when {
            queueIndex + 1 in 0 until queueSize -> true
            repeatMode == Player.REPEAT_MODE_ALL -> true
            else -> false
        }
    }

    fun resolveNextIndex(
        queueSize: Int,
        queueIndex: Int,
        repeatMode: Int,
        @Suppress("UNUSED_PARAMETER") shuffleEnabled: Boolean = false,
        isAutoAdvance: Boolean = false,
    ): Int? = PlaybackQueueShuffler.nextIndex(
        queueSize = queueSize,
        queueIndex = queueIndex,
        repeatMode = repeatMode,
        isAutoAdvance = isAutoAdvance,
    )

    fun resolvePreviousIndex(
        queueSize: Int,
        queueIndex: Int,
        repeatMode: Int,
        currentPositionMs: Long,
        restartThresholdMs: Long = 3_000L,
    ): Int? {
        if (currentPositionMs > restartThresholdMs) return null
        return PlaybackQueueShuffler.prevIndex(
            queueSize = queueSize,
            queueIndex = queueIndex,
            repeatMode = repeatMode,
        )
    }

    fun shouldAutoAdvanceOnEnd(
        hasNext: Boolean,
        repeatMode: Int,
        autoplayEnabled: Boolean,
        hasActiveTrack: Boolean,
        sleepAtEndOfTrack: Boolean,
    ): Boolean {
        if (sleepAtEndOfTrack) return false
        if (repeatMode == Player.REPEAT_MODE_ONE) return false
        return hasNext || (autoplayEnabled && hasActiveTrack)
    }

    fun selectUpcomingPrecacheCandidates(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        lookaheadCount: Int = 2,
        repeatMode: Int = Player.REPEAT_MODE_OFF,
    ): List<AndroidTrack> {
        if (queue.isEmpty() || currentIndex !in queue.indices || lookaheadCount <= 0) return emptyList()
        return buildList {
            for (offset in 1..lookaheadCount) {
                val rawIdx = currentIndex + offset
                val nextIdx = when {
                    rawIdx in queue.indices -> rawIdx
                    repeatMode == Player.REPEAT_MODE_ALL && queue.size > 1 -> rawIdx % queue.size
                    else -> -1
                }
                if (nextIdx in queue.indices && nextIdx != currentIndex) {
                    add(queue[nextIdx])
                }
            }
        }.distinctBy { it.id }
    }

    /**
     * Selects adjacent queue tracks to keep warm and quality-upgraded in cache:
     * next track first (critical for instant skip & Automix), then previous track, then extra lookahead.
     */
    fun selectAdjacentPrecacheCandidates(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        lookaheadCount: Int = 2,
        includePrevious: Boolean = true,
        repeatMode: Int = Player.REPEAT_MODE_OFF,
    ): List<AndroidTrack> {
        if (queue.isEmpty() || currentIndex !in queue.indices) return emptyList()
        val upcoming = selectUpcomingPrecacheCandidates(
            queue = queue,
            currentIndex = currentIndex,
            lookaheadCount = lookaheadCount,
            repeatMode = repeatMode,
        )
        val prevTrack = if (includePrevious) {
            val prevIdx = when {
                currentIndex - 1 in queue.indices -> currentIndex - 1
                repeatMode == Player.REPEAT_MODE_ALL && queue.size > 1 -> queue.lastIndex
                else -> -1
            }
            if (prevIdx in queue.indices && prevIdx != currentIndex) queue[prevIdx] else null
        } else {
            null
        }
        return buildList {
            upcoming.firstOrNull()?.let(::add)
            if (prevTrack != null) add(prevTrack)
            upcoming.drop(1).forEach(::add)
        }.distinctBy { it.id }
    }
}

/**
 * Narrow ended-state transition guard for `PlaybackService`'s forwarding player.
 *
 * When a single-item ExoPlayer reaches `STATE_ENDED` while the ViewModel queue has a pending
 * next track (or autoplay), reporting `STATE_BUFFERING` until the next item loads prevents
 * Media3's `MediaSessionService` from demoting the foreground notification during background
 * or screen-locked track transitions.
 *
 * Suppression is cleared unconditionally on `STATE_READY`, `STATE_IDLE`, playback error,
 * pause (`playWhenReady == false`), stop, genuine end-of-queue, and service destruction.
 */
class EndedStateTransitionGuard {
    @Volatile
    private var suppressEnded: Boolean = false

    val isSuppressingEnded: Boolean
        get() = suppressEnded

    fun onUnderlyingPlaybackStateChanged(
        rawState: Int,
        hasPendingNextTransition: Boolean,
    ): Boolean {
        return when (rawState) {
            Player.STATE_ENDED -> {
                if (hasPendingNextTransition) {
                    suppressEnded = true
                    true
                } else {
                    suppressEnded = false
                    false
                }
            }
            Player.STATE_READY, Player.STATE_IDLE -> {
                suppressEnded = false
                false
            }
            else -> false
        }
    }

    fun effectivePlaybackState(rawState: Int): Int {
        return if (rawState == Player.STATE_ENDED && suppressEnded) {
            Player.STATE_BUFFERING
        } else {
            rawState
        }
    }

    fun onPlayWhenReadyChanged(playWhenReady: Boolean) {
        if (!playWhenReady) {
            suppressEnded = false
        }
    }

    fun clear() {
        suppressEnded = false
    }
}

/**
 * Minimal player abstraction allowing atomic stream swaps to follow one explicit contract
 * in both production `MediaController` playback and deterministic JVM tests.
 */
interface StreamSwapPlayer {
    val currentPositionMs: Long
    val isPlaying: Boolean
    val playWhenReady: Boolean

    fun replaceMediaItem(track: AndroidTrack, stream: AndroidResolvedStream, positionMs: Long)
    fun prepare()
    fun play()
    fun pause()
}

data class StreamSwapResult(
    val applied: Boolean,
    val positionMs: Long,
    val playIntent: Boolean,
)

/**
 * Named atomic stream swap contract:
 * 1. Verify the caller's generation and active track still match.
 * 2. Snapshot current position and play intent (unless overridden for recovery).
 * 3. Replace media item at that exact position and call `prepare()`.
 * 4. Restore play intent (`play()` if playing/intended, `pause()` if paused).
 * 5. Invoke [onCommitted] ONLY after the player swap succeeds so UI state never diverges.
 */
internal inline fun performAtomicStreamSwap(
    player: StreamSwapPlayer?,
    track: AndroidTrack,
    stream: AndroidResolvedStream,
    overridePositionMs: Long? = null,
    overridePlayIntent: Boolean? = null,
    isStillCurrent: () -> Boolean,
    onCommitted: (positionMs: Long, playIntent: Boolean) -> Unit,
): StreamSwapResult {
    if (!isStillCurrent() || player == null) {
        return StreamSwapResult(applied = false, positionMs = 0L, playIntent = false)
    }
    val snapshotPositionMs = (overridePositionMs ?: player.currentPositionMs).coerceAtLeast(0L)
    val snapshotPlayIntent = overridePlayIntent ?: (player.isPlaying || player.playWhenReady)
    player.replaceMediaItem(track, stream, snapshotPositionMs)
    player.prepare()
    if (snapshotPlayIntent) {
        player.play()
    } else {
        player.pause()
    }
    onCommitted(snapshotPositionMs, snapshotPlayIntent)
    return StreamSwapResult(
        applied = true,
        positionMs = snapshotPositionMs,
        playIntent = snapshotPlayIntent,
    )
}

/**
 * Snapshot state emitted by [PlaybackOrchestrationController] for deterministic unit testing
 * of multi-track races, same-track replays, recovery budgets, Hi-Fi swaps, and cancellations.
 */
data class OrchestratedPlaybackState(
    val generation: Long = 0L,
    val queue: List<AndroidTrack> = emptyList(),
    val originalQueue: List<AndroidTrack> = emptyList(),
    val queueIndex: Int = -1,
    val activeTrack: AndroidTrack? = null,
    val activeStream: AndroidResolvedStream? = null,
    val streamBadge: String = "",
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val isUpgradingQuality: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffleEnabled: Boolean = false,
    val autoplayEnabled: Boolean = false,
    val lyrics: List<AndroidLyricLine> = emptyList(),
    val searchResults: List<AndroidTrack> = emptyList(),
    val status: String = "",
) {
    val hasNext: Boolean
        get() = PlaybackEligibility.hasNextInQueue(queue.size, queueIndex, repeatMode, shuffleEnabled)
}

/**
 * Pluggable stream resolution strategy for [PlaybackOrchestrationController].
 * Default implementation calls [MediaStreamGateway] and [CatalogAuthGateway] directly (used by
 * standalone JVM tests); production [dev.sonata.android.viewmodel.PlaybackQueueController] plugs
 * in stream caching, JioSaavn/SMB/self-hosted routing, and extension verification handling.
 */
interface PlaybackStreamDelegate {
    suspend fun resolveBaseStream(
        media: MediaStreamGateway,
        track: AndroidTrack,
        cachedStream: AndroidResolvedStream?,
    ): Result<AndroidResolvedStream> = runSuspendCatching {
        cachedStream ?: media.resolveStream(track)
    }

    fun canResolveExplicitCounterpart(track: AndroidTrack): Boolean =
        !track.isExplicit && !track.id.startsWith("ext:") && track.title.isNotBlank()

    suspend fun resolveExplicitCounterpart(
        catalogAuth: CatalogAuthGateway,
        track: AndroidTrack,
    ): AndroidTrack? = runSuspendCatching {
        catalogAuth.resolveExplicitCounterpart(track)
    }.getOrNull()

    suspend fun resolveUpgradeStream(
        media: MediaStreamGateway,
        track: AndroidTrack,
        currentStream: AndroidResolvedStream,
    ): AndroidResolvedStream? = runSuspendCatching {
        media.resolveHifiUpgrade(track, currentStream)
    }.getOrNull()

    suspend fun resolveRecoveryStream(
        media: MediaStreamGateway,
        track: AndroidTrack,
    ): Result<AndroidResolvedStream> = runSuspendCatching {
        media.resolveRecovery(track)
    }
}

internal object DefaultPlaybackStreamDelegate : PlaybackStreamDelegate

/**
 * Production lifecycle hooks emitted by [PlaybackOrchestrationController] after generation checks
 * and atomic player swaps succeed, keeping UI state, persistence, and prefetching synchronized
 * with the real orchestrator without coupling core orchestration logic to Android UI types.
 */
interface PlaybackOrchestratorCallbacks {
    fun canAttemptQualityUpgrade(track: AndroidTrack, currentStream: AndroidResolvedStream): Boolean =
        !isPersonalTrackId(track.id)

    fun onEngineUnavailable(generation: Long, track: AndroidTrack) {}

    fun onExplicitCounterpartMatched(
        generation: Long,
        originalTrack: AndroidTrack,
        explicitTrack: AndroidTrack,
        upgradedQueue: List<AndroidTrack>,
    ) {}

    fun onStreamSwapCommitted(
        generation: Long,
        track: AndroidTrack,
        stream: AndroidResolvedStream,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        positionMs: Long,
        playIntent: Boolean,
    ) {}

    fun onStreamSwapSkipped(generation: Long, track: AndroidTrack) {}

    fun onStreamPlaybackFailed(generation: Long, track: AndroidTrack, error: Throwable) {}

    fun onUpgradeStateChanged(generation: Long, track: AndroidTrack, upgrading: Boolean) {}

    fun onUpgradeSwapCommitted(
        generation: Long,
        track: AndroidTrack,
        upgradedStream: AndroidResolvedStream,
        positionMs: Long,
        playIntent: Boolean,
    ) {}

    fun onRecoveryAttemptStarted(generation: Long, track: AndroidTrack, attempt: Int) {}

    fun onRecoverySwapCommitted(
        generation: Long,
        track: AndroidTrack,
        recoveredStream: AndroidResolvedStream,
        positionMs: Long,
        playIntent: Boolean,
    ) {}

    fun onRecoveryFailed(
        generation: Long,
        track: AndroidTrack,
        error: Throwable,
        exhausted: Boolean,
    ) {}
}

internal object NoOpPlaybackOrchestratorCallbacks : PlaybackOrchestratorCallbacks

/**
 * Focused, Android-framework-free playback orchestrator owning monotonic playback generation,
 * job cancellation, recovery budget, atomic stream swap, explicit counterpart race, Hi-Fi
 * upgrade swap, queue navigation, and foreground ended-state transition rules for both
 * production [dev.sonata.android.viewmodel.PlaybackQueueController] and JVM unit tests.
 */
class PlaybackOrchestrationController(
    private val scope: CoroutineScope,
    private val catalogAuthProvider: suspend () -> CatalogAuthGateway?,
    private val mediaProvider: suspend () -> MediaStreamGateway?,
    private val playerProvider: () -> StreamSwapPlayer?,
    private val endedGuard: EndedStateTransitionGuard = EndedStateTransitionGuard(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val random: Random = Random.Default,
    private val stringsProvider: () -> SonataStrings = { EnglishSonataStrings },
    private val streamDelegate: PlaybackStreamDelegate = DefaultPlaybackStreamDelegate,
    private val callbacks: PlaybackOrchestratorCallbacks = NoOpPlaybackOrchestratorCallbacks,
    private val upgradeSwapper: (suspend (track: AndroidTrack, upgraded: AndroidResolvedStream, stillCurrent: () -> Boolean) -> StreamSwapResult?)? = null,
    recoveryMaxAttempts: Int = RecoveryBudget.DEFAULT_MAX_ATTEMPTS,
) {
    constructor(
        scope: CoroutineScope,
        catalogAuth: CatalogAuthGateway,
        media: MediaStreamGateway,
        player: StreamSwapPlayer,
        endedGuard: EndedStateTransitionGuard = EndedStateTransitionGuard(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
        mainDispatcher: CoroutineDispatcher = Dispatchers.Default,
        random: Random = Random.Default,
        stringsProvider: () -> SonataStrings = { EnglishSonataStrings },
    ) : this(
        scope = scope,
        catalogAuthProvider = { catalogAuth },
        mediaProvider = { media },
        playerProvider = { player },
        endedGuard = endedGuard,
        ioDispatcher = ioDispatcher,
        mainDispatcher = mainDispatcher,
        random = random,
        stringsProvider = stringsProvider,
    )

    val generationCounter = PlaybackGenerationCounter()
    val recoveryBudget = RecoveryBudget(recoveryMaxAttempts)

    private val _state = MutableStateFlow(OrchestratedPlaybackState())
    val state: StateFlow<OrchestratedPlaybackState> = _state.asStateFlow()

    private var playJob: Job? = null
    private var upgradeJob: Job? = null
    private var recoveryJob: Job? = null
    private var lyricsJob: Job? = null
    private var searchJob: Job? = null
    private var autoplayJob: Job? = null

    private fun isCurrentGenerationAndTrack(generation: Long, trackId: String?): Boolean =
        PlaybackEligibility.canAcceptGenerationResult(
            expectedGeneration = generation,
            currentGeneration = generationCounter.current,
            expectedTrackId = trackId,
            activeTrackId = _state.value.activeTrack?.id,
        )

    /**
     * Advances the monotonic generation counter and cancels any in-flight execution jobs.
     * Used by [dev.sonata.android.viewmodel.PlaybackQueueController] at the start of every
     * track transition (including offline/remote/video routes) so stale async results drop.
     */
    fun prepareNewGeneration(
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        streamBadge: String = "",
    ): Long {
        cancelPlaybackExecutionJobs()
        val generation = generationCounter.next()
        _state.update {
            it.copy(
                generation = generation,
                queue = queue,
                queueIndex = queueIndex,
                activeTrack = activeTrack,
                streamBadge = streamBadge,
                isBuffering = activeTrack != null,
                isUpgradingQuality = false,
            )
        }
        return generation
    }

    /**
     * Synchronizes orchestrated active track / queue / generation metadata when a transition
     * is committed externally (e.g. seamless dual-deck crossfade commit or queue drop).
     */
    fun syncExternalTransition(
        generation: Long,
        activeTrack: AndroidTrack?,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        streamBadge: String = "",
        isPlaying: Boolean = _state.value.isPlaying,
    ) {
        _state.update {
            it.copy(
                generation = generation,
                activeTrack = activeTrack,
                queue = queue,
                queueIndex = queueIndex,
                streamBadge = streamBadge,
                isPlaying = isPlaying,
                isBuffering = false,
                isUpgradingQuality = false,
            )
        }
    }

    fun advanceAndInvalidateGeneration(): Long {
        cancelPlaybackExecutionJobs()
        val generation = generationCounter.next()
        _state.update {
            it.copy(
                generation = generation,
                activeTrack = null,
                activeStream = null,
                queue = emptyList(),
                originalQueue = emptyList(),
                queueIndex = -1,
                isPlaying = false,
                isBuffering = false,
                isUpgradingQuality = false,
                streamBadge = "",
            )
        }
        return generation
    }

    fun cancelQualityUpgrade() {
        upgradeJob?.cancel()
        upgradeJob = null
    }

    fun cancelPlaybackExecutionJobs(
        includeUpgrade: Boolean = true,
        includeRecovery: Boolean = true,
    ) {
        playJob?.cancel()
        playJob = null
        if (includeUpgrade) {
            upgradeJob?.cancel()
            upgradeJob = null
        }
        if (includeRecovery) {
            recoveryJob?.cancel()
            recoveryJob = null
        }
        autoplayJob?.cancel()
        autoplayJob = null
        lyricsJob?.cancel()
        lyricsJob = null
    }

    fun onCleared() {
        cancelPlaybackExecutionJobs()
        cancelSearch()
    }

    fun setQueueOptions(
        repeatMode: Int = _state.value.repeatMode,
        shuffleEnabled: Boolean = _state.value.shuffleEnabled,
        autoplayEnabled: Boolean = _state.value.autoplayEnabled,
    ) {
        _state.update { current ->
            val shuffledState = when {
                shuffleEnabled && !current.shuffleEnabled ->
                    PlaybackQueueShuffler.enableShuffle(
                        queue = current.queue,
                        originalQueue = current.originalQueue.ifEmpty { current.queue },
                        queueIndex = current.queueIndex,
                        random = random,
                    )
                !shuffleEnabled && current.shuffleEnabled ->
                    PlaybackQueueShuffler.disableShuffle(
                        currentQueue = current.queue,
                        originalQueue = current.originalQueue.ifEmpty { current.queue },
                        queueIndex = current.queueIndex,
                    )
                else -> null
            }
            current.copy(
                queue = shuffledState?.queue ?: current.queue,
                originalQueue = shuffledState?.originalQueue ?: current.originalQueue,
                queueIndex = shuffledState?.queueIndex ?: current.queueIndex,
                repeatMode = repeatMode,
                shuffleEnabled = shuffleEnabled,
                autoplayEnabled = autoplayEnabled,
            )
        }
    }

    fun playTrack(
        track: AndroidTrack,
        queueList: List<AndroidTrack>? = null,
        attemptHifiUpgrade: Boolean = true,
    ): Long {
        val updatedQueue = when {
            !queueList.isNullOrEmpty() ->
                if (queueList.any { it.id == track.id }) queueList else listOf(track) + queueList
            _state.value.queue.any { it.id == track.id } -> _state.value.queue
            else -> listOf(track)
        }
        val updatedIndex = updatedQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)

        val s = stringsProvider()
        cancelPlaybackExecutionJobs()
        val generation = generationCounter.next()
        _state.update {
            val nextOriginal = when {
                !queueList.isNullOrEmpty() && !it.shuffleEnabled -> updatedQueue
                it.originalQueue.isEmpty() -> updatedQueue
                else -> it.originalQueue
            }
            it.copy(
                generation = generation,
                queue = updatedQueue,
                originalQueue = nextOriginal,
                queueIndex = updatedIndex,
                activeTrack = track,
                streamBadge = s.resolving,
                isBuffering = true,
                isUpgradingQuality = false,
                lyrics = emptyList(),
                status = s.resolvingTrackStatus(track.title),
            )
        }

        executeOnlineStreamPlayback(
            generation = generation,
            track = track,
            queue = updatedQueue,
            queueIndex = updatedIndex,
            cachedStream = null,
            initialPositionMs = 0L,
            attemptHifiUpgrade = attemptHifiUpgrade,
        )

        return generation
    }

    /**
     * Cancels any active play/upgrade/recovery job and launches [block] as the single tracked
     * playback execution job on [ioDispatcher].
     */
    fun launchPlayWork(block: suspend CoroutineScope.() -> Unit) {
        playJob?.cancel()
        upgradeJob?.cancel()
        recoveryJob?.cancel()
        playJob = scope.launch(ioDispatcher, block = block)
    }

    /**
     * Executes generation-isolated online stream resolution (with parallel explicit counterpart
     * race), atomic player swap on [mainDispatcher], and optional background Hi-Fi upgrade.
     */
    fun executeOnlineStreamPlayback(
        generation: Long,
        track: AndroidTrack,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        cachedStream: AndroidResolvedStream? = null,
        initialPositionMs: Long = 0L,
        attemptHifiUpgrade: Boolean = true,
        beforeResolveAsync: (suspend () -> Unit)? = null,
        shouldContinueAfterResolve: () -> Boolean = { true },
        onBeforeSwapSuccess: ((effectiveTrack: AndroidTrack, stream: AndroidResolvedStream) -> Unit)? = null,
    ) {
        launchPlayWork {
            executeOnlineStreamPlaybackSuspending(
                generation = generation,
                track = track,
                queue = queue,
                queueIndex = queueIndex,
                cachedStream = cachedStream,
                initialPositionMs = initialPositionMs,
                attemptHifiUpgrade = attemptHifiUpgrade,
                beforeResolveAsync = beforeResolveAsync,
                shouldContinueAfterResolve = shouldContinueAfterResolve,
                onBeforeSwapSuccess = onBeforeSwapSuccess,
            )
        }
    }

    suspend fun executeOnlineStreamPlaybackSuspending(
        generation: Long,
        track: AndroidTrack,
        queue: List<AndroidTrack>,
        queueIndex: Int,
        cachedStream: AndroidResolvedStream? = null,
        initialPositionMs: Long = 0L,
        attemptHifiUpgrade: Boolean = true,
        beforeResolveAsync: (suspend () -> Unit)? = null,
        shouldContinueAfterResolve: () -> Boolean = { true },
        onBeforeSwapSuccess: ((effectiveTrack: AndroidTrack, stream: AndroidResolvedStream) -> Unit)? = null,
    ) = coroutineScope {
        beforeResolveAsync?.invoke()
        if (!isActive || !generationCounter.isCurrent(generation)) return@coroutineScope

        val media = mediaProvider() ?: run {
            if (isCurrentGenerationAndTrack(generation, track.id)) {
                _state.update { it.copy(isBuffering = false, isPlaying = false) }
                callbacks.onEngineUnavailable(generation, track)
            }
            return@coroutineScope
        }
        if (!isActive || !generationCounter.isCurrent(generation) || !shouldContinueAfterResolve()) return@coroutineScope

        val (effectiveTrack, effectiveQueue, streamResult) = coroutineScope {
            val baseDeferred = async {
                streamDelegate.resolveBaseStream(media, track, cachedStream)
            }
            val explicitDeferred = if (streamDelegate.canResolveExplicitCounterpart(track)) {
                async {
                    withTimeoutOrNull(1_200L) {
                        val catalogAuth = catalogAuthProvider() ?: return@withTimeoutOrNull null
                        streamDelegate.resolveExplicitCounterpart(catalogAuth, track)
                    }
                }
            } else {
                null
            }
            val explicitMatch = explicitDeferred?.await()?.takeIf { it.id != track.id }
            if (explicitMatch != null) {
                baseDeferred.cancel()
                if (!isActive || !generationCounter.isCurrent(generation)) {
                    return@coroutineScope Triple(
                        track,
                        queue,
                        Result.failure<AndroidResolvedStream>(IllegalStateException("Stale generation")),
                    )
                }
                val upgradedQueue = queue.toMutableList().apply {
                    if (queueIndex in indices) set(queueIndex, explicitMatch)
                }
                _state.update {
                    if (it.generation == generation) {
                        it.copy(activeTrack = explicitMatch, queue = upgradedQueue)
                    } else {
                        it
                    }
                }
                callbacks.onExplicitCounterpartMatched(
                    generation = generation,
                    originalTrack = track,
                    explicitTrack = explicitMatch,
                    upgradedQueue = upgradedQueue,
                )
                val explicitRes = streamDelegate.resolveBaseStream(media, explicitMatch, null)
                Triple(explicitMatch, upgradedQueue, explicitRes)
            } else if (!isActive || !generationCounter.isCurrent(generation)) {
                baseDeferred.cancel()
                Triple(
                    track,
                    queue,
                    Result.failure<AndroidResolvedStream>(IllegalStateException("Stale generation")),
                )
            } else {
                Triple(track, queue, baseDeferred.await())
            }
        }

        if (!isActive || !isCurrentGenerationAndTrack(generation, effectiveTrack.id)) return@coroutineScope

        streamResult
            .onSuccess { resolved ->
                if (!isActive || !isCurrentGenerationAndTrack(generation, effectiveTrack.id)) return@onSuccess
                onBeforeSwapSuccess?.invoke(effectiveTrack, resolved)
                val targetPosMs = initialPositionMs.coerceAtLeast(0L)
                val swap = withContext(mainDispatcher) {
                    runSuspendCatching {
                        performAtomicStreamSwap(
                            player = playerProvider(),
                            track = effectiveTrack,
                            stream = resolved,
                            overridePositionMs = targetPosMs,
                            overridePlayIntent = true,
                            isStillCurrent = {
                                isActive && isCurrentGenerationAndTrack(generation, effectiveTrack.id)
                            },
                            onCommitted = { pos, playIntent ->
                                endedGuard.clear()
                                _state.update {
                                    it.copy(
                                        queue = effectiveQueue,
                                        activeTrack = effectiveTrack,
                                        activeStream = resolved,
                                        streamBadge = resolved.badge,
                                        isPlaying = playIntent,
                                        isBuffering = false,
                                        status = stringsProvider().playingTrackStatus(effectiveTrack.title),
                                    )
                                }
                                callbacks.onStreamSwapCommitted(
                                    generation = generation,
                                    track = effectiveTrack,
                                    stream = resolved,
                                    queue = effectiveQueue,
                                    queueIndex = queueIndex,
                                    positionMs = pos,
                                    playIntent = playIntent,
                                )
                            },
                        )
                    }.getOrElse {
                        StreamSwapResult(applied = false, positionMs = 0L, playIntent = false)
                    }
                }
                if (!swap.applied) {
                    callbacks.onStreamSwapSkipped(generation, effectiveTrack)
                    return@onSuccess
                }
                if (attemptHifiUpgrade) {
                    launchQualityUpgrade(generation, effectiveTrack, resolved)
                }
            }
            .onFailure { err ->
                if (!isActive || !isCurrentGenerationAndTrack(generation, effectiveTrack.id)) return@onFailure
                endedGuard.clear()
                val errStrings = stringsProvider()
                _state.update {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        isUpgradingQuality = false,
                        streamBadge = errStrings.streamBadgeError,
                        status = errStrings.playFailedStatus(err.message.orEmpty()),
                    )
                }
                callbacks.onStreamPlaybackFailed(generation, effectiveTrack, err)
            }
    }

    fun launchQualityUpgrade(
        generation: Long,
        track: AndroidTrack,
        baseStream: AndroidResolvedStream,
    ) {
        if (!callbacks.canAttemptQualityUpgrade(track, baseStream)) return
        upgradeJob?.cancel()
        _state.update {
            if (it.generation == generation && it.activeTrack?.id == track.id) {
                it.copy(isUpgradingQuality = true)
            } else {
                it
            }
        }
        callbacks.onUpgradeStateChanged(generation, track, true)
        upgradeJob = scope.launch(ioDispatcher) {
            try {
                val media = mediaProvider() ?: return@launch
                val upgraded = streamDelegate.resolveUpgradeStream(media, track, baseStream) ?: return@launch

                if (!isActive || !isCurrentGenerationAndTrack(generation, track.id)) {
                    return@launch
                }

                withContext(mainDispatcher) {
                    val stillCurrent: () -> Boolean = {
                        isActive && isCurrentGenerationAndTrack(generation, track.id)
                    }
                    val customSwapper = upgradeSwapper
                    val swap = if (customSwapper != null) {
                        customSwapper(track, upgraded, stillCurrent)
                    } else {
                        performAtomicStreamSwap(
                            player = playerProvider(),
                            track = track,
                            stream = upgraded,
                            isStillCurrent = stillCurrent,
                            onCommitted = { _, _ -> },
                        )
                    }
                    if (swap != null && swap.applied) {
                        _state.update {
                            it.copy(
                                activeStream = upgraded,
                                streamBadge = upgraded.badge,
                                isPlaying = swap.playIntent,
                            )
                        }
                        callbacks.onUpgradeSwapCommitted(
                            generation = generation,
                            track = track,
                            upgradedStream = upgraded,
                            positionMs = swap.positionMs,
                            playIntent = swap.playIntent,
                        )
                    }
                }
            } finally {
                if (isCurrentGenerationAndTrack(generation, track.id)) {
                    _state.update { it.copy(isUpgradingQuality = false) }
                    callbacks.onUpgradeStateChanged(generation, track, false)
                }
            }
        }
    }

    fun onPlaybackError(reason: String = stringsProvider().streamBadgeError): Boolean {
        val snapshot = _state.value
        val active = snapshot.activeTrack ?: return false
        return recoverActiveTrack(
            track = active,
            generation = snapshot.generation,
            reason = reason,
            fallbackIsPlaying = snapshot.isPlaying,
        )
    }

    fun recoverActiveTrack(
        track: AndroidTrack,
        generation: Long,
        reason: String = stringsProvider().streamBadgeError,
        fallbackIsPlaying: Boolean = _state.value.isPlaying,
        overridePositionMs: Long? = null,
        overridePlayIntent: Boolean? = null,
    ): Boolean {
        val attempt = recoveryBudget.consumeAttempt(generation)
        if (attempt == null) {
            endedGuard.clear()
            val stopStrings = stringsProvider()
            _state.update {
                if (it.generation == generation) {
                    it.copy(
                        isPlaying = false,
                        isBuffering = false,
                        status = stopStrings.playbackStoppedStatus(reason),
                    )
                } else {
                    it
                }
            }
            callbacks.onRecoveryFailed(
                generation = generation,
                track = track,
                error = IllegalStateException(reason),
                exhausted = true,
            )
            return false
        }

        val currentPlayer = playerProvider()
        val resumePositionMs = (overridePositionMs ?: currentPlayer?.currentPositionMs ?: 0L).coerceAtLeast(0L)
        val resumePlayIntent = overridePlayIntent
            ?: ((currentPlayer?.let { it.isPlaying || it.playWhenReady } == true) || fallbackIsPlaying)
        recoveryJob?.cancel()
        upgradeJob?.cancel()
        recoveryJob = scope.launch(ioDispatcher) {
            val recStrings = stringsProvider()
            _state.update {
                if (it.generation == generation && it.activeTrack?.id == track.id) {
                    it.copy(isBuffering = true, status = recStrings.recoveringStreamStatus)
                } else {
                    it
                }
            }
            callbacks.onRecoveryAttemptStarted(generation, track, attempt)
            val media = mediaProvider() ?: run {
                if (isCurrentGenerationAndTrack(generation, track.id)) {
                    _state.update { it.copy(isBuffering = false) }
                    callbacks.onEngineUnavailable(generation, track)
                }
                return@launch
            }
            streamDelegate.resolveRecoveryStream(media, track)
                .onSuccess { recovered ->
                    if (!isActive || !isCurrentGenerationAndTrack(generation, track.id)) return@onSuccess
                    withContext(mainDispatcher) {
                        runSuspendCatching {
                            performAtomicStreamSwap(
                                player = playerProvider(),
                                track = track,
                                stream = recovered,
                                overridePositionMs = resumePositionMs,
                                overridePlayIntent = resumePlayIntent,
                                isStillCurrent = {
                                    isActive && isCurrentGenerationAndTrack(generation, track.id)
                                },
                                onCommitted = { pos, playIntent ->
                                    endedGuard.clear()
                                    _state.update {
                                        it.copy(
                                            activeStream = recovered,
                                            streamBadge = recovered.badge,
                                            isPlaying = playIntent,
                                            isBuffering = false,
                                            status = stringsProvider().playingTrackStatus(track.title),
                                        )
                                    }
                                    callbacks.onRecoverySwapCommitted(
                                        generation = generation,
                                        track = track,
                                        recoveredStream = recovered,
                                        positionMs = pos,
                                        playIntent = playIntent,
                                    )
                                },
                            )
                        }
                    }
                }
                .onFailure { err ->
                    if (!isActive || !isCurrentGenerationAndTrack(generation, track.id)) return@onFailure
                    endedGuard.clear()
                    _state.update {
                        it.copy(
                            isPlaying = false,
                            isBuffering = false,
                            status = stringsProvider().playbackErrorStatus(err.message.orEmpty()),
                        )
                    }
                    callbacks.onRecoveryFailed(
                        generation = generation,
                        track = track,
                        error = err,
                        exhausted = false,
                    )
                }
        }
        return true
    }

    fun fetchLyrics(track: AndroidTrack, generation: Long = generationCounter.current) {
        lyricsJob?.cancel()
        lyricsJob = scope.launch(ioDispatcher) {
            val media = mediaProvider() ?: return@launch
            val fetched = runSuspendCatching { media.fetchLyrics(track) }.getOrDefault(emptyList())
            if (isActive && isCurrentGenerationAndTrack(generation, track.id)) {
                _state.update { it.copy(lyrics = fetched) }
            }
        }
    }

    fun search(query: String) {
        searchJob?.cancel()
        searchJob = scope.launch(ioDispatcher) {
            val catalogAuth = catalogAuthProvider() ?: return@launch
            runSuspendCatching { catalogAuth.searchSongs(query) }
                .onSuccess { results ->
                    if (isActive) {
                        _state.update { it.copy(searchResults = results) }
                    }
                }
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        searchJob = null
    }

    fun cancelLyrics() {
        lyricsJob?.cancel()
        lyricsJob = null
    }

    fun nextTrack(isAutoAdvance: Boolean = false): Boolean {
        val snapshot = _state.value
        val wrappingShuffledRepeatAll = snapshot.shuffleEnabled &&
            snapshot.repeatMode == Player.REPEAT_MODE_ALL &&
            snapshot.queue.size > 1 &&
            snapshot.queueIndex == snapshot.queue.lastIndex
        if (wrappingShuffledRepeatAll) {
            val nextCycle = PlaybackQueueShuffler.reshuffleForRepeatCycle(
                queue = snapshot.queue,
                lastTrack = snapshot.queue.lastOrNull(),
                random = random,
            )
            playTrack(nextCycle[0], nextCycle)
            return true
        }
        val nextIdx = PlaybackQueueShuffler.nextIndex(
            queueSize = snapshot.queue.size,
            queueIndex = snapshot.queueIndex,
            repeatMode = snapshot.repeatMode,
            isAutoAdvance = isAutoAdvance,
        ) ?: return false
        playTrack(snapshot.queue[nextIdx], snapshot.queue)
        return true
    }

    fun prevTrack(): Boolean {
        val snapshot = _state.value
        val prevIdx = PlaybackEligibility.resolvePreviousIndex(
            queueSize = snapshot.queue.size,
            queueIndex = snapshot.queueIndex,
            repeatMode = snapshot.repeatMode,
            currentPositionMs = playerProvider()?.currentPositionMs ?: 0L,
        )
        if (prevIdx == null) {
            return false
        }
        playTrack(snapshot.queue[prevIdx], snapshot.queue)
        return true
    }

    fun onUnderlyingPlaybackEnded(): Int {
        val snapshot = _state.value
        val shouldTransition = PlaybackEligibility.shouldAutoAdvanceOnEnd(
            hasNext = snapshot.hasNext,
            repeatMode = snapshot.repeatMode,
            autoplayEnabled = snapshot.autoplayEnabled,
            hasActiveTrack = snapshot.activeTrack != null,
            sleepAtEndOfTrack = false,
        )
        endedGuard.onUnderlyingPlaybackStateChanged(Player.STATE_ENDED, shouldTransition)
        val effective = endedGuard.effectivePlaybackState(Player.STATE_ENDED)
        if (shouldTransition) {
            if (!nextTrack(isAutoAdvance = true) && snapshot.autoplayEnabled && snapshot.activeTrack != null) {
                val seed = snapshot.activeTrack
                val gen = snapshot.generation
                val seedAllowedForRadio = seed.id.startsWith("tidal:", ignoreCase = true) ||
                    seed.id.startsWith("qobuz:", ignoreCase = true) ||
                    seed.id.startsWith("deezer:", ignoreCase = true) ||
                    (seed.id.length == 11 && seed.id.all { it.isLetterOrDigit() || it == '-' || it == '_' })
                if (!seedAllowedForRadio) {
                    endedGuard.clear()
                    _state.update { it.copy(isPlaying = false) }
                    return effective
                }
                autoplayJob?.cancel()
                autoplayJob = scope.launch(ioDispatcher) {
                    val catalogAuth = catalogAuthProvider() ?: run {
                        if (isActive && generationCounter.isCurrent(gen)) {
                            endedGuard.clear()
                            _state.update { it.copy(isPlaying = false) }
                        }
                        return@launch
                    }
                    val radio = runSuspendCatching { catalogAuth.fetchRadioQueue(seed.id) }
                        .getOrDefault(emptyList())
                        .filter { cand -> snapshot.queue.none { it.id == cand.id } }
                    if (isActive && generationCounter.isCurrent(gen) && radio.isNotEmpty()) {
                        playTrack(radio.first(), snapshot.queue + radio)
                    } else if (isActive && generationCounter.isCurrent(gen)) {
                        endedGuard.clear()
                        _state.update { it.copy(isPlaying = false) }
                    }
                }
            }
        } else {
            _state.update { it.copy(isPlaying = false) }
        }
        return effective
    }
}
