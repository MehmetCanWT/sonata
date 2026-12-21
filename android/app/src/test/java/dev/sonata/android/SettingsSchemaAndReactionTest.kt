package dev.sonata.android

import dev.sonata.android.data.AnimatedArtworkReaction
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.CarLyricsLines
import dev.sonata.android.data.CarLyricsStyle
import dev.sonata.android.data.AutoDownloadLikedReaction
import dev.sonata.android.data.CustomEqPreset
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.DeviceAutoEqReaction
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.data.DownloadStorageLocation
import dev.sonata.android.data.InMemoryPrefsStore
import dev.sonata.android.data.LocalMusicReaction
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.ThemeMode
import dev.sonata.android.data.VideoDownloadQuality
import dev.sonata.android.data.VideoQualityPreference
import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.data.computeSettingsReactions
import dev.sonata.android.discord.DiscordActivityType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class SettingsSchemaAndReactionTest {

    private fun nonDefaultSettingsState(): SonataSettingsState = SonataSettingsState(
        onboardingCompleted = true,
        userDisplayName = "Ada Lovelace",
        appLanguage = AppLanguage.TURKISH,
        designTheme = DesignTheme.CRIMSON_RELIQUARY,
        themeMode = ThemeMode.DARK,
        widgetTheme = WidgetTheme.LIQUID_GLASS,
        materialDynamicColor = false,
        liquidGlassEnabled = false,
        glassPerformance = true,
        reduceDynamicBlur = true,
        reduceAnimation = true,
        animatedArtwork = false,
        animatedArtworkCellular = false,
        artworkTintedPages = false,
        fullScreenCoverArt = false,
        fullScreenDetailCover = false,
        showTotalDuration = true,
        hideLyricsPreview = true,
        playerBackdropMode = PlayerBackdropMode.BLURRED_COVER,
        fpsLimit = 90,
        hideRecents = true,
        hideTopPicks = true,
        hideHomeMoods = true,
        hideHomeVideos = true,
        squareVideoThumbnails = true,
        audioQuality = AudioQualityTier.LOSSLESS,
        preferHighQuality = false,
        gaplessEnabled = false,
        crossfadeEnabled = true,
        crossfadeSeconds = 9,
        automixEnabled = true,
        motifEnabled = false,
        verseEnabled = false,
        normalizationMode = NormalizationMode.REPLAYGAIN_ALBUM,
        skipSilenceEnabled = true,
        usbBitPerfectEnabled = true,
        sleepTimerFadeOut = false,
        playbackSpeed = 1.35f,
        eqEnabled = true,
        eqPreset = "Studio Reference",
        eqBandsDb = listOf(2f, 1.5f, 0f, -1f, 3f, 2.5f, 1f, 0f, -0.5f, 1.5f),
        eqStateJson = "",
        customEqPresets = listOf(
            CustomEqPreset(
                name = "Studio Reference",
                bandsDb = listOf(2f, 1.5f, 0f, -1f, 3f, 2.5f, 1f, 0f, -0.5f, 1.5f),
            ),
        ),
        deviceAutoEqEnabled = false,
        deviceEqProfiles = mapOf("bt:wh-1000xm5" to "Studio Reference"),
        autoplayEnabled = false,
        shuffleEnabled = true,
        shuffledPlaylistIds = setOf("PL_1", "PL_2"),
        repeatMode = 2,
        lyricsBlurEnabled = false,
        lyricsTranslationEnabled = true,
        lyricsTranslationLang = "tr",
        lyricsRomanizationEnabled = true,
        lyricsOffsetMs = -450L,
        prioritizeWordSync = false,
        lyricFontId = "inter",
        lyricsProviderOrder = listOf("lrclib", "netease") +
            SonataPreferences.DEFAULT_LYRICS_PROVIDER_ORDER.filterNot { it == "lrclib" || it == "netease" },
        downloadQuality = DownloadQualityTier.LOSSLESS_FLAC,
        downloadIncludeJioSaavn = true,
        downloadIncludeExtensions = false,
        autoDownloadPlayedFlac = true,
        autoUpgradeDownloadsToFlac = true,
        downloadStorageLocation = DownloadStorageLocation.EXTERNAL,
        wifiOnlyDownloads = false,
        exportDownloads = true,
        autoDownloadLiked = true,
        downloadVideosIfAvailable = true,
        videoDownloadQuality = VideoDownloadQuality.P1080,
        smartOfflineSyncEnabled = true,
        smartSyncPinnedPlaylists = false,
        smartSyncLikedSongs = false,
        smartSyncWifiOnly = false,
        smartSyncStorageLimitGb = 12,
        smartSyncIntervalHours = 12,
        anonymousUsageStatsEnabled = false,
        hideStatusBarInPlayer = true,
        hideSongStatus = true,
        stopMusicOnClose = true,
        showNerdStats = true,
        jioSaavnEnabled = true,
        personalOnlyMode = true,
        localMusicEnabled = false,
        excludeNonMusicAudio = false,
        localMusicMinDurationSecs = 45,
        localMusicFolders = setOf("Music/FLAC", "Downloads/Audio"),
        attributePersonalToYtm = true,
        suppressVideoAudioQualityWarning = true,
        videoQuality = VideoQualityPreference.P720,
        discordRpcEnabled = true,
        discordActivityType = DiscordActivityType.LISTENING,
        discordShowTimestamps = true,
        discordShowArtwork = true,
        discordShowButtons = true,
        connectEnabled = true,
        connectDeviceName = "Pixel Studio",
        lastFmEnabled = true,
        listenBrainzEnabled = true,
        carLyricsEnabled = true,
        carLyricsOnPhoneEnabled = true,
        carLyricsStyle = CarLyricsStyle.LINES,
        carLyricsKeepTitle = true,
        carLyricsLines = CarLyricsLines.ONE_LINE,
        carLyricsTranslationEnabled = true,
        carGridEnabled = false,
        carFoldersCsv = "library,recent",
        carSessionButtonsCsv = "LIKE,BACK_10,AHEAD_30",
        carHoldSeekEnabled = true,
        carHoldSeekSeconds = 15,
        carScreenOnEnabled = true,
        carDeviceKey = "bt:car-stereo",
        carDeviceName = "My Car Audio",
    )

    @Test
    fun inMemoryStoreRoundTripsAllSchemaFieldsAndBackupJson() {
        val store = InMemoryPrefsStore()
        val prefs = SonataPreferences(store)
        val expected = nonDefaultSettingsState()

        prefs.update { expected }
        prefs.setTrackLyricOffsetMs("track_1", 600L)

        // Reload from the exact same InMemoryPrefsStore -> every schema field must match.
        val reloaded = SonataPreferences(store)
        assertEquals(expected, reloaded.state.value)
        assertEquals(600L, reloaded.getTrackLyricOffsetMs("track_1"))

        // Export -> parse -> import into a fresh InMemoryPrefsStore must match identically.
        val backupJson = reloaded.exportBackupJson()
        val freshStore = InMemoryPrefsStore()
        val restored = SonataPreferences(freshStore)
        assertTrue(restored.importBackupJson(backupJson))
        assertEquals(expected, restored.state.value)
        assertEquals(600L, restored.getTrackLyricOffsetMs("track_1"))
    }

    @Test
    fun deltaWritePersistsOnlyChangedKeysAndSkipsNoOpUpdates() {
        val store = InMemoryPrefsStore()
        val prefs = SonataPreferences(store)
        assertTrue("Initial read should not write to store", store.editHistory.isEmpty())

        // No-op update must not touch the store at all.
        prefs.update { it }
        assertTrue(store.editHistory.isEmpty())

        // Changing 1 boolean writes exactly 1 key.
        prefs.update { it.copy(gaplessEnabled = false) }
        assertEquals(1, store.editHistory.size)
        assertEquals(setOf("gapless_enabled"), store.editHistory.last())

        // Changing usbBitPerfectEnabled writes exactly 1 key.
        prefs.update { it.copy(usbBitPerfectEnabled = true) }
        assertEquals(2, store.editHistory.size)
        assertEquals(setOf("usb_bit_perfect_enabled"), store.editHistory.last())

        // Changing smartSyncStorageLimitGb writes exactly 1 key.
        prefs.update { it.copy(smartSyncStorageLimitGb = 15) }
        assertEquals(3, store.editHistory.size)
        assertEquals(setOf("smart_sync_storage_limit_gb"), store.editHistory.last())
    }

    @Test
    fun missingCarLyricsPreferenceUsesOffButExplicitLegacyStyleSurvives() {
        assertEquals(CarLyricsStyle.OFF, SonataPreferences(InMemoryPrefsStore()).state.value.carLyricsStyle)
        assertEquals(
            CarLyricsStyle.TEXT,
            SonataPreferences(InMemoryPrefsStore(mapOf("car_lyrics_style" to "TEXT"))).state.value.carLyricsStyle,
        )
    }

    @Test
    fun schemaPreservesLegacyMigrationsAndBackupClamping() {
        val legacyStore = InMemoryPrefsStore(
            mapOf(
                "loudness_norm_enabled" to true,
                "theme_mode" to "ELECTRIC_LAVENDER",
                "export_downloads" to true,
                "lyrics_translation_lang" to "en",
                "fps_limit" to 144,
                "smart_sync_storage_limit_gb" to 99,
                "smart_sync_interval_hours" to 11,
            ),
        )
        val prefs = SonataPreferences(legacyStore).state.value
        assertEquals(NormalizationMode.DYNAMIC, prefs.normalizationMode)
        assertEquals(ThemeMode.DARK, prefs.themeMode)
        assertEquals(DownloadStorageLocation.EXTERNAL, prefs.downloadStorageLocation)
        assertEquals(SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO, prefs.lyricsTranslationLang)
        assertEquals(120, prefs.fpsLimit)
        assertEquals(20, prefs.smartSyncStorageLimitGb)
        assertEquals(12, prefs.smartSyncIntervalHours)

        // Explicit custom "en" language flag is respected.
        val customLangStore = InMemoryPrefsStore(
            mapOf(
                "lyrics_translation_lang" to "en",
                "lyrics_translation_lang_custom" to true,
            ),
        )
        assertEquals("en", SonataPreferences(customLangStore).state.value.lyricsTranslationLang)

        // Backup import clamps out-of-range fields.
        val exported = JSONObject(SonataPreferences(InMemoryPrefsStore()).exportBackupJson())
        exported.getJSONObject("settings").apply {
            put("smart_sync_storage_limit_gb", 0)
            put("smart_sync_interval_hours", 999)
            put("crossfade_seconds", 40)
            put("playback_speed", 4.5)
            put("lyrics_offset_ms", -90_000L)
            put("repeat_mode", 7)
            put("local_music_min_duration_secs", 2000)
        }
        val restored = SonataPreferences(InMemoryPrefsStore())
        assertTrue(restored.importBackupJson(exported.toString()))
        assertEquals(1, restored.state.value.smartSyncStorageLimitGb)
        assertEquals(24, restored.state.value.smartSyncIntervalHours)
        assertEquals(12, restored.state.value.crossfadeSeconds)
        assertEquals(2.0f, restored.state.value.playbackSpeed, 0.001f)
        assertEquals(-30_000L, restored.state.value.lyricsOffsetMs)
        assertEquals(2, restored.state.value.repeatMode)
        assertEquals(600, restored.state.value.localMusicMinDurationSecs)
    }

    @Test
    fun initialLoadReactionsSyncRuntimeWithoutFiringTransitionOnlyEffects() {
        val loaded = nonDefaultSettingsState()
        val reactions = computeSettingsReactions(
            previous = null,
            current = loaded,
            supports120Hz = true,
            deviceLocale = Locale.US,
        )

        assertTrue(reactions.isInitialLoad)
        assertTrue(reactions.syncVisualFlags)
        assertTrue(reactions.syncServerFlags)
        assertTrue(reactions.syncNavigationPersonalOnly)
        assertTrue(reactions.syncPlaybackUiFlags)
        assertTrue(reactions.syncMediaControllerRepeatMode)
        assertTrue(reactions.syncEngineAudioQuality)
        assertTrue(reactions.applyAudioSettings)
        assertTrue(reactions.stageCrossfadeNext)
        assertEquals(AnimatedArtworkReaction.CLEAR, reactions.animatedArtworkAction)

        // Transition-only side effects MUST NOT fire on initial load.
        assertFalse(reactions.invalidateStreamCacheAndPrefetch)
        assertFalse(reactions.resolveReplayGainForActiveTrack)
        assertFalse(reactions.refreshWidgets)
        assertFalse(reactions.syncSmartOfflineSchedule)
        assertFalse(reactions.triggerSmartOfflineSyncNow)
        assertEquals(AutoDownloadLikedReaction.NONE, reactions.autoDownloadLikedAction)
        assertFalse(reactions.applyConnectEnabled)
        assertFalse(reactions.updateConnectDeviceName)
        assertEquals(LocalMusicReaction.NONE, reactions.localMusicAction)
        assertFalse(reactions.personalOnlyModeChanged)
        assertEquals(DeviceAutoEqReaction.NONE, reactions.deviceAutoEqAction)
        assertFalse(reactions.pingAnonymousUsageStats)
        assertFalse(reactions.effectiveLanguageChanged)
    }

    @Test
    fun unifiedReactionsDetectUsbBitPerfectSmartSyncLimitIntervalAutoDownloadAndWidgets() {
        val base = SonataSettingsState()

        // 1. usbBitPerfectEnabled triggers applyAudioSettings (fixes syncPreferences omission).
        val usbReactions = computeSettingsReactions(base, base.copy(usbBitPerfectEnabled = true))
        assertTrue(usbReactions.applyAudioSettings)
        assertFalse(usbReactions.stageCrossfadeNext)

        // 2. Both smartSyncStorageLimitGb AND smartSyncIntervalHours trigger syncSmartOfflineSchedule.
        val limitReactions = computeSettingsReactions(base, base.copy(smartSyncStorageLimitGb = 8))
        assertTrue(limitReactions.syncSmartOfflineSchedule)
        assertFalse(limitReactions.triggerSmartOfflineSyncNow)

        val intervalReactions = computeSettingsReactions(base, base.copy(smartSyncIntervalHours = 12))
        assertTrue(intervalReactions.syncSmartOfflineSchedule)
        assertFalse(intervalReactions.triggerSmartOfflineSyncNow)

        val enableSyncReactions = computeSettingsReactions(base, base.copy(smartOfflineSyncEnabled = true))
        assertTrue(enableSyncReactions.syncSmartOfflineSchedule)
        assertTrue(enableSyncReactions.triggerSmartOfflineSyncNow)

        // 3. autoDownloadLiked transitions trigger sync vs disable.
        val enableAutoLiked = computeSettingsReactions(base, base.copy(autoDownloadLiked = true))
        assertEquals(AutoDownloadLikedReaction.TRIGGER_SYNC, enableAutoLiked.autoDownloadLikedAction)

        val disableAutoLiked = computeSettingsReactions(
            base.copy(autoDownloadLiked = true),
            base.copy(autoDownloadLiked = false),
        )
        assertEquals(AutoDownloadLikedReaction.DISABLE, disableAutoLiked.autoDownloadLikedAction)

        // 4. Widget refresh triggers on appLanguage, themeMode, and widgetTheme.
        assertTrue(computeSettingsReactions(base, base.copy(widgetTheme = WidgetTheme.LIQUID_GLASS)).refreshWidgets)
        assertTrue(computeSettingsReactions(base, base.copy(themeMode = ThemeMode.DARK)).refreshWidgets)
        val sameEffectiveLang = computeSettingsReactions(
            base.copy(appLanguage = AppLanguage.SYSTEM),
            base.copy(appLanguage = AppLanguage.ENGLISH),
            deviceLocale = Locale.US,
        )
        assertTrue(sameEffectiveLang.refreshWidgets)
        assertFalse(sameEffectiveLang.effectiveLanguageChanged)

        val changedEffectiveLang = computeSettingsReactions(
            base.copy(appLanguage = AppLanguage.ENGLISH),
            base.copy(appLanguage = AppLanguage.TURKISH),
            deviceLocale = Locale.US,
        )
        assertTrue(changedEffectiveLang.refreshWidgets)
        assertTrue(changedEffectiveLang.effectiveLanguageChanged)
        assertEquals("tr", changedEffectiveLang.effectiveLanguageCode)

        // 5. Local music folder/filter changes trigger RESCAN or CLEAR.
        assertEquals(
            LocalMusicReaction.RESCAN,
            computeSettingsReactions(base, base.copy(localMusicFolders = setOf("Music"))).localMusicAction,
        )
        assertEquals(
            LocalMusicReaction.CLEAR,
            computeSettingsReactions(base, base.copy(localMusicEnabled = false)).localMusicAction,
        )

        // 6. Backup import through SonataPreferences updates state so reactions fire identically.
        val store = InMemoryPrefsStore()
        val prefs = SonataPreferences(store)
        val before = prefs.state.value
        val backupWithUsbAndAutoLiked = SonataPreferences.formatBackupJson(
            current = before.copy(
                usbBitPerfectEnabled = true,
                autoDownloadLiked = true,
                smartSyncStorageLimitGb = 10,
                crossfadeEnabled = true,
                crossfadeSeconds = 6,
            ),
            offsets = emptyMap(),
        )
        assertTrue(prefs.importBackupJson(backupWithUsbAndAutoLiked))
        val importReactions = computeSettingsReactions(before, prefs.state.value)
        assertTrue(importReactions.applyAudioSettings)
        assertTrue(importReactions.stageCrossfadeNext)
        assertTrue(importReactions.syncSmartOfflineSchedule)
        assertEquals(AutoDownloadLikedReaction.TRIGGER_SYNC, importReactions.autoDownloadLikedAction)
    }

    @Test
    fun domainSlicesProjectCohesiveSubsetsWithoutCrossSliceNoise() {
        val base = SonataSettingsState()
        val withPlaybackChange = base.copy(usbBitPerfectEnabled = true, playbackSpeed = 1.5f)
        assertEquals(base.toAppearanceSlice(), withPlaybackChange.toAppearanceSlice())
        assertEquals(base.toDownloadsStorageSlice(), withPlaybackChange.toDownloadsStorageSlice())
        assertEquals(base.toSourcesContentSlice(), withPlaybackChange.toSourcesContentSlice())
        assertEquals(base.toEcosystemSlice(), withPlaybackChange.toEcosystemSlice())
        assertNotEquals(base.toPlaybackSlice(), withPlaybackChange.toPlaybackSlice())
    }
}
