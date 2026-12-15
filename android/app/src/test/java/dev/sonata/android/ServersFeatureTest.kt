package dev.sonata.android

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.PersonalStatsGateway
import dev.sonata.android.data.ServersGateway
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.ui.components.isSaveableExternalCollection
import dev.sonata.android.ui.i18n.EnglishServerStrings
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.RussianServerStrings
import dev.sonata.android.ui.i18n.TurkishServerStrings
import dev.sonata.android.ui.i18n.resolveSonataStrings
import dev.sonata.android.viewmodel.CoreControllerEnv
import dev.sonata.android.viewmodel.EngineAccess
import dev.sonata.android.viewmodel.LibraryActionsPort
import dev.sonata.android.viewmodel.NavigationUiPort
import dev.sonata.android.viewmodel.ServersAndSourcesController
import dev.sonata.android.viewmodel.StreamCachePort
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.sonata_android.AndroidServerHealthReport
import uniffi.sonata_android.AndroidServerKind
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSpeedTestReport

@OptIn(ExperimentalCoroutinesApi::class)
class ServersFeatureTest {

    private inline fun <reified T> noopProxy(): T = Proxy.newProxyInstance(
        T::class.java.classLoader,
        arrayOf(T::class.java),
    ) { _, method, _ ->
        when (method.returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            else -> Unit
        }
    } as T

    private fun testPrefsContext(): Context {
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
                "remove" -> {
                    (args?.getOrNull(0) as? String)?.let { prefsMap.remove(it) }
                    proxy
                }
                "clear" -> {
                    prefsMap.clear()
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
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    @Test
    fun `ServersAndSourcesController coordinates server CRUD, diagnostics, and status via narrow ServersGateway`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val serversGateway = FakeServersGateway()
        val status = MutableStateFlow("")
        val env = CoreControllerEnv(
            scope = this,
            ioDispatcher = dispatcher,
            mainDispatcher = dispatcher,
            preferences = SonataPreferences(testPrefsContext()),
            engineAccess = object : EngineAccess {
                override val engineInitFailed: Boolean = false
                override suspend fun requireCatalogAuthOrNull(): CatalogAuthGateway? = null
                override suspend fun requireMediaStreamOrNull(): MediaStreamGateway? = null
                override suspend fun requireServersOrNull(): ServersGateway = serversGateway
                override suspend fun requirePersonalStatsOrNull(): PersonalStatsGateway? = null
                override suspend fun requireAutomixOrNull(): AutomixGateway? = null
                override suspend fun requireExtensionsOrNull(): ExtensionsGateway? = null
                override fun engineUnavailableMessage(): String = "unavailable"
                override fun ensureBootstrapIfNeeded() = Unit
            },
            stringsProvider = { EnglishSonataStrings },
            statusMessage = status,
        )
        val controller = ServersAndSourcesController(
            application = Application(),
            env = env,
            navigationPort = noopProxy<NavigationUiPort>(),
            streamCachePort = noopProxy<StreamCachePort>(),
            libraryActionsPort = noopProxy<LibraryActionsPort>(),
        )

        val jf = AndroidServerProfile(
            id = "jf-1",
            name = "Home Jellyfin",
            kind = AndroidServerKind.JELLYFIN,
            baseUrl = "https://jf.internal",
            enabled = true,
            username = "alice",
            password = "secret",
            apiKey = null,
            accessToken = "tok-123",
            userId = "uid-1",
            bearerToken = null,
            libraryIds = emptyList(),
        )
        serversGateway.upsertServerHandler = { profile -> listOf(profile) }
        serversGateway.setServerEnabledHandler = { id, enabled -> listOf(jf.copy(id = id, enabled = enabled)) }
        serversGateway.deleteServerHandler = { emptyList() }
        serversGateway.probeServerHealthHandler = {
            AndroidServerHealthReport(alive = true, latencyMs = 14uL, message = "Reachable")
        }
        serversGateway.runServerSpeedTestHandler = {
            AndroidServerSpeedTestReport(
                alive = true,
                latencyMs = 14uL,
                downloadMbps = 184.5,
                bytesTested = 2_097_152uL,
                sampleNote = "FLAC sample",
            )
        }

        controller.testServerConnection(jf)
        advanceUntilIdle()
        assertFalse(controller.serverBrowserState.value.testResultIsError)

        controller.saveServer(jf)
        advanceUntilIdle()
        assertEquals(
            "browserError=${controller.serverBrowserState.value.error} status=${status.value}",
            listOf(jf),
            controller.serversState.value.servers,
        )

        controller.setServerEnabled("jf-1", false)
        advanceUntilIdle()
        assertFalse(controller.serversState.value.servers.single().enabled)

        controller.probeServerHealth("jf-1")
        controller.runServerSpeedTest("jf-1")
        advanceUntilIdle()
        val diag = controller.serversState.value.serverDiagnostics["jf-1"]
        assertEquals(true, diag?.healthReport?.alive)
        assertEquals(14uL, diag?.healthReport?.latencyMs)
        assertEquals(184.5, diag?.speedTestReport?.downloadMbps ?: 0.0, 0.01)

        controller.deleteServer("jf-1")
        advanceUntilIdle()
        assertTrue(controller.serversState.value.servers.isEmpty())
    }

    @Test
    fun `self-hosted track and collection IDs route cleanly and keep headers isolated`() {
        assertTrue(isSelfHostedId("jellyfin:srv1:item1"))
        assertTrue(isSelfHostedId("subsonic:srv2:item2"))
        assertTrue(isSelfHostedId("webdav:srv3:/Music/track.flac"))
        assertFalse(isSelfHostedId("dQw4w9WgXcQ"))
        assertFalse(isSelfHostedId("jiosaavn:abc"))
        assertFalse(isSelfHostedId("local:123"))
        assertFalse(isSelfHostedId(null))

        assertEquals("JFN", selfHostedKindTag("jellyfin:srv1:item1"))
        assertEquals("SUB", selfHostedKindTag("subsonic:srv2:item2"))
        assertEquals("DAV", selfHostedKindTag("webdav:srv3:/Music/track.flac"))
        assertNull(selfHostedKindTag("dQw4w9WgXcQ"))

        assertFalse(isSaveableExternalCollection("jellyfin:srv1:alb1", isOwned = false))
        assertFalse(isSaveableExternalCollection("subsonic:srv2:pl1", isOwned = false))
        assertFalse(isSaveableExternalCollection("webdav:srv3:/Music", isOwned = false))
        assertTrue(isSaveableExternalCollection("MPREb_12345", isOwned = false))

        val coordinator = AudioPipelineCoordinator()
        coordinator.clearStreamHeaders()
        coordinator.registerStreamHeaders(
            url = "https://jf.internal/Audio/123/stream?static=true",
            headers = mapOf(
                "X-Emby-Token" to "secret-token",
                "Authorization" to "MediaBrowser Token=\"secret-token\"",
            ),
        )
        val resolvedHeaders = coordinator.headersForStreamUrl(
            "https://jf.internal/Audio/123/stream?static=true",
        )
        assertEquals("secret-token", resolvedHeaders["X-Emby-Token"])
        assertEquals("MediaBrowser Token=\"secret-token\"", resolvedHeaders["Authorization"])
        assertTrue(coordinator.headersForStreamUrl("https://other.example/audio").isEmpty())

        coordinator.clearStreamHeaders()
        assertTrue(
            coordinator.headersForStreamUrl("https://jf.internal/Audio/123/stream?static=true").isEmpty(),
        )
    }

    @Test
    fun `server localization strings are complete and distinct across en, tr, and ru`() {
        val en = resolveSonataStrings(AppLanguage.ENGLISH).servers
        val tr = resolveSonataStrings(AppLanguage.TURKISH).servers
        val ru = resolveSonataStrings(AppLanguage.RUSSIAN).servers

        assertEquals(EnglishServerStrings, en)
        assertEquals(TurkishServerStrings, tr)
        assertEquals(RussianServerStrings, ru)

        listOf(en, tr, ru).forEach { s ->
            assertTrue(s.selfHostedServers.isNotBlank())
            assertTrue(s.manageServers.isNotBlank())
            assertTrue(s.manageServersSummary.isNotBlank())
            assertTrue(s.addServer.isNotBlank())
            assertTrue(s.editServer.isNotBlank())
            assertTrue(s.deleteServer.isNotBlank())
            assertTrue(s.testConnection.isNotBlank())
            assertTrue(s.saveServer.isNotBlank())
            assertTrue(s.kindJellyfin.isNotBlank())
            assertTrue(s.kindSubsonic.isNotBlank())
            assertTrue(s.kindWebDav.isNotBlank())
            assertTrue(s.footerServers.isNotBlank())
            assertTrue(s.enabledCountSummary(1, 2).isNotBlank())
            assertTrue(s.connectionOk("OK").contains("OK"))
            assertTrue(s.connectionFailed("err").contains("err"))
            assertTrue(s.deleteServerConfirmBody("NAS").contains("NAS"))
            assertTrue(s.serverSaved("NAS").contains("NAS"))
            assertTrue(s.serverDeleted("NAS").contains("NAS"))
            assertTrue(s.serverTracksCount(3).contains("3"))
        }

        assertFalse(en.selfHostedServers == tr.selfHostedServers)
        assertFalse(en.selfHostedServers == ru.selfHostedServers)
        assertFalse(tr.selfHostedServers == ru.selfHostedServers)
    }
}
