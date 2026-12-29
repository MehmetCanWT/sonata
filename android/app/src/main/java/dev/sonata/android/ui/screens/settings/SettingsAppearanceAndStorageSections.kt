/*
 * Appearance, Performance, Storage, Your Data, and Miscellaneous sections for Sonata Settings.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.data.CACHE_LIMIT_OPTIONS_GB
import dev.sonata.android.data.CacheBudgetManager
import dev.sonata.android.data.CacheUsageBreakdown
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.ThemeMode
import dev.sonata.android.data.sanitizeCacheLimitGb
import dev.sonata.android.widget.SonataAppleControlWidgetProvider
import dev.sonata.android.widget.SonataPortraitCoverWidgetProvider
import dev.sonata.android.widget.SonataStackedAmberWidgetProvider
import dev.sonata.android.isGlassSupported
import dev.sonata.android.ui.PillSegmentedControl
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.CrimsonPalette
import dev.sonata.android.ui.theme.Material3FallbackDarkColorScheme
import dev.sonata.android.ui.theme.Material3FallbackLightColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidStatsSummary
import kotlin.math.roundToInt

@Composable
internal fun AppearanceCategoryContent(
    settings: SonataSettingsState,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onOpenChoice: (SettingsChoiceKind) -> Unit,
    onShowWelcomeScreen: () -> Unit = {},
) {
    val strings = LocalSonataStrings.current
    val activeDesign = settings.resolvedDesignTheme()

    if (search.matches("Display Name", "Name", "Welcome", "Onboarding", "Görünen Ad", "Karşılama", "Имя", "Приветствие")) {
        var displayNameDraft by remember(settings.userDisplayName) { mutableStateOf(settings.userDisplayName) }
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.onboarding.displayNameSettingTitle,
            footer = strings.onboarding.displayNameSettingDesc,
            secondaryText = secondaryText,
        ) {
            addRow(dividerStart = ROW_INSET) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = displayNameDraft,
                        onValueChange = { displayNameDraft = it },
                        placeholder = { Text(strings.onboarding.displayNamePlaceholder) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            val cleaned = displayNameDraft.trim()
                            onUpdateSettings { it.copy(userDisplayName = cleaned) }
                        },
                    ) {
                        Text(strings.save, color = primaryText, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            SettingsActionRow(
                title = strings.onboarding.showWelcomeScreen,
                subtitle = strings.onboarding.showWelcomeScreenDesc,
                titleColor = primaryText,
                secondaryText = secondaryText,
                onClick = onShowWelcomeScreen,
            )
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches("Language", "Dil", "Язык", "Turkish", "Türkçe", "Russian", "Русский", "English", "System", "Appearance", "Görünüm")) {
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.sectionLanguage,
            secondaryText = secondaryText,
        ) {
            SettingsRow(
                icon = SonataIcons.Translate,
                title = strings.appLanguage,
                subtitle = strings.appLanguageDesc,
                value = appLanguageLabel(settings.appLanguage, strings),
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = { onOpenChoice(SettingsChoiceKind.APP_LANGUAGE) },
            )
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches("Theme", "Tema", "Basic", "Crimson", "Material", "Dark", "Light", "Appearance", "Görünüm", "Dynamic", "Color", "Palette", "Renk", "Palet", "Цвет", "Палитра")) {
        val isDarkPreview = settings.isDarkActive(androidx.compose.foundation.isSystemInDarkTheme())
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.sectionTheme,
            footer = strings.footerAppearanceTheme,
            secondaryText = secondaryText,
        ) {
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(strings.designTheme, style = MaterialTheme.typography.bodyLarge, color = primaryText)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DesignThemePreviewCard(
                            theme = DesignTheme.BASIC,
                            title = strings.themeBasicName,
                            subtitle = strings.themeBasicDesc,
                            selected = activeDesign == DesignTheme.BASIC,
                            darkPreview = isDarkPreview,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accentTint = accentTint,
                            onClick = { onUpdateSettings { it.copy(designTheme = DesignTheme.BASIC) } },
                            modifier = Modifier.weight(1f),
                        )
                        DesignThemePreviewCard(
                            theme = DesignTheme.CRIMSON_RELIQUARY,
                            title = strings.themeCrimsonShort,
                            subtitle = strings.themeCrimsonDesc,
                            selected = activeDesign == DesignTheme.CRIMSON_RELIQUARY,
                            darkPreview = isDarkPreview,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accentTint = accentTint,
                            onClick = { onUpdateSettings { it.copy(designTheme = DesignTheme.CRIMSON_RELIQUARY) } },
                            modifier = Modifier.weight(1f),
                        )
                        DesignThemePreviewCard(
                            theme = DesignTheme.MATERIAL_3,
                            title = strings.themeMaterial3Short,
                            subtitle = strings.themeMaterial3Desc,
                            selected = activeDesign == DesignTheme.MATERIAL_3,
                            darkPreview = isDarkPreview,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accentTint = accentTint,
                            onClick = { onUpdateSettings { it.copy(designTheme = DesignTheme.MATERIAL_3) } },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(strings.colorAppearance, style = MaterialTheme.typography.bodyLarge, color = primaryText)
                    val modes = listOf(
                        strings.themeModeSystem,
                        strings.themeModeLight,
                        strings.themeModeDark,
                    )
                    val selectedIdx = when (settings.themeMode) {
                        ThemeMode.SYSTEM -> 0
                        ThemeMode.LIGHT -> 1
                        ThemeMode.DARK -> 2
                    }
                    PillSegmentedControl(
                        options = modes,
                        selectedIndex = selectedIdx,
                        onSelect = { idx ->
                            val nextMode = when (idx) {
                                0 -> ThemeMode.SYSTEM
                                1 -> ThemeMode.LIGHT
                                else -> ThemeMode.DARK
                            }
                            onUpdateSettings { it.copy(themeMode = nextMode) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (activeDesign == DesignTheme.MATERIAL_3) {
                SettingsSwitchRow(
                    title = strings.materialDynamicColor,
                    subtitle = strings.materialDynamicColorDesc,
                    checked = settings.materialDynamicColor,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(materialDynamicColor = enabled) }
                    },
                )
                addRow(dividerStart = ROW_INSET) {
                    Material3PaletteSettingsSection(
                        settings = settings,
                        darkPreview = isDarkPreview,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        onUpdateSettings = onUpdateSettings,
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches("Widget", "Wide", "Portrait", "Amber", "Home Screen", "Ana Ekran", "Виджет")) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val widgetStrings = strings.widget
        val widgetModes = listOf(
            widgetStrings.widgetWide to SonataAppleControlWidgetProvider::class.java,
            widgetStrings.widgetPortrait to SonataPortraitCoverWidgetProvider::class.java,
            widgetStrings.widgetAmber to SonataStackedAmberWidgetProvider::class.java,
        )
        var selectedWidgetIdx by remember { mutableStateOf(0) }
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = widgetStrings.sectionHomeWidget,
            secondaryText = secondaryText,
        ) {
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(widgetStrings.widgetStyle, style = MaterialTheme.typography.bodyLarge, color = primaryText)
                    PillSegmentedControl(
                        options = widgetModes.map { it.first },
                        selectedIndex = selectedWidgetIdx,
                        onSelect = { selectedWidgetIdx = it },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            SettingsActionRow(
                title = widgetStrings.widgetAddToHome,
                subtitle = widgetStrings.widgetAddToHomeDesc,
                titleColor = primaryText,
                secondaryText = secondaryText,
                onClick = {
                    val manager = android.appwidget.AppWidgetManager.getInstance(context)
                    val providerClass = widgetModes[selectedWidgetIdx].second
                    val component = android.content.ComponentName(context, providerClass)
                    val supported = manager.isRequestPinAppWidgetSupported
                    val requested = supported && manager.requestPinAppWidget(component, null, null)
                    val feedback = if (requested) {
                        widgetStrings.widgetPinRequested
                    } else {
                        widgetStrings.widgetPinUnsupported
                    }
                    android.widget.Toast.makeText(context, feedback, android.widget.Toast.LENGTH_SHORT).show()
                },
            )
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches("Liquid Glass", "Glass", "Dynamic Blur", "Blur", "Animation")) {
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.sectionGlassMotion,
            secondaryText = secondaryText,
        ) {
            if (search.matches("Liquid Glass", "Glass")) {
                val glassApiSupported = isGlassSupported()
                SettingsSwitchRow(
                    title = strings.liquidGlass,
                    subtitle = if (glassApiSupported) {
                        strings.liquidGlassDesc
                    } else {
                        strings.liquidGlassApiHint
                    },
                    checked = settings.liquidGlassEnabled && glassApiSupported,
                    enabled = glassApiSupported,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(liquidGlassEnabled = enabled) } },
                )
            }
            if (search.matches("Glass Performance", "Glass", "Performance")) {
                SettingsSwitchRow(
                    title = strings.glassPerformanceMode,
                    subtitle = strings.glassPerformanceDesc,
                    checked = settings.glassPerformance,
                    enabled = settings.liquidGlassEnabled && isGlassSupported(),
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(glassPerformance = enabled) } },
                )
            }
            if (search.matches("Reduce Dynamic Blur", "Dynamic Blur", "Blur")) {
                SettingsSwitchRow(
                    title = strings.reduceDynamicBlur,
                    subtitle = strings.reduceDynamicBlurDesc,
                    checked = settings.reduceDynamicBlur,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(reduceDynamicBlur = enabled) } },
                )
            }
            if (search.matches("Reduce Animation", "Animation", "Motion")) {
                SettingsSwitchRow(
                    title = strings.reduceAnimation,
                    subtitle = strings.reduceAnimationDesc,
                    checked = settings.reduceAnimation,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(reduceAnimation = enabled) } },
                )
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches(
            "Full-Screen",
            "Cover Art",
            "Detail Cover",
            "Total Duration",
            "Backdrop",
            "Animated",
            "Cellular",
            "Artwork",
            "Player",
        )
    ) {
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.sectionPlayerCovers,
            secondaryText = secondaryText,
        ) {
            if (search.matches("Full-Screen Cover Art", "Full-Screen", "Cover Art")) {
                SettingsSwitchRow(
                    title = strings.fullScreenCoverArt,
                    subtitle = strings.fullScreenCoverArtDesc,
                    checked = settings.fullScreenCoverArt,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(fullScreenCoverArt = enabled) } },
                )
            }
            if (search.matches("Full-Screen Detail Cover", "Detail Cover", "Album")) {
                SettingsSwitchRow(
                    title = strings.fullScreenDetailCover,
                    subtitle = strings.fullScreenDetailCoverDesc,
                    checked = settings.fullScreenDetailCover,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(fullScreenDetailCover = enabled) } },
                )
            }
            if (search.matches("Show Total Duration", "Total Duration", "Time", "Remaining")) {
                SettingsSwitchRow(
                    title = strings.showTotalDuration,
                    subtitle = strings.showTotalDurationDesc,
                    checked = settings.showTotalDuration,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(showTotalDuration = enabled) } },
                )
            }
            if (search.matches("Player Backdrop", "Backdrop", "Mesh", "Blur")) {
                SettingsRow(
                    icon = SonataIcons.Sparkles,
                    title = strings.playerBackdrop,
                    value = backdropLabel(settings.playerBackdropMode, strings),
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onClick = { onOpenChoice(SettingsChoiceKind.PLAYER_BACKDROP) },
                )
            }
            if (search.matches("Animated Cover Art", "Animated", "Canvas", "Motion")) {
                SettingsSwitchRow(
                    title = strings.animatedArtwork,
                    subtitle = strings.animatedArtworkDesc,
                    checked = settings.animatedArtwork,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(animatedArtwork = enabled) } },
                )
            }
            if (search.matches("Play Animated Cover Over Cellular", "Cellular", "Animated")) {
                SettingsSwitchRow(
                    title = strings.animatedArtworkCellular,
                    subtitle = strings.animatedArtworkCellularDesc,
                    checked = settings.animatedArtworkCellular,
                    enabled = settings.animatedArtwork,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(animatedArtworkCellular = enabled) } },
                )
            }
        }
        Spacer(Modifier.height(14.dp))
    }

    if (search.matches(
            "Lyrics",
            "Preview",
            "Blur",
            "Word-by-Word",
            "Translate",
            "Language",
            "Romanize",
            "Offset",
        )
    ) {
        SettingsGroup(
            cardBg = cardBg,
            dividerColor = dividerColor,
            header = strings.lyrics,
            secondaryText = secondaryText,
        ) {
            if (search.matches("Hide Lyrics Preview", "Preview", "Lyrics")) {
                SettingsSwitchRow(
                    title = strings.hideLyricsPreview,
                    subtitle = strings.hideLyricsPreviewDesc,
                    checked = settings.hideLyricsPreview,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideLyricsPreview = enabled) } },
                )
            }
            if (search.matches("Blur Unfocused Lyrics", "Blur", "Lyrics")) {
                SettingsSwitchRow(
                    title = strings.blurUnfocusedLyrics,
                    subtitle = strings.blurUnfocusedLyricsDesc,
                    checked = settings.lyricsBlurEnabled,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(lyricsBlurEnabled = enabled) } },
                )
            }
            if (search.matches("Word-by-Word", "Karaoke", "Sync", "Lyrics")) {
                SettingsSwitchRow(
                    title = strings.wordByWordSync,
                    subtitle = strings.wordByWordSyncDesc,
                    checked = settings.prioritizeWordSync,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(prioritizeWordSync = enabled) } },
                )
            }
            if (search.matches("Translate", "Translation", "Language", "Lyrics")) {
                SettingsSwitchRow(
                    title = strings.translateLyrics,
                    subtitle = strings.translateLyricsDesc,
                    checked = settings.lyricsTranslationEnabled,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(lyricsTranslationEnabled = enabled) } },
                )
                if (settings.lyricsTranslationEnabled) {
                    val effectiveLang = settings.effectiveLyricsTranslationLang()
                    val langName = if (settings.lyricsTranslationLang == dev.sonata.android.data.SonataPreferences.LYRICS_TRANSLATION_LANG_AUTO) {
                        "${strings.translationLangName("auto")} · ${strings.translationLangName(effectiveLang)}"
                    } else {
                        strings.translationLangName(settings.lyricsTranslationLang)
                    }
                    SettingsRow(
                        icon = SonataIcons.Translate,
                        title = strings.translationLanguage,
                        value = langName,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        onClick = { onOpenChoice(SettingsChoiceKind.LYRICS_LANGUAGE) },
                    )
                }
            }
            if (search.matches("Romanize", "Romanization", "Lyrics")) {
                SettingsSwitchRow(
                    title = strings.romanizeLyrics,
                    subtitle = strings.romanizeLyricsDesc,
                    checked = settings.lyricsRomanizationEnabled,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(lyricsRomanizationEnabled = enabled) } },
                )
            }
            if (search.matches("Global Lyric Offset", "Offset", "Timing", "Lyrics")) {
                addRow(dividerStart = ROW_INSET) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(strings.globalLyricOffset, style = MaterialTheme.typography.bodyLarge, color = primaryText)
                            Text(
                                "${if (settings.lyricsOffsetMs >= 0) "+" else ""}${settings.lyricsOffsetMs} ms",
                                style = MaterialTheme.typography.labelLarge,
                                color = primaryText,
                            )
                        }
                        Slider(
                            value = settings.lyricsOffsetMs.toFloat(),
                            onValueChange = { v ->
                                val snapped = ((v / 50f).roundToInt() * 50L).coerceIn(-5000L, 5000L)
                                onUpdateSettings { it.copy(lyricsOffsetMs = snapped) }
                            },
                            valueRange = -2500f..2500f,
                            colors = SliderDefaults.colors(
                                thumbColor = accentTint,
                                activeTrackColor = accentTint,
                                inactiveTrackColor = dividerColor,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun PerformanceCategoryContent(
    settings: SonataSettingsState,
    supports120Hz: Boolean,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
) {
    val strings = LocalSonataStrings.current
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrDisplayRendering,
        footer = strings.footerDisplayRendering,
        secondaryText = secondaryText,
    ) {
        if (supports120Hz && search.matches("Refresh Rate", "120 Hz", "60 Hz", "FPS", "Performance")) {
            SettingsSwitchRow(
                title = strings.refreshRateHigh,
                subtitle = strings.refreshRateDesc,
                checked = settings.fpsLimit >= 120,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled ->
                    onUpdateSettings { it.copy(fpsLimit = if (enabled) 120 else 60) }
                },
            )
        }
        if (search.matches("Glass Performance", "Glass", "Performance")) {
            SettingsSwitchRow(
                title = strings.glassPerformanceMode,
                subtitle = strings.glassPerformanceDesc,
                checked = settings.glassPerformance,
                enabled = settings.liquidGlassEnabled && isGlassSupported(),
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(glassPerformance = enabled) } },
            )
        }
        if (search.matches("Reduce Dynamic Blur", "Blur", "Performance")) {
            SettingsSwitchRow(
                title = strings.reduceDynamicBlur,
                subtitle = strings.reduceDynamicBlurDesc,
                checked = settings.reduceDynamicBlur,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(reduceDynamicBlur = enabled) } },
            )
        }
        if (search.matches("Reduce Animation", "Animation", "Motion")) {
            SettingsSwitchRow(
                title = strings.reduceAnimation,
                subtitle = strings.reduceAnimationDesc,
                checked = settings.reduceAnimation,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(reduceAnimation = enabled) } },
            )
        }
    }
}

@Composable
internal fun StorageCategoryContent(
    settings: SonataSettingsState,
    downloadStorageStats: SonataDownloadManager.DownloadStorageStats,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onOpenDownloads: () -> Unit,
    onClearMediaCache: () -> Unit,
    onClearImageCache: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val context = LocalContext.current
    var cacheRefreshTick by remember { mutableIntStateOf(0) }
    val usage by produceState(
        initialValue = CacheUsageBreakdown(0L, 0L, 0L, 0L),
        key1 = context,
        key2 = cacheRefreshTick,
        key3 = settings.cacheLimitGb,
    ) {
        if (cacheRefreshTick > 0) delay(400L)
        value = withContext(Dispatchers.IO) {
            runCatching { CacheBudgetManager.measureCacheUsage(context) }
                .getOrDefault(CacheUsageBreakdown(0L, 0L, 0L, 0L))
        }
    }
    val pageCacheBytes = usage.pageBytes
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrStorageCache,
        secondaryText = secondaryText,
    ) {
        if (search.matches("Cache", "Budget", "Limit", "Önbellek", "Кэш")) {
            val selectedGb = sanitizeCacheLimitGb(settings.cacheLimitGb)
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.cacheLimitLabel,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = primaryText,
                        )
                        Text(
                            text = "$selectedGb GB",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = secondaryText,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CACHE_LIMIT_OPTIONS_GB.forEach { gb ->
                            val selected = selectedGb == gb
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) primaryText else dividerColor.copy(alpha = 0.55f))
                                    .clickable {
                                        onUpdateSettings { it.copy(cacheLimitGb = gb) }
                                        cacheRefreshTick++
                                    }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = "$gb GB",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (selected) cardBg else primaryText,
                                )
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "${strings.cacheBreakdownAudio}: ${formatStorageBytes(usage.audioBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                        )
                        Text(
                            text = "${strings.cacheBreakdownArtwork}: ${formatStorageBytes(usage.imageBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                        )
                        Text(
                            text = "${strings.cacheBreakdownCanvas}: ${formatStorageBytes(usage.canvasBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                        )
                        Text(
                            text = "${strings.pageCacheLabel}: ${formatStorageBytes(usage.pageBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                        )
                        Text(
                            text = "${strings.cacheBreakdownTotal}: ${formatStorageBytes(usage.totalBytes)}",
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = primaryText,
                        )
                    }
                }
            }
        }
        if (search.matches("Downloaded", "Downloads", "Offline", "Storage")) {
            val localizedStorageLabel = if (downloadStorageStats.locationLabel.contains("External", ignoreCase = true)) {
                strings.storageExternalLabel
            } else {
                strings.storageInternalLabel
            }
            SettingsRow(
                icon = SonataIcons.Download,
                title = strings.downloadedSongs,
                subtitle = "${strings.tracksCount(downloadStorageStats.trackCount)} · $localizedStorageLabel",
                value = formatStorageBytes(downloadStorageStats.downloadedBytes),
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = onOpenDownloads,
            )
        }
        if (search.matches("Audio Cache", "Media Cache", "Lyrics Cache", "Page Cache", "Sayfa Önbelleği", "Кэш страниц", "Clear")) {
            val cacheSubtitle = "${strings.clearAudioCacheDesc} · ${strings.pageCacheLabel}: ${formatStorageBytes(pageCacheBytes)}"
            SettingsActionRow(
                title = strings.clearAudioCache,
                subtitle = cacheSubtitle,
                titleColor = primaryText,
                secondaryText = secondaryText,
                onClick = {
                    onClearMediaCache()
                    cacheRefreshTick++
                },
            )
        }
        if (search.matches("Image Cache", "Artwork Cache", "Clear")) {
            SettingsActionRow(
                title = strings.clearImageCache,
                subtitle = strings.clearImageCacheDesc,
                titleColor = primaryText,
                secondaryText = secondaryText,
                onClick = {
                    onClearImageCache()
                    cacheRefreshTick++
                },
            )
        }
    }
}

@Composable
internal fun YourDataCategoryContent(
    settings: SonataSettingsState,
    eco: EcosystemStrings,
    statsSummary: AndroidStatsSummary?,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onOpenStats: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.listeningStatsTitle,
        footer = eco.statsPrivacyNote,
        secondaryText = secondaryText,
    ) {
        SettingsRow(
            icon = SonataIcons.Sparkles,
            title = eco.listeningStatsTitle,
            subtitle = eco.listeningStatsSubtitle,
            value = statsSummary?.let { "${it.totalPlays} · ${eco.statsDurationMinutes(it.totalMinutes)}" } ?: "",
            primaryText = primaryText,
            secondaryText = secondaryText,
            onClick = onOpenStats,
        )
    }

    Spacer(Modifier.height(14.dp))

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrAnonymousUsageStats,
        footer = strings.anonymousUsageStatsFooter,
        secondaryText = secondaryText,
    ) {
        SettingsSwitchRow(
            title = strings.anonymousUsageStatsTitle,
            subtitle = strings.anonymousUsageStatsDesc,
            checked = settings.anonymousUsageStatsEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { enabled ->
                onUpdateSettings { it.copy(anonymousUsageStatsEnabled = enabled) }
            },
        )
    }
}

@Composable
internal fun MiscellaneousCategoryContent(
    settings: SonataSettingsState,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
) {
    val strings = LocalSonataStrings.current
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.hdrPlayerSystem,
        secondaryText = secondaryText,
    ) {
        if (search.matches("Hide Status Bar", "Status Bar", "Player")) {
            SettingsSwitchRow(
                title = strings.hideStatusBarPlayer,
                subtitle = strings.hideStatusBarPlayerDesc,
                checked = settings.hideStatusBarInPlayer,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideStatusBarInPlayer = enabled) } },
            )
        }
        if (search.matches("Hide Quality Badge", "Quality Badge", "Song Status")) {
            SettingsSwitchRow(
                title = strings.hideQualityBadge,
                subtitle = strings.hideQualityBadgeDesc,
                checked = settings.hideSongStatus,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(hideSongStatus = enabled) } },
            )
        }
        if (search.matches("Stop Music on Close", "Stop Music", "Close", "Swipe")) {
            SettingsSwitchRow(
                title = strings.stopMusicOnClose,
                subtitle = strings.stopMusicOnCloseDesc,
                checked = settings.stopMusicOnClose,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(stopMusicOnClose = enabled) } },
            )
        }
        if (search.matches("Show Nerd Stats", "Nerd Stats", "Codec", "Bitrate", "Telemetry")) {
            SettingsSwitchRow(
                title = strings.showNerdStats,
                subtitle = strings.showNerdStatsDesc,
                checked = settings.showNerdStats,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(showNerdStats = enabled) } },
            )
        }
    }
}

@Composable
private fun DesignThemePreviewCard(
    theme: DesignTheme,
    title: String,
    subtitle: String,
    selected: Boolean,
    darkPreview: Boolean,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bgColor: Color
    val surfaceColor: Color
    val accentColor: Color
    val mutedColor: Color
    val borderColor: Color
    when (theme) {
        DesignTheme.BASIC -> {
            bgColor = if (darkPreview) BasicPalette.DarkBackground else BasicPalette.LightBackground
            surfaceColor = if (darkPreview) BasicPalette.DarkSurfaceVariant else BasicPalette.LightSurfaceVariant
            accentColor = if (darkPreview) BasicPalette.LuminousCyan else BasicPalette.LightCyan
            mutedColor = if (darkPreview) BasicPalette.DarkOnSurfaceVariant else BasicPalette.LightOnSurfaceVariant
            borderColor = if (darkPreview) BasicPalette.DarkOutline else BasicPalette.LightOutline
        }
        DesignTheme.CRIMSON_RELIQUARY -> {
            bgColor = if (darkPreview) CrimsonPalette.DarkBackground else CrimsonPalette.LightBackground
            surfaceColor = if (darkPreview) CrimsonPalette.DarkSurfaceCard else CrimsonPalette.LightSurfaceCard
            accentColor = if (darkPreview) CrimsonPalette.CrimsonPrimary else CrimsonPalette.LightCrimsonPrimary
            mutedColor = if (darkPreview) CrimsonPalette.AntiqueGold else CrimsonPalette.LightTextSecondary
            borderColor = if (darkPreview) CrimsonPalette.DarkHairline else CrimsonPalette.LightHairline
        }
        DesignTheme.MATERIAL_3 -> {
            val scheme = if (darkPreview) Material3FallbackDarkColorScheme else Material3FallbackLightColorScheme
            bgColor = scheme.background
            surfaceColor = scheme.surfaceContainerHigh
            accentColor = scheme.primary
            mutedColor = scheme.secondaryContainer
            borderColor = scheme.outlineVariant
        }
    }

    val cardShape = RoundedCornerShape(14.dp)
    val previewShape = RoundedCornerShape(10.dp)
    val strokeColor = if (selected) accentTint else primaryText.copy(alpha = 0.14f)
    val strokeWidth = if (selected) 1.5.dp else 0.5.dp

    Column(
        modifier = modifier
            .clip(cardShape)
            .background(
                if (selected) accentTint.copy(alpha = 0.10f) else primaryText.copy(alpha = 0.04f),
                cardShape,
            )
            .border(strokeWidth, strokeColor, cardShape)
            .clickable(onClick = onClick)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // Abstract geometric miniature wireframe preview (no fake song/artist copy)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .clip(previewShape)
                .background(bgColor)
                .border(0.5.dp, borderColor, previewShape)
                .padding(7.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            when (theme) {
                DesignTheme.BASIC -> {
                    // Monochrome editorial: header bar + tall square tile + floating capsule nav
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Box(Modifier.width(24.dp).height(5.dp).clip(CircleShape).background(mutedColor.copy(alpha = 0.75f)))
                        Box(Modifier.size(6.dp).clip(CircleShape).background(surfaceColor))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(surfaceColor))
                        Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(surfaceColor.copy(alpha = 0.75f)))
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(CircleShape)
                            .background(surfaceColor)
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Box(Modifier.width(14.dp).height(6.dp).clip(CircleShape).background(accentColor))
                    }
                }
                DesignTheme.CRIMSON_RELIQUARY -> {
                    // Gothic asymmetric showcase + crimson filigree line + 3-col tiles + grounded bar
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(26.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(surfaceColor)
                                .border(0.6.dp, accentColor.copy(alpha = 0.65f), RoundedCornerShape(5.dp)),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Box(Modifier.width(24.dp).height(4.dp).clip(CircleShape).background(mutedColor))
                            Box(Modifier.size(10.dp).clip(CircleShape).background(accentColor))
                        }
                    }
                    // Filigree divider line + center diamond dot
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f).height(0.8.dp).background(accentColor.copy(alpha = 0.45f)))
                        Box(Modifier.padding(horizontal = 3.dp).size(4.dp).clip(CircleShape).background(accentColor))
                        Box(Modifier.weight(1f).height(0.8.dp).background(accentColor.copy(alpha = 0.45f)))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        repeat(3) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(14.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(surfaceColor)
                                    .border(0.5.dp, borderColor, RoundedCornerShape(4.dp)),
                            )
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(9.dp).clip(RoundedCornerShape(4.dp)).background(surfaceColor))
                }
                DesignTheme.MATERIAL_3 -> {
                    // Expressive M3 hero card + tonal quick-resume tiles + pill nav with indicator
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(26.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(surfaceColor)
                            .padding(5.dp),
                        contentAlignment = Alignment.BottomEnd,
                    ) {
                        Box(Modifier.size(11.dp).clip(RoundedCornerShape(4.dp)).background(accentColor))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.weight(1f).height(13.dp).clip(RoundedCornerShape(6.dp)).background(mutedColor))
                        Box(Modifier.weight(1f).height(13.dp).clip(RoundedCornerShape(6.dp)).background(surfaceColor))
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(CircleShape)
                            .background(surfaceColor)
                            .padding(horizontal = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Box(Modifier.width(16.dp).height(7.dp).clip(CircleShape).background(accentColor.copy(alpha = 0.85f)))
                        Box(Modifier.size(5.dp).clip(CircleShape).background(mutedColor))
                        Box(Modifier.size(5.dp).clip(CircleShape).background(mutedColor))
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontFamily = if (theme == DesignTheme.CRIMSON_RELIQUARY) FontFamily.Serif else MaterialTheme.typography.labelLarge.fontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                ),
                color = primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                Icon(
                    imageVector = SonataIcons.Check,
                    contentDescription = null,
                    tint = accentTint,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp, lineHeight = 13.sp),
            color = secondaryText,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
