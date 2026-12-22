package dev.sonata.android

import androidx.compose.ui.unit.IntSize
import dev.sonata.android.wear.WEAR_SYNC_MAX_ATTEMPTS
import dev.sonata.android.wear.WearSessionSyncClient
import dev.sonata.android.wear.WearSessionSyncCrypto
import dev.sonata.android.wear.WearSessionSyncServer
import dev.sonata.android.wear.WearSyncError
import dev.sonata.android.wear.WearSyncException
import dev.sonata.android.wear.WearSyncServerStatus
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
            assertTrue(s.syncToWatchTitle.isNotBlank())
            assertTrue(s.syncFromPhoneAction.isNotBlank())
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
    fun wearSessionSync_loopbackClaimSucceedsOnce() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = WearSessionSyncServer(scope = scope, ttlMs = 30_000L)
        val client = WearSessionSyncClient()
        try {
            val expectedCookie = "TEST_COOKIE=test-token-1"
            server.start(
                cookieHeader = expectedCookie,
                deviceName = "Test Phone",
                bindAddress = InetAddress.getByName("127.0.0.1"),
                broadcastDiscovery = false,
            )
            val state = server.state.value
            assertEquals(WearSyncServerStatus.WAITING, state.status)
            assertEquals(6, state.pin.length)

            val beacon = client.fetchSenderInfo("127.0.0.1", state.port).getOrThrow()
            assertEquals("127.0.0.1", beacon.hostAddress)

            val wrongPin = if (state.pin == "000000") "111111" else "000000"
            val wrongRes = client.claimSession(beacon, wrongPin)
            assertTrue(wrongRes.isFailure)
            assertEquals(WearSyncError.INVALID_PIN, (wrongRes.exceptionOrNull() as? WearSyncException)?.error)

            val claim = client.claimSession(
                beacon = beacon,
                pin = state.pin,
            ).getOrThrow()
            assertEquals(expectedCookie, claim.cookieHeader)
            assertEquals("127.0.0.1", claim.peerHostAddress)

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
