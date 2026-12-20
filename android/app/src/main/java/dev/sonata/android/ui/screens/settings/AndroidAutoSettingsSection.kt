package dev.sonata.android.ui.screens.settings

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import dev.sonata.android.data.CarLyricsLines
import dev.sonata.android.data.CarLyricsStyle
import dev.sonata.android.data.CarSessionButton
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.CarLyricsCard
import dev.sonata.android.playback.CarState
import dev.sonata.android.playback.SonataAutoArtworkProvider
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.carLyricLines
import dev.sonata.android.playback.carLyricPageIndex
import dev.sonata.android.playback.carLyricPages
import dev.sonata.android.ui.LYRIC_SYNC_LEAD_MS
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.currentBluetoothCarOutput
import dev.sonata.android.ui.i18n.EcosystemStrings
import dev.sonata.android.ui.rememberArtworkRequest
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidLyricLine
import uniffi.sonata_android.AndroidLyricWord
import uniffi.sonata_android.AndroidTrack

private val HeadUnitSurface = Color(0xFF0C0D12)
private val HeadUnitBorder = Color(0xFF232630)
private val StatusConnectedGreen = Color(0xFF34C759)
private const val PREVIEW_POLL_INTERVAL_MS = 300L
private const val SAMPLE_CURRENT_POSITION_MS = 6_000L

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AndroidAutoCategoryContent(
    settings: SonataSettingsState,
    eco: EcosystemStrings,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    previewTrack: AndroidTrack? = null,
    previewLyrics: List<AndroidLyricLine> = emptyList(),
    previewIsPlaying: Boolean = false,
    previewPositionMsProvider: () -> Long = { 0L },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = LocalLunariaColors.current

    var markFailedNotBluetooth by remember(settings.carDeviceKey) { mutableStateOf(false) }
    var setupHelpExpanded by remember { mutableStateOf(false) }
    var isConnectedToAuto by remember { mutableStateOf(false) }

    DisposableEffect(context) {
        val carState = CarState(context, scope) { driving ->
            isConnectedToAuto = driving
        }
        carState.start()
        onDispose { carState.stop() }
    }

    val cleanedLyrics = remember(previewLyrics) {
        carLyricLines(previewLyrics).takeIf { source ->
            source.any { it.timeSecs.isFinite() && it.timeSecs > 0.0 && it.text.isNotBlank() }
        }.orEmpty()
    }
    val hasSyncedLyrics = cleanedLyrics.isNotEmpty()
    val sampleLines = remember(eco) { samplePreviewLines(eco) }
    val previewLines = if (hasSyncedLyrics) cleanedLyrics else sampleLines

    var livePositionMs by remember(previewTrack?.id, hasSyncedLyrics) {
        mutableLongStateOf(
            if (hasSyncedLyrics) previewPositionMsProvider().coerceAtLeast(0L) else SAMPLE_CURRENT_POSITION_MS,
        )
    }
    LaunchedEffect(previewTrack?.id, previewIsPlaying, hasSyncedLyrics) {
        if (!hasSyncedLyrics) {
            livePositionMs = SAMPLE_CURRENT_POSITION_MS
            return@LaunchedEffect
        }
        while (true) {
            livePositionMs = previewPositionMsProvider().coerceAtLeast(0L)
            if (!previewIsPlaying) break
            delay(PREVIEW_POLL_INTERVAL_MS)
        }
    }

    var blurredBackground by remember(previewTrack?.thumbnailUrl) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(previewTrack?.thumbnailUrl) {
        val url = previewTrack?.thumbnailUrl
        blurredBackground = if (url.isNullOrBlank()) {
            null
        } else {
            withContext(Dispatchers.IO) {
                runCatching { CarLyricsCard.loadBlurredBackground(context, url) }.getOrNull()
            }
        }
    }

    val activeLineIndex = remember(previewLines, livePositionMs, hasSyncedLyrics) {
        if (hasSyncedLyrics) {
            CarLyricsCard.lineAt(previewLines, livePositionMs).coerceIn(0, previewLines.lastIndex)
        } else {
            1.coerceAtMost(previewLines.lastIndex)
        }
    }
    val activeLine = previewLines.getOrNull(activeLineIndex)
    val activeKaraokeSungWords = remember(activeLine, livePositionMs, hasSyncedLyrics) {
        if (activeLine == null) {
            -1
        } else if (hasSyncedLyrics) {
            if (activeLine.words.isNotEmpty()) {
                CarLyricsCard.sungWordCount(activeLine, livePositionMs)
            } else {
                // Demo highlight on plain synced line so users can still see karaoke preview style.
                -1
            }
        } else {
            (activeLine.words.size / 2).coerceAtLeast(1)
        }
    }

    var linesPreviewImage by remember { mutableStateOf<ImageBitmap?>(null) }
    var karaokePreviewImage by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(previewLines, activeLineIndex, blurredBackground) {
        if (previewLines.isEmpty() || activeLineIndex !in previewLines.indices) {
            linesPreviewImage = null
            return@LaunchedEffect
        }
        val rendered = withContext(Dispatchers.Default) {
            runCatching {
                CarLyricsCard.render(
                    background = blurredBackground,
                    lines = previewLines,
                    index = activeLineIndex,
                    sungWords = -1,
                ).asImageBitmap()
            }.getOrNull()
        }
        if (rendered != null) linesPreviewImage = rendered
    }

    LaunchedEffect(previewLines, activeLineIndex, activeKaraokeSungWords, blurredBackground) {
        if (previewLines.isEmpty() || activeLineIndex !in previewLines.indices) {
            karaokePreviewImage = null
            return@LaunchedEffect
        }
        val rendered = withContext(Dispatchers.Default) {
            runCatching {
                CarLyricsCard.render(
                    background = blurredBackground,
                    lines = previewLines,
                    index = activeLineIndex,
                    sungWords = activeKaraokeSungWords,
                ).asImageBitmap()
            }.getOrNull()
        }
        if (rendered != null) karaokePreviewImage = rendered
    }

    val activeFolders = remember(settings.carFoldersCsv) {
        SonataAutoBrowser.rootFolderIds(settings.carFoldersCsv)
    }
    val activeButtons = remember(settings.carSessionButtonsCsv) {
        CarSessionButton.parseCsv(settings.carSessionButtonsCsv).take(CarSessionButton.MAX_VISIBLE)
    }

    val baseTitle = previewTrack?.title?.takeIf { it.isNotBlank() } ?: eco.carPreviewSampleTitle
    val baseArtist = previewTrack?.artist?.takeIf { it.isNotBlank() } ?: eco.carPreviewSampleArtist
    val effectiveKeepTitle = settings.carLyricsKeepTitle &&
        settings.carLyricsStyle != CarLyricsStyle.TEXT && settings.carLyricsStyle != CarLyricsStyle.OFF

    val (previewTitle, previewSubtitle) = remember(
        settings.carLyricsEnabled,
        settings.carLyricsStyle,
        settings.carLyricsLines,
        effectiveKeepTitle,
        activeLine,
        activeLineIndex,
        previewLines,
        baseTitle,
        baseArtist,
        livePositionMs,
        hasSyncedLyrics,
    ) {
        if (!settings.carLyricsEnabled || settings.carLyricsStyle == CarLyricsStyle.OFF || activeLine == null) {
            baseTitle to baseArtist
        } else {
            val pages = carLyricPages(
                line = activeLine.text,
                songTitle = baseTitle,
                songArtist = baseArtist,
                keepTitle = effectiveKeepTitle,
                linesMode = settings.carLyricsLines,
            )
            val pageIdx = if (hasSyncedLyrics) {
                carLyricPageIndex(
                    line = activeLine,
                    nextStartSecs = previewLines.getOrNull(activeLineIndex + 1)?.timeSecs,
                    adjustedMs = livePositionMs + LYRIC_SYNC_LEAD_MS,
                    pages = pages,
                )
            } else {
                0
            }
            val page = pages[pageIdx.coerceIn(0, pages.lastIndex)]
            page.title to page.artist
        }
    }

    val previewProgress = remember(previewTrack?.durationSecs, livePositionMs, hasSyncedLyrics) {
        val durMs = (previewTrack?.durationSecs?.toLong() ?: 0L) * 1_000L
        if (durMs > 0L && hasSyncedLyrics) {
            (livePositionMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0.42f
        }
    }

    // 1. Live Status, Head-Unit Preview & Setup Help
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.carPreviewHeading,
        secondaryText = secondaryText,
    ) {
        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CarStatusPill(
                    connected = isConnectedToAuto,
                    text = if (isConnectedToAuto) eco.carStatusConnected else eco.carStatusReady,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    accentTint = accentTint,
                )
                CarHeadUnitPreview(
                    folders = activeFolders,
                    buttons = activeButtons,
                    eco = eco,
                    artworkUrl = previewTrack?.thumbnailUrl,
                    cardBitmap = when {
                        !settings.carLyricsEnabled || settings.carLyricsStyle == CarLyricsStyle.OFF -> null
                        settings.carLyricsStyle == CarLyricsStyle.LINES -> linesPreviewImage
                        settings.carLyricsStyle == CarLyricsStyle.KARAOKE -> karaokePreviewImage
                        else -> null
                    },
                    title = previewTitle,
                    subtitle = previewSubtitle,
                    progress = previewProgress,
                    isPlaying = previewIsPlaying,
                    accentTint = accentTint,
                )
            }
        }
        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { setupHelpExpanded = !setupHelpExpanded }
                    .padding(horizontal = ROW_INSET, vertical = 12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = eco.carSetupHelpTitle,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = primaryText,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (setupHelpExpanded) SonataIcons.ArrowUp else SonataIcons.ArrowDown,
                        contentDescription = null,
                        tint = secondaryText,
                        modifier = Modifier.size(18.dp),
                    )
                }
                AnimatedVisibility(
                    visible = setupHelpExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Text(
                        text = eco.carSetupHelpBody,
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                        color = secondaryText,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 2. Android Auto Lyrics & Visual Style Cards
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.carLyricsTitle,
        secondaryText = secondaryText,
    ) {
        SettingsSwitchRow(
            title = eco.carLyricsTitle,
            subtitle = eco.carLyricsDescription,
            checked = settings.carLyricsEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { enabled ->
                onUpdateSettings {
                    it.copy(
                        carLyricsEnabled = enabled,
                        carLyricsStyle = if (enabled && it.carLyricsStyle == CarLyricsStyle.OFF) {
                            CarLyricsStyle.TEXT
                        } else {
                            it.carLyricsStyle
                        },
                    )
                }
            },
        )
        SettingsSwitchRow(
            title = eco.carLyricsOnPhoneTitle,
            subtitle = eco.carLyricsOnPhoneDescription,
            checked = settings.carLyricsOnPhoneEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { enabled ->
                onUpdateSettings {
                    it.copy(
                        carLyricsOnPhoneEnabled = enabled,
                        carLyricsStyle = if (enabled && it.carLyricsStyle == CarLyricsStyle.OFF) {
                            CarLyricsStyle.TEXT
                        } else {
                            it.carLyricsStyle
                        },
                    )
                }
            },
        )

        if (settings.carLyricsEnabled || settings.carLyricsOnPhoneEnabled) {
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = eco.carLyricsStyleTitle,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = primaryText,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CarLyricsStyle.entries.forEach { style ->
                            val title = when (style) {
                                CarLyricsStyle.OFF -> eco.carLyricsStyleOff
                                CarLyricsStyle.TEXT -> eco.carLyricsStyleText
                                CarLyricsStyle.LINES -> eco.carLyricsStyleLines
                                CarLyricsStyle.KARAOKE -> eco.carLyricsStyleKaraoke
                            }
                            val desc = when (style) {
                                CarLyricsStyle.OFF -> eco.carLyricsStyleOffDesc
                                CarLyricsStyle.TEXT -> eco.carLyricsStyleTextDesc
                                CarLyricsStyle.LINES -> eco.carLyricsStyleLinesDesc
                                CarLyricsStyle.KARAOKE -> eco.carLyricsStyleKaraokeDesc
                            }
                            val cardPreview = when (style) {
                                CarLyricsStyle.OFF -> null
                                CarLyricsStyle.TEXT -> null
                                CarLyricsStyle.LINES -> linesPreviewImage
                                CarLyricsStyle.KARAOKE -> karaokePreviewImage
                            }
                            CarLyricsStyleCard(
                                title = title,
                                description = desc,
                                style = style,
                                artworkUrl = previewTrack?.thumbnailUrl,
                                previewBitmap = cardPreview,
                                selected = settings.carLyricsStyle == style,
                                primaryText = primaryText,
                                secondaryText = secondaryText,
                                accentTint = accentTint,
                                modifier = Modifier.weight(1f),
                                onClick = { onUpdateSettings { it.copy(carLyricsStyle = style) } },
                            )
                        }
                    }
                }
            }

            if (settings.carLyricsStyle != CarLyricsStyle.TEXT && settings.carLyricsStyle != CarLyricsStyle.OFF) {
                SettingsSwitchRow(
                    title = eco.carLyricsKeepTitle,
                    subtitle = eco.carLyricsKeepTitleDescription,
                    checked = settings.carLyricsKeepTitle,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { keep -> onUpdateSettings { it.copy(carLyricsKeepTitle = keep) } },
                )
            }

            val longLinesApply = !(settings.carLyricsKeepTitle &&
                settings.carLyricsStyle != CarLyricsStyle.TEXT && settings.carLyricsStyle != CarLyricsStyle.OFF)
            addRow(dividerStart = ROW_INSET) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (longLinesApply) 1f else 0.45f)
                        .padding(horizontal = ROW_INSET, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = eco.carLyricsLinesTitle,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = primaryText,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CarLyricsLines.entries.forEach { mode ->
                            val label = if (mode == CarLyricsLines.ONE_LINE) {
                                eco.carLyricsOneLine
                            } else {
                                eco.carLyricsWrapTwo
                            }
                            CarOptionPill(
                                label = label,
                                selected = settings.carLyricsLines == mode,
                                enabled = longLinesApply,
                                primaryText = primaryText,
                                secondaryText = secondaryText,
                                accentTint = accentTint,
                                onClick = { onUpdateSettings { it.copy(carLyricsLines = mode) } },
                            )
                        }
                    }
                }
            }

            if (settings.lyricsTranslationEnabled) {
                SettingsSwitchRow(
                    title = eco.carLyricsTranslationTitle,
                    subtitle = eco.carLyricsTranslationDescription,
                    checked = settings.carLyricsTranslationEnabled,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onCheckedChange = { enabled ->
                        onUpdateSettings { it.copy(carLyricsTranslationEnabled = enabled) }
                    },
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 3. Browse Layout & Color-Coded Folders
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.carFoldersTitle,
        footer = eco.carSettingsSubtitle,
        secondaryText = secondaryText,
    ) {
        SettingsSwitchRow(
            title = eco.carGridTitle,
            subtitle = eco.carGridDescription,
            checked = settings.carGridEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { enabled -> onUpdateSettings { it.copy(carGridEnabled = enabled) } },
        )
        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 12.dp),
            ) {
                Text(
                    text = eco.carFoldersTitle,
                    color = primaryText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = eco.carFoldersDescription,
                    color = secondaryText,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SonataAutoBrowser.ALL_ROOT_FOLDER_IDS.forEach { folderId ->
                        val label = folderLabelFor(folderId, eco)
                        val iconName = folderIconFor(folderId)
                        val dotColor = Color(SonataAutoArtworkProvider.tileColorFor(iconName))
                        val selected = folderId in activeFolders
                        CarOptionPill(
                            label = if (selected) "${activeFolders.indexOf(folderId) + 1}. $label" else label,
                            selected = selected,
                            enabled = if (selected) {
                                activeFolders.size > 1
                            } else {
                                activeFolders.size < SonataAutoBrowser.MAX_ROOT_TABS
                            },
                            dotColor = dotColor,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accentTint = accentTint,
                            onClick = {
                                val next = if (selected) {
                                    activeFolders - folderId
                                } else {
                                    (activeFolders + folderId).distinct()
                                }
                                if (next.isNotEmpty()) {
                                    val csv = if (next == SonataAutoBrowser.CAR_ROOT_FOLDERS) {
                                        ""
                                    } else {
                                        next.joinToString(",") { it.removePrefix("sonata:") }
                                    }
                                    onUpdateSettings { it.copy(carFoldersCsv = csv) }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 4. Car Controls
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.carButtonsTitle,
        secondaryText = secondaryText,
    ) {
        addRow(dividerStart = ROW_INSET) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 12.dp),
            ) {
                Text(
                    text = eco.carButtonsTitle,
                    color = primaryText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = eco.carButtonsDescription,
                    color = secondaryText,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CarSessionButton.entries.forEach { button ->
                        val label = buttonLabelFor(button, eco)
                        val selected = button in activeButtons
                        CarOptionPill(
                            label = if (selected) "${activeButtons.indexOf(button) + 1}. $label" else label,
                            enabled = if (selected) {
                                activeButtons.size > 1
                            } else {
                                activeButtons.size < CarSessionButton.MAX_VISIBLE
                            },
                            selected = selected,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accentTint = accentTint,
                            onClick = {
                                val next = if (selected) {
                                    activeButtons - button
                                } else {
                                    (activeButtons + button).distinct()
                                }
                                if (next.isNotEmpty()) {
                                    onUpdateSettings { it.copy(carSessionButtonsCsv = CarSessionButton.toCsv(next)) }
                                }
                            },
                        )
                    }
                }
            }
        }
        SettingsSwitchRow(
            title = eco.carHoldSeekTitle,
            subtitle = eco.carHoldSeekDescription,
            checked = settings.carHoldSeekEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { enabled -> onUpdateSettings { it.copy(carHoldSeekEnabled = enabled) } },
        )
        if (settings.carHoldSeekEnabled) {
            addRow(dividerStart = ROW_INSET) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ROW_INSET, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(5, 10, 15, 30).forEach { seconds ->
                        CarOptionPill(
                            label = eco.carHoldSeekSecondsLabel(seconds),
                            selected = settings.carHoldSeekSeconds == seconds,
                            primaryText = primaryText,
                            secondaryText = secondaryText,
                            accentTint = accentTint,
                            onClick = { onUpdateSettings { it.copy(carHoldSeekSeconds = seconds) } },
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 5. Bluetooth Car
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = eco.carBluetoothGroupTitle,
        secondaryText = secondaryText,
    ) {
        SettingsSwitchRow(
            title = eco.carScreenOnTitle,
            subtitle = eco.carScreenOnDescription,
            checked = settings.carScreenOnEnabled,
            primaryText = primaryText,
            secondaryText = secondaryText,
            onCheckedChange = { enabled -> onUpdateSettings { it.copy(carScreenOnEnabled = enabled) } },
        )
        if (settings.carScreenOnEnabled) {
            val markStatus = when {
                markFailedNotBluetooth -> eco.carMarkDeviceNotBluetooth
                settings.carDeviceKey.isNotBlank() -> eco.carMarkDeviceMarked(settings.carDeviceName)
                else -> eco.carMarkDeviceNone
            }
            SettingsRow(
                icon = SonataIcons.Wifi,
                title = eco.carMarkDeviceTitle,
                subtitle = markStatus,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onClick = {
                    val bt = currentBluetoothCarOutput(context)
                    if (bt == null) {
                        markFailedNotBluetooth = true
                    } else {
                        markFailedNotBluetooth = false
                        onUpdateSettings { it.copy(carDeviceKey = bt.first, carDeviceName = bt.second) }
                    }
                },
            )
            if (settings.carDeviceKey.isNotBlank()) {
                SettingsRow(
                    icon = SonataIcons.Close,
                    title = eco.carForgetDeviceTitle,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    onClick = {
                        markFailedNotBluetooth = false
                        onUpdateSettings { it.copy(carDeviceKey = "", carDeviceName = "") }
                    },
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // 6. Reset Android Auto Defaults
    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        secondaryText = secondaryText,
    ) {
        SettingsActionRow(
            title = eco.carResetDefaultsTitle,
            subtitle = eco.carResetDefaultsSubtitle,
            titleColor = tokens.destructive,
            secondaryText = secondaryText,
            onClick = {
                markFailedNotBluetooth = false
                val defaults = SonataSettingsState()
                onUpdateSettings {
                    it.copy(
                        carLyricsEnabled = defaults.carLyricsEnabled,
                        carLyricsOnPhoneEnabled = defaults.carLyricsOnPhoneEnabled,
                        carLyricsStyle = defaults.carLyricsStyle,
                        carLyricsKeepTitle = defaults.carLyricsKeepTitle,
                        carLyricsLines = defaults.carLyricsLines,
                        carLyricsTranslationEnabled = defaults.carLyricsTranslationEnabled,
                        carGridEnabled = defaults.carGridEnabled,
                        carFoldersCsv = defaults.carFoldersCsv,
                        carSessionButtonsCsv = defaults.carSessionButtonsCsv,
                        carHoldSeekEnabled = defaults.carHoldSeekEnabled,
                        carHoldSeekSeconds = defaults.carHoldSeekSeconds,
                        carScreenOnEnabled = defaults.carScreenOnEnabled,
                        carDeviceKey = defaults.carDeviceKey,
                        carDeviceName = defaults.carDeviceName,
                    )
                }
            },
        )
    }
}

@Composable
private fun CarStatusPill(
    connected: Boolean,
    text: String,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
) {
    val dotColor = if (connected) StatusConnectedGreen else accentTint.copy(alpha = 0.85f)
    val bgColor = if (connected) {
        StatusConnectedGreen.copy(alpha = 0.14f)
    } else {
        secondaryText.copy(alpha = 0.12f)
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bgColor)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            color = if (connected) primaryText else secondaryText,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CarHeadUnitPreview(
    folders: List<String>,
    buttons: List<CarSessionButton>,
    eco: EcosystemStrings,
    artworkUrl: String?,
    cardBitmap: ImageBitmap?,
    title: String,
    subtitle: String,
    progress: Float,
    isPlaying: Boolean,
    accentTint: Color,
) {
    val frameShape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(frameShape)
            .background(HeadUnitSurface)
            .border(1.dp, HeadUnitBorder, frameShape)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Mini top navigation bar showing chosen folder tabs
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            folders.take(SonataAutoBrowser.MAX_ROOT_TABS).forEachIndexed { index, folderId ->
                val dotColor = Color(SonataAutoArtworkProvider.tileColorFor(folderIconFor(folderId)))
                val activeTab = index == 0
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            if (activeTab) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.05f),
                        )
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = folderLabelFor(folderId, eco),
                        color = if (activeTab) Color.White else Color.White.copy(alpha = 0.65f),
                        fontSize = 9.5.sp,
                        fontWeight = if (activeTab) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Main player row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CarArtworkThumbnail(
                artworkUrl = artworkUrl,
                cardBitmap = cardBitmap,
                modifier = Modifier
                    .size(96.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    color = Color.White.copy(alpha = 0.70f),
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                // Thin progress bar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 2.dp)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.16f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0.05f, 1f))
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(accentTint),
                    )
                }

                // Transport controls + selected session button badges
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = SonataIcons.SkipPrevious,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(18.dp),
                    )
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color.White),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (isPlaying) SonataIcons.Pause else SonataIcons.Play,
                            contentDescription = null,
                            tint = HeadUnitSurface,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Icon(
                        imageVector = SonataIcons.SkipNext,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(18.dp),
                    )

                    Spacer(Modifier.weight(1f))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        buttons.take(CarSessionButton.MAX_VISIBLE).forEach { btn ->
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.10f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = buttonIconFor(btn),
                                    contentDescription = buttonLabelFor(btn, eco),
                                    tint = Color.White.copy(alpha = 0.82f),
                                    modifier = Modifier.size(11.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CarArtworkThumbnail(
    artworkUrl: String?,
    cardBitmap: ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    val req = rememberArtworkRequest(artworkUrl, 240, 240)
    Box(
        modifier = modifier.background(
            Brush.linearGradient(
                colors = listOf(Color(0xFF2D1B54), Color(0xFF131521)),
            ),
        ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            cardBitmap != null -> Image(
                bitmap = cardBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            req != null -> AsyncImage(
                model = req,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            else -> Icon(
                imageVector = SonataIcons.MusicNote,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.55f),
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun CarLyricsStyleCard(
    title: String,
    description: String,
    style: CarLyricsStyle,
    artworkUrl: String?,
    previewBitmap: ImageBitmap?,
    selected: Boolean,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val borderColor = if (selected) accentTint else secondaryText.copy(alpha = 0.22f)
    val bgColor = if (selected) accentTint.copy(alpha = 0.10f) else Color.Transparent
    Column(
        modifier = modifier
            .clip(shape)
            .background(bgColor)
            .border(if (selected) 1.5.dp else 1.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CarArtworkThumbnail(
            artworkUrl = artworkUrl,
            cardBitmap = if (style == CarLyricsStyle.LINES || style == CarLyricsStyle.KARAOKE) previewBitmap else null,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(10.dp)),
        )
        Text(
            text = title,
            color = primaryText,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = description,
            color = secondaryText,
            fontSize = 9.5.sp,
            lineHeight = 12.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CarOptionPill(
    label: String,
    selected: Boolean,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    dotColor: Color? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = if (selected) accentTint.copy(alpha = 0.18f) else Color.Transparent
    val border = if (selected) accentTint else secondaryText.copy(alpha = 0.28f)
    val fg = if (selected) primaryText else secondaryText
    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (enabled || selected) dotColor else dotColor.copy(alpha = 0.45f)),
            )
        }
        Text(
            text = label,
            color = if (enabled || selected) fg else fg.copy(alpha = 0.5f),
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun folderLabelFor(folderId: String, eco: EcosystemStrings): String = when (folderId) {
    SonataAutoBrowser.HOME_ID -> eco.autoHome
    SonataAutoBrowser.MADE_FOR_YOU_ID -> eco.autoMadeForYou
    SonataAutoBrowser.RECENT_ID -> eco.autoRecents
    SonataAutoBrowser.LIKED_ID -> eco.autoLikedMusic
    SonataAutoBrowser.PLAYLISTS_ID -> eco.autoPlaylists
    SonataAutoBrowser.DOWNLOADS_ID -> eco.autoDownloads
    SonataAutoBrowser.LOCAL_ID -> eco.autoLocalMusic
    else -> eco.autoLibrary
}

private fun folderIconFor(folderId: String): String = when (folderId) {
    SonataAutoBrowser.HOME_ID -> SonataAutoBrowser.ICON_HOME
    SonataAutoBrowser.MADE_FOR_YOU_ID -> SonataAutoBrowser.ICON_FORYOU
    SonataAutoBrowser.RECENT_ID -> SonataAutoBrowser.ICON_RECENT
    SonataAutoBrowser.LIKED_ID -> SonataAutoBrowser.ICON_LIKED
    SonataAutoBrowser.PLAYLISTS_ID -> SonataAutoBrowser.ICON_PLAYLIST
    SonataAutoBrowser.DOWNLOADS_ID -> SonataAutoBrowser.ICON_DOWNLOADS
    SonataAutoBrowser.LOCAL_ID -> SonataAutoBrowser.ICON_LOCAL
    else -> SonataAutoBrowser.ICON_LIBRARY
}

private fun buttonLabelFor(button: CarSessionButton, eco: EcosystemStrings): String = when (button) {
    CarSessionButton.LIKE -> eco.autoLikeAction
    CarSessionButton.SHUFFLE -> eco.autoShuffleAction
    CarSessionButton.REPEAT -> eco.autoRepeatAction
    CarSessionButton.CAR_LYRICS -> eco.autoShowLyricsAction
    CarSessionButton.RADIO -> eco.autoStartRadioAction
    CarSessionButton.DISLIKE -> eco.autoDislikeAction
    CarSessionButton.BACK_10 -> eco.autoBack10Action
    CarSessionButton.AHEAD_30 -> eco.autoAhead30Action
}

private fun buttonIconFor(button: CarSessionButton): ImageVector = when (button) {
    CarSessionButton.LIKE -> SonataIcons.Heart
    CarSessionButton.SHUFFLE -> SonataIcons.Shuffle
    CarSessionButton.REPEAT -> SonataIcons.Repeat
    CarSessionButton.CAR_LYRICS -> SonataIcons.LyricsQuote
    CarSessionButton.RADIO -> SonataIcons.Infinity
    CarSessionButton.DISLIKE -> SonataIcons.ThumbDown
    CarSessionButton.BACK_10 -> SonataIcons.History
    CarSessionButton.AHEAD_30 -> SonataIcons.FastForward
}

private fun samplePreviewLines(eco: EcosystemStrings): List<AndroidLyricLine> {
    val currentText = eco.carPreviewSampleCurrent
    val words = currentText.split(' ').filter { it.isNotEmpty() }
    val wordDuration = if (words.isNotEmpty()) 4.0 / words.size else 0.0
    val timedWords = words.mapIndexed { index, word ->
        val start = 4.0 + index * wordDuration
        AndroidLyricWord(
            startSecs = start,
            endSecs = start + wordDuration,
            text = word,
        )
    }
    return listOf(
        AndroidLyricLine(
            timeSecs = 0.0,
            text = eco.carPreviewSamplePrev,
            words = emptyList(),
            isCounterVoice = false,
        ),
        AndroidLyricLine(
            timeSecs = 4.0,
            text = currentText,
            words = timedWords,
            isCounterVoice = false,
        ),
        AndroidLyricLine(
            timeSecs = 8.0,
            text = eco.carPreviewSampleNext,
            words = emptyList(),
            isCounterVoice = false,
        ),
    )
}
