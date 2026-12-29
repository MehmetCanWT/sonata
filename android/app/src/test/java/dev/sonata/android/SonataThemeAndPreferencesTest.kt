package dev.sonata.android

import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.ui.graphics.Color
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.data.DownloadStorageLocation
import dev.sonata.android.data.LyricFontRepository
import dev.sonata.android.data.LyricFontSource
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.ThemeMode
import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.data.toAndroidAudioQualityTier
import uniffi.sonata_android.AndroidAudioQualityTier
import dev.sonata.android.ui.theme.BasicDarkTokens
import dev.sonata.android.ui.theme.BasicLightTokens
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.SonataAppFontFamily
import dev.sonata.android.ui.theme.SonataMotion
import dev.sonata.android.ui.theme.lunariaColorScheme
import dev.sonata.android.ui.theme.lunariaTokens
import dev.sonata.android.ui.components.ScrollActivityTracker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import androidx.compose.ui.text.font.FontFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SonataThemeAndPreferencesTest {

    @Test
    fun defaultSettingsMatchBasicSystemTheme() {
        val defaults = SonataSettingsState()
        assertEquals(DesignTheme.BASIC, defaults.designTheme)
        assertEquals(ThemeMode.SYSTEM, defaults.themeMode)
        assertEquals(WidgetTheme.ONE_UI, defaults.widgetTheme)
        assertEquals(DesignTheme.BASIC, defaults.resolvedDesignTheme())
        assertFalse(defaults.isDarkActive(systemDark = false))
        assertTrue(defaults.isDarkActive(systemDark = true))
        assertTrue(defaults.liquidGlassEnabled)
        assertEquals(AudioQualityTier.HIGH, defaults.audioQuality)
        assertEquals(DownloadQualityTier.HIGH, defaults.downloadQuality)
        assertEquals(PlayerBackdropMode.ARTWORK_MESH, defaults.playerBackdropMode)
    }

    @Test
    fun explicitThemeModesControlLightAndDarkAppearanceInBasicTheme() {
        val light = SonataSettingsState(themeMode = ThemeMode.LIGHT)
        assertEquals(DesignTheme.BASIC, light.resolvedDesignTheme())
        assertFalse(light.isDarkActive(systemDark = true))

        val dark = SonataSettingsState(themeMode = ThemeMode.DARK)
        assertEquals(DesignTheme.BASIC, dark.resolvedDesignTheme())
        assertTrue(dark.isDarkActive(systemDark = false))

        val system = SonataSettingsState(themeMode = ThemeMode.SYSTEM)
        assertEquals(DesignTheme.BASIC, system.resolvedDesignTheme())
        assertTrue(system.isDarkActive(systemDark = true))
        assertFalse(system.isDarkActive(systemDark = false))
    }

    @Test
    fun legacyThemeModeStringsMigrateCleanlyToBasicLightOrDark() {
        assertEquals(ThemeMode.DARK, SonataPreferences.parseThemeMode("DARK", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.LIGHT, SonataPreferences.parseThemeMode(" light ", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.DARK, SonataPreferences.parseThemeMode("ELECTRIC_LAVENDER", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.LIGHT, SonataPreferences.parseThemeMode("IMPERIAL_VIOLET", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.DARK, SonataPreferences.parseThemeMode("VIOLET_DARK", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.LIGHT, SonataPreferences.parseThemeMode("VIOLET_LIGHT", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.DARK, SonataPreferences.parseThemeMode("MOONFLOWER_DARK", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.LIGHT, SonataPreferences.parseThemeMode("MOONFLOWER_LIGHT", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.DARK, SonataPreferences.parseThemeMode("BASIC_DARK", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.LIGHT, SonataPreferences.parseThemeMode("BASIC_LIGHT", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.DARK, SonataPreferences.parseThemeMode("AMOLED", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.SYSTEM, SonataPreferences.parseThemeMode("unknown_value", ThemeMode.SYSTEM))
        assertEquals(ThemeMode.SYSTEM, SonataPreferences.parseThemeMode(null, ThemeMode.SYSTEM))
    }

    @Test
    fun sanitizeClampsOutOfRangeValuesAndNormalizesStrings() {
        val dirty = SonataSettingsState(
            fpsLimit = 144,
            crossfadeSeconds = 99,
            playbackSpeed = 5.0f,
            eqPreset = "   ",
            eqBandsDb = listOf(-40f, Float.NaN, 3.5f, 50f, 0f, 0f, 0f, 0f, 0f, 0f),
            lyricsTranslationLang = "  TR ",
            lyricsOffsetMs = -99_000L,
        )
        val clean = SonataPreferences.sanitize(dirty)
        assertEquals(120, clean.fpsLimit)
        assertEquals(12, clean.crossfadeSeconds)
        assertEquals(2.0f, clean.playbackSpeed, 0.001f)
        assertEquals("Flat", clean.eqPreset)
        assertEquals(listOf(-12f, 0f, 3.5f, 12f, 0f, 0f, 0f, 0f, 0f, 0f), clean.eqBandsDb)
        assertEquals("tr", clean.lyricsTranslationLang)
        assertEquals(-30_000L, clean.lyricsOffsetMs)

        val slow = SonataPreferences.sanitize(
            SonataSettingsState(
                fpsLimit = 45,
                crossfadeSeconds = 0,
                playbackSpeed = Float.POSITIVE_INFINITY,
                lyricsTranslationLang = " ",
                lyricsOffsetMs = 45_000L,
            ),
        )
        assertEquals(60, slow.fpsLimit)
        assertEquals(1, slow.crossfadeSeconds)
        assertEquals(1.0f, slow.playbackSpeed, 0.001f)
        assertEquals(SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO, slow.lyricsTranslationLang)
        assertEquals(30_000L, slow.lyricsOffsetMs)
    }

    @Test
    fun lyricsTranslationDefaultsToAppLanguageAndHonorsExplicitOverride() {
        val defaults = SonataSettingsState()
        assertEquals(SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO, defaults.lyricsTranslationLang)
        assertEquals("tr", defaults.effectiveLyricsTranslationLang(java.util.Locale.forLanguageTag("tr-TR")))
        assertEquals("ru", defaults.effectiveLyricsTranslationLang(java.util.Locale.forLanguageTag("ru-RU")))
        assertEquals("en", defaults.effectiveLyricsTranslationLang(java.util.Locale.US))

        val explicitTurkishApp = defaults.copy(appLanguage = dev.sonata.android.data.AppLanguage.TURKISH)
        assertEquals("tr", explicitTurkishApp.effectiveLyricsTranslationLang(java.util.Locale.US))

        val explicitOverride = explicitTurkishApp.copy(lyricsTranslationLang = "de")
        assertEquals("de", explicitOverride.effectiveLyricsTranslationLang(java.util.Locale.forLanguageTag("tr-TR")))
    }

    @Test
    fun eqBandsAndTrackOffsetsJsonHelpersRoundtrip() {
        val bands = listOf(-3.5f, 0f, 2.5f, 4.0f, -1.0f, 1.5f, -2.0f, 0.5f, 3.0f, -0.5f)
        val encodedBands = SonataPreferences.encodeBands(bands)
        val decodedBands = SonataPreferences.parseBands(encodedBands, List(10) { 0f })
        assertEquals(10, decodedBands.size)
        for (i in bands.indices) {
            assertEquals(bands[i], decodedBands[i], 0.01f)
        }

        val fallback = List(10) { 1f }
        assertEquals(fallback, SonataPreferences.parseBands("not json", fallback))
        assertEquals(fallback, SonataPreferences.parseBands("", fallback))

        val encodedOffsets = SonataPreferences.encodeTrackOffsets(
            mapOf(
                "vid_ok" to 750L,
                "vid_zero" to 0L,
                "" to 500L,
                "vid_high" to 99_000L,
            ),
        )
        assertTrue(encodedOffsets.contains("\"vid_ok\":750"))
        assertTrue(encodedOffsets.contains("\"vid_high\":30000"))
        assertFalse(encodedOffsets.contains("vid_zero"))
    }

    @Test
    fun basicThemeLightAndDarkUseMonochromeSurfacesAndNeutralLiquidGlass() {
        assertEquals(BasicLightTokens, lunariaTokens(darkTheme = false, amoled = false, designTheme = DesignTheme.BASIC))
        assertEquals(BasicDarkTokens, lunariaTokens(darkTheme = true, amoled = false, designTheme = DesignTheme.BASIC))
        assertEquals(BasicDarkTokens, lunariaTokens(darkTheme = true, amoled = true, designTheme = DesignTheme.BASIC))
        assertEquals(BasicPalette.DarkBackground, BasicDarkTokens.eclipseBase)
        assertEquals(BasicPalette.LightBackground, BasicLightTokens.eclipseBase)
        val basicDarkScheme = lunariaColorScheme(darkTheme = true, amoled = false, designTheme = DesignTheme.BASIC)
        assertEquals(BasicPalette.DarkBackground, basicDarkScheme.background)
        assertEquals(BasicPalette.LuminousCyan, basicDarkScheme.primary)
        assertEquals(BasicPalette.DestructiveCoral, BasicDarkTokens.destructive)
        val basicLightScheme = lunariaColorScheme(darkTheme = false, amoled = false, designTheme = DesignTheme.BASIC)
        assertEquals(BasicPalette.LightBackground, basicLightScheme.background)
        assertEquals(BasicPalette.LightCyan, basicLightScheme.primary)

        // Atmospheric Obsidian & Daylight glass tokens keep translucent lift and WCAG AA contrast.
        for (token in listOf(BasicLightTokens, BasicDarkTokens)) {
            assertTrue("Liquid Glass pill should remain translucent", token.pillIndicatorColor.alpha in 0.10f..0.55f)
            assertTrue("Liquid Glass tint should remain translucent", token.glassTint.alpha in 0.45f..0.75f)
        }
        assertTrue(wcagContrast(basicDarkScheme.onBackground, basicDarkScheme.background) >= 4.5)
        assertTrue(wcagContrast(basicDarkScheme.onSurfaceVariant, basicDarkScheme.surfaceContainerHigh) >= 4.5)
        assertTrue(wcagContrast(basicDarkScheme.primary, basicDarkScheme.background) >= 4.5)
        assertTrue(wcagContrast(basicDarkScheme.secondary, basicDarkScheme.background) >= 4.5)
        assertTrue(wcagContrast(basicLightScheme.onBackground, basicLightScheme.background) >= 4.5)
        assertTrue(wcagContrast(basicLightScheme.onSurfaceVariant, basicLightScheme.surfaceContainerLow) >= 4.5)
        assertTrue(wcagContrast(basicLightScheme.primary, basicLightScheme.background) >= 4.5)
        assertTrue(wcagContrast(basicLightScheme.secondary, basicLightScheme.background) >= 4.5)
    }

    @Test
    fun backupJsonExcludesAllSessionCookiesAndCredentials() {
        val json = SonataPreferences.formatBackupJson(
            current = SonataSettingsState(
                onboardingCompleted = true,
                userDisplayName = "Alex",
                lyricFontId = "inter",
                jioSaavnEnabled = true,
            ),
            offsets = mapOf("vid_123" to 250L),
            exportedAtMs = 1_700_000_000_000L,
        )
        val lowered = json.lowercase()
        val forbiddenTokens = listOf(
            "cookie",
            "sapisid",
            "sp_dc",
            "authorization",
            "bearer",
            "ytm_session",
            "password",
            "secret",
            "token",
        )
        for (token in forbiddenTokens) {
            assertFalse("Backup JSON must never contain credential field `$token`", lowered.contains(token))
        }
        assertTrue(json.contains("\"jiosaavn_enabled\": true"))
        assertTrue(json.contains("\"vid_123\": 250"))
    }

    @Test
    fun basicThemeTokensAndDownloadSettingsBehaveAsExpected() {
        assertEquals(BasicDarkTokens, lunariaTokens(darkTheme = true, amoled = false, designTheme = DesignTheme.BASIC))
        assertEquals(BasicLightTokens, lunariaTokens(darkTheme = false, amoled = false, designTheme = DesignTheme.BASIC))
        assertTrue(BasicDarkTokens.isBasic)
        assertFalse(BasicDarkTokens.isCrimsonReliquary)
        assertFalse(BasicDarkTokens.isMaterial3)
        assertEquals(BasicPalette.DarkBackground, BasicDarkTokens.eclipseBase)
        assertEquals(BasicPalette.LightBackground, BasicLightTokens.eclipseBase)

        val basicDark = SonataSettingsState(themeMode = ThemeMode.DARK)
        assertEquals(DesignTheme.BASIC, basicDark.resolvedDesignTheme())
        assertTrue(basicDark.isDarkActive(systemDark = false))

        val basicLight = SonataSettingsState(themeMode = ThemeMode.LIGHT)
        assertEquals(DesignTheme.BASIC, basicLight.resolvedDesignTheme())
        assertFalse(basicLight.isDarkActive(systemDark = true))

        // Download quality tiers ordered strictly Lossless FLAC -> Lowest with MB/song metadata.
        val tiers = DownloadQualityTier.entries
        assertEquals(DownloadQualityTier.LOSSLESS_FLAC, tiers.first())
        assertEquals(DownloadQualityTier.LOW, tiers.last())
        for (i in 0 until tiers.lastIndex) {
            assertTrue(tiers[i].maxBitrateKbps > tiers[i + 1].maxBitrateKbps)
            assertTrue(tiers[i].approxMbPerSong.contains("MB"))
        }
        assertTrue(tiers.last().approxMbPerSong.contains("MB"))

        // Storage location helper & backup serialization (including extended Appearance/Content/Misc fields).
        val externalState = SonataSettingsState(
            downloadQuality = DownloadQualityTier.HIGHEST,
            downloadIncludeJioSaavn = true,
            downloadStorageLocation = DownloadStorageLocation.EXTERNAL,
            hideRecents = true,
            hideTopPicks = true,
            hideHomeMoods = true,
            hideHomeVideos = true,
            squareVideoThumbnails = true,
            fullScreenCoverArt = false,
            widgetTheme = WidgetTheme.LIQUID_GLASS,
            fullScreenDetailCover = true,
            showTotalDuration = true,
            animatedArtworkCellular = false,
            hideLyricsPreview = true,
            sleepTimerFadeOut = false,
            hideStatusBarInPlayer = true,
            hideSongStatus = true,
            stopMusicOnClose = true,
            showNerdStats = true,
        )
        assertTrue(externalState.usesExternalDownloadStorage())
        val backup = SonataPreferences.formatBackupJson(externalState, emptyMap(), 1_700_000_000_000L)
        assertTrue(backup.contains("\"download_include_jiosaavn\": true"))
        assertTrue(backup.contains("\"download_storage_location\": \"EXTERNAL\""))
        assertTrue(backup.contains("\"hide_recents\": true"))
        assertTrue(backup.contains("\"hide_top_picks\": true"))
        assertTrue(backup.contains("\"square_video_thumbnails\": true"))
        assertTrue(backup.contains("\"full_screen_cover_art\": false"))
        assertTrue(backup.contains("\"widget_theme\": \"LIQUID_GLASS\""))
        assertTrue(backup.contains("\"full_screen_detail_cover\": true"))
        assertTrue(backup.contains("\"show_total_duration\": true"))
        assertTrue(backup.contains("\"hide_lyrics_preview\": true"))
        assertTrue(backup.contains("\"sleep_timer_fade_out\": false"))
        assertTrue(backup.contains("\"hide_status_bar_in_player\": true"))
        assertTrue(backup.contains("\"stop_music_on_close\": true"))
        assertTrue(backup.contains("\"show_nerd_stats\": true"))
        assertTrue(backup.contains("\"app_language\": \"SYSTEM\""))
    }

    @Test
    fun androidLanguageDefaultsToSystemAndResolvesTurkishAndEnglish() {
        assertEquals(dev.sonata.android.data.AppLanguage.SYSTEM, SonataSettingsState().appLanguage)

        val trSystem = dev.sonata.android.ui.i18n.resolveSonataStrings(
            dev.sonata.android.data.AppLanguage.SYSTEM,
            java.util.Locale.forLanguageTag("tr-TR"),
        )
        assertEquals("Ana Sayfa", trSystem.tabHome)
        assertEquals("Ayarlar", trSystem.settingsTitle)

        val enSystem = dev.sonata.android.ui.i18n.resolveSonataStrings(
            dev.sonata.android.data.AppLanguage.SYSTEM,
            java.util.Locale.US,
        )
        assertEquals("Home", enSystem.tabHome)
        assertEquals("Settings", enSystem.settingsTitle)

        val forcedEn = dev.sonata.android.ui.i18n.resolveSonataStrings(
            dev.sonata.android.data.AppLanguage.ENGLISH,
            java.util.Locale.forLanguageTag("tr-TR"),
        )
        assertEquals("Home", forcedEn.tabHome)

        val forcedTr = dev.sonata.android.ui.i18n.resolveSonataStrings(
            dev.sonata.android.data.AppLanguage.TURKISH,
            java.util.Locale.US,
        )
        assertEquals("Ana Sayfa", forcedTr.tabHome)

        val ruSystem = dev.sonata.android.ui.i18n.resolveSonataStrings(
            dev.sonata.android.data.AppLanguage.SYSTEM,
            java.util.Locale.forLanguageTag("ru-RU"),
        )
        assertEquals("Главная", ruSystem.tabHome)
        assertEquals("Настройки", ruSystem.settingsTitle)

        val forcedRu = dev.sonata.android.ui.i18n.resolveSonataStrings(
            dev.sonata.android.data.AppLanguage.RUSSIAN,
            java.util.Locale.US,
        )
        assertEquals("Главная", forcedRu.tabHome)
    }

    @Test
    fun editableUserPlaylistGuardRejectsLikedSongsAndAlbums() {
        assertTrue(dev.sonata.android.ui.components.isEditableUserPlaylist("VLPL1234567890", signedIn = true))
        assertTrue(dev.sonata.android.ui.components.isEditableUserPlaylist("PL1234567890", signedIn = true))
        assertFalse(dev.sonata.android.ui.components.isEditableUserPlaylist("VLPL1234567890", signedIn = false))
        assertFalse(dev.sonata.android.ui.components.isEditableUserPlaylist("VLLM", signedIn = true))
        assertFalse(dev.sonata.android.ui.components.isEditableUserPlaylist("LM", signedIn = true))
        assertFalse(dev.sonata.android.ui.components.isEditableUserPlaylist("MPREb_album123", signedIn = true))
        assertFalse(dev.sonata.android.ui.components.isEditableUserPlaylist("RDCLAK5uy_mix", signedIn = true))
        assertFalse(dev.sonata.android.ui.components.isEditableUserPlaylist(null, signedIn = true))
    }

    @Test
    fun shuffleAndRepeatPersistenceSanitizationAndLocalizedShelvesWork() {
        val defaults = SonataSettingsState()
        assertFalse(defaults.shuffleEnabled)
        assertEquals(0, defaults.repeatMode)

        assertEquals(0, SonataPreferences.sanitize(defaults.copy(repeatMode = -2)).repeatMode)
        assertEquals(2, SonataPreferences.sanitize(defaults.copy(repeatMode = 9)).repeatMode)

        val persisted = SonataSettingsState(shuffleEnabled = true, repeatMode = 2)
        val backup = SonataPreferences.formatBackupJson(persisted, emptyMap(), 1_700_000_000_000L)
        assertTrue(backup.contains("\"shuffle_enabled\": true"))
        assertTrue(backup.contains("\"repeat_mode\": 2"))

        val tr = dev.sonata.android.ui.i18n.TurkishSonataStrings
        val ru = dev.sonata.android.ui.i18n.RussianSonataStrings
        assertEquals(tr.quickPicks, dev.sonata.android.ui.i18n.localizeShelfTitle("Quick picks", tr))
        assertEquals(ru.newReleases, dev.sonata.android.ui.i18n.localizeShelfTitle("New Releases", ru))
        assertEquals("Custom Editorial Shelf", dev.sonata.android.ui.i18n.localizeShelfTitle("Custom Editorial Shelf", tr))
        assertEquals(tr.moodWorkout, dev.sonata.android.ui.i18n.localizeMoodTitle("Workout", tr))
        assertEquals(ru.moodFocus, dev.sonata.android.ui.i18n.localizeMoodTitle("Focus", ru))
        assertFalse(defaults.suppressVideoAudioQualityWarning)
        assertEquals(dev.sonata.android.data.VideoQualityPreference.AUTO, defaults.videoQuality)

        val withVideoPrefs = defaults.copy(
            suppressVideoAudioQualityWarning = true,
            videoQuality = dev.sonata.android.data.VideoQualityPreference.P720,
        )
        val videoBackup = SonataPreferences.formatBackupJson(withVideoPrefs, emptyMap(), 1_700_000_000_000L)
        assertTrue(videoBackup.contains("\"suppress_video_audio_warning\": true"))
        assertTrue(videoBackup.contains("\"video_quality\": \"P720\""))

        assertFalse(defaults.downloadVideosIfAvailable)
        assertEquals(
            dev.sonata.android.data.VideoDownloadQuality.P720,
            defaults.videoDownloadQuality,
        )
        assertEquals(
            dev.sonata.android.data.VideoQualityPreference.P1080,
            dev.sonata.android.data.VideoDownloadQuality.P1080.toVideoQualityPreference(),
        )
        assertEquals(
            dev.sonata.android.data.VideoQualityPreference.P360,
            dev.sonata.android.data.VideoDownloadQuality.P360.toVideoQualityPreference(),
        )
        val withVideoDownloadPrefs = defaults.copy(
            downloadVideosIfAvailable = true,
            videoDownloadQuality = dev.sonata.android.data.VideoDownloadQuality.P1080,
        )
        val dlBackup = SonataPreferences.formatBackupJson(withVideoDownloadPrefs, emptyMap(), 1_700_000_000_000L)
        assertTrue(dlBackup.contains("\"download_videos_if_available\": true"))
        assertTrue(dlBackup.contains("\"video_download_quality\": \"P1080\""))
    }

    @Test
    fun dismissedHistorySuppressionMatchesByIdAndCanonicalKey() {
        val removedTrack = uniffi.sonata_android.AndroidTrack(
            id = "vid_removed",
            title = "Midnight City (feat. Guest) [Remastered]",
            artist = "M83",
            album = "Hurry Up",
            durationSecs = 243uL,
            thumbnailUrl = null,
            liked = false,
            albumId = null,
            isExplicit = false,
        )
        val sameKeyDifferentId = removedTrack.copy(id = "vid_other_upload", title = "Midnight City")
        val keptTrack = removedTrack.copy(id = "vid_kept", title = "Wait", artist = "M83")

        val key = SonataViewModel.canonicalTrackKey(removedTrack)
        val pairs = setOf(removedTrack.id to key)
        val ids = setOf(removedTrack.id)
        val keys = setOf(key)

        assertTrue(dev.sonata.android.viewmodel.isDismissedHistoryTrack(removedTrack, pairs, ids, keys))
        assertTrue(dev.sonata.android.viewmodel.isDismissedHistoryTrack(sameKeyDifferentId, pairs, ids, keys))
        assertFalse(dev.sonata.android.viewmodel.isDismissedHistoryTrack(keptTrack, pairs, ids, keys))
    }

    @Test
    fun shuffledPlaylistIdsPreserveCaseSensitivityAndSlashesAcrossBackupAndPrefs() {
        val ids = linkedSetOf(
            "VLPLaBcDeF123",
            "VLPLabcdef123",
            "webdav:srv-1:/Music//Mix",
        )
        val encoded = SonataPreferences.encodeExactStringSet(ids)
        val decoded = SonataPreferences.parseExactStringSet(encoded)
        assertEquals(ids, decoded)

        val backup = SonataPreferences.formatBackupJson(
            current = SonataSettingsState(shuffledPlaylistIds = ids),
            offsets = emptyMap(),
            exportedAtMs = 1_700_000_000_000L,
        )
        val parsed = SonataPreferences.parseBackupJson(backup)
        assertTrue(parsed != null)
        assertEquals(ids, parsed!!.first.shuffledPlaylistIds)
    }

    @Test
    fun designThemeSelectionPersistsAndSanitizesAcrossAllThreeThemes() {
        for (theme in DesignTheme.entries) {
            val state = SonataSettingsState(designTheme = theme)
            assertEquals(theme, state.resolvedDesignTheme())
            val sanitized = SonataPreferences.sanitize(state)
            assertEquals(theme, sanitized.designTheme)
            assertEquals(theme, sanitized.resolvedDesignTheme())

            val backup = SonataPreferences.formatBackupJson(sanitized, emptyMap(), 1_700_000_000_000L)
            val parsed = SonataPreferences.parseBackupJson(backup)
            assertTrue(parsed != null)
            assertEquals(theme, parsed!!.first.designTheme)
        }
    }

    @Test
    fun materialDynamicColorDefaultsTrueAndRoundtripsInBackupJson() {
        val defaults = SonataSettingsState()
        assertTrue(defaults.materialDynamicColor)

        val disabled = defaults.copy(
            designTheme = DesignTheme.MATERIAL_3,
            materialDynamicColor = false,
        )
        val backup = SonataPreferences.formatBackupJson(disabled, emptyMap(), 1_700_000_000_000L)
        assertTrue(backup.contains("\"material_dynamic_color\": false"))
        val parsed = SonataPreferences.parseBackupJson(backup)
        assertTrue(parsed != null)
        assertFalse(parsed!!.first.materialDynamicColor)
        assertEquals(DesignTheme.MATERIAL_3, parsed.first.designTheme)
    }

    @Test
    fun crimsonReliquaryAndMaterial3ProduceDistinctLightAndDarkTokensAndColorSchemes() {
        val basicDark = lunariaTokens(darkTheme = true, designTheme = DesignTheme.BASIC)
        val crimsonDark = lunariaTokens(darkTheme = true, designTheme = DesignTheme.CRIMSON_RELIQUARY)
        val crimsonLight = lunariaTokens(darkTheme = false, designTheme = DesignTheme.CRIMSON_RELIQUARY)
        val m3Dark = lunariaTokens(darkTheme = true, designTheme = DesignTheme.MATERIAL_3)
        val m3Light = lunariaTokens(darkTheme = false, designTheme = DesignTheme.MATERIAL_3)

        assertTrue(basicDark.isBasic && !basicDark.isCrimsonReliquary && !basicDark.isMaterial3)
        assertTrue(crimsonDark.isCrimsonReliquary && !crimsonDark.isBasic && !crimsonDark.isMaterial3)
        assertTrue(m3Dark.isMaterial3 && !m3Dark.isBasic && !m3Dark.isCrimsonReliquary)

        assertTrue(crimsonDark.isDark)
        assertFalse(crimsonLight.isDark)
        assertTrue(m3Dark.isDark)
        assertFalse(m3Light.isDark)

        assertTrue(basicDark.eclipseBase != crimsonDark.eclipseBase)
        assertTrue(crimsonDark.eclipseBase != m3Dark.eclipseBase)
        assertTrue(crimsonDark.petalLavender != m3Dark.petalLavender)
        assertTrue(crimsonLight.eclipseBase != m3Light.eclipseBase)

        val crimsonSchemeDark = lunariaColorScheme(darkTheme = true, designTheme = DesignTheme.CRIMSON_RELIQUARY)
        val crimsonSchemeLight = lunariaColorScheme(darkTheme = false, designTheme = DesignTheme.CRIMSON_RELIQUARY)
        val m3SchemeDark = lunariaColorScheme(darkTheme = true, designTheme = DesignTheme.MATERIAL_3)
        assertTrue(crimsonSchemeDark.background != crimsonSchemeLight.background)
        assertTrue(crimsonSchemeDark.primary != m3SchemeDark.primary)
    }

    @Test
    fun onboardingAndLyricFontPreferencesSanitizeAndRoundtripInBackupJson() {
        val defaults = SonataSettingsState()
        assertFalse(defaults.onboardingCompleted)
        assertEquals("", defaults.userDisplayName)
        assertEquals("system", defaults.lyricFontId)

        val dirty = defaults.copy(
            onboardingCompleted = true,
            userDisplayName = "  Alex\u0000 " + "x".repeat(64),
            lyricFontId = "   ",
        )
        val clean = SonataPreferences.sanitize(dirty)
        assertTrue(clean.onboardingCompleted)
        assertEquals(SonataPreferences.MAX_USER_DISPLAY_NAME_LENGTH, clean.userDisplayName.length)
        assertFalse(clean.userDisplayName.contains('\u0000'))
        assertEquals(SonataPreferences.DEFAULT_LYRIC_FONT_ID, clean.lyricFontId)

        val configured = defaults.copy(
            onboardingCompleted = true,
            userDisplayName = "Test Listener",
            lyricFontId = "playfair_display",
        )
        val backup = SonataPreferences.formatBackupJson(configured, emptyMap(), 1_700_000_000_000L)
        assertTrue(backup.contains("\"onboarding_completed\": true"))
        assertTrue(backup.contains("\"user_display_name\": \"Test Listener\""))
        assertTrue(backup.contains("\"lyric_font_id\": \"playfair_display\""))

        val parsed = SonataPreferences.parseBackupJson(backup)
        assertTrue(parsed != null)
        assertTrue(parsed!!.first.onboardingCompleted)
        assertEquals("Test Listener", parsed.first.userDisplayName)
        assertEquals("playfair_display", parsed.first.lyricFontId)
    }

    @Test
    fun motionWaitsForBothCarouselAndPageScrollToStop() = runBlocking {
        val scrolling = ScrollActivityTracker.isScrolling
        assertFalse(scrolling.first())
        ScrollActivityTracker.setScrolling(true)
        try {
            ScrollActivityTracker.setScrolling(true)
            ScrollActivityTracker.setScrolling(false)
            assertTrue(scrolling.first())
        } finally {
            ScrollActivityTracker.setScrolling(false)
        }
        assertFalse(scrolling.first())
    }

    @Test
    fun lyricFontRepositoryCatalogCss2ParserAndLocalStorageLifecycleWork() = runBlocking {
        val catalog = LyricFontRepository.CURATED_GOOGLE_FONTS
        assertTrue(catalog.size >= 24)
        assertEquals(catalog.size, catalog.map { it.id }.toSet().size)
        assertTrue(catalog.all { it.familyName.isNotBlank() })

        val sampleCss = """
            @font-face {
              font-family: 'Inter';
              font-style: italic;
              font-weight: 400;
              src: url(https://fonts.gstatic.com/s/inter/v20/italic400.ttf) format('truetype');
            }
            @font-face {
              font-family: 'Inter';
              font-style: normal;
              font-weight: 400;
              src: url(https://fonts.gstatic.com/s/inter/v20/regular400.ttf) format('truetype');
            }
            @font-face {
              font-family: 'Inter';
              font-style: normal;
              font-weight: 600;
              src: url(https://fonts.gstatic.com/s/inter/v20/semi600.ttf) format('truetype');
            }
            @font-face {
              font-family: 'Inter';
              font-style: normal;
              font-weight: 700;
              src: url(https://fonts.gstatic.com/s/inter/v20/bold700.ttf) format('truetype');
            }
        """.trimIndent()
        val parsedCss = LyricFontRepository.parseGoogleFontsCss2(sampleCss)
        assertTrue(parsedCss != null)
        assertEquals("Inter", parsedCss!!.resolvedFamily)
        assertEquals("https://fonts.gstatic.com/s/inter/v20/regular400.ttf", parsedCss.regularUrl)
        assertEquals("https://fonts.gstatic.com/s/inter/v20/semi600.ttf", parsedCss.semiBoldUrl)
        assertEquals("https://fonts.gstatic.com/s/inter/v20/bold700.ttf", parsedCss.boldUrl)

        assertEquals("ttf", LyricFontRepository.detectFontExtension(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0, 0, 0, 0, 0, 0, 0, 0)))
        assertEquals("otf", LyricFontRepository.detectFontExtension(byteArrayOf(0x4F, 0x54, 0x54, 0x4F, 0, 0, 0, 0, 0, 0, 0, 0)))
        assertEquals(null, LyricFontRepository.detectFontExtension("<html>not a font</html>".toByteArray()))

        val tempDir = Files.createTempDirectory("sonata_font_repo_test").toFile()
        try {
            val repo = LyricFontRepository(fontsDir = tempDir)
            assertEquals(FontFamily.Default, repo.resolveFontFamily(LyricFontRepository.FONT_ID_SYSTEM))
            assertEquals(SonataAppFontFamily, repo.resolveFontFamily(LyricFontRepository.FONT_ID_SONATA_SANS))

            val invalidResult = repo.importLocalFontBytes("bad.txt", "not a font payload".toByteArray())
            assertTrue(invalidResult.isFailure)

            val fakeTtfHeader = ByteArray(32).apply {
                this[0] = 0x00
                this[1] = 0x01
                this[2] = 0x00
                this[3] = 0x00
            }
            val imported = repo.importLocalFontBytes("Test_Lyric-Font.ttf", fakeTtfHeader).getOrThrow()
            assertEquals("Test Lyric Font", imported.displayName)
            assertEquals(LyricFontSource.LOCAL_IMPORT, imported.source)
            assertTrue(java.io.File(tempDir, imported.regularFileName).isFile)

            // Reloading from disk preserves persisted catalog metadata
            val reloaded = LyricFontRepository(fontsDir = tempDir)
            assertEquals(1, reloaded.getInstalledFonts().size)
            assertEquals(imported.id, reloaded.getInstalledFonts().first().id)

            // Deletion removes both file and metadata
            assertTrue(reloaded.deleteFont(imported.id))
            assertTrue(reloaded.getInstalledFonts().isEmpty())
            val fallback = reloaded.loadFont(imported.id, includeTypeface = true)
            assertEquals(FontFamily.Default, fallback.family)
            assertEquals(null, fallback.typeface)
            assertFalse(java.io.File(tempDir, imported.regularFileName).exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun audioQualityTiersMapCleanlyToNativeUniFFITiers() {
        assertEquals(AndroidAudioQualityTier.LOSSLESS, AudioQualityTier.LOSSLESS.toAndroidAudioQualityTier())
        assertEquals(AndroidAudioQualityTier.HIGH, AudioQualityTier.HIGH.toAndroidAudioQualityTier())
        assertEquals(AndroidAudioQualityTier.MEDIUM, AudioQualityTier.MEDIUM.toAndroidAudioQualityTier())
        assertEquals(AndroidAudioQualityTier.LOW, AudioQualityTier.LOW.toAndroidAudioQualityTier())
    }

    @Test
    fun deduplicateExploreTrackShelves_dropsDuplicateChartsAndKeepsUniqueTracks() {
        fun testTrack(id: String, title: String, artist: String) = uniffi.sonata_android.AndroidTrack(
            id,
            title,
            artist,
            "Test Album",
            180uL,
            null,
            false,
            null,
            false,
        )

        val shared = (1..4).map { i -> testTrack("t-$i", "Test Track $i", "Test Artist $i") }
        val fresh = (5..8).map { i -> testTrack("t-$i", "Test Track $i", "Test Artist $i") }
        val albumCard = uniffi.sonata_android.AndroidHomeCard(
            kind = uniffi.sonata_android.AndroidHomeCardKind.ALBUM,
            id = "alb-1",
            title = "Test Album",
            subtitle = "Test Artist",
            thumbnailUrl = null,
            track = null,
        )

        val shelves = listOf(
            uniffi.sonata_android.AndroidHomeShelf("Top Tracks", shared, emptyList()),
            uniffi.sonata_android.AndroidHomeShelf(
                "Top Worldwide",
                listOf(
                    testTrack("t-1", "Test Track 1", "Test Artist 1"),
                    testTrack("t-alt-2", "test track 2", "TEST ARTIST 2"),
                    testTrack("t-extra", "Test Extra", "Test Extra Artist"),
                ),
                emptyList(),
            ),
            uniffi.sonata_android.AndroidHomeShelf("Top Albums", emptyList(), listOf(albumCard)),
            uniffi.sonata_android.AndroidHomeShelf(
                "New Releases",
                listOf(testTrack("t-1", "Test Track 1", "Test Artist 1")) + fresh,
                emptyList(),
            ),
        )

        val result = deduplicateExploreTrackShelves(shelves)
        assertEquals(listOf("Top Tracks", "Top Albums", "New Releases"), result.map { it.title })
        assertEquals(4, result[0].tracks.size)
        assertEquals(listOf("alb-1"), result[1].cards.map { it.id })
        assertEquals(listOf("t-5", "t-6", "t-7", "t-8"), result[2].tracks.map { it.id })
    }

    @Test
    fun personalizeExploreShelves_promotesTasteTracksAndCardsPreservingRegionalTies() {
        fun testTrack(id: String, title: String, artist: String) = uniffi.sonata_android.AndroidTrack(
            id,
            title,
            artist,
            "Test Album",
            180uL,
            null,
            false,
            null,
            false,
        )
        val shelves = listOf(
            uniffi.sonata_android.AndroidHomeShelf(
                "Top Tracks",
                listOf(
                    testTrack("t-1", "Test Chart 1", "Test Artist Neutral"),
                    testTrack("t-2", "Test Liked 2", "Test Artist Liked"),
                    testTrack("t-3", "Test Taste 3", "Test Artist Fav"),
                ),
                emptyList(),
            ),
            uniffi.sonata_android.AndroidHomeShelf(
                "Top Artists",
                emptyList(),
                listOf(
                    uniffi.sonata_android.AndroidHomeCard(
                        uniffi.sonata_android.AndroidHomeCardKind.ARTIST,
                        "art-1",
                        "Test Artist Neutral",
                        "Artist",
                        null,
                        null,
                    ),
                    uniffi.sonata_android.AndroidHomeCard(
                        uniffi.sonata_android.AndroidHomeCardKind.ARTIST,
                        "art-2",
                        "Test Artist Fav",
                        "Artist",
                        null,
                        null,
                    ),
                ),
            ),
        )
        val ranked = personalizeExploreShelves(
            shelves = shelves,
            preferredArtistWeights = mapOf("test artist fav" to 30),
            likedTrackIds = setOf("t-2"),
        )
        assertEquals(listOf("t-3", "t-2", "t-1"), ranked[0].tracks.map { it.id })
        assertEquals(listOf("art-2", "art-1"), ranked[1].cards.map { it.id })
    }

    @Test
    fun sonataMotionConstantsAndReducedMotionSpecsMatchDesignSpec() {
        assertEquals(160, SonataMotion.SnappyMs)
        assertEquals(220, SonataMotion.StandardMs)
        assertEquals(320, SonataMotion.AmbientMs)

        // SignatureEasing is a crisp ease-out curve CubicBezierEasing(0.22f, 1f, 0.36f, 1f)
        assertEquals(0f, SonataMotion.SignatureEasing.transform(0f), 0.001f)
        assertEquals(1f, SonataMotion.SignatureEasing.transform(1f), 0.001f)
        assertTrue(
            "Expected SignatureEasing to decelerate rapidly (> 0.5 at midpoint)",
            SonataMotion.SignatureEasing.transform(0.5f) > 0.75f,
        )

        val snappy = SonataMotion.snappySpec<Float>(reduceMotion = false)
        assertTrue("Expected TweenSpec for snappySpec(false)", snappy is TweenSpec)
        assertEquals(160, (snappy as TweenSpec).durationMillis)
        assertEquals(SonataMotion.SignatureEasing, snappy.easing)

        val standard = SonataMotion.standardSpec<Float>(reduceMotion = false)
        assertTrue("Expected TweenSpec for standardSpec(false)", standard is TweenSpec)
        assertEquals(220, (standard as TweenSpec).durationMillis)
        assertEquals(SonataMotion.SignatureEasing, standard.easing)

        val ambient = SonataMotion.ambientSpec<Float>(reduceMotion = false)
        assertTrue("Expected TweenSpec for ambientSpec(false)", ambient is TweenSpec)
        assertEquals(320, (ambient as TweenSpec).durationMillis)
        assertEquals(SonataMotion.SignatureEasing, ambient.easing)

        assertTrue("Expected SnapSpec for snappySpec(true)", SonataMotion.snappySpec<Float>(reduceMotion = true) is SnapSpec)
        assertTrue("Expected SnapSpec for standardSpec(true)", SonataMotion.standardSpec<Float>(reduceMotion = true) is SnapSpec)
        assertTrue("Expected SnapSpec for ambientSpec(true)", SonataMotion.ambientSpec<Float>(reduceMotion = true) is SnapSpec)
    }
}
