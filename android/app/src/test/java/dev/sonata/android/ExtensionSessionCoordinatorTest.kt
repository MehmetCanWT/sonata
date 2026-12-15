package dev.sonata.android

import dev.sonata.android.viewmodel.ExtensionNetworkMonitor
import dev.sonata.android.viewmodel.ExtensionSessionCoordinator
import dev.sonata.android.viewmodel.PendingExtensionVerificationUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidTrack

private class FakeExtensionNetworkMonitor(
    var online: Boolean = true,
) : ExtensionNetworkMonitor {
    val reconnections = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

    override fun isOnline(): Boolean = online

    override fun observeReconnections(): Flow<Unit> = reconnections
}

@OptIn(ExperimentalCoroutinesApi::class)
class ExtensionSessionCoordinatorTest {
    private fun createCoordinator(
        scope: CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        extensions: FakeExtensionsGateway,
        networkMonitor: FakeExtensionNetworkMonitor = FakeExtensionNetworkMonitor(),
        clockMs: () -> Long = { 1_000_000L },
        keepAliveCalls: MutableList<Boolean> = mutableListOf(),
        statusMessages: MutableList<String> = mutableListOf(),
        cacheClears: MutableList<Unit> = mutableListOf(),
        playbackRetries: MutableList<Unit> = mutableListOf(),
        repairRetries: MutableList<Unit> = mutableListOf(),
        searchRetries: MutableList<Unit> = mutableListOf(),
        trackRetries: MutableList<PendingExtensionVerificationUi> = mutableListOf(),
        clearedWebSessions: MutableList<String> = mutableListOf(),
    ): ExtensionSessionCoordinator = ExtensionSessionCoordinator(
        scope = scope,
        ioDispatcher = dispatcher,
        mainDispatcher = dispatcher,
        extensionsProvider = { extensions },
        networkMonitor = networkMonitor,
        keepAliveScheduler = { keepAliveCalls.add(it) },
        clockMs = clockMs,
        verifiedStatusMessage = { "Verified" },
        verificationFailedStatusMessage = { "Failed" },
        onStatusMessage = { statusMessages.add(it) },
        onClearStreamCache = { cacheClears.add(Unit) },
        onRetryLosslessPlayback = { playbackRetries.add(Unit) },
        onRetryLosslessRepairs = { repairRetries.add(Unit) },
        onRetrySearch = { searchRetries.add(Unit) },
        onRetryTrackPlayback = { trackRetries.add(it) },
        onClearWebSession = { clearedWebSessions.add(it) },
    )

    @Test
    fun foregroundMaintenanceSyncsKeepAliveAndSurfacesTypedPendingChallenge() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val extensions = FakeExtensionsGateway()
        extensions.snapshot = extensions.snapshot.copy(
            installed = listOf(
                makeInstalledExtension(
                    id = "tidal-web",
                    enabled = true,
                    requiresSignedSession = true,
                    sessionPresent = true,
                    sessionAuthenticated = false,
                ),
            ),
        )
        extensions.pendingVerification = makePendingVerification(
            extensionId = "tidal-web",
            authUrl = "https://gateway.example/challenge?id=1",
        )
        val keepAliveCalls = mutableListOf<Boolean>()
        val coordinator = createCoordinator(
            scope = this,
            dispatcher = dispatcher,
            extensions = extensions,
            keepAliveCalls = keepAliveCalls,
        )

        coordinator.maintainSessions()
        assertEquals(listOf(true to true), extensions.maintainSessionCalls)
        assertEquals(listOf(true), keepAliveCalls)
        assertEquals("tidal-web", coordinator.pendingVerification.value?.extensionId)
        assertEquals("https://gateway.example/challenge?id=1", coordinator.pendingVerification.value?.authUrl)

        // When no signed-session extension remains, keep-alive is disabled.
        coordinator.dismissVerification()
        extensions.snapshot = extensions.snapshot.copy(installed = emptyList())
        coordinator.maintainSessions()
        assertEquals(listOf(true, false), keepAliveCalls)
    }

    @Test
    fun networkReconnectUpdatesChallengeWithoutConnectivityManager() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val extensions = FakeExtensionsGateway()
        val networkMonitor = FakeExtensionNetworkMonitor(online = true)
        var currentChallengeUrl = "https://gateway.example/challenge?id=old"
        extensions.startVerificationHandler = { extId ->
            makePendingVerification(extensionId = extId, authUrl = currentChallengeUrl)
        }
        val coordinator = createCoordinator(
            scope = this,
            dispatcher = dispatcher,
            extensions = extensions,
            networkMonitor = networkMonitor,
        )
        coordinator.offerVerification(
            PendingExtensionVerificationUi(
                extensionId = "qobuz-web",
                authUrl = "https://gateway.example/challenge?id=old",
                retryTrack = null,
            ),
        )

        val watchJob = backgroundScope.launch(dispatcher) { coordinator.watchSessions() }
        runCurrent()

        currentChallengeUrl = "https://gateway.example/challenge?id=fresh"
        networkMonitor.reconnections.emit(Unit)
        runCurrent()

        val active = coordinator.pendingVerification.value
        assertNotNull(active)
        assertEquals("https://gateway.example/challenge?id=fresh", active?.authUrl)
        assertEquals(1L, active?.networkRevision)

        // If verification already resolved on server, reconnect clears pending dialog.
        extensions.startVerificationHandler = { null }
        networkMonitor.reconnections.emit(Unit)
        runCurrent()
        assertNull(coordinator.pendingVerification.value)

        watchJob.cancelAndJoin()
    }

    @Test
    fun dismissCooldownPausesAutomaticChallengesWhileAllowingUserInitiated() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val extensions = FakeExtensionsGateway()
        var nowMs = 10_000L
        extensions.snapshot = extensions.snapshot.copy(
            installed = listOf(
                makeInstalledExtension(
                    id = "ext-a",
                    enabled = true,
                    requiresSignedSession = true,
                    sessionPresent = true,
                ),
            ),
        )
        extensions.pendingVerification = makePendingVerification(
            extensionId = "ext-a",
            authUrl = "https://gateway.example/challenge?id=auto",
        )
        val coordinator = createCoordinator(
            scope = this,
            dispatcher = dispatcher,
            extensions = extensions,
            clockMs = { nowMs },
        )

        coordinator.dismissVerification()
        assertNull(coordinator.pendingVerification.value)

        // During 30m cooldown, automatic maintenance passes canOfferInteractive = false.
        nowMs += 60_000L
        coordinator.maintainSessions()
        assertEquals(true to false, extensions.maintainSessionCalls.last())
        assertNull(coordinator.pendingVerification.value)

        // User-initiated verification bypasses the cooldown immediately.
        coordinator.requestVerification("ext-a", "https://gateway.example/challenge?id=manual")
        val manual = coordinator.pendingVerification.value
        assertNotNull(manual)
        assertTrue(manual!!.userInitiated)
        assertFalse(manual.trySilently)

        // Dismiss again, advance past 30m cooldown, and verify automatic offering resumes.
        coordinator.dismissVerification()
        nowMs += ExtensionSessionCoordinator.DISMISS_COOLDOWN_MS + 1L
        coordinator.maintainSessions()
        assertEquals(true to true, extensions.maintainSessionCalls.last())
        assertNotNull(coordinator.pendingVerification.value)
    }

    @Test
    fun coldReturnAcceptBrowserGrantMatchesPersistedTypedPendingAuthUrl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val extensions = FakeExtensionsGateway()
        val challengeUrl = "https://gateway.example/challenge?cb=sonata%3A%2F%2Fsession-grant%3Fstate%3Dabc123"
        val callbackUrl = "sonata://session-grant?state=abc123&grant=gr_cold_return_1"
        val authenticatedSnap = extensions.snapshot.copy(
            installed = listOf(
                makeInstalledExtension(
                    id = "ext-cold",
                    enabled = true,
                    requiresSignedSession = true,
                    sessionPresent = true,
                    sessionAuthenticated = true,
                ),
            ),
        )
        extensions.snapshot = extensions.snapshot.copy(
            installed = listOf(
                makeInstalledExtension(
                    id = "ext-cold",
                    enabled = true,
                    requiresSignedSession = true,
                    pendingAuthUrl = challengeUrl,
                ),
            ),
        )
        extensions.completeGrantHandler = { _, _ -> authenticatedSnap }

        val coordinator = createCoordinator(
            scope = this,
            dispatcher = dispatcher,
            extensions = extensions,
        )

        // Non-matching callback state is ignored.
        coordinator.acceptBrowserGrant("sonata://session-grant?state=wrong&grant=gr_cold_return_1")
        advanceUntilIdle()
        assertTrue(extensions.completeGrantCalls.isEmpty())

        // Matching cold-return callback matches persisted pendingAuthUrl and completes grant.
        coordinator.acceptBrowserGrant(callbackUrl)
        advanceUntilIdle()
        assertEquals(listOf("ext-cold" to callbackUrl), extensions.completeGrantCalls)
        assertTrue(coordinator.snapshot.value.installed.single().sessionAuthenticated)
    }

    @Test
    fun completeVerificationTriggersRetriesAndHandlesFailureCooldown() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val extensions = FakeExtensionsGateway()
        var nowMs = 50_000L
        val keepAliveCalls = mutableListOf<Boolean>()
        val statusMessages = mutableListOf<String>()
        val cacheClears = mutableListOf<Unit>()
        val playbackRetries = mutableListOf<Unit>()
        val repairRetries = mutableListOf<Unit>()
        val searchRetries = mutableListOf<Unit>()
        val trackRetries = mutableListOf<PendingExtensionVerificationUi>()

        val coordinator = createCoordinator(
            scope = this,
            dispatcher = dispatcher,
            extensions = extensions,
            clockMs = { nowMs },
            keepAliveCalls = keepAliveCalls,
            statusMessages = statusMessages,
            cacheClears = cacheClears,
            playbackRetries = playbackRetries,
            repairRetries = repairRetries,
            searchRetries = searchRetries,
            trackRetries = trackRetries,
        )

        val retryTrack = AndroidTrack("ext:ext-a:1", "Title", "Artist", "Album", 180uL, null, false)
        extensions.completeGrantHandler = { _, _ ->
            extensions.snapshot.copy(
                installed = listOf(
                    makeInstalledExtension(
                        id = "ext-a",
                        enabled = true,
                        requiresSignedSession = true,
                        sessionPresent = true,
                        sessionAuthenticated = true,
                    ),
                ),
            )
        }

        coordinator.offerVerification(
            PendingExtensionVerificationUi(
                extensionId = "ext-a",
                authUrl = "https://gateway.example/challenge?id=1",
                retryTrack = retryTrack,
                retrySearch = true,
                playbackGeneration = 7L,
            ),
        )
        coordinator.completeVerification(
            extensionId = "ext-a",
            authUrl = "https://gateway.example/challenge?id=1",
            grantOrUrl = "gr_success_token",
        )
        advanceUntilIdle()

        assertNull(coordinator.pendingVerification.value)
        assertEquals(listOf("Verified"), statusMessages)
        assertEquals(1, cacheClears.size)
        assertEquals(0, playbackRetries.size)
        assertEquals(1, repairRetries.size)
        assertEquals(1, searchRetries.size)
        assertEquals(1, trackRetries.size)
        assertEquals(retryTrack.id, trackRetries.single().retryTrack?.id)
        assertEquals(listOf(true), keepAliveCalls)

        // When retryTrack == null, lossless playback retry is invoked instead of track retry.
        coordinator.offerVerification(
            PendingExtensionVerificationUi(
                extensionId = "ext-a",
                authUrl = "https://gateway.example/challenge?id=2",
                retryTrack = null,
                retrySearch = false,
            ),
        )
        coordinator.completeVerification(
            extensionId = "ext-a",
            authUrl = "https://gateway.example/challenge?id=2",
            grantOrUrl = "gr_success_2",
        )
        advanceUntilIdle()
        assertEquals(1, playbackRetries.size)

        // Failure triggers 5m cooldown and status message.
        extensions.completeGrantHandler = { _, _ -> throw java.io.IOException("network down") }
        coordinator.offerVerification(
            PendingExtensionVerificationUi(
                extensionId = "ext-a",
                authUrl = "https://gateway.example/challenge?id=3",
                retryTrack = null,
            ),
        )
        coordinator.completeVerification(
            extensionId = "ext-a",
            authUrl = "https://gateway.example/challenge?id=3",
            grantOrUrl = "gr_fail",
        )
        advanceUntilIdle()
        assertEquals("Failed", statusMessages.last())
        coordinator.maintainSessions()
        assertEquals(true to false, extensions.maintainSessionCalls.last())
    }
}
