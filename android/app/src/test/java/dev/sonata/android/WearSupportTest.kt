package dev.sonata.android

import androidx.compose.ui.unit.IntSize
import dev.sonata.android.connect.AndroidConnectHost
import dev.sonata.android.connect.ConnectBeacon
import dev.sonata.android.connect.ConnectCommand
import dev.sonata.android.connect.ConnectController
import dev.sonata.android.connect.ConnectStateSnapshot
import dev.sonata.android.connect.ConnectTrackSnapshot
import dev.sonata.android.connect.InMemoryConnectSecretStore
import dev.sonata.android.connect.SonataConnectClient
import dev.sonata.android.connect.WEAR_SYNC_MAX_ATTEMPTS
import dev.sonata.android.connect.WearSessionSyncClient
import dev.sonata.android.connect.WearSessionSyncCrypto
import dev.sonata.android.connect.WearSessionSyncServer
import dev.sonata.android.connect.WearSyncError
import dev.sonata.android.connect.WearSyncException
import dev.sonata.android.connect.WearSyncServerStatus
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.ui.i18n.WearStrings
import dev.sonata.android.ui.i18n.resolveWearStrings
import dev.sonata.android.ui.wear.computeWearProgressFraction
import dev.sonata.android.ui.wear.formatWearDurationMs
import dev.sonata.android.ui.wear.ringPointToFraction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class WearSupportTest {
    @Test
    fun ringPointToFraction_mapsPerimeterAnglesAndIgnoresInnerCenter() {
        val size = IntSize(454, 454)
        assertNull(ringPointToFraction(227f, 227f, size))
        assertEquals(0.5f, ringPointToFraction(227f, 10f, size)!!, 0.02f)
        assertEquals(0.2f, ringPointToFraction(10f, 227f, size)!!, 0.02f)
        assertEquals(0.8f, ringPointToFraction(444f, 227f, size)!!, 0.02f)
    }

    @Test
    fun formatWearDurationMs_formatsMinutesAndSeconds() {
        assertEquals("0:00", formatWearDurationMs(-500L))
        assertEquals("0:05", formatWearDurationMs(5_000L))
        assertEquals("3:34", formatWearDurationMs(214_000L))
    }

    @Test
    fun computeWearProgressFraction_clampsWithinUnitInterval() {
        assertEquals(0f, computeWearProgressFraction(1_000L, 0L), 0.0001f)
        assertEquals(0.5f, computeWearProgressFraction(50_000L, 100_000L), 0.0001f)
        assertEquals(1f, computeWearProgressFraction(120_000L, 100_000L), 0.0001f)
    }

    @Test
    fun wearStrings_allLocalesHaveNonBlankCopy() {
        val locales = listOf(AppLanguage.ENGLISH, AppLanguage.TURKISH, AppLanguage.RUSSIAN)
        for (lang in locales) {
            val s: WearStrings = resolveWearStrings(lang)
            assertTrue(s.appTitle.isNotBlank())
            assertTrue(s.noTrackPlaying.isNotBlank())
            assertTrue(s.playlistsTitle.isNotBlank())
            assertTrue(s.searchTitle.isNotBlank())
            assertTrue(s.queueHeader.isNotBlank())
            assertTrue(s.connectHeader.isNotBlank())
            assertTrue(s.syncToWatchTitle.isNotBlank())
            assertTrue(s.syncFromPhoneAction.isNotBlank())
            assertTrue(s.playingOnDevice("Test Device").isNotBlank())
            assertTrue(s.songsCount(3).isNotBlank())
            assertTrue(s.signedInAs("Test User").isNotBlank())
            assertTrue(s.syncExpiresIn("2:30").isNotBlank())
        }
    }

    @Test
    fun wearSessionSyncCrypto_encryptsAndVerifiesProof() {
        val pin = "482913"
        val salt = "test-salt-1234567890"
        val nonce = "test-nonce-1234567890"
        val key = WearSessionSyncCrypto.deriveKey(pin, salt)
        val wrongKey = WearSessionSyncCrypto.deriveKey("000000", salt)

        val proof = WearSessionSyncCrypto.computeClaimProof(key, nonce)
        assertTrue(WearSessionSyncCrypto.verifyClaimProof(key, nonce, proof))
        assertFalse(WearSessionSyncCrypto.verifyClaimProof(wrongKey, nonce, proof))

        val payload = "TEST_COOKIE=test-token-1"
        val (iv, ct) = WearSessionSyncCrypto.encryptPayload(key, salt, nonce, payload)
        assertEquals(payload, WearSessionSyncCrypto.decryptPayload(key, salt, nonce, iv, ct))
    }

    @Test
    fun wearSessionSync_loopbackClaimSucceedsOnceAndExchangesCompanionTrust() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = WearSessionSyncServer(scope = scope, ttlMs = 30_000L)
        val client = WearSessionSyncClient()
        val pairedPeerId = AtomicReference<String?>(null)
        val pairedPeerName = AtomicReference<String?>(null)
        val pairedToken = AtomicReference<String?>(null)
        try {
            val expectedCookie = "TEST_COOKIE=test-token-1"
            server.start(
                cookieHeader = expectedCookie,
                deviceName = "Test Phone",
                hostDeviceId = "test-phone-1",
                hostConnectPort = 45999,
                onPeerPaired = { peerId, peerName, token ->
                    pairedPeerId.set(peerId)
                    pairedPeerName.set(peerName)
                    pairedToken.set(token)
                },
                bindAddress = InetAddress.getByName("127.0.0.1"),
                broadcastDiscovery = false,
            )
            val state = server.state.value
            assertEquals(WearSyncServerStatus.WAITING, state.status)
            assertEquals(6, state.pin.length)

            val beacon = client.fetchSenderInfo("127.0.0.1", state.port).getOrThrow()
            assertEquals("127.0.0.1", beacon.hostAddress)

            val wrongPin = if (state.pin == "000000") "111111" else "000000"
            val wrongRes = client.claimSession(beacon, wrongPin, localDeviceId = "test-watch-1", localDeviceName = "Test Watch")
            assertTrue(wrongRes.isFailure)
            assertEquals(WearSyncError.INVALID_PIN, (wrongRes.exceptionOrNull() as? WearSyncException)?.error)
            assertNull(pairedPeerId.get())

            val claim = client.claimSession(
                beacon = beacon,
                pin = state.pin,
                localDeviceId = "test-watch-1",
                localDeviceName = "Test Watch",
            ).getOrThrow()
            assertEquals(expectedCookie, claim.cookieHeader)
            assertEquals("test-phone-1", claim.peerDeviceId)
            assertEquals("Test Phone", claim.peerDeviceName)
            assertEquals(45999, claim.peerConnectPort)
            assertEquals("127.0.0.1", claim.peerHostAddress)
            assertNotNull(claim.connectSecret)
            assertEquals("test-watch-1", pairedPeerId.get())
            assertEquals("Test Watch", pairedPeerName.get())
            assertEquals(claim.connectSecret, pairedToken.get())

            val deadline = System.currentTimeMillis() + 2_000L
            while (server.state.value.status != WearSyncServerStatus.COMPLETED && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(WearSyncServerStatus.COMPLETED, server.state.value.status)

            // Single-use: second claim must fail after server shuts down.
            val replayRes = client.claimSession(beacon, state.pin)
            assertTrue(replayRes.isFailure)
        } finally {
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun androidConnectHost_servesSignedStateAndDispatchesCommands() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hostStore = InMemoryConnectSecretStore()
        val mockToken = "test-token-bidirectional-1"
        hostStore.saveSecret("test-watch-1", mockToken)
        hostStore.saveDeviceName("test-watch-1", "Test Watch")

        val receivedCommands = CopyOnWriteArrayList<ConnectCommand>()
        val host = AndroidConnectHost(
            scope = scope,
            deviceIdProvider = { "test-phone-1" },
            deviceNameProvider = { "Test Phone" },
            platform = "android",
            appVersionProvider = { "1.0.0" },
            secretStore = hostStore,
            stateSnapshotProvider = {
                ConnectStateSnapshot(
                    deviceId = "test-phone-1",
                    deviceName = "Test Phone",
                    isPlaying = true,
                    positionMs = 42_000L,
                    durationMs = 180_000L,
                    volume = 0.75f,
                    activeTrack = ConnectTrackSnapshot(
                        id = "test-track-1",
                        title = "Test Track",
                        artist = "Test Artist",
                        album = "Test Album",
                        durationSecs = 180L,
                        thumbnailUrl = null,
                    ),
                    queue = listOf(
                        ConnectTrackSnapshot(
                            id = "test-track-1",
                            title = "Test Track",
                            artist = "Test Artist",
                            album = "Test Album",
                            durationSecs = 180L,
                            thumbnailUrl = null,
                        ),
                    ),
                    queueIndex = 0,
                )
            },
            onCommand = { receivedCommands.add(it) },
        )
        try {
            val port = host.start(
                bindAddress = InetAddress.getByName("127.0.0.1"),
                broadcastDiscovery = false,
            )
            assertTrue(port > 0)
            val baseUrl = "http://127.0.0.1:$port"
            val watchClient = SonataConnectClient(localDeviceId = "test-watch-1")

            assertTrue(watchClient.checkTrust(baseUrl, mockToken).getOrThrow())
            assertFalse(watchClient.checkTrust(baseUrl, "wrong-token").getOrThrow())

            val snapshot = watchClient.fetchState(baseUrl, mockToken).getOrThrow()
            assertEquals("test-phone-1", snapshot.deviceId)
            assertEquals("test-track-1", snapshot.activeTrack?.id)
            assertTrue(snapshot.isPlaying)
            assertEquals(42_000L, snapshot.positionMs)

            assertTrue(watchClient.sendCommand(baseUrl, mockToken, ConnectCommand.Pause).isSuccess)
            assertTrue(watchClient.sendCommand(baseUrl, mockToken, ConnectCommand.SeekAbsolute(90_000L)).isSuccess)
            assertTrue(
                watchClient.sendCommand(
                    baseUrl,
                    mockToken,
                    ConnectCommand.TransferQueue(
                        tracks = listOf(
                            ConnectTrackSnapshot(
                                id = "test-track-2",
                                title = "Test Track 2",
                                artist = "Test Artist",
                                album = "Test Album",
                                durationSecs = 200L,
                                thumbnailUrl = null,
                            ),
                        ),
                        startIndex = 0,
                        positionMs = 12_000L,
                        playWhenReady = true,
                    ),
                ).isSuccess,
            )
            assertTrue(watchClient.sendCommand(baseUrl, "wrong-token", ConnectCommand.Play).isFailure)

            assertEquals(3, receivedCommands.size)
            assertTrue(receivedCommands[0] is ConnectCommand.Pause)
            assertEquals(90_000L, (receivedCommands[1] as ConnectCommand.SeekAbsolute).positionMs)
            val transfer = receivedCommands[2] as ConnectCommand.TransferQueue
            assertEquals("test-track-2", transfer.tracks.first().id)
            assertEquals(12_000L, transfer.positionMs)
        } finally {
            host.stop()
            scope.cancel()
        }
    }

    @Test
    fun connectController_autoReconnectsOnlyToPairedCompanionAndRespectsManualDisconnect() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val hostStore = InMemoryConnectSecretStore()
        val mockToken = "test-token-companion-1"
        hostStore.saveSecret("test-watch-1", mockToken)
        hostStore.saveDeviceName("test-watch-1", "Test Watch")

        val phoneHost = AndroidConnectHost(
            scope = scope,
            deviceIdProvider = { "test-phone-1" },
            deviceNameProvider = { "Test Phone" },
            platform = "android",
            appVersionProvider = { "1.0.0" },
            secretStore = hostStore,
            stateSnapshotProvider = {
                ConnectStateSnapshot(
                    deviceId = "test-phone-1",
                    deviceName = "Test Phone",
                    isPlaying = true,
                    positionMs = 5_000L,
                    durationMs = 120_000L,
                    volume = 1f,
                    activeTrack = null,
                )
            },
            onCommand = {},
        )
        val watchStore = InMemoryConnectSecretStore()
        watchStore.saveSecret("other-desktop-1", "test-token-other-1")
        watchStore.saveDeviceName("other-desktop-1", "Test Desktop")

        val watchClient = SonataConnectClient(localDeviceId = "test-watch-1")
        val autoConnectCallbacks = AtomicInteger(0)
        val controller = ConnectController(
            client = watchClient,
            secretStore = watchStore,
            scope = scope,
            deviceNameProvider = { "Test Watch" },
            localDeviceIdProvider = { "test-watch-1" },
            autoConnectCompanion = true,
            canAutoConnectCompanion = { true },
            onCompanionAutoConnected = { autoConnectCallbacks.incrementAndGet() },
            statePollIntervalMs = 60_000L,
        )
        try {
            val phonePort = phoneHost.start(
                bindAddress = InetAddress.getByName("127.0.0.1"),
                broadcastDiscovery = false,
            )
            controller.setEnabled(true)

            // Self-beacon must be ignored, and ordinary non-companion trusted peer must NOT auto-connect.
            val selfBeacon = ConnectBeacon(
                deviceId = "test-watch-1",
                deviceName = "Test Watch",
                platform = "wear",
                httpPort = 45901,
                hostAddress = "127.0.0.1",
            )
            val otherBeacon = ConnectBeacon(
                deviceId = "other-desktop-1",
                deviceName = "Test Desktop",
                platform = "linux",
                httpPort = phonePort,
                hostAddress = "127.0.0.1",
            )
            watchClient.ingestBeaconPacket(selfBeacon.toJson(), "127.0.0.1")
            watchClient.ingestBeaconPacket(otherBeacon.toJson(), "127.0.0.1")
            Thread.sleep(200)
            assertTrue(controller.state.value.discoveredDevices.none { it.deviceId == "test-watch-1" })
            assertNull(controller.state.value.activePeer)

            // Register phone as companion -> companion beacon must auto-connect.
            controller.registerTrustedPeer(
                deviceId = "test-phone-1",
                deviceName = "Test Phone",
                sharedSecret = mockToken,
                markAsCompanion = true,
            )
            assertTrue(controller.hasCompanionDevice())
            val phoneBeacon = ConnectBeacon(
                deviceId = "test-phone-1",
                deviceName = "Test Phone",
                platform = "android",
                httpPort = phonePort,
                hostAddress = "127.0.0.1",
            )
            watchClient.ingestBeaconPacket(phoneBeacon.toJson(), "127.0.0.1")

            val deadline = System.currentTimeMillis() + 3_000L
            while (controller.state.value.activePeer?.deviceId != "test-phone-1" && System.currentTimeMillis() < deadline) {
                Thread.sleep(15)
            }
            assertEquals("test-phone-1", controller.state.value.activePeer?.deviceId)
            assertEquals(1, autoConnectCallbacks.get())

            // Manual disconnect must suppress auto-reconnect when beacon arrives again.
            controller.disconnect(userInitiated = true)
            assertNull(controller.state.value.activePeer)
            watchClient.ingestBeaconPacket(phoneBeacon.toJson(), "127.0.0.1")
            Thread.sleep(200)
            assertNull(controller.state.value.activePeer)
        } finally {
            controller.close()
            phoneHost.stop()
            scope.cancel()
        }
    }

    @Test
    fun playbackQueueBridge_externalSeekAndLikeResetCleanly() {
        val coordinator = AudioPipelineCoordinator()
        assertFalse(coordinator.hasActiveQueueCallbacks())

        var seekedPos = -1L
        var likedFlag: Boolean? = null
        coordinator.setQueueCallbacks(
            QueueCallbacks(
                onExternalSeek = { pos -> seekedPos = pos },
                onSetCurrentTrackLiked = { liked -> likedFlag = liked },
            ),
        )
        assertTrue(coordinator.hasActiveQueueCallbacks())

        coordinator.queueCallbacks.onExternalSeek(85_000L)
        coordinator.queueCallbacks.onSetCurrentTrackLiked(true)
        assertEquals(85_000L, seekedPos)
        assertEquals(true, likedFlag)

        coordinator.clearQueueCallbacks()
        assertFalse(coordinator.hasActiveQueueCallbacks())
    }

    @Test
    fun wearSessionSync_locksOutAfterMaxWrongPinAttempts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = WearSessionSyncServer(scope = scope, ttlMs = 30_000L)
        val client = WearSessionSyncClient()
        try {
            server.start(
                cookieHeader = "TEST_COOKIE=test-token-2",
                deviceName = "Test Phone",
                bindAddress = InetAddress.getByName("127.0.0.1"),
                broadcastDiscovery = false,
            )
            val state = server.state.value
            val beacon = client.fetchSenderInfo("127.0.0.1", state.port).getOrThrow()
            val wrongPin = if (state.pin == "000000") "111111" else "000000"

            repeat(WEAR_SYNC_MAX_ATTEMPTS - 1) {
                val res = client.claimSession(beacon, wrongPin)
                assertEquals(WearSyncError.INVALID_PIN, (res.exceptionOrNull() as? WearSyncException)?.error)
            }
            val finalRes = client.claimSession(beacon, wrongPin)
            assertEquals(WearSyncError.LOCKED_OUT, (finalRes.exceptionOrNull() as? WearSyncException)?.error)

            val deadline = System.currentTimeMillis() + 2_000L
            while (server.state.value.status != WearSyncServerStatus.LOCKED_OUT && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(WearSyncServerStatus.LOCKED_OUT, server.state.value.status)
        } finally {
            server.stop()
            scope.cancel()
        }
    }
}
