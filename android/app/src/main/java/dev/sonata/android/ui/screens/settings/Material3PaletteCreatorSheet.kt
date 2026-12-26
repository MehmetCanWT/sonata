/*
 * Material 3 Custom Theme Color & Palette Creator for Sonata Android.
 *
 * Lets users pick curated Material 3 Expressive color presets, customize Primary / Secondary /
 * Tertiary colors via interactive HSL sliders or HEX input, pick a tonal harmony style
 * (Tonal, Vibrant, Expressive, Neutral, Monochrome), preview the live generated Material 3
 * ColorScheme, and save/manage multiple named custom palettes.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.CustomMaterialPalette
import dev.sonata.android.data.MaterialPaletteStyle
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.resolveEffectiveLanguageCode
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.theme.Material3PresetPalettes
import dev.sonata.android.ui.theme.generateMaterial3ColorScheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Immutable
private data class M3PaletteStrings(
    val sectionTitle: String,
    val sectionSubtitle: String,
    val presetsLabel: String,
    val myPalettesLabel: String,
    val createPaletteButton: String,
    val creatorTitle: String,
    val paletteNameLabel: String,
    val paletteNamePlaceholder: String,
    val livePreviewLabel: String,
    val previewTrackTitle: String,
    val previewTrackArtist: String,
    val previewPlayButton: String,
    val previewChip: String,
    val rolePrimary: String,
    val roleSecondary: String,
    val roleTertiary: String,
    val autoHarmonyLabel: String,
    val hueLabel: String,
    val saturationLabel: String,
    val lightnessLabel: String,
    val hexLabel: String,
    val styleLabel: String,
    val styleTonal: String,
    val styleVibrant: String,
    val styleExpressive: String,
    val styleNeutral: String,
    val styleMonochrome: String,
    val saveAndApply: String,
    val cancel: String,
    val deletePaletteDesc: String,
)

private fun resolveM3PaletteStrings(appLanguage: AppLanguage): M3PaletteStrings =
    when (resolveEffectiveLanguageCode(appLanguage, Locale.getDefault())) {
        "tr" -> M3PaletteStrings(
            sectionTitle = "Material 3 Renk Paleti",
            sectionSubtitle = "Hazır bir tema rengi seç veya kendi özel paletini oluştur",
            presetsLabel = "Hazır Renkler",
            myPalettesLabel = "Özel Paletlerin",
            createPaletteButton = "Renk Paleti Oluştur",
            creatorTitle = "Özel Renk Paleti Oluştur",
            paletteNameLabel = "Palet Adı",
            paletteNamePlaceholder = "Örn. Gece Moru",
            livePreviewLabel = "CANLI ÖNİZLEME",
            previewTrackTitle = "Gece Yarısı Yankısı",
            previewTrackArtist = "Sonata Stüdyo",
            previewPlayButton = "Çal",
            previewChip = "Miks",
            rolePrimary = "Ana Renk",
            roleSecondary = "İkincil",
            roleTertiary = "Vurgu",
            autoHarmonyLabel = "Ana renkten otomatik üret",
            hueLabel = "Renk Tonu",
            saturationLabel = "Doygunluk",
            lightnessLabel = "Parlaklık",
            hexLabel = "HEX Kodu",
            styleLabel = "Palet Tarzı",
            styleTonal = "Dengeli",
            styleVibrant = "Canlı",
            styleExpressive = "İfadeli",
            styleNeutral = "Doğal",
            styleMonochrome = "Tek Renk",
            saveAndApply = "Kaydet ve Uygula",
            cancel = "Vazgeç",
            deletePaletteDesc = "Paleti sil",
        )
        "ru" -> M3PaletteStrings(
            sectionTitle = "Цветовая палитра Material 3",
            sectionSubtitle = "Выберите готовый цвет или создайте собственную палитру",
            presetsLabel = "Готовые цвета",
            myPalettesLabel = "Ваши палитры",
            createPaletteButton = "Создать палитру",
            creatorTitle = "Новая цветовая палитра",
            paletteNameLabel = "Название палитры",
            paletteNamePlaceholder = "Напр. Ночной неон",
            livePreviewLabel = "ПРЕДПРОСМОТР",
            previewTrackTitle = "Полуночное эхо",
            previewTrackArtist = "Sonata Studio",
            previewPlayButton = "Играть",
            previewChip = "Микс",
            rolePrimary = "Основной",
            roleSecondary = "Вторичный",
            roleTertiary = "Акцент",
            autoHarmonyLabel = "Подбирать автоматически",
            hueLabel = "Оттенок",
            saturationLabel = "Насыщенность",
            lightnessLabel = "Яркость",
            hexLabel = "HEX-код",
            styleLabel = "Стиль палитры",
            styleTonal = "Тональный",
            styleVibrant = "Яркий",
            styleExpressive = "Выразительный",
            styleNeutral = "Нейтральный",
            styleMonochrome = "Монохром",
            saveAndApply = "Сохранить и применить",
            cancel = "Отмена",
            deletePaletteDesc = "Удалить палитру",
        )
        else -> M3PaletteStrings(
            sectionTitle = "Material 3 Color Palette",
            sectionSubtitle = "Pick a curated theme color or craft your own custom palette",
            presetsLabel = "Presets",
            myPalettesLabel = "Your Palettes",
            createPaletteButton = "Create Color Palette",
            creatorTitle = "Create Custom Palette",
            paletteNameLabel = "Palette Name",
            paletteNamePlaceholder = "e.g. Midnight Velvet",
            livePreviewLabel = "LIVE PREVIEW",
            previewTrackTitle = "Midnight Reverie",
            previewTrackArtist = "Sonata Studio",
            previewPlayButton = "Play",
            previewChip = "Mix",
            rolePrimary = "Primary",
            roleSecondary = "Secondary",
            roleTertiary = "Tertiary",
            autoHarmonyLabel = "Auto-harmonize from primary",
            hueLabel = "Hue",
            saturationLabel = "Saturation",
            lightnessLabel = "Lightness",
            hexLabel = "HEX Code",
            styleLabel = "Palette Style",
            styleTonal = "Tonal",
            styleVibrant = "Vibrant",
            styleExpressive = "Expressive",
            styleNeutral = "Neutral",
            styleMonochrome = "Mono",
            saveAndApply = "Save & Apply",
            cancel = "Cancel",
            deletePaletteDesc = "Delete palette",
        )
    }

@Composable
internal fun Material3PaletteSettingsSection(
    settings: SonataSettingsState,
    darkPreview: Boolean,
    primaryText: Color,
    secondaryText: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
) {
    val pStrings = remember(settings.appLanguage) { resolveM3PaletteStrings(settings.appLanguage) }
    val scheme = MaterialTheme.colorScheme
    var showCreator by remember { mutableStateOf(false) }

    val applyPalette: (CustomMaterialPalette) -> Unit = { palette ->
        onUpdateSettings {
            it.copy(
                materialDynamicColor = false,
                materialCustomSeedArgb = palette.seedArgb,
                materialCustomSecondaryArgb = palette.secondaryArgb,
                materialCustomTertiaryArgb = palette.tertiaryArgb,
                materialPaletteStyle = palette.style,
                materialActivePaletteId = palette.id,
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ROW_INSET, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = pStrings.sectionTitle,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = primaryText,
            )
            Text(
                text = pStrings.sectionSubtitle,
                style = MaterialTheme.typography.bodySmall,
                color = secondaryText,
            )
        }

        // Curated Preset Swatches
        Text(
            text = pStrings.presetsLabel,
            style = MaterialTheme.typography.labelMedium,
            color = secondaryText,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Material3PresetPalettes.forEach { preset ->
                val isSelected = !settings.materialDynamicColor &&
                    (settings.materialActivePaletteId == preset.id ||
                        (settings.materialActivePaletteId.isEmpty() && settings.materialCustomSeedArgb == preset.seedArgb))
                val previewScheme = remember(preset, darkPreview) {
                    generateMaterial3ColorScheme(
                        seedArgb = preset.seedArgb,
                        darkTheme = darkPreview,
                        secondaryArgb = preset.secondaryArgb,
                        tertiaryArgb = preset.tertiaryArgb,
                        style = preset.style,
                    )
                }
                PaletteSwatchCircle(
                    primary = previewScheme.primary,
                    secondary = previewScheme.secondaryContainer,
                    tertiary = previewScheme.tertiary,
                    selected = isSelected,
                    borderAccent = scheme.primary,
                    onClick = { applyPalette(preset) },
                )
            }
        }

        // User's Saved Custom Palettes
        if (settings.materialSavedPalettes.isNotEmpty()) {
            Text(
                text = pStrings.myPalettesLabel,
                style = MaterialTheme.typography.labelMedium,
                color = secondaryText,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                settings.materialSavedPalettes.forEach { saved ->
                    val isSelected = !settings.materialDynamicColor && settings.materialActivePaletteId == saved.id
                    val previewScheme = remember(saved, darkPreview) {
                        generateMaterial3ColorScheme(
                            seedArgb = saved.seedArgb,
                            darkTheme = darkPreview,
                            secondaryArgb = saved.secondaryArgb,
                            tertiaryArgb = saved.tertiaryArgb,
                            style = saved.style,
                        )
                    }
                    SavedPaletteChip(
                        palette = saved,
                        primary = previewScheme.primary,
                        secondary = previewScheme.secondary,
                        tertiary = previewScheme.tertiary,
                        selected = isSelected,
                        primaryText = primaryText,
                        deleteDesc = pStrings.deletePaletteDesc,
                        onSelect = { applyPalette(saved) },
                        onDelete = {
                            onUpdateSettings { state ->
                                val nextList = state.materialSavedPalettes.filterNot { it.id == saved.id }
                                val clearingActive = state.materialActivePaletteId == saved.id
                                state.copy(
                                    materialSavedPalettes = nextList,
                                    materialActivePaletteId = if (clearingActive) "" else state.materialActivePaletteId,
                                )
                            }
                        },
                    )
                }
            }
        }

        // Create Custom Palette CTA
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.primaryContainer.copy(alpha = 0.65f))
                .border(0.75.dp, scheme.primary.copy(alpha = 0.38f), RoundedCornerShape(14.dp))
                .clickable { showCreator = true }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = SonataIcons.Sparkles,
                contentDescription = null,
                tint = scheme.onPrimaryContainer,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = pStrings.createPaletteButton,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = scheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (showCreator) {
        val initialSeed = settings.materialCustomSeedArgb.takeIf { it != 0L } ?: 0xFF6750A4L
        Material3PaletteCreatorDialog(
            strings = pStrings,
            darkPreview = darkPreview,
            initialSeedArgb = initialSeed,
            initialSecondaryArgb = settings.materialCustomSecondaryArgb,
            initialTertiaryArgb = settings.materialCustomTertiaryArgb,
            initialStyle = settings.materialPaletteStyle,
            onDismiss = { showCreator = false },
            onSaveAndApply = { created ->
                onUpdateSettings { state ->
                    val updatedList = (listOf(created) + state.materialSavedPalettes.filterNot { it.id == created.id }).take(24)
                    state.copy(
                        materialDynamicColor = false,
                        materialCustomSeedArgb = created.seedArgb,
                        materialCustomSecondaryArgb = created.secondaryArgb,
                        materialCustomTertiaryArgb = created.tertiaryArgb,
                        materialPaletteStyle = created.style,
                        materialSavedPalettes = updatedList,
                        materialActivePaletteId = created.id,
                    )
                }
                showCreator = false
            },
        )
    }
}

@Composable
private fun PaletteSwatchCircle(
    primary: Color,
    secondary: Color,
    tertiary: Color,
    selected: Boolean,
    borderAccent: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(46.dp)
            .clip(CircleShape)
            .border(
                width = if (selected) 2.5.dp else 1.dp,
                color = if (selected) borderAccent else Color.Gray.copy(alpha = 0.28f),
                shape = CircleShape,
            )
            .padding(3.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(primary),
            )
            Row(modifier = Modifier.fillMaxWidth().weight(1f)) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight().background(secondary))
                Box(modifier = Modifier.weight(1f).fillMaxHeight().background(tertiary))
            }
        }
        if (selected) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = SonataIcons.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

@Composable
private fun SavedPaletteChip(
    palette: CustomMaterialPalette,
    primary: Color,
    secondary: Color,
    tertiary: Color,
    selected: Boolean,
    primaryText: Color,
    deleteDesc: String,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) scheme.secondaryContainer else scheme.surfaceContainerHigh)
            .border(
                width = if (selected) 1.5.dp else 0.75.dp,
                color = if (selected) scheme.primary else scheme.outlineVariant.copy(alpha = 0.5f),
                shape = shape,
            )
            .clickable(onClick = onSelect)
            .padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(primary))
            Box(Modifier.size(10.dp).clip(CircleShape).background(secondary))
            Box(Modifier.size(10.dp).clip(CircleShape).background(tertiary))
        }
        Text(
            text = palette.name,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) scheme.onSecondaryContainer else primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .clickable(onClick = onDelete),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = SonataIcons.Close,
                contentDescription = deleteDesc,
                tint = (if (selected) scheme.onSecondaryContainer else primaryText).copy(alpha = 0.65f),
                modifier = Modifier.size(13.dp),
            )
        }
    }
}

@Composable
private fun Material3PaletteCreatorDialog(
    strings: M3PaletteStrings,
    darkPreview: Boolean,
    initialSeedArgb: Long,
    initialSecondaryArgb: Long,
    initialTertiaryArgb: Long,
    initialStyle: MaterialPaletteStyle,
    onDismiss: () -> Unit,
    onSaveAndApply: (CustomMaterialPalette) -> Unit,
) {
    var paletteName by remember { mutableStateOf("") }
    var activeRole by remember { mutableIntStateOf(0) } // 0 = Primary, 1 = Secondary, 2 = Tertiary
    var primaryArgb by remember { mutableLongStateOf(initialSeedArgb) }
    var secondaryAuto by remember { mutableStateOf(initialSecondaryArgb == 0L) }
    var secondaryArgb by remember { mutableLongStateOf(if (initialSecondaryArgb != 0L) initialSecondaryArgb else 0xFF625B71L) }
    var tertiaryAuto by remember { mutableStateOf(initialTertiaryArgb == 0L) }
    var tertiaryArgb by remember { mutableLongStateOf(if (initialTertiaryArgb != 0L) initialTertiaryArgb else 0xFF7D5260L) }
    var style by remember { mutableStateOf(initialStyle) }

    val currentRoleArgb = when (activeRole) {
        1 -> secondaryArgb
        2 -> tertiaryArgb
        else -> primaryArgb
    }
    val initialHsl = remember(activeRole) { argbLongToHsl(currentRoleArgb) }
    var hue by remember(activeRole) { mutableFloatStateOf(initialHsl[0]) }
    var sat by remember(activeRole) { mutableFloatStateOf(initialHsl[1]) }
    var lit by remember(activeRole) { mutableFloatStateOf(initialHsl[2].coerceIn(0.18f, 0.82f)) }
    var hexDraft by remember(activeRole) { mutableStateOf(formatHexRgb(currentRoleArgb)) }

    val commitRoleColor: (Float, Float, Float) -> Unit = { h, s, l ->
        hue = h
        sat = s
        lit = l
        val nextArgb = hslToArgbLong(h, s, l)
        hexDraft = formatHexRgb(nextArgb)
        when (activeRole) {
            1 -> {
                secondaryAuto = false
                secondaryArgb = nextArgb
            }
            2 -> {
                tertiaryAuto = false
                tertiaryArgb = nextArgb
            }
            else -> primaryArgb = nextArgb
        }
    }

    val previewScheme = remember(primaryArgb, secondaryAuto, secondaryArgb, tertiaryAuto, tertiaryArgb, style, darkPreview) {
        generateMaterial3ColorScheme(
            seedArgb = primaryArgb,
            darkTheme = darkPreview,
            secondaryArgb = if (secondaryAuto) 0L else secondaryArgb,
            tertiaryArgb = if (tertiaryAuto) 0L else tertiaryArgb,
            style = style,
        )
    }

    val quickSwatches = remember {
        listOf(
            0xFF6750A4L, 0xFFE53935L, 0xFFD81B60L, 0xFFFF6D00L, 0xFFF9A825L,
            0xFF2E7D32L, 0xFF00897BL, 0xFF00ACC1L, 0xFF1E88E5L, 0xFF3949ABL,
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 8.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .heightIn(max = 720.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = strings.creatorTitle,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.Close,
                            contentDescription = strings.cancel,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                // Live Material 3 Preview Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(previewScheme.background)
                        .border(1.dp, previewScheme.outlineVariant.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = strings.livePreviewLabel,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.1.sp,
                            ),
                            color = previewScheme.primary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Box(Modifier.size(14.dp).clip(CircleShape).background(previewScheme.primary))
                            Box(Modifier.size(14.dp).clip(CircleShape).background(previewScheme.secondary))
                            Box(Modifier.size(14.dp).clip(CircleShape).background(previewScheme.tertiary))
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(previewScheme.surfaceContainer)
                            .padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(previewScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = SonataIcons.MusicNote,
                                contentDescription = null,
                                tint = previewScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.previewTrackTitle,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = previewScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = strings.previewTrackArtist,
                                style = MaterialTheme.typography.bodySmall,
                                color = previewScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(previewScheme.primary)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = strings.previewPlayButton,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = previewScheme.onPrimary,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(previewScheme.tertiaryContainer)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = strings.previewChip,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = previewScheme.onTertiaryContainer,
                            )
                        }
                    }
                }

                // Palette Name Input
                OutlinedTextField(
                    value = paletteName,
                    onValueChange = { paletteName = it.take(36) },
                    label = { Text(strings.paletteNameLabel) },
                    placeholder = { Text(strings.paletteNamePlaceholder) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Role Tabs: Primary / Secondary / Tertiary
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val roles = listOf(
                        Triple(0, strings.rolePrimary, previewScheme.primary),
                        Triple(1, strings.roleSecondary, previewScheme.secondary),
                        Triple(2, strings.roleTertiary, previewScheme.tertiary),
                    )
                    roles.forEach { (idx, label, swatch) ->
                        val active = activeRole == idx
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (active) MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainer,
                                )
                                .border(
                                    width = if (active) 1.25.dp else 0.75.dp,
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(12.dp),
                                )
                                .clickable { activeRole = idx }
                                .padding(horizontal = 8.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(swatch))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (activeRole == 1 || activeRole == 2) {
                    val isAuto = if (activeRole == 1) secondaryAuto else tertiaryAuto
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = strings.autoHarmonyLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = isAuto,
                            onCheckedChange = { checked ->
                                if (activeRole == 1) secondaryAuto = checked else tertiaryAuto = checked
                            },
                        )
                    }
                }

                val editingEnabled = activeRole == 0 || (activeRole == 1 && !secondaryAuto) || (activeRole == 2 && !tertiaryAuto)
                if (editingEnabled) {
                    // Quick Harmony Swatches
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        quickSwatches.forEach { argb ->
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(Color(argb.toInt()))
                                    .border(
                                        width = if (currentRoleArgb == argb) 2.dp else 0.75.dp,
                                        color = if (currentRoleArgb == argb) Color.White else Color.Black.copy(alpha = 0.2f),
                                        shape = CircleShape,
                                    )
                                    .clickable {
                                        val hsl = argbLongToHsl(argb)
                                        commitRoleColor(hsl[0], hsl[1], hsl[2].coerceIn(0.18f, 0.82f))
                                    },
                            )
                        }
                    }

                    // Hue Rainbow Bar + Slider
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(strings.hueLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${hue.roundToInt()}°", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.horizontalGradient(
                                        listOf(
                                            Color(0xFFFF3B30),
                                            Color(0xFFFFCC00),
                                            Color(0xFF34C759),
                                            Color(0xFF00C7BE),
                                            Color(0xFF007AFF),
                                            Color(0xFFAF52DE),
                                            Color(0xFFFF2D55),
                                            Color(0xFFFF3B30),
                                        ),
                                    ),
                                ),
                        )
                        Slider(
                            value = hue,
                            onValueChange = { commitRoleColor(it, sat, lit) },
                            valueRange = 0f..360f,
                            colors = SliderDefaults.colors(
                                thumbColor = Color(hslToArgbLong(hue, sat, lit).toInt()),
                                activeTrackColor = Color(hslToArgbLong(hue, sat, lit).toInt()),
                            ),
                        )
                    }

                    // Saturation Slider
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(strings.saturationLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${(sat * 100f).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                        Slider(
                            value = sat,
                            onValueChange = { commitRoleColor(hue, it, lit) },
                            valueRange = 0f..1f,
                        )
                    }

                    // Lightness Slider
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(strings.lightnessLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text("${(lit * 100f).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
                        }
                        Slider(
                            value = lit,
                            onValueChange = { commitRoleColor(hue, sat, it) },
                            valueRange = 0.18f..0.82f,
                        )
                    }

                    // HEX Input
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(currentRoleArgb.toInt()))
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp)),
                        )
                        OutlinedTextField(
                            value = hexDraft,
                            onValueChange = { raw ->
                                val clean = raw.uppercase(Locale.ROOT).filter { it == '#' || it in '0'..'9' || it in 'A'..'F' }.take(7)
                                hexDraft = clean
                                parseHexRgbOrNull(clean)?.let { parsed ->
                                    val hsl = argbLongToHsl(parsed)
                                    hue = hsl[0]
                                    sat = hsl[1]
                                    lit = hsl[2].coerceIn(0.18f, 0.82f)
                                    when (activeRole) {
                                        1 -> secondaryArgb = parsed
                                        2 -> tertiaryArgb = parsed
                                        else -> primaryArgb = parsed
                                    }
                                }
                            },
                            label = { Text(strings.hexLabel) },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                // Palette Harmony Style selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = strings.styleLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        val styles = listOf(
                            MaterialPaletteStyle.TONAL_SPOT to strings.styleTonal,
                            MaterialPaletteStyle.VIBRANT to strings.styleVibrant,
                            MaterialPaletteStyle.EXPRESSIVE to strings.styleExpressive,
                            MaterialPaletteStyle.NEUTRAL to strings.styleNeutral,
                            MaterialPaletteStyle.MONOCHROME to strings.styleMonochrome,
                        )
                        styles.forEach { (st, label) ->
                            val selected = style == st
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(
                                        if (selected) previewScheme.primary
                                        else MaterialTheme.colorScheme.surfaceContainer,
                                    )
                                    .border(
                                        width = 0.75.dp,
                                        color = if (selected) previewScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                        shape = CircleShape,
                                    )
                                    .clickable { style = st }
                                    .padding(horizontal = 13.dp, vertical = 7.dp),
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (selected) previewScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                // Footer Actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(strings.cancel)
                    }
                    Button(
                        onClick = {
                            val cleanName = paletteName.trim().ifBlank { formatHexRgb(primaryArgb) }
                            val id = "custom_${System.currentTimeMillis()}"
                            onSaveAndApply(
                                CustomMaterialPalette(
                                    id = id,
                                    name = cleanName,
                                    seedArgb = primaryArgb,
                                    secondaryArgb = if (secondaryAuto) 0L else secondaryArgb,
                                    tertiaryArgb = if (tertiaryAuto) 0L else tertiaryArgb,
                                    style = style,
                                ),
                            )
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = previewScheme.primary,
                            contentColor = previewScheme.onPrimary,
                        ),
                        shape = CircleShape,
                        modifier = Modifier.weight(1.6f),
                    ) {
                        Text(
                            text = strings.saveAndApply,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

private fun argbLongToHsl(argb: Long): FloatArray {
    val c = argb.toInt()
    val r = ((c ushr 16) and 0xFF) / 255f
    val g = ((c ushr 8) and 0xFF) / 255f
    val b = (c and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val delta = max - min
    val l = (max + min) / 2f
    val s = if (delta == 0f) 0f else delta / (1f - abs(2f * l - 1f))
    val h = when {
        delta == 0f -> 0f
        max == r -> ((g - b) / delta) % 6f
        max == g -> ((b - r) / delta) + 2f
        else -> ((r - g) / delta) + 4f
    } * 60f
    return floatArrayOf(if (h < 0f) h + 360f else h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

private fun hslToArgbLong(h: Float, s: Float, l: Float): Long {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val lit = l.coerceIn(0f, 1f)
    val c = (1f - abs(2f * lit - 1f)) * sat
    val x = c * (1f - abs((hue / 60f) % 2f - 1f))
    val m = lit - c / 2f
    val (r1, g1, b1) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    val r = ((r1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val g = ((g1 + m) * 255f).roundToInt().coerceIn(0, 255)
    val b = ((b1 + m) * 255f).roundToInt().coerceIn(0, 255)
    return (0xFFL shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
}

private fun formatHexRgb(argb: Long): String {
    val rgb = argb.toInt() and 0xFFFFFF
    return String.format(Locale.US, "#%06X", rgb)
}

private fun parseHexRgbOrNull(input: String): Long? {
    val hex = input.removePrefix("#")
    if (hex.length != 6) return null
    val parsed = hex.toLongOrNull(16) ?: return null
    return 0xFF000000L or parsed
}
