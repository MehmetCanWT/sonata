/*
 * Custom Lyrics Font Picker Bottom Sheet for Sonata Android.
 *
 * Supports built-in fonts (System Default, Sonata Sans), curated downloadable Google Fonts
 * fetched directly via HTTPS (zero Play Services dependency), arbitrary Google Font search
 * & download, local `.ttf`/`.otf` document import persisted in `filesDir/fonts/`, deletion,
 * and live lyric sample preview cards.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.player

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.data.CuratedGoogleFont
import dev.sonata.android.data.InstalledLyricFont
import dev.sonata.android.data.LyricFontCategory
import dev.sonata.android.data.LyricFontRepository
import dev.sonata.android.data.rememberInstalledFont
import dev.sonata.android.data.rememberLyricFontRepository
import dev.sonata.android.data.LyricFontSource
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.LunariaThemeTokens
import dev.sonata.android.ui.theme.SonataAppFontFamily
import kotlinx.coroutines.launch

private enum class FontFilterCategory {
    ALL,
    SANS,
    SERIF,
    MONO,
    CUSTOM,
}

/**
 * Modal bottom sheet allowing the user to preview, download, import, select, or delete
 * custom lyrics fonts.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricFontPickerSheet(
    selectedFontId: String,
    previewLines: List<String> = emptyList(),
    onSelectFont: (fontId: String) -> Unit,
    onDismiss: () -> Unit,
    onStatusMessage: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val fpStrings = strings.fontPicker
    val repo = rememberLyricFontRepository() ?: return
    val installedFonts by repo.installedFonts.collectAsState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategory by rememberSaveable { mutableStateOf(FontFilterCategory.ALL) }
    var activeDownloadKey by remember { mutableStateOf<String?>(null) }
    var importingLocal by remember { mutableStateOf(false) }

    val cleanPreviewLine1 = remember(previewLines, fpStrings) {
        previewLines.getOrNull(0)?.takeIf { it.isNotBlank() } ?: fpStrings.sampleLyricLine1
    }
    val cleanPreviewLine2 = remember(previewLines, fpStrings) {
        previewLines.getOrNull(1)?.takeIf { it.isNotBlank() } ?: fpStrings.sampleLyricLine2
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        importingLocal = true
        scope.launch {
            val result = repo.importLocalFont(context, uri)
            importingLocal = false
            result.onSuccess { imported ->
                onSelectFont(imported.id)
                onStatusMessage(fpStrings.fontImportedToast(imported.displayName))
            }.onFailure {
                onStatusMessage(fpStrings.importFontFailed)
            }
        }
    }

    fun triggerGoogleFontDownload(
        familyName: String,
        fontIdOverride: String? = null,
        categoryHint: LyricFontCategory = LyricFontCategory.SANS,
        actionKey: String = fontIdOverride ?: familyName.lowercase(),
    ) {
        if (activeDownloadKey != null) return
        activeDownloadKey = actionKey
        scope.launch {
            val result = repo.downloadGoogleFont(
                familyName = familyName,
                fontIdOverride = fontIdOverride,
                categoryHint = categoryHint,
            )
            activeDownloadKey = null
            result.onSuccess { font ->
                onSelectFont(font.id)
                onStatusMessage(fpStrings.fontDownloadedToast(font.displayName))
            }.onFailure {
                onStatusMessage(fpStrings.downloadFontFailed)
            }
        }
    }

    val installedById = remember(installedFonts) {
        installedFonts.associateBy { it.id }
    }

    val queryTrimmed = searchQuery.trim()
    val showBuiltIns = selectedCategory == FontFilterCategory.ALL || selectedCategory == FontFilterCategory.SANS
    val showSystemBuiltin = showBuiltIns && (
        queryTrimmed.isEmpty() ||
            fpStrings.systemDefaultTitle.contains(queryTrimmed, ignoreCase = true) ||
            "system".contains(queryTrimmed, ignoreCase = true)
        )
    val showSonataSansBuiltin = showBuiltIns && (
        queryTrimmed.isEmpty() ||
            fpStrings.sonataSansTitle.contains(queryTrimmed, ignoreCase = true) ||
            "plus jakarta sans".contains(queryTrimmed, ignoreCase = true)
        )

    val filteredInstalled = remember(installedFonts, queryTrimmed, selectedCategory) {
        installedFonts.filter { font ->
            val matchesQuery = queryTrimmed.isEmpty() ||
                font.displayName.contains(queryTrimmed, ignoreCase = true)
            val matchesCategory = when (selectedCategory) {
                FontFilterCategory.ALL -> true
                FontFilterCategory.SANS -> font.category == LyricFontCategory.SANS || font.category == LyricFontCategory.DISPLAY
                FontFilterCategory.SERIF -> font.category == LyricFontCategory.SERIF
                FontFilterCategory.MONO -> font.category == LyricFontCategory.MONO
                FontFilterCategory.CUSTOM -> font.source == LyricFontSource.LOCAL_IMPORT || font.category == LyricFontCategory.CUSTOM
            }
            matchesQuery && matchesCategory
        }
    }

    val filteredCurated = remember(installedById, queryTrimmed, selectedCategory) {
        if (selectedCategory == FontFilterCategory.CUSTOM) {
            emptyList()
        } else {
            LyricFontRepository.CURATED_GOOGLE_FONTS.filter { curated ->
                if (curated.id in installedById) return@filter false
                val matchesQuery = queryTrimmed.isEmpty() ||
                    curated.familyName.contains(queryTrimmed, ignoreCase = true) ||
                    curated.styleHint.contains(queryTrimmed, ignoreCase = true)
                val matchesCategory = when (selectedCategory) {
                    FontFilterCategory.ALL -> true
                    FontFilterCategory.SANS -> curated.category == LyricFontCategory.SANS || curated.category == LyricFontCategory.DISPLAY
                    FontFilterCategory.SERIF -> curated.category == LyricFontCategory.SERIF
                    FontFilterCategory.MONO -> curated.category == LyricFontCategory.MONO
                    FontFilterCategory.CUSTOM -> false
                }
                matchesQuery && matchesCategory
            }
        }
    }

    val hasExactInstalledOrCuratedMatch = remember(installedFonts, queryTrimmed) {
        if (queryTrimmed.length < 2) {
            true
        } else {
            installedFonts.any { it.displayName.equals(queryTrimmed, ignoreCase = true) } ||
                LyricFontRepository.CURATED_GOOGLE_FONTS.any {
                    it.familyName.equals(queryTrimmed, ignoreCase = true)
                }
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sheetBg = tokens.eclipseSurface

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        contentColor = tokens.onSurfacePrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .background(sheetBg)
                .navigationBarsPadding(),
        ) {
            // Drag handle
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(tokens.onSurfaceSecondary.copy(alpha = 0.35f)),
                )
            }

            // Header + Import local .ttf/.otf action
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = fpStrings.title,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 21.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = tokens.onSurfacePrimary,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = fpStrings.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.onSurfaceSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                val importShape = RoundedCornerShape(percent = 50)
                Row(
                    modifier = Modifier
                        .clip(importShape)
                        .background(tokens.eclipseCard)
                        .border(1.dp, tokens.cardStroke, importShape)
                        .clickable(enabled = !importingLocal) {
                            openDocumentLauncher.launch(
                                arrayOf(
                                    "font/*",
                                    "font/ttf",
                                    "font/otf",
                                    "application/x-font-ttf",
                                    "application/x-font-opentype",
                                    "application/font-sfnt",
                                    "application/octet-stream",
                                    "*/*",
                                ),
                            )
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (importingLocal) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = tokens.onSurfacePrimary,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = tokens.onSurfacePrimary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(
                        text = fpStrings.importFontButton,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.onSurfacePrimary,
                        maxLines = 1,
                    )
                }
            }

            // Search bar
            val searchShape = RoundedCornerShape(percent = 50)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .height(46.dp)
                    .clip(searchShape)
                    .background(tokens.eclipseCard.copy(alpha = 0.85f))
                    .border(1.dp, tokens.cardStroke, searchShape)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(10.dp))
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = fpStrings.searchPlaceholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.onSurfaceSecondary.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = tokens.onSurfacePrimary,
                        ),
                        cursorBrush = SolidColor(tokens.onSurfacePrimary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(
                            onSearch = {
                                focusManager.clearFocus()
                                if (queryTrimmed.length >= 2 && !hasExactInstalledOrCuratedMatch) {
                                    triggerGoogleFontDownload(
                                        familyName = queryTrimmed,
                                        actionKey = "query:$queryTrimmed",
                                    )
                                }
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = strings.clear,
                        tint = tokens.onSurfaceSecondary,
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .clickable { searchQuery = "" },
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            // Category filter pills
            val categories = listOf(
                FontFilterCategory.ALL to fpStrings.categoryAll,
                FontFilterCategory.SANS to fpStrings.categorySans,
                FontFilterCategory.SERIF to fpStrings.categorySerif,
                FontFilterCategory.MONO to fpStrings.categoryMono,
                FontFilterCategory.CUSTOM to fpStrings.categoryCustom,
            )
            LazyRow(
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(categories, key = { it.first.name }) { (cat, label) ->
                    val isSelected = selectedCategory == cat
                    val chipShape = RoundedCornerShape(percent = 50)
                    val chipBg = if (isSelected) {
                        tokens.onSurfacePrimary
                    } else {
                        tokens.eclipseCard.copy(alpha = 0.72f)
                    }
                    val chipFg = if (isSelected) {
                        tokens.eclipseBase
                    } else {
                        tokens.onSurfacePrimary
                    }
                    Box(
                        modifier = Modifier
                            .clip(chipShape)
                            .background(chipBg)
                            .border(
                                width = 1.dp,
                                color = if (isSelected) Color.Transparent else tokens.cardStroke,
                                shape = chipShape,
                            )
                            .clickable { selectedCategory = cat }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = chipFg,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            // Font list + Live Google Fonts query action
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (queryTrimmed.length >= 2 && !hasExactInstalledOrCuratedMatch) {
                    item(key = "online_query_action") {
                        val actionKey = "query:$queryTrimmed"
                        val isDownloading = activeDownloadKey == actionKey
                        OnlineGoogleFontActionCard(
                            label = if (isDownloading) {
                                fpStrings.downloading
                            } else {
                                fpStrings.searchOnlineAction(queryTrimmed)
                            },
                            isLoading = isDownloading,
                            enabled = activeDownloadKey == null,
                            tokens = tokens,
                            onClick = {
                                focusManager.clearFocus()
                                triggerGoogleFontDownload(
                                    familyName = queryTrimmed,
                                    actionKey = actionKey,
                                )
                            },
                        )
                    }
                }

                if (showSystemBuiltin) {
                    item(key = "builtin_${LyricFontRepository.FONT_ID_SYSTEM}") {
                        LyricFontPreviewCard(
                            title = fpStrings.systemDefaultTitle,
                            subtitle = fpStrings.systemDefaultSubtitle,
                            badge = null,
                            previewLine1 = cleanPreviewLine1,
                            previewLine2 = cleanPreviewLine2,
                            fontFamily = FontFamily.Default,
                            isSelected = selectedFontId == LyricFontRepository.FONT_ID_SYSTEM || selectedFontId.isBlank(),
                            isDownloading = false,
                            isDownloaded = true,
                            canDelete = false,
                            tokens = tokens,
                            selectedLabel = fpStrings.selected,
                            deleteContentDescription = fpStrings.deleteFont,
                            onClick = { onSelectFont(LyricFontRepository.FONT_ID_SYSTEM) },
                            onDelete = {},
                        )
                    }
                }

                if (showSonataSansBuiltin) {
                    item(key = "builtin_${LyricFontRepository.FONT_ID_SONATA_SANS}") {
                        LyricFontPreviewCard(
                            title = fpStrings.sonataSansTitle,
                            subtitle = fpStrings.sonataSansSubtitle,
                            badge = null,
                            previewLine1 = cleanPreviewLine1,
                            previewLine2 = cleanPreviewLine2,
                            fontFamily = SonataAppFontFamily,
                            isSelected = selectedFontId == LyricFontRepository.FONT_ID_SONATA_SANS,
                            isDownloading = false,
                            isDownloaded = true,
                            canDelete = false,
                            tokens = tokens,
                            selectedLabel = fpStrings.selected,
                            deleteContentDescription = fpStrings.deleteFont,
                            onClick = { onSelectFont(LyricFontRepository.FONT_ID_SONATA_SANS) },
                            onDelete = {},
                        )
                    }
                }

                if (filteredInstalled.isNotEmpty()) {
                    item(key = "hdr_installed") {
                        FontSectionLabel(text = fpStrings.sectionInstalled, tokens = tokens)
                    }
                    items(filteredInstalled, key = { "installed_${it.id}" }) { installed ->
                        val resolvedFamily = rememberInstalledFont(repo, installed).family
                        val sourceBadge = when (installed.source) {
                            LyricFontSource.LOCAL_IMPORT -> fpStrings.imported
                            LyricFontSource.GOOGLE_FONTS -> fpStrings.downloaded
                        }
                        val categoryLabel = when (installed.category) {
                            LyricFontCategory.SANS -> fpStrings.categorySans
                            LyricFontCategory.SERIF -> fpStrings.categorySerif
                            LyricFontCategory.MONO -> fpStrings.categoryMono
                            LyricFontCategory.DISPLAY -> fpStrings.categoryDisplay
                            LyricFontCategory.CUSTOM -> fpStrings.categoryCustom
                        }
                        LyricFontPreviewCard(
                            title = installed.displayName,
                            subtitle = categoryLabel,
                            badge = sourceBadge,
                            previewLine1 = cleanPreviewLine1,
                            previewLine2 = cleanPreviewLine2,
                            fontFamily = resolvedFamily,
                            isSelected = selectedFontId == installed.id,
                            isDownloading = false,
                            isDownloaded = true,
                            canDelete = true,
                            tokens = tokens,
                            selectedLabel = fpStrings.selected,
                            deleteContentDescription = fpStrings.deleteFont,
                            onClick = { onSelectFont(installed.id) },
                            onDelete = {
                                scope.launch {
                                    val deleted = repo.deleteFont(installed.id)
                                    if (deleted && selectedFontId == installed.id) {
                                        onSelectFont(LyricFontRepository.FONT_ID_SYSTEM)
                                    }
                                }
                            },
                        )
                    }
                }

                if (filteredCurated.isNotEmpty()) {
                    item(key = "hdr_curated") {
                        FontSectionLabel(text = fpStrings.sectionCurated, tokens = tokens)
                    }
                    items(filteredCurated, key = { "curated_${it.id}" }) { curated ->
                        val isDownloading = activeDownloadKey == curated.id
                        val fallbackFamily = remember(curated.category) {
                            curatedFallbackFontFamily(curated.category)
                        }
                        LyricFontPreviewCard(
                            title = curated.familyName,
                            subtitle = fpStrings.styleHintFor(curated.id, curated.styleHint),
                            badge = if (isDownloading) fpStrings.downloading else null,
                            previewLine1 = cleanPreviewLine1,
                            previewLine2 = cleanPreviewLine2,
                            fontFamily = fallbackFamily,
                            isSelected = false,
                            isDownloading = isDownloading,
                            isDownloaded = false,
                            canDelete = false,
                            tokens = tokens,
                            selectedLabel = fpStrings.selected,
                            deleteContentDescription = fpStrings.deleteFont,
                            onClick = {
                                triggerGoogleFontDownload(
                                    familyName = curated.familyName,
                                    fontIdOverride = curated.id,
                                    categoryHint = curated.category,
                                    actionKey = curated.id,
                                )
                            },
                            onDelete = {},
                        )
                    }
                }

                val totalVisible = (if (showSystemBuiltin) 1 else 0) +
                    (if (showSonataSansBuiltin) 1 else 0) +
                    filteredInstalled.size +
                    filteredCurated.size
                if (totalVisible == 0 && queryTrimmed.length < 2) {
                    item(key = "empty_fonts") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = fpStrings.noMatchingFonts,
                                style = MaterialTheme.typography.bodyMedium,
                                color = tokens.onSurfaceSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FontSectionLabel(
    text: String,
    tokens: LunariaThemeTokens,
) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.8.sp,
        ),
        color = tokens.onSurfaceSecondary,
        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp, start = 4.dp),
    )
}

@Composable
private fun OnlineGoogleFontActionCard(
    label: String,
    isLoading: Boolean,
    enabled: Boolean,
    tokens: LunariaThemeTokens,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(tokens.petalLavender.copy(alpha = if (tokens.isDark) 0.14f else 0.10f))
            .border(1.dp, tokens.petalLavender.copy(alpha = 0.45f), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = tokens.petalLavender,
            )
        } else {
            Icon(
                imageVector = SonataIcons.Download,
                contentDescription = null,
                tint = tokens.petalLavender,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = tokens.onSurfacePrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LyricFontPreviewCard(
    title: String,
    subtitle: String,
    badge: String?,
    previewLine1: String,
    previewLine2: String,
    fontFamily: FontFamily,
    isSelected: Boolean,
    isDownloading: Boolean,
    isDownloaded: Boolean,
    canDelete: Boolean,
    tokens: LunariaThemeTokens,
    selectedLabel: String,
    deleteContentDescription: String,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val accentBorder = if (isSelected) {
        tokens.onSurfacePrimary.copy(alpha = 0.72f)
    } else {
        tokens.cardStroke
    }
    val cardBg = if (isSelected) {
        tokens.eclipseCard
    } else {
        tokens.eclipseCard.copy(alpha = if (tokens.isDark) 0.65f else 0.85f)
    }

    val cardModifier = Modifier
        .fillMaxWidth()
        .then(
            if (isSelected) {
                Modifier.shadow(
                    elevation = 10.dp,
                    shape = shape,
                    ambientColor = tokens.moonGlow.copy(alpha = 0.18f),
                    spotColor = tokens.moonGlow.copy(alpha = 0.18f),
                )
            } else {
                Modifier
            },
        )
        .clip(shape)
        .background(cardBg)
        .border(width = if (isSelected) 1.5.dp else 1.dp, color = accentBorder, shape = shape)
        .clickable(enabled = !isDownloading, onClick = onClick)
        .padding(14.dp)

    Column(modifier = cardModifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                        ),
                        color = tokens.onSurfacePrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isSelected) {
                        StatusPill(
                            text = selectedLabel,
                            bg = tokens.onSurfacePrimary,
                            fg = tokens.eclipseBase,
                        )
                    } else if (!badge.isNullOrBlank()) {
                        StatusPill(
                            text = badge,
                            bg = tokens.onSurfaceSecondary.copy(alpha = 0.16f),
                            fg = tokens.onSurfaceSecondary,
                        )
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (canDelete) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onDelete),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Delete,
                            contentDescription = deleteContentDescription,
                            tint = tokens.onSurfaceSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                when {
                    isDownloading -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = tokens.onSurfacePrimary,
                        )
                    }
                    isSelected -> {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .background(tokens.onSurfacePrimary),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = tokens.eclipseBase,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    !isDownloaded -> {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(tokens.onSurfaceSecondary.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = SonataIcons.Download,
                                contentDescription = null,
                                tint = tokens.onSurfacePrimary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        // Live lyric lines preview box
        val previewBoxShape = RoundedCornerShape(12.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(previewBoxShape)
                .background(
                    if (tokens.isDark) {
                        Color.White.copy(alpha = 0.045f)
                    } else {
                        Color.Black.copy(alpha = 0.035f)
                    },
                )
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = previewLine1,
                fontFamily = fontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 16.sp,
                lineHeight = 22.sp,
                color = tokens.onSurfacePrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            AnimatedVisibility(visible = previewLine2.isNotBlank()) {
                Text(
                    text = previewLine2,
                    fontFamily = fontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    color = tokens.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    bg: Color,
    fg: Color,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = fg,
            maxLines = 1,
        )
    }
}

private fun curatedFallbackFontFamily(category: LyricFontCategory): FontFamily = when (category) {
    LyricFontCategory.SANS, LyricFontCategory.DISPLAY, LyricFontCategory.CUSTOM -> FontFamily.SansSerif
    LyricFontCategory.SERIF -> FontFamily.Serif
    LyricFontCategory.MONO -> FontFamily.Monospace
}
