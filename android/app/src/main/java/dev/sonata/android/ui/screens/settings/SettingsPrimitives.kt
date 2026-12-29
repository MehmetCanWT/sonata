/*
 * Reusable monochrome inset-grouped settings primitives, search matcher,
 * route/choice enums, and localized label formatters.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.AudioOutputDeviceInfo
import dev.sonata.android.OutputDeviceKind
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.CustomEqPreset
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.data.DownloadStorageLocation
import dev.sonata.android.data.PlayerBackdropMode
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.SmartSyncStopReason
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.VideoDownloadQuality
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.SourcesStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.screens.SettingsCategory
import dev.sonata.android.ui.theme.BasicPalette
import java.util.Locale

internal val GroupShape = RoundedCornerShape(16.dp)
internal val GROUP_INSET = 16.dp
internal val ROW_INSET = 16.dp
internal val ICON_SIZE = 20.dp
internal val ICON_BADGE_SIZE = 32.dp
internal val ICON_GAP = 12.dp
internal val TEXT_INSET = ROW_INSET + ICON_BADGE_SIZE + ICON_GAP

internal enum class SettingsChoiceKind(val title: String) {
    STREAMING_QUALITY("Streaming Quality"),
    DOWNLOAD_QUALITY("Download Quality"),
    VIDEO_DOWNLOAD_QUALITY("Video Download Quality"),
    DOWNLOAD_STORAGE("Storage Location"),
    APP_LANGUAGE("Language"),
    DESIGN_THEME("Theme"),
    PLAYER_BACKDROP("Player Backdrop"),
    LYRICS_LANGUAGE("Translation Language"),
    DISCORD_ACTIVITY_TYPE("Activity Type"),
}

internal fun SettingsChoiceKind.localizedTitle(strings: SonataStrings): String = when (this) {
    SettingsChoiceKind.STREAMING_QUALITY -> strings.streamingQuality
    SettingsChoiceKind.DOWNLOAD_QUALITY -> strings.downloadQuality
    SettingsChoiceKind.VIDEO_DOWNLOAD_QUALITY -> strings.videoDownloadQuality
    SettingsChoiceKind.DOWNLOAD_STORAGE -> strings.downloadLocation
    SettingsChoiceKind.APP_LANGUAGE -> strings.appLanguage
    SettingsChoiceKind.DESIGN_THEME -> strings.designTheme
    SettingsChoiceKind.PLAYER_BACKDROP -> strings.playerBackdrop
    SettingsChoiceKind.LYRICS_LANGUAGE -> strings.translationLanguage
    SettingsChoiceKind.DISCORD_ACTIVITY_TYPE -> strings.discordActivityType
}

internal fun SettingsCategory.localizedTitle(
    strings: SonataStrings,
    sources: SourcesStrings,
    eco: EcosystemStrings,
): String = when (this) {
    SettingsCategory.APPEARANCE -> strings.settingsV2.catAppearancePerf
    SettingsCategory.PLAYBACK -> strings.settingsV2.catPlaybackContent
    SettingsCategory.SOURCES -> sources.sourcesTitle
    SettingsCategory.EXTENSIONS -> strings.settingsV2.catExtensions
    SettingsCategory.DOWNLOADS -> strings.settingsV2.catDownloadsStorage
    SettingsCategory.INTEGRATIONS -> strings.settingsV2.catIntegrations
    SettingsCategory.DATA_UPDATES -> strings.settingsV2.catDataUpdates
    SettingsCategory.ANDROID_AUTO -> eco.carSettingsTitle
    SettingsCategory.WEAR_OS -> strings.settingsV2.catWearOs
}

internal fun appLanguageLabel(lang: AppLanguage, strings: SonataStrings): String = when (lang) {
    AppLanguage.SYSTEM -> strings.langSystem
    AppLanguage.ENGLISH -> strings.langEnglish
    AppLanguage.TURKISH -> strings.langTurkish
    AppLanguage.RUSSIAN -> strings.langRussian
}

internal fun appLanguageDescription(lang: AppLanguage, strings: SonataStrings): String = when (lang) {
    AppLanguage.SYSTEM -> strings.langSystemDesc
    AppLanguage.ENGLISH -> strings.langEnglishDesc
    AppLanguage.TURKISH -> strings.langTurkishDesc
    AppLanguage.RUSSIAN -> strings.langRussianDesc
}

internal sealed interface SettingsRoute {
    data object Root : SettingsRoute
    data class Category(val category: SettingsCategory) : SettingsRoute
    data class Choice(val kind: SettingsChoiceKind, val parent: SettingsRoute) : SettingsRoute
}

internal val EqPresets = EqDefaults.BUILTIN_EQ_PRESETS.map { it.first }
internal val TranslationLangs = listOf(
    "auto" to "Auto",
    "en" to "English",
    "tr" to "Turkish",
    "ru" to "Russian",
    "es" to "Spanish",
    "ja" to "Japanese",
    "ko" to "Korean",
    "de" to "German",
)

@Composable
internal fun SettingsPageTitle(
    title: String,
    color: Color,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.displayLarge.copy(
            fontSize = 32.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = (-0.5).sp,
        ),
        color = color,
        modifier = Modifier.padding(start = GROUP_INSET + 4.dp, end = GROUP_INSET, top = 4.dp, bottom = 14.dp),
    )
}

@Composable
internal fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    cardBg: Color,
    primaryText: Color,
    secondaryText: Color,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GROUP_INSET)
            .padding(bottom = 16.dp)
            .height(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(cardBg)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = SonataIcons.Search,
            contentDescription = null,
            tint = secondaryText,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = LocalSonataStrings.current.searchSettingsPlaceholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryText,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = primaryText),
                cursorBrush = SolidColor(primaryText),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Icon(
                imageVector = SonataIcons.Close,
                contentDescription = LocalSonataStrings.current.clear,
                tint = secondaryText,
                modifier = Modifier
                    .size(18.dp)
                    .clickable { onQueryChange("") },
            )
        }
    }
}

@Composable
internal fun SettingsGroup(
    cardBg: Color,
    dividerColor: Color,
    secondaryText: Color,
    header: String? = null,
    footer: String? = null,
    content: @Composable SettingsGroupScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = GROUP_INSET),
    ) {
        if (!header.isNullOrBlank()) {
            Text(
                text = header,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = secondaryText,
                modifier = Modifier.padding(start = 12.dp, bottom = 7.dp),
            )
        }
        val items = mutableListOf<Pair<Dp, @Composable () -> Unit>>()
        val scope = object : SettingsGroupScope {
            override fun addRow(dividerStart: Dp, row: @Composable () -> Unit) {
                items.add(dividerStart to row)
            }
        }
        scope.content()
        if (items.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(GroupShape)
                    .background(cardBg)
                    .border(0.5.dp, dividerColor.copy(alpha = 0.65f), GroupShape),
            ) {
                items.forEachIndexed { idx, (dividerStart, row) ->
                    row()
                    if (idx < items.lastIndex) {
                        HorizontalDivider(
                            color = dividerColor,
                            thickness = 0.5.dp,
                            modifier = Modifier.padding(start = dividerStart),
                        )
                    }
                }
            }
        }
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp),
                color = secondaryText,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 7.dp),
            )
        }
    }
}

internal interface SettingsGroupScope {
    fun addRow(dividerStart: Dp = ROW_INSET, row: @Composable () -> Unit)
}

@Composable
internal fun SettingsGroupScope.SettingsRow(
    icon: ImageVector,
    title: String,
    primaryText: Color,
    secondaryText: Color,
    subtitle: String? = null,
    value: String? = null,
    avatarUrl: String? = null,
    showChevron: Boolean = true,
    onClick: (() -> Unit)?,
) {
    addRow(dividerStart = TEXT_INSET) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = ROW_INSET, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!avatarUrl.isNullOrBlank()) {
                val req = rememberArtworkRequest(avatarUrl, 96, 96)
                Box(
                    modifier = Modifier
                        .size(ICON_BADGE_SIZE)
                        .clip(CircleShape)
                        .background(secondaryText.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (req != null) {
                        AsyncImage(
                            model = req,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Spacer(Modifier.width(ICON_GAP))
            } else {
                Box(
                    modifier = Modifier
                        .size(ICON_BADGE_SIZE)
                        .clip(RoundedCornerShape(9.dp))
                        .background(primaryText.copy(alpha = 0.08f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = primaryText,
                        modifier = Modifier.size(ICON_SIZE),
                    )
                }
                Spacer(Modifier.width(ICON_GAP))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (!value.isNullOrBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 156.dp),
                )
            }
            if (showChevron && onClick != null) {
                Spacer(Modifier.width(6.dp))
                Icon(
                    imageVector = SonataIcons.ChevronRight,
                    contentDescription = null,
                    tint = secondaryText.copy(alpha = 0.7f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun SettingsGroupScope.SettingsSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    primaryText: Color,
    secondaryText: Color,
    onCheckedChange: (Boolean) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    addRow(dividerStart = ROW_INSET) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .alpha(if (enabled) 1f else 0.45f)
                .clickable(enabled = enabled) {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(!checked)
                }
                .padding(horizontal = ROW_INSET, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = primaryText,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            MonochromeIosSwitch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = { next ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(next)
                },
            )
        }
    }
}

@Composable
internal fun SettingsGroupScope.SettingsActionRow(
    title: String,
    subtitle: String? = null,
    titleColor: Color,
    secondaryText: Color,
    onClick: () -> Unit,
) {
    addRow(dividerStart = ROW_INSET) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 50.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = ROW_INSET, vertical = 12.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = titleColor,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryText,
                )
            }
        }
    }
}

@Composable
internal fun SettingsGroupScope.SettingsChoiceRow(
    title: String,
    subtitle: String? = null,
    badge: String? = null,
    selected: Boolean,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onClick: () -> Unit,
) {
    addRow(dividerStart = ROW_INSET) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = ROW_INSET, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        ),
                        color = primaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!badge.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(primaryText.copy(alpha = 0.09f))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = secondaryText,
                            )
                        }
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                    )
                }
            }
            if (selected) {
                Spacer(Modifier.width(10.dp))
                Icon(
                    imageVector = SonataIcons.Check,
                    contentDescription = LocalSonataStrings.current.done,
                    tint = accentTint,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
internal fun MonochromeIosSwitch(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val successColor = dev.sonata.android.ui.theme.LocalLunariaColors.current.success
    val thumbColor = if (checked && successColor.luminance() > 0.5f) {
        BasicPalette.NeutralInk
    } else {
        Color.White
    }
    val trackColor by animateColorAsState(
        targetValue = if (checked) successColor else Color(0xFF787880).copy(alpha = 0.36f),
        animationSpec = tween(180),
        label = "iosSwitchTrack",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = tween(180),
        label = "iosSwitchThumb",
    )
    Box(
        modifier = Modifier
            .width(50.dp)
            .height(30.dp)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(26.dp)
                .clip(CircleShape)
                .background(thumbColor)
                .border(0.5.dp, BasicPalette.NeutralInk.copy(alpha = 0.08f), CircleShape),
        )
    }
}

@Composable
internal fun EqPresetChip(
    label: String,
    selected: Boolean,
    cardBg: Color,
    primaryText: Color,
    secondaryText: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onDelete: (() -> Unit)? = null,
    deleteContentDescription: String? = null,
) {
    val contentColor = if (selected) {
        if (primaryText.luminance() > 0.5f) BasicPalette.NeutralInk else Color.White
    } else {
        secondaryText
    }
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) primaryText else cardBg)
            .clickable(onClick = onClick)
            .padding(horizontal = if (onDelete != null) 10.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (onDelete != null) {
            Spacer(Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.Close,
                    contentDescription = deleteContentDescription,
                    tint = contentColor.copy(alpha = 0.8f),
                    modifier = Modifier.size(12.dp),
                )
            }
        }
    }
}

internal class SettingsSearchMatcher(rawQuery: String) {
    private val terms = rawQuery.trim().lowercase(Locale.US)
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }

    val active: Boolean get() = terms.isNotEmpty()

    fun matches(vararg haystacks: String): Boolean {
        if (!active) return true
        val combined = haystacks.joinToString(" ").lowercase(Locale.US)
        return terms.all { it in combined }
    }
}

internal fun formatStorageBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.1f MB", mb)
        else -> String.format(Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
    }
}

internal fun audioQualityShortLabel(tier: AudioQualityTier, strings: SonataStrings): String = when (tier) {
    AudioQualityTier.LOSSLESS -> strings.qualityLossless
    AudioQualityTier.HIGH -> strings.qualityHigh
    AudioQualityTier.MEDIUM -> strings.qualityMedium
    AudioQualityTier.LOW -> strings.qualityLow
}

internal fun audioQualityLabel(tier: AudioQualityTier, strings: SonataStrings): String = when (tier) {
    AudioQualityTier.LOSSLESS -> strings.qualityLosslessDetail
    AudioQualityTier.HIGH -> strings.qualityHighDetail
    AudioQualityTier.MEDIUM -> strings.qualityMediumDetail
    AudioQualityTier.LOW -> strings.qualityLowDetail
}

internal fun audioQualityDetail(tier: AudioQualityTier, strings: SonataStrings): String = when (tier) {
    AudioQualityTier.LOSSLESS -> strings.qualityLosslessDesc
    AudioQualityTier.HIGH -> strings.qualityHighDesc
    AudioQualityTier.MEDIUM -> strings.qualityMediumDesc
    AudioQualityTier.LOW -> strings.qualityLowDesc
}

internal fun downloadQualityShortLabel(tier: DownloadQualityTier, strings: SonataStrings): String = when (tier) {
    DownloadQualityTier.LOSSLESS_FLAC -> strings.dlLosslessFlac
    DownloadQualityTier.HIGHEST -> strings.dlHighest
    DownloadQualityTier.HIGH -> strings.dlHigh
    DownloadQualityTier.STANDARD -> strings.dlStandard
    DownloadQualityTier.LOW -> strings.dlLow
}

internal fun downloadQualityDetail(tier: DownloadQualityTier, strings: SonataStrings): String = when (tier) {
    DownloadQualityTier.LOSSLESS_FLAC -> strings.dlLosslessFlacDesc
    DownloadQualityTier.HIGHEST -> strings.dlHighestDesc
    DownloadQualityTier.HIGH -> strings.dlHighDesc
    DownloadQualityTier.STANDARD -> strings.dlStandardDesc
    DownloadQualityTier.LOW -> strings.dlLowDesc
}

internal fun downloadQualitySize(tier: DownloadQualityTier, strings: SonataStrings): String = when (tier) {
    DownloadQualityTier.LOSSLESS_FLAC -> strings.dlLosslessFlacSize
    DownloadQualityTier.HIGHEST -> strings.dlHighestSize
    DownloadQualityTier.HIGH -> strings.dlHighSize
    DownloadQualityTier.STANDARD -> strings.dlStandardSize
    DownloadQualityTier.LOW -> strings.dlLowSize
}

internal fun videoDownloadQualityTitle(quality: VideoDownloadQuality, strings: SonataStrings): String = when (quality) {
    VideoDownloadQuality.P1080 -> strings.videoDl1080Title
    VideoDownloadQuality.P720 -> strings.videoDl720Title
    VideoDownloadQuality.P480 -> strings.videoDl480Title
    VideoDownloadQuality.P360 -> strings.videoDl360Title
}

internal fun videoDownloadQualityDesc(quality: VideoDownloadQuality, strings: SonataStrings): String = when (quality) {
    VideoDownloadQuality.P1080 -> strings.videoDl1080Desc
    VideoDownloadQuality.P720 -> strings.videoDl720Desc
    VideoDownloadQuality.P480 -> strings.videoDl480Desc
    VideoDownloadQuality.P360 -> strings.videoDl360Desc
}

internal fun videoDownloadQualitySize(quality: VideoDownloadQuality, strings: SonataStrings): String = when (quality) {
    VideoDownloadQuality.P1080 -> strings.videoDl1080Size
    VideoDownloadQuality.P720 -> strings.videoDl720Size
    VideoDownloadQuality.P480 -> strings.videoDl480Size
    VideoDownloadQuality.P360 -> strings.videoDl360Size
}

internal fun downloadStorageShortLabel(loc: DownloadStorageLocation, strings: SonataStrings): String = when (loc) {
    DownloadStorageLocation.INTERNAL -> strings.storageLocationInternal
    DownloadStorageLocation.EXTERNAL -> strings.storageLocationExternal
}

internal fun downloadStorageDetail(loc: DownloadStorageLocation, strings: SonataStrings): String = when (loc) {
    DownloadStorageLocation.INTERNAL -> strings.storageInternalDesc
    DownloadStorageLocation.EXTERNAL -> strings.storageExternalDesc
}

internal fun backdropLabel(mode: PlayerBackdropMode, strings: SonataStrings): String = when (mode) {
    PlayerBackdropMode.ARTWORK_MESH -> strings.backdropMesh
    PlayerBackdropMode.AMBIENT_WAVES -> strings.backdropWaves
    PlayerBackdropMode.BLURRED_COVER -> strings.backdropBlurred
}

internal fun backdropDetail(mode: PlayerBackdropMode, strings: SonataStrings): String = when (mode) {
    PlayerBackdropMode.ARTWORK_MESH -> strings.backdropMeshDesc
    PlayerBackdropMode.AMBIENT_WAVES -> strings.backdropWavesDesc
    PlayerBackdropMode.BLURRED_COVER -> strings.backdropBlurredDesc
}

internal fun eqPresetLabel(preset: String, strings: SonataStrings): String =
    when (preset.trim().lowercase(Locale.ROOT)) {
        "flat" -> strings.eqPresetFlat
        "harman" -> strings.eqPresetHarman
        "bass boost" -> strings.eqPresetBassBoost
        "deep sub" -> strings.eqPresetDeepSub
        "vocal" -> strings.eqPresetVocal
        "acoustic" -> strings.eqPresetAcoustic
        "electronic" -> strings.eqPresetElectronic
        "rock" -> strings.eqPresetRock
        "classical" -> strings.eqPresetClassical
        "late night" -> strings.eqPresetLateNight
        "treble sparkle" -> strings.eqPresetTrebleSparkle
        "podcast" -> strings.eqPresetPodcast
        "custom" -> strings.eqPresetCustom
        else -> preset
    }

internal fun eqPresetCurve(
    preset: String,
    customPresets: List<CustomEqPreset> = emptyList(),
): List<Float> {
    SonataPreferences.resolveBuiltinEqPresetBands(preset)?.let { return it }
    val trimmed = preset.trim()
    if (trimmed.isNotEmpty()) {
        customPresets.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }?.let { match ->
            return SonataPreferences.sanitizeEqBands(match.bandsDb)
        }
    }
    return List(EqDefaults.BAND_COUNT) { 0f }
}

internal fun outputDeviceKindLabel(kind: OutputDeviceKind, strings: SonataStrings): String = when (kind) {
    OutputDeviceKind.BLUETOOTH -> strings.eqDeviceKindBluetooth
    OutputDeviceKind.USB -> strings.eqDeviceKindUsb
    OutputDeviceKind.WIRED -> strings.eqDeviceKindWired
    OutputDeviceKind.SPEAKER -> strings.eqDeviceKindSpeaker
    OutputDeviceKind.OTHER -> strings.eqDeviceKindOther
}

internal fun formatDeviceBindingLabel(
    deviceId: String,
    activeDevice: AudioOutputDeviceInfo,
    strings: SonataStrings,
): String {
    if (deviceId == activeDevice.id && activeDevice.label.isNotBlank()) {
        return activeDevice.label
    }
    return when {
        deviceId.equals("speaker", ignoreCase = true) -> strings.eqDeviceKindSpeaker
        deviceId.equals("wired", ignoreCase = true) -> strings.eqDeviceKindWired
        deviceId.startsWith("bt:", ignoreCase = true) ->
            "${strings.eqDeviceKindBluetooth} · ${deviceId.removePrefix("bt:")}"
        deviceId.startsWith("usb:", ignoreCase = true) ->
            "${strings.eqDeviceKindUsb} · ${deviceId.removePrefix("usb:")}"
        deviceId.startsWith("other:", ignoreCase = true) ->
            deviceId.removePrefix("other:")
        else -> deviceId
    }
}

internal fun smartSyncStatusLabel(
    status: SmartSyncStatus,
    limitGb: Int,
    strings: SonataStrings,
): String {
    if (status.isRunning) {
        return strings.smartSyncRunning(status.downloadedThisRun, status.pendingTotal)
    }
    return when (status.lastStopReason) {
        SmartSyncStopReason.METERED_NETWORK -> strings.smartSyncPausedWifi
        SmartSyncStopReason.STORAGE_LIMIT_REACHED -> strings.smartSyncLimitReached(limitGb)
        SmartSyncStopReason.NO_SOURCES -> strings.smartSyncNoSources
        SmartSyncStopReason.ERROR -> strings.smartSyncFailed
        SmartSyncStopReason.COMPLETED -> if (status.downloadedThisRun > 0) {
            strings.smartSyncCompleted(status.downloadedThisRun)
        } else {
            strings.smartSyncUpToDate
        }
        SmartSyncStopReason.CANCELLED,
        SmartSyncStopReason.DISABLED,
        null -> strings.smartSyncUpToDate
    }
}
