package dev.sonata.android

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.sonata.android.connect.ConnectBeacon
import dev.sonata.android.connect.ConnectCommand
import dev.sonata.android.connect.ConnectController
import dev.sonata.android.connect.ConnectDeviceInfo
import dev.sonata.android.connect.ConnectError
import dev.sonata.android.connect.ConnectPlaybackRouter
import dev.sonata.android.connect.ConnectStateSnapshot
import dev.sonata.android.connect.ConnectTrackSnapshot
import dev.sonata.android.connect.InMemoryConnectSecretStore
import dev.sonata.android.connect.PairAck
import dev.sonata.android.connect.PairApprovalInitAck
import dev.sonata.android.connect.PairApprovalStatus
import dev.sonata.android.connect.PairRequest
import dev.sonata.android.connect.PairStatusAck
import dev.sonata.android.connect.SonataConnectClient
import dev.sonata.android.connect.SonataConnectCrypto
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.LiveAutoDataProvider
import dev.sonata.android.playback.QueueCallbacks
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.ui.i18n.EnglishEcosystemStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.viewmodel.CoreControllerEnv
import dev.sonata.android.viewmodel.EcosystemAndStatsController
import dev.sonata.android.viewmodel.EngineAccess
import dev.sonata.android.viewmodel.LibraryActionsPort
import dev.sonata.android.viewmodel.NavigationUiPort
import dev.sonata.android.viewmodel.PlaybackActionsPort
import dev.sonata.android.viewmodel.SharedStateSlices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidSourceStat
import uniffi.sonata_android.AndroidStatsSummary
import uniffi.sonata_android.AndroidStatsWindow
import uniffi.sonata_android.AndroidTrack
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.concurrent.thread

class Faz4UiIntegrationTest {

    private fun track(
        id: String,
        title: String,
        artist: String = "Artist",
        album: String = "Album",
        durationSecs: ULong? = 210uL,
    ) = AndroidTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        durationSecs = durationSecs,
        thumbnailUrl = "https://example.com/$id.jpg",
        liked = id.startsWith("liked"),
        albumId = "alb_$id",
        isExplicit = false,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `EcosystemAndStatsController queries stats windows and records plays via narrow PersonalStatsGateway`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controllerScope = CoroutineScope(dispatcher + SupervisorJob())
        try {
        val statsGateway = FakePersonalStatsGateway()
        val weekSummary = AndroidStatsSummary(
            totalPlays = 1uL,
            totalMinutes = 4uL,
            uniqueTracks = 1uL,
            uniqueArtists = 1uL,
            streakDays = 1uL,
            topArtists = emptyList(),
            topTracks = emptyList(),
            topAlbums = emptyList(),
            sourceBreakdown = listOf(AndroidSourceStat("YTM", 1uL, 4uL)),
        )
        val yearSummary = weekSummary.copy(
            totalPlays = 3uL,
            totalMinutes = 12uL,
            sourceBreakdown = listOf(AndroidSourceStat("JFN", 1uL, 5uL)),
        )
        statsGateway.queryListeningStatsHandler = { window ->
            when (window) {
                AndroidStatsWindow.WEEK -> weekSummary
                AndroidStatsWindow.YEAR -> yearSummary
                else -> weekSummary
            }
        }

        val prefsMap = HashMap<String, Any?>()
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "putString", "putInt", "putLong", "putFloat", "putBoolean" -> {
                    (args?.getOrNull(0) as? String)?.let { prefsMap[it] = args[1] }
                    proxy
                }
                "putStringSet" -> {
                    (args?.getOrNull(0) as? String)?.let { prefsMap[it] = (args[1] as? Set<*>)?.toSet() }
                    proxy
                }
                "commit" -> true
                else -> proxy
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getAll" -> HashMap(prefsMap)
                "getString" -> prefsMap[args?.getOrNull(0)] as? String ?: args?.getOrNull(1)
                "getStringSet" -> (prefsMap[args?.getOrNull(0)] as? Set<*>)?.toMutableSet() ?: args?.getOrNull(1)
                "getInt" -> prefsMap[args?.getOrNull(0)] as? Int ?: (args?.getOrNull(1) ?: 0)
                "getLong" -> prefsMap[args?.getOrNull(0)] as? Long ?: (args?.getOrNull(1) ?: 0L)
                "getFloat" -> prefsMap[args?.getOrNull(0)] as? Float ?: (args?.getOrNull(1) ?: 0f)
                "getBoolean" -> prefsMap[args?.getOrNull(0)] as? Boolean ?: (args?.getOrNull(1) ?: false)
                "contains" -> prefsMap.containsKey(args?.getOrNull(0))
                "edit" -> editor
                else -> Unit
            }
        } as SharedPreferences
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        val env = CoreControllerEnv(
            scope = controllerScope,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            preferences = SonataPreferences(ctx),
            engineAccess = object : EngineAccess {
                override val engineInitFailed: Boolean = false
                override suspend fun requireCatalogAuthOrNull(): CatalogAuthGateway? = null
                override suspend fun requireMediaStreamOrNull(): MediaStreamGateway? = null
                override suspend fun requireServersOrNull(): ServersGateway? = null
                override suspend fun requirePersonalStatsOrNull(): PersonalStatsGateway = statsGateway
                override suspend fun requireAutomixOrNull(): AutomixGateway? = null
                override suspend fun requireExtensionsOrNull(): ExtensionsGateway? = null
                override fun engineUnavailableMessage(): String = "unavailable"
                override fun ensureBootstrapIfNeeded() = Unit
            },
            stringsProvider = { EnglishSonataStrings },
            statusMessage = MutableStateFlow(""),
        )
        fun <T : Any> noopProxy(clazz: Class<T>): T {
            @Suppress("UNCHECKED_CAST")
            return Proxy.newProxyInstance(clazz.classLoader, arrayOf(clazz)) { _, _, _ -> Unit } as T
        }
        val controller = EcosystemAndStatsController(
            application = Application(),
            env = env,
            slices = noopProxy(SharedStateSlices::class.java),
            prefsDelegate = lazyOf(prefs),
            playbackActionsPort = noopProxy(PlaybackActionsPort::class.java),
            libraryActionsPort = noopProxy(LibraryActionsPort::class.java),
            navigationPort = noopProxy(NavigationUiPort::class.java),
            autoDataProviderProvider = { error("unused in unit test") },
        )

        controller.selectStatsWindow(AndroidStatsWindow.YEAR)
        advanceUntilIdle()
        assertEquals(AndroidStatsWindow.YEAR, controller.ecosystemState.value.statsWindow)
        assertEquals(
            "queried=${statsGateway.queriedWindows} loading=${controller.ecosystemState.value.statsLoading}",
            yearSummary,
            controller.ecosystemState.value.statsSummary,
        )

        val playedTrack = track("yt_1", "Song Week", "Artist A", "Album 1", 240uL)
        controller.dispatchRecordListeningStat(playedTrack, "YTM", 240uL, 1_700_500_000uL)
        advanceUntilIdle()
        assertEquals(1, statsGateway.recordedStats.size)
        assertEquals("yt_1", statsGateway.recordedStats.single().trackId)
        assertEquals(AndroidStatsWindow.YEAR, statsGateway.queriedWindows.last())
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun `scrobble threshold tracker enforces 40s and 50 percent rule without duplicate triggers`() {
        val tracker = ScrobbleAndStatsTracker()

        // Long track (240s): 40s triggers before 50% (120s)
        val longTrack = track("yt_long", "Long Song", durationSecs = 240uL)
        tracker.onTrackStarted(generation = 1L, track = longTrack, sourceTag = "YTM", startedAtUnixSecs = 1_700_000_000L)
        assertEquals(longTrack, tracker.consumeNowPlaying(1L))
        assertNull("Now playing must only fire once", tracker.consumeNowPlaying(1L))

        val beforeThreshold = tracker.advance(1L, 39_000L)
        assertNull(beforeThreshold.scrobbleTriggerTimestampUnix)
        assertNull(beforeThreshold.statsPlayedSecs)
        assertFalse(tracker.isThresholdTriggered(1L))

        val atThreshold = tracker.advance(1L, 1_500L)
        assertEquals(1_700_000_000L, atThreshold.scrobbleTriggerTimestampUnix)
        assertEquals(240L, atThreshold.statsPlayedSecs)
        assertEquals("YTM", atThreshold.sourceTag)
        assertTrue(tracker.isThresholdTriggered(1L))

        val afterThreshold = tracker.advance(1L, 60_000L)
        assertNull("Must not double-scrobble", afterThreshold.scrobbleTriggerTimestampUnix)
        assertNull("Must not double-record stats", afterThreshold.statsPlayedSecs)

        // Short track (50s): 50% (25s) triggers before 40s
        val shortTrack = track("local:short", "Short Track", durationSecs = 50uL)
        tracker.onTrackStarted(generation = 2L, track = shortTrack, sourceTag = "LOC", startedAtUnixSecs = 1_700_001_000L)
        assertNull(tracker.advance(2L, 24_000L).scrobbleTriggerTimestampUnix)
        val shortHit = tracker.advance(2L, 1_000L)
        assertEquals(1_700_001_000L, shortHit.scrobbleTriggerTimestampUnix)
        assertEquals(50L, shortHit.statsPlayedSecs)
        assertEquals("LOC", shortHit.sourceTag)

        // Unknown duration requires full 40s
        val unknownDur = track("yt_unknown", "Unknown", durationSecs = null)
        tracker.onTrackStarted(generation = 3L, track = unknownDur, sourceTag = "YTM", startedAtUnixSecs = 1_700_002_000L)
        assertNull(tracker.advance(3L, 39_000L).scrobbleTriggerTimestampUnix)
        val unknownHit = tracker.advance(3L, 1_000L)
        assertEquals(1_700_002_000L, unknownHit.scrobbleTriggerTimestampUnix)
        assertEquals(40L, unknownHit.statsPlayedSecs)
    }

    @Test
    fun `auto browser provider exposes live categories and dispatches QueueCallbacks onPlayMediaId`() {
        val coordinator = AudioPipelineCoordinator()
        val liked = listOf(track("liked_1", "Liked Track"))
        val personal = listOf(AndroidPlaylist("personal:p1", "Lossless Vault", null, isOwned = true))
        val ytmPlaylists = listOf(AndroidPlaylist("PL_road", "Roadtrip", null, isOwned = false))
        val personalTracks = listOf(track("local:10", "FLAC Track"))
        val ytmTracks = listOf(track("yt_road_1", "Road Song"))
        val downloads = listOf(track("dl_1", "Offline Track"))
        val local = listOf(track("local:10", "FLAC Track"))
        val recent = listOf(track("rec_1", "Recent Track"))

        val provider = LiveAutoDataProvider(
            likedTracksProvider = { liked },
            playlistsProvider = { ytmPlaylists + personal },
            playlistTracksProvider = { id ->
                when (id) {
                    "personal:p1" -> personalTracks
                    "PL_road" -> ytmTracks
                    else -> emptyList()
                }
            },
            downloadedTracksProvider = { downloads },
            localTracksProvider = { local },
            recentTracksProvider = { recent },
        )

        val browser = SonataAutoBrowser(
            dataProvider = provider,
            stringsProvider = { EnglishEcosystemStrings },
        )

        fun selectedId(item: androidx.media3.common.MediaItem): String {
            val selection = requireNotNull(browser.resolveSelection(item.mediaId))
            return selection.tracks[selection.index].id
        }
        assertEquals(listOf("liked_1"), browser.getChildren(SonataAutoBrowser.LIKED_ID)?.map(::selectedId))
        assertEquals(
            listOf("sonata:playlist:PL_road", "sonata:playlist:personal:p1"),
            browser.getChildren(SonataAutoBrowser.PLAYLISTS_ID)?.map { it.mediaId },
        )
        assertEquals(listOf("local:10"), browser.getChildren("sonata:playlist:personal:p1")?.map(::selectedId))
        assertEquals(listOf("dl_1"), browser.getChildren(SonataAutoBrowser.DOWNLOADS_ID)?.map(::selectedId))
        assertEquals(listOf("local:10"), browser.getChildren(SonataAutoBrowser.LOCAL_ID)?.map(::selectedId))
        assertEquals(listOf("rec_1"), browser.getChildren(SonataAutoBrowser.RECENT_ID)?.map(::selectedId))

        var playedPair: Pair<AndroidTrack, List<AndroidTrack>>? = null
        coordinator.setQueueCallbacks(
            QueueCallbacks(
                onPlayMediaId = { mediaId ->
                    playedPair = provider.resolvePlaybackTarget(mediaId)
                },
            ),
        )

        coordinator.queueCallbacks.onPlayMediaId("dl_1")
        assertNotNull(playedPair)
        assertEquals("dl_1", playedPair!!.first.id)
        assertEquals(listOf("dl_1"), playedPair!!.second.map { it.id })

        coordinator.queueCallbacks.onPlayMediaId("sonata:playlist:PL_road")
        assertNotNull(playedPair)
        assertEquals("yt_road_1", playedPair!!.first.id)
        assertEquals(listOf("yt_road_1"), playedPair!!.second.map { it.id })

        coordinator.clearQueueCallbacks()
    }

    @Test
    fun `connect controller pairs via 6-digit PIN, dispatches remote controls, and transfers queue`() = runTest {
        val secret = "connect-test-secret-0123456789"
        val receivedCommands = mutableListOf<ConnectCommand>()
        val server = ServerSocket(0)
        val port = server.localPort

        val serverThread = thread(isDaemon = true) {
            // Pair + fetchState + Pause + fetchState + TransferQueue + fetchState
            repeat(6) {
                val sock = runCatching { server.accept() }.getOrNull() ?: return@thread
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                    val reqLine = reader.readLine().orEmpty()
                    val headers = HashMap<String, String>()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val name = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                            val value = line.substring(idx + 1).trim()
                            headers[name] = value
                            if (name == "content-length") contentLen = value.toIntOrNull() ?: 0
                        }
                    }
                    val body = if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(buf, read, contentLen - read)
                            if (n < 0) break
                            read += n
                        }
                        String(buf, 0, read)
                    } else {
                        ""
                    }

                    val resp = when {
                        reqLine.startsWith("POST /connect/pair") -> {
                            val req = PairRequest.fromJson(body)
                            assertEquals("482910", req?.pin)
                            PairAck(
                                accepted = true,
                                deviceId = "desktop-host",
                                deviceName = "Sonata Desktop",
                                sharedSecret = secret,
                            ).toJson()
                        }
                        reqLine.startsWith("GET /connect/state") -> {
                            ConnectStateSnapshot(
                                deviceId = "desktop-host",
                                deviceName = "Sonata Desktop",
                                isPlaying = true,
                                positionMs = 10_000L,
                                durationMs = 200_000L,
                                volume = 0.8f,
                                activeTrack = ConnectTrackSnapshot("yt_1", "Song 1", "Artist 1", "Album 1", 200L),
                            ).toJson()
                        }
                        reqLine.startsWith("POST /connect/command") -> {
                            val ts = headers[SonataConnectClient.HEADER_TIMESTAMP.lowercase(Locale.ROOT)].orEmpty()
                            val nonce = headers[SonataConnectClient.HEADER_NONCE.lowercase(Locale.ROOT)].orEmpty()
                            val sig = headers[SonataConnectClient.HEADER_SIGNATURE.lowercase(Locale.ROOT)].orEmpty()
                            assertTrue(
                                SonataConnectCrypto.verifyRequestSignature(
                                    secret,
                                    "POST",
                                    "/connect/command",
                                    ts,
                                    nonce,
                                    body,
                                    sig,
                                ),
                            )
                            val cmd = ConnectCommand.fromJson(body)
                            assertNotNull(cmd)
                            receivedCommands.add(cmd!!)
                            JSONObject().put("ok", true).toString()
                        }
                        else -> "{}"
                    }

                    val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                    val out = s.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val client = SonataConnectClient(localDeviceId = "android-peer-1")
            val controller = ConnectController(
                client = client,
                secretStore = InMemoryConnectSecretStore(),
                scope = controllerScope,
                deviceNameProvider = { "Pixel 9" },
            )

            val beacon = ConnectBeacon(
                deviceId = "desktop-host",
                deviceName = "Sonata Desktop",
                platform = "linux",
                httpPort = port,
                protocolVersion = 1,
                hostAddress = "127.0.0.1",
            )
            client.ingestBeaconPacket(beacon.toJson(), "127.0.0.1")

            assertTrue(controller.pairAndConnect(beacon, "482910"))
            assertEquals("desktop-host", controller.state.value.activePeer?.deviceId)
            assertTrue("desktop-host" in controller.state.value.pairedDeviceIds)

            assertTrue(controller.sendCommand(ConnectCommand.Pause).isSuccess)

            val queue = listOf(
                track("yt_a", "Alpha", "Artist A", "Album A", 180uL),
                track("local:b", "Beta", "Artist B", "Album B", 240uL),
            )
            val transferResult = controller.transferQueue(
                tracks = queue,
                startIndex = 1,
                positionMs = 45_000L,
                playWhenReady = true,
            )
            assertTrue(transferResult.isSuccess)

            assertEquals(2, receivedCommands.size)
            assertEquals(ConnectCommand.Pause, receivedCommands[0])
            val handoff = receivedCommands[1] as ConnectCommand.TransferQueue
            assertEquals(listOf("yt_a", "local:b"), handoff.tracks.map { it.id })
            assertEquals(1, handoff.startIndex)
            assertEquals(45_000L, handoff.positionMs)
            assertTrue(handoff.playWhenReady)

            controller.close()
        } finally {
            controllerScope.cancel()
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    @Test
    fun `connect interactive approval polls into trusted devices without auto-connecting on passive discovery`() = runTest {
        val mockPairToken = "test-connect-token-1"
        var statusPolls = 0
        val server = ServerSocket(0)
        val port = server.localPort

        val serverThread = thread(isDaemon = true) {
            // 1x POST /connect/pair/request + 3x GET /connect/pair/status (pending, pending, approved)
            repeat(4) {
                val sock = runCatching { server.accept() }.getOrNull() ?: return@thread
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                    val reqLine = reader.readLine().orEmpty()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0 && line.substring(0, idx).trim().equals("content-length", ignoreCase = true)) {
                            contentLen = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(buf, read, contentLen - read)
                            if (n < 0) break
                            read += n
                        }
                    }

                    val (statusLine, resp) = when {
                        reqLine.startsWith("POST /connect/pair/request") -> {
                            "HTTP/1.1 202 Accepted" to PairApprovalInitAck(
                                requestId = "pair-req-1",
                                status = "pending",
                                deviceId = "desktop-linux",
                                deviceName = "Sonata Linux",
                            ).toJson()
                        }
                        reqLine.startsWith("GET /connect/pair/status?request_id=pair-req-1") -> {
                            statusPolls++
                            if (statusPolls < 3) {
                                "HTTP/1.1 200 OK" to PairStatusAck(
                                    status = PairApprovalStatus.PENDING,
                                    accepted = false,
                                    deviceId = "desktop-linux",
                                    deviceName = "Sonata Linux",
                                ).toJson()
                            } else {
                                "HTTP/1.1 200 OK" to PairStatusAck(
                                    status = PairApprovalStatus.APPROVED,
                                    accepted = true,
                                    deviceId = "desktop-linux",
                                    deviceName = "Sonata Linux",
                                    sharedSecret = mockPairToken,
                                ).toJson()
                            }
                        }
                        else -> "HTTP/1.1 404 Not Found" to "{}"
                    }

                    val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                    val out = s.getOutputStream()
                    out.write(
                        (
                            "$statusLine\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secretStore = InMemoryConnectSecretStore()
        try {
            val client = SonataConnectClient(localDeviceId = "android-peer-2")
            val controller = ConnectController(
                client = client,
                secretStore = secretStore,
                scope = controllerScope,
                deviceNameProvider = { "Test Phone" },
                pairPollIntervalMs = 20L,
                pairTimeoutMs = 2_000L,
            )

            val beacon = ConnectBeacon(
                deviceId = "desktop-linux",
                deviceName = "Sonata Linux",
                platform = "linux",
                httpPort = port,
                protocolVersion = 1,
                hostAddress = "127.0.0.1",
            )
            client.ingestBeaconPacket(beacon.toJson(), "127.0.0.1")

            assertTrue(controller.requestPairApproval(beacon))
            assertEquals(3, statusPolls)
            assertTrue("desktop-linux" in controller.state.value.pairedDeviceIds)
            assertEquals("Sonata Linux", controller.state.value.trustedDeviceNames["desktop-linux"])
            assertEquals(mockPairToken, secretStore.getSecret("desktop-linux"))
            assertNull(controller.state.value.pendingPair)
            assertNull(controller.state.value.pairingError)
            // Must NOT auto-connect on approval or passive discovery.
            assertNull(controller.state.value.activePeer)
            controller.close()

            // Re-discover the same trusted host on a fresh controller: recognized as trusted, NEVER auto-connected.
            val freshClient = SonataConnectClient(localDeviceId = "android-peer-2")
            val freshController = ConnectController(
                client = freshClient,
                secretStore = secretStore,
                scope = controllerScope,
                deviceNameProvider = { "Test Phone" },
            )
            freshClient.ingestBeaconPacket(beacon.toJson(), "127.0.0.1")
            // Poll in wall-clock time because freshController dispatches on real Dispatchers.IO
            val deadlineMs = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadlineMs) {
                val snap = freshController.state.value
                if ("desktop-linux" in snap.pairedDeviceIds && snap.discoveredDevices.size == 1) {
                    break
                }
                Thread.sleep(10L)
            }
            assertTrue("desktop-linux" in freshController.state.value.pairedDeviceIds)
            assertEquals(1, freshController.state.value.discoveredDevices.size)
            assertNull(freshController.state.value.activePeer)
            freshController.close()
        } finally {
            controllerScope.cancel()
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    @Test
    fun `connect handles interactive rejection and clears stale local trust on host 401`() = runTest {
        val server = ServerSocket(0)
        val port = server.localPort
        val serverThread = thread(isDaemon = true) {
            // 1x pair/request + 1x pair/status (rejected) + 1x trust (401)
            repeat(3) {
                val sock = runCatching { server.accept() }.getOrNull() ?: return@thread
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                    val reqLine = reader.readLine().orEmpty()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0 && line.substring(0, idx).trim().equals("content-length", ignoreCase = true)) {
                            contentLen = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(buf, read, contentLen - read)
                            if (n < 0) break
                            read += n
                        }
                    }
                    val (statusLine, resp) = when {
                        reqLine.startsWith("POST /connect/pair/request") ->
                            "HTTP/1.1 202 Accepted" to PairApprovalInitAck("req-rej", "pending", "desktop-2", "Sonata Linux").toJson()
                        reqLine.startsWith("GET /connect/pair/status") ->
                            "HTTP/1.1 200 OK" to PairStatusAck(PairApprovalStatus.REJECTED, false, "desktop-2", "Sonata Linux").toJson()
                        reqLine.startsWith("GET /connect/trust") ->
                            "HTTP/1.1 401 Unauthorized" to """{"trusted":false}"""
                        else -> "HTTP/1.1 404 Not Found" to "{}"
                    }
                    val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                    val out = s.getOutputStream()
                    out.write(
                        (
                            "$statusLine\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secretStore = InMemoryConnectSecretStore()
        try {
            val client = SonataConnectClient(localDeviceId = "android-peer-3")
            val controller = ConnectController(
                client = client,
                secretStore = secretStore,
                scope = controllerScope,
                deviceNameProvider = { "Test Phone" },
                pairPollIntervalMs = 20L,
                pairTimeoutMs = 1_000L,
            )
            val beacon = ConnectBeacon("desktop-2", "Sonata Linux", "linux", port, 1, "127.0.0.1")

            assertFalse(controller.requestPairApproval(beacon))
            assertEquals(ConnectError.PAIRING_REJECTED, controller.state.value.pairingError)
            assertFalse("desktop-2" in controller.state.value.pairedDeviceIds)

            // Simulate previously trusted device revoked on host (401)
            secretStore.saveSecret("desktop-2", "stale-secret")
            secretStore.saveDeviceName("desktop-2", "Sonata Linux")
            assertFalse(controller.connectToPaired(beacon))
            assertEquals(ConnectError.TRUST_REVOKED, controller.state.value.pairingError)
            assertNull(secretStore.getSecret("desktop-2"))
            assertFalse("desktop-2" in controller.state.value.pairedDeviceIds)
            assertNull(controller.state.value.activePeer)
            controller.close()
        } finally {
            controllerScope.cancel()
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }

    @Test
    fun `connect playback router pauses local player, routes all controls until disconnect, and restores local`() = runTest {
        val secret = "router-secret-0123456789abcdef"
        val receivedCommands = mutableListOf<ConnectCommand>()
        val server = ServerSocket(0)
        val port = server.localPort

        val serverThread = thread(isDaemon = true) {
            // trust + state + 7 commands * (command + state) = 16 requests
            repeat(16) {
                val sock = runCatching { server.accept() }.getOrNull() ?: return@thread
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
                    val reqLine = reader.readLine().orEmpty()
                    val headers = HashMap<String, String>()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val name = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                            val value = line.substring(idx + 1).trim()
                            headers[name] = value
                            if (name == "content-length") contentLen = value.toIntOrNull() ?: 0
                        }
                    }
                    val body = if (contentLen > 0) {
                        val buf = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(buf, read, contentLen - read)
                            if (n < 0) break
                            read += n
                        }
                        String(buf, 0, read)
                    } else {
                        ""
                    }
                    val resp = when {
                        reqLine.startsWith("GET /connect/trust") -> """{"trusted":true}"""
                        reqLine.startsWith("GET /connect/state") -> ConnectStateSnapshot(
                            deviceId = "desktop-router",
                            deviceName = "Sonata Linux",
                            isPlaying = true,
                            positionMs = 15_000L,
                            durationMs = 210_000L,
                            volume = 0.8f,
                            activeTrack = ConnectTrackSnapshot("test-track-1", "Test Track", "Test Artist", "Test Album", 210L),
                        ).toJson()
                        reqLine.startsWith("POST /connect/command") -> {
                            val ts = headers[SonataConnectClient.HEADER_TIMESTAMP.lowercase(Locale.ROOT)].orEmpty()
                            val nonce = headers[SonataConnectClient.HEADER_NONCE.lowercase(Locale.ROOT)].orEmpty()
                            val sig = headers[SonataConnectClient.HEADER_SIGNATURE.lowercase(Locale.ROOT)].orEmpty()
                            assertTrue(
                                SonataConnectCrypto.verifyRequestSignature(
                                    secret,
                                    "POST",
                                    "/connect/command",
                                    ts,
                                    nonce,
                                    body,
                                    sig,
                                ),
                            )
                            ConnectCommand.fromJson(body)?.let(receivedCommands::add)
                            """{"ok":true}"""
                        }
                        else -> "{}"
                    }
                    val bytes = resp.toByteArray(StandardCharsets.UTF_8)
                    val out = s.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(StandardCharsets.US_ASCII),
                    )
                    out.write(bytes)
                    out.flush()
                }
            }
        }

        val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val secretStore = InMemoryConnectSecretStore().apply {
            saveSecret("desktop-router", secret)
            saveDeviceName("desktop-router", "Sonata Linux")
        }
        try {
            val client = SonataConnectClient(localDeviceId = "android-router-1")
            val controller = ConnectController(
                client = client,
                secretStore = secretStore,
                scope = controllerScope,
                deviceNameProvider = { "Test Phone" },
                statePollIntervalMs = 60_000L,
            )
            val router = ConnectPlaybackRouter(controller)
            val beacon = ConnectBeacon("desktop-router", "Sonata Linux", "linux", port, 1, "127.0.0.1")

            var localCalls = 0
            val t1 = track("test-track-1", "Track One", "Test Artist")
            val t2 = track("test-track-2", "Track Two", "Test Artist")
            val t3 = track("test-track-3", "Track Three", "Test Artist")

            // Before connecting: everything stays local
            assertFalse(router.playTrack(t1, listOf(t1, t2)) { _, _ -> localCalls++ })
            assertFalse(router.syncUpdatedQueue(listOf(t1, t3, t2), currentIndex = 0, positionMs = 12_000L, playWhenReady = true))
            assertEquals(1, localCalls)
            assertTrue(receivedCommands.isEmpty())

            // Connect to trusted PC -> pauses local player
            var localPaused = false
            assertTrue(router.connectToDevice(beacon) { localPaused = true })
            assertTrue(localPaused)
            assertTrue(router.isRemoteActive)
            assertEquals("Sonata Linux", router.activeDeviceName)

            // All playback and queue-enqueue actions route to Desktop until disconnect
            assertTrue(router.playTrack(t2, listOf(t1, t2)) { _, _ -> localCalls++ })
            assertTrue(router.togglePlayPause(fallbackIsPlaying = true) { localCalls++ })
            assertTrue(router.nextTrack { localCalls++ })
            assertTrue(router.prevTrack { localCalls++ })
            assertTrue(router.seekTo(55_000L) { localCalls++ })
            assertTrue(router.setVolume(0.65f).isSuccess)
            assertTrue(
                router.syncUpdatedQueue(
                    tracks = listOf(t1, t3, t2),
                    currentIndex = 0,
                    positionMs = 32_000L,
                    playWhenReady = true,
                ),
            )
            assertEquals(1, localCalls)

            assertEquals(7, receivedCommands.size)
            val transfer = receivedCommands[0] as ConnectCommand.TransferQueue
            assertEquals(listOf("test-track-1", "test-track-2"), transfer.tracks.map { it.id })
            assertEquals(1, transfer.startIndex)
            assertEquals(0L, transfer.positionMs)
            assertTrue(transfer.playWhenReady)
            assertEquals(ConnectCommand.Pause, receivedCommands[1])
            assertEquals(ConnectCommand.Next, receivedCommands[2])
            assertEquals(ConnectCommand.Prev, receivedCommands[3])
            assertEquals(ConnectCommand.SeekAbsolute(55_000L), receivedCommands[4])
            assertEquals(ConnectCommand.SetVolume(0.65f), receivedCommands[5])
            val enqueuedSync = receivedCommands[6] as ConnectCommand.TransferQueue
            assertEquals(listOf("test-track-1", "test-track-3", "test-track-2"), enqueuedSync.tracks.map { it.id })
            assertEquals(0, enqueuedSync.startIndex)
            assertEquals(32_000L, enqueuedSync.positionMs)
            assertTrue(enqueuedSync.playWhenReady)

            // Disconnect ("This Phone") -> restores local routing
            var localRestored = false
            router.disconnectToLocal { localRestored = true }
            assertTrue(localRestored)
            assertFalse(router.isRemoteActive)
            assertNull(router.activeDeviceName)

            assertFalse(router.togglePlayPause(fallbackIsPlaying = false) { localCalls++ })
            assertEquals(2, localCalls)
            controller.close()
        } finally {
            controllerScope.cancel()
            runCatching { server.close() }
            serverThread.join(2_000L)
        }
    }
}
