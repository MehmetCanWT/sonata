@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.player

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.toEqualizerState
import dev.sonata.android.playback.EqBandConfig
import dev.sonata.android.playback.EqDefaults
import dev.sonata.android.playback.EqFilterType
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.SonataDspAudioProcessor
import dev.sonata.android.playback.clampEqGainDb
import dev.sonata.android.playback.computeAutoHeadroomTrimDb
import dev.sonata.android.playback.computeCompositeResponseDb
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.screens.settings.eqPresetLabel
import dev.sonata.android.ui.theme.LocalLunariaColors
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

private const val STUDIO_TAB_GRAPHIC = 0
private const val STUDIO_TAB_PARAMETRIC = 1
private const val STUDIO_TAB_TONE_STAGE = 2

private val CURVE_SAMPLE_FREQUENCIES = FloatArray(72) { idx ->
    val minLog = log10(20f)
    val maxLog = log10(20_000f)
    10f.pow(minLog + ((maxLog - minLog) * idx) / 71f)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EqualizerStudioSheet(
    settings: SonataSettingsState,
    isPlaying: Boolean,
    onUpdateEqualizer: ((EqualizerState) -> EqualizerState) -> Unit,
    onApplyPreset: (String) -> Unit,
    onImportAutoEq: (String) -> Boolean,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onResetEqualizer: () -> Unit,
    onSetSpectrumActive: (Boolean) -> Unit,
    onReadSpectrum: (FloatArray) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val strings = LocalSonataStrings.current
    val themeTokens = LocalLunariaColors.current
    var verticalControlDragging by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { !verticalControlDragging },
    )
    val sheetDragBlocker = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset =
                if (verticalControlDragging) available else Offset.Zero

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset =
                if (verticalControlDragging) available else Offset.Zero

            override suspend fun onPreFling(available: Velocity): Velocity =
                if (verticalControlDragging) available else Velocity.Zero

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                if (verticalControlDragging) available else Velocity.Zero
        }
    }

    val eqState = remember(
        settings.eqEnabled,
        settings.eqPreset,
        settings.eqBandsDb,
        settings.eqStateJson,
    ) {
        settings.toEqualizerState()
    }

    var selectedTab by rememberSaveable { mutableIntStateOf(STUDIO_TAB_GRAPHIC) }
    var selectedBandIndex by rememberSaveable { mutableIntStateOf(0) }
    var abBypass by rememberSaveable { mutableStateOf(false) }
    var showSaveDialog by rememberSaveable { mutableStateOf(false) }
    var draftPresetName by rememberSaveable { mutableStateOf("") }
    var importNotice by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val scrollState = rememberScrollState()

    val spectrumValues = remember { FloatArray(SonataDspAudioProcessor.SPECTRUM_BAR_COUNT) }
    var spectrumFrameTick by remember { mutableIntStateOf(0) }

    val latestEqState by rememberUpdatedState(eqState)

    // Manage live FFT spectrum tap & clean A/B bypass restoration on sheet exit.
    DisposableEffect(Unit) {
        onSetSpectrumActive(true)
        onDispose {
            onSetSpectrumActive(false)
            AudioPipelineCoordinator.shared.applyEqualizer(latestEqState)
        }
    }

    LaunchedEffect(abBypass, eqState) {
        if (abBypass) {
            AudioPipelineCoordinator.shared.applyEqualizer(eqState.copy(enabled = false))
        } else {
            AudioPipelineCoordinator.shared.applyEqualizer(eqState)
        }
    }

    LaunchedEffect(isPlaying) {
        if (!isPlaying) {
            spectrumValues.fill(0f)
            spectrumFrameTick++
            return@LaunchedEffect
        }
        while (true) {
            onReadSpectrum(spectrumValues)
            spectrumFrameTick++
            delay(33L)
        }
    }

    val autoEqLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        val ok = text != null && onImportAutoEq(text)
        importNotice = ok to if (ok) strings.eqImportAutoEqSuccess else strings.eqImportAutoEqError
    }

    val sheetSurface = remember(themeTokens) {
        if (themeTokens.isDark) {
            lerp(themeTokens.eclipseSurface, themeTokens.eclipseCard, 0.45f).copy(alpha = 0.96f)
        } else {
            lerp(themeTokens.eclipseSurface, Color.White, 0.35f).copy(alpha = 0.97f)
        }
    }
    val cardBg = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.075f else 0.05f)
    val cardBorder = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.12f else 0.09f)
    val accent = themeTokens.petalLavender
    val checkedSwitchThumbColor = if (accent.luminance() > 0.7f) themeTokens.eclipseBase else Color.White
    val primaryText = themeTokens.onSurfacePrimary
    val secondaryText = themeTokens.onSurfaceSecondary

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetSurface,
        contentColor = primaryText,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .nestedScroll(sheetDragBlocker)
                .verticalScroll(scrollState, enabled = !verticalControlDragging)
                .padding(horizontal = 18.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header Row: Title, A/B Bypass pill, Power Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.16f))
                        .border(0.75.dp, accent.copy(alpha = 0.4f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.eqStudioTitle,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = primaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            abBypass -> strings.eqBypassed
                            eqState.enabled -> eqPresetLabel(eqState.activePresetName, strings)
                            else -> strings.off
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (abBypass) accent else secondaryText,
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (abBypass) accent.copy(alpha = 0.22f) else cardBg)
                        .border(
                            0.75.dp,
                            if (abBypass) accent else cardBorder,
                            RoundedCornerShape(999.dp),
                        )
                        .clickable(enabled = eqState.enabled) { abBypass = !abBypass }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = strings.eqBypassAb,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = if (abBypass) accent else primaryText,
                    )
                }
                Switch(
                    checked = eqState.enabled,
                    onCheckedChange = { enabled ->
                        abBypass = false
                        onUpdateEqualizer { it.copy(enabled = enabled) }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = checkedSwitchThumbColor,
                        checkedTrackColor = accent,
                    ),
                )
            }

            // Interactive Frequency Curve + Live FFT Spectrum Analyzer
            InteractiveEqSpectrumCanvas(
                eqState = eqState,
                effectiveEnabled = eqState.enabled && !abBypass,
                selectedBandIndex = selectedBandIndex,
                allowHorizontalFreqDrag = selectedTab == STUDIO_TAB_PARAMETRIC,
                spectrumBars = spectrumValues,
                spectrumFrameTick = spectrumFrameTick,
                accent = accent,
                cardBg = cardBg,
                cardBorder = cardBorder,
                primaryText = primaryText,
                secondaryText = secondaryText,
                onSelectBand = { selectedBandIndex = it },
                onVerticalDragActiveChange = { verticalControlDragging = it },
                onDragBand = { idx, nextFreq, nextGain ->
                    onUpdateEqualizer { current ->
                        val updatedBands = current.bands.mapIndexed { i, band ->
                            if (i == idx) {
                                band.copy(
                                    freqHz = nextFreq ?: band.freqHz,
                                    gainDb = nextGain,
                                    enabled = true,
                                )
                            } else {
                                band
                            }
                        }
                        current.copy(bands = updatedBands, activePresetName = "Custom", enabled = true)
                    }
                },
            )

            // Frequency axis labels aligned visually under Canvas
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k").forEach { lbl ->
                    Text(
                        text = lbl,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = secondaryText,
                    )
                }
            }

            // Action strip: AutoEQ Import, Save Preset, Reset
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StudioActionPill(
                    label = strings.eqImportAutoEq,
                    cardBg = cardBg,
                    cardBorder = cardBorder,
                    primaryText = primaryText,
                    modifier = Modifier.weight(1f),
                    onClick = { autoEqLauncher.launch(arrayOf("text/plain", "*/*")) },
                )
                StudioActionPill(
                    label = strings.eqSavePreset,
                    cardBg = cardBg,
                    cardBorder = cardBorder,
                    primaryText = primaryText,
                    onClick = {
                        val existingCustom = settings.customEqPresets.firstOrNull {
                            it.name.equals(eqState.activePresetName, ignoreCase = true)
                        }
                        draftPresetName = existingCustom?.name ?: ""
                        showSaveDialog = true
                    },
                )
                StudioActionPill(
                    label = strings.eqReset,
                    cardBg = cardBg,
                    cardBorder = cardBorder,
                    primaryText = primaryText,
                    onClick = {
                        abBypass = false
                        onResetEqualizer()
                    },
                )
            }

            importNotice?.let { (success, message) ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (success) accent else LocalLunariaColors.current.destructive,
                )
            }

            // Horizontal Presets Carousel (12 built-ins + Custom user presets)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EqDefaults.BUILTIN_EQ_PRESETS.forEach { (presetName, _) ->
                    val selected = eqState.activePresetName.equals(presetName, ignoreCase = true)
                    StudioFilterChip(
                        label = eqPresetLabel(presetName, strings),
                        selected = selected,
                        accent = accent,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        secondaryText = secondaryText,
                        onClick = {
                            abBypass = false
                            onApplyPreset(presetName)
                        },
                    )
                }
                settings.customEqPresets.forEach { custom ->
                    val selected = eqState.activePresetName.equals(custom.name, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (selected) accent.copy(alpha = 0.2f) else cardBg)
                            .border(
                                0.75.dp,
                                if (selected) accent else cardBorder,
                                RoundedCornerShape(999.dp),
                            )
                            .clickable {
                                abBypass = false
                                onApplyPreset(custom.name)
                            }
                            .padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = custom.name,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            color = if (selected) accent else primaryText,
                        )
                        Icon(
                            imageVector = SonataIcons.Close,
                            contentDescription = strings.eqDeletePreset,
                            tint = secondaryText,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable {
                                    onUpdateSettings { current ->
                                        SonataPreferences.deleteCustomEqPreset(current, custom.name)
                                    }
                                },
                        )
                    }
                }
            }

            // Mode Tabs: Graphic | Parametric | Tone & Stage
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(cardBg)
                    .border(0.6.dp, cardBorder, RoundedCornerShape(14.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(
                    STUDIO_TAB_GRAPHIC to strings.eqTabGraphic,
                    STUDIO_TAB_PARAMETRIC to strings.eqTabParametric,
                    STUDIO_TAB_TONE_STAGE to strings.eqTabToneStage,
                ).forEach { (tabId, label) ->
                    val active = selectedTab == tabId
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (active) accent.copy(alpha = 0.22f) else Color.Transparent)
                            .clickable { selectedTab = tabId }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = if (active) accent else secondaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            when (selectedTab) {
                STUDIO_TAB_GRAPHIC -> {
                    GraphicTabContent(
                        eqState = eqState,
                        accent = accent,
                        checkedSwitchThumbColor = checkedSwitchThumbColor,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        strings = strings,
                        onVerticalDragActiveChange = { verticalControlDragging = it },
                        onUpdateEqualizer = { transform ->
                            abBypass = false
                            onUpdateEqualizer(transform)
                        },
                    )
                }
                STUDIO_TAB_PARAMETRIC -> {
                    ParametricTabContent(
                        eqState = eqState,
                        selectedBandIndex = selectedBandIndex.coerceIn(0, EqDefaults.BAND_COUNT - 1),
                        accent = accent,
                        checkedSwitchThumbColor = checkedSwitchThumbColor,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        strings = strings,
                        onSelectBand = { selectedBandIndex = it },
                        onUpdateEqualizer = { transform ->
                            abBypass = false
                            onUpdateEqualizer(transform)
                        },
                    )
                }
                STUDIO_TAB_TONE_STAGE -> {
                    ToneAndStageTabContent(
                        eqState = eqState,
                        settings = settings,
                        accent = accent,
                        checkedSwitchThumbColor = checkedSwitchThumbColor,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        primaryText = primaryText,
                        secondaryText = secondaryText,
                        strings = strings,
                        onUpdateEqualizer = { transform ->
                            abBypass = false
                            onUpdateEqualizer(transform)
                        },
                        onUpdateSettings = onUpdateSettings,
                    )
                }
            }
        }
    }

    if (showSaveDialog) {
        val sanitizedDraft = SonataPreferences.sanitizeCustomEqPresetName(draftPresetName)
        val trimmedDraft = draftPresetName.trim()
        val isReservedName = EqDefaults.RESERVED_PRESET_NAMES.any { it.equals(trimmedDraft, ignoreCase = true) }
        val validationError = when {
            trimmedDraft.length > SonataPreferences.MAX_CUSTOM_EQ_PRESET_NAME_LENGTH ->
                strings.eqPresetNameTooLongError
            isReservedName -> strings.eqPresetNameReservedError
            else -> null
        }
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            containerColor = sheetSurface,
            titleContentColor = primaryText,
            textContentColor = secondaryText,
            title = { Text(strings.eqSavePresetTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(cardBg)
                            .border(1.dp, cardBorder, RoundedCornerShape(10.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (draftPresetName.isEmpty()) {
                            Text(
                                text = strings.eqPresetNamePlaceholder,
                                style = MaterialTheme.typography.bodyMedium,
                                color = secondaryText,
                            )
                        }
                        BasicTextField(
                            value = draftPresetName,
                            onValueChange = { draftPresetName = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = primaryText),
                            cursorBrush = SolidColor(primaryText),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        text = validationError ?: strings.eqPresetNameHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (validationError != null) LocalLunariaColors.current.destructive else secondaryText,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = sanitizedDraft != null,
                    onClick = {
                        onUpdateSettings { current ->
                            SonataPreferences.saveCustomEqPreset(current, draftPresetName, eqState.bandsDb())
                                ?: current
                        }
                        showSaveDialog = false
                    },
                ) {
                    Text(
                        text = strings.save,
                        color = if (sanitizedDraft != null) primaryText else secondaryText.copy(alpha = 0.4f),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text(strings.cancel, color = primaryText)
                }
            },
        )
    }
}

@Composable
private fun InteractiveEqSpectrumCanvas(
    eqState: EqualizerState,
    effectiveEnabled: Boolean,
    selectedBandIndex: Int,
    allowHorizontalFreqDrag: Boolean,
    spectrumBars: FloatArray,
    spectrumFrameTick: Int,
    accent: Color,
    cardBg: Color,
    cardBorder: Color,
    primaryText: Color,
    secondaryText: Color,
    onSelectBand: (Int) -> Unit,
    onVerticalDragActiveChange: (Boolean) -> Unit,
    onDragBand: (index: Int, freqHz: Float?, gainDb: Float) -> Unit,
) {
    val curveDb = remember(eqState) {
        computeCompositeResponseDb(
            state = eqState,
            sampleRateHz = 48_000f,
            frequenciesHz = CURVE_SAMPLE_FREQUENCIES,
            includeAutoHeadroom = false,
        )
    }
    var draggedIndex by remember { mutableIntStateOf(-1) }
    val currentEqState by rememberUpdatedState(eqState)
    val currentAllowHorizontal by rememberUpdatedState(allowHorizontalFreqDrag)
    val currentOnSelectBand by rememberUpdatedState(onSelectBand)
    val currentOnDragBand by rememberUpdatedState(onDragBand)
    val currentOnVerticalDragActiveChange by rememberUpdatedState(onVerticalDragActiveChange)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(176.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(cardBg)
            .border(0.75.dp, cardBorder, RoundedCornerShape(18.dp)),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentOnVerticalDragActiveChange(true)
                        try {
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val h = size.height.toFloat().coerceAtLeast(1f)
                            val padX = 24f
                            val padY = 20f
                            val bands = currentEqState.bands
                            var bestIdx = 0
                            var bestDist = Float.MAX_VALUE
                            bands.forEachIndexed { i, b ->
                                val bx = freqToX(b.freqHz, w, padX)
                                val by = dbToY(b.gainDb + currentEqState.preampDb, h, padY)
                                val d = (bx - down.position.x) * (bx - down.position.x) +
                                    (by - down.position.y) * (by - down.position.y)
                                if (d < bestDist) {
                                    bestDist = d
                                    bestIdx = i
                                }
                            }
                            draggedIndex = bestIdx
                            currentOnSelectBand(bestIdx)
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                if (change.positionChanged()) {
                                    change.consume()
                                    val idx = draggedIndex
                                    if (idx in currentEqState.bands.indices) {
                                        val rawGain = yToDb(change.position.y, h, padY) - currentEqState.preampDb
                                        val snappedGain = clampEqGainDb((rawGain * 2f).roundToInt() / 2f)
                                        val nextFreq = if (currentAllowHorizontal) {
                                            xToFreq(change.position.x, w, padX)
                                        } else {
                                            null
                                        }
                                        currentOnDragBand(idx, nextFreq, snappedGain)
                                    }
                                }
                            }
                        } finally {
                            draggedIndex = -1
                            currentOnVerticalDragActiveChange(false)
                        }
                    }
                },
        ) {
            @Suppress("UNUSED_EXPRESSION")
            spectrumFrameTick // Read frame tick so live spectrum redraws smoothly at 30fps without recomposition.

            val padX = 24f
            val padY = 20f
            val plotW = (size.width - padX * 2f).coerceAtLeast(1f)
            val plotH = (size.height - padY * 2f).coerceAtLeast(1f)

            // 1. Live 32-band FFT spectrum bars
            val barCount = spectrumBars.size
            if (barCount > 0) {
                val slotW = plotW / barCount.toFloat()
                val barW = (slotW * 0.64f).coerceAtLeast(2f)
                val barColor = (if (effectiveEnabled) accent else secondaryText).copy(alpha = 0.24f)
                for (i in 0 until barCount) {
                    val level = spectrumBars[i].coerceIn(0f, 1f)
                    if (level > 0.01f) {
                        val barH = level * (size.height - 8f)
                        drawRoundRect(
                            color = barColor,
                            topLeft = Offset(padX + i * slotW + (slotW - barW) * 0.5f, size.height - 4f - barH),
                            size = Size(barW, barH),
                            cornerRadius = CornerRadius(3f, 3f),
                        )
                    }
                }
            }

            // 2. Horizontal dB grid lines (-12, -6, 0, +6, +12)
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
            for (db in intArrayOf(-12, -6, 0, 6, 12)) {
                val y = dbToY(db.toFloat(), size.height, padY)
                drawLine(
                    color = primaryText.copy(alpha = if (db == 0) 0.28f else 0.09f),
                    start = Offset(padX, y),
                    end = Offset(size.width - padX, y),
                    strokeWidth = if (db == 0) 1.5f else 1f,
                    pathEffect = if (db == 0) dashEffect else null,
                )
            }

            // 3. Log-frequency grid lines
            for (freq in EqDefaults.BAND_FREQUENCIES_HZ) {
                val x = freqToX(freq, size.width, padX)
                drawLine(
                    color = primaryText.copy(alpha = 0.07f),
                    start = Offset(x, padY),
                    end = Offset(x, size.height - padY),
                    strokeWidth = 1f,
                )
            }

            // 4. Composite frequency response curve + fill
            val curvePath = Path()
            val fillPath = Path()
            val zeroY = dbToY(0f, size.height, padY)
            CURVE_SAMPLE_FREQUENCIES.forEachIndexed { idx, freq ->
                val x = freqToX(freq, size.width, padX)
                val y = dbToY(curveDb[idx], size.height, padY)
                if (idx == 0) {
                    curvePath.moveTo(x, y)
                    fillPath.moveTo(x, zeroY)
                    fillPath.lineTo(x, y)
                } else {
                    curvePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            val lastX = freqToX(CURVE_SAMPLE_FREQUENCIES.last(), size.width, padX)
            fillPath.lineTo(lastX, zeroY)
            fillPath.close()

            val strokeColor = if (effectiveEnabled) accent else secondaryText.copy(alpha = 0.7f)
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(strokeColor.copy(alpha = 0.26f), Color.Transparent),
                    startY = padY,
                    endY = padY + plotH,
                ),
            )
            drawPath(
                path = curvePath,
                color = strokeColor,
                style = Stroke(width = 3.2f, cap = StrokeCap.Round),
            )

            // 5. Draggable band handles
            eqState.bands.forEachIndexed { idx, band ->
                val cx = freqToX(band.freqHz, size.width, padX)
                val cy = dbToY(band.gainDb + eqState.preampDb, size.height, padY)
                val isSelected = idx == selectedBandIndex || idx == draggedIndex
                val radius = if (isSelected) 9f else 6.5f
                val handleColor = when {
                    !band.enabled -> secondaryText.copy(alpha = 0.45f)
                    isSelected -> primaryText
                    else -> strokeColor
                }
                if (isSelected) {
                    drawCircle(
                        color = accent.copy(alpha = 0.25f),
                        radius = 15f,
                        center = Offset(cx, cy),
                    )
                }
                drawCircle(
                    color = handleColor,
                    radius = radius,
                    center = Offset(cx, cy),
                )
            }
        }
    }
}

@Composable
private fun GraphicTabContent(
    eqState: EqualizerState,
    accent: Color,
    checkedSwitchThumbColor: Color,
    cardBg: Color,
    cardBorder: Color,
    primaryText: Color,
    secondaryText: Color,
    strings: SonataStrings,
    onVerticalDragActiveChange: (Boolean) -> Unit,
    onUpdateEqualizer: ((EqualizerState) -> EqualizerState) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // 10 vertical band faders
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(cardBg)
                .border(0.6.dp, cardBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 8.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            eqState.bands.forEachIndexed { idx, band ->
                val label = EqDefaults.BAND_LABELS.getOrNull(idx)?.replace(" Hz", "")?.replace(" kHz", "k")
                    ?: "${band.freqHz.roundToInt()}"
                VerticalEqFaderColumn(
                    label = label,
                    gainDb = band.gainDb,
                    enabled = eqState.enabled && band.enabled,
                    accent = accent,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    cardBorder = cardBorder,
                    modifier = Modifier.weight(1f),
                    onVerticalDragActiveChange = onVerticalDragActiveChange,
                    onGainChange = { nextDb ->
                        onUpdateEqualizer { current ->
                            val updated = current.bands.mapIndexed { i, b ->
                                if (i == idx) b.copy(gainDb = nextDb, enabled = true) else b
                            }
                            current.copy(bands = updated, activePresetName = "Custom")
                        }
                    },
                )
            }
        }

        // Preamp + Auto-Headroom + Soft Limiter
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(cardBg)
                .border(0.6.dp, cardBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val trimDb = computeAutoHeadroomTrimDb(eqState)
            StudioLabeledSlider(
                title = strings.eqPreamp,
                valueLabel = buildString {
                    append(String.format(Locale.US, "%+.1f dB", eqState.preampDb))
                    if (trimDb < -0.05f) {
                        append("  (${String.format(Locale.US, "%.1f", trimDb)} dB)")
                    }
                },
                value = eqState.preampDb,
                valueRange = EqDefaults.MIN_DB..EqDefaults.MAX_DB,
                accent = accent,
                primaryText = primaryText,
                secondaryText = secondaryText,
                dividerColor = cardBorder,
                onValueChange = { raw ->
                    val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(EqDefaults.MIN_DB, EqDefaults.MAX_DB)
                    onUpdateEqualizer { it.copy(preampDb = snapped) }
                },
            )
            HorizontalDivider(color = cardBorder, thickness = 0.5.dp)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(strings.eqAutoHeadroom, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                Switch(
                    checked = eqState.autoHeadroom,
                    onCheckedChange = { checked -> onUpdateEqualizer { it.copy(autoHeadroom = checked) } },
                    colors = SwitchDefaults.colors(checkedThumbColor = checkedSwitchThumbColor, checkedTrackColor = accent),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(strings.eqSoftLimiter, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                Switch(
                    checked = eqState.softLimiter,
                    onCheckedChange = { checked -> onUpdateEqualizer { it.copy(softLimiter = checked) } },
                    colors = SwitchDefaults.colors(checkedThumbColor = checkedSwitchThumbColor, checkedTrackColor = accent),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ParametricTabContent(
    eqState: EqualizerState,
    selectedBandIndex: Int,
    accent: Color,
    checkedSwitchThumbColor: Color,
    cardBg: Color,
    cardBorder: Color,
    primaryText: Color,
    secondaryText: Color,
    strings: SonataStrings,
    onSelectBand: (Int) -> Unit,
    onUpdateEqualizer: ((EqualizerState) -> EqualizerState) -> Unit,
) {
    val selectedBand = eqState.bands.getOrElse(selectedBandIndex) {
        EqBandConfig(freqHz = EqDefaults.BAND_FREQUENCIES_HZ[0])
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Band selector strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            eqState.bands.forEachIndexed { idx, band ->
                val selected = idx == selectedBandIndex
                val freqStr = if (band.freqHz >= 1000f) {
                    String.format(Locale.US, "%.1fk", band.freqHz / 1000f)
                } else {
                    "${band.freqHz.roundToInt()}"
                }
                StudioFilterChip(
                    label = "B${idx + 1} · $freqStr",
                    selected = selected,
                    accent = accent,
                    cardBg = cardBg,
                    cardBorder = cardBorder,
                    secondaryText = secondaryText,
                    onClick = { onSelectBand(idx) },
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(cardBg)
                .border(0.6.dp, cardBorder, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(strings.eqBandEnabled, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                Switch(
                    checked = selectedBand.enabled,
                    onCheckedChange = { enabled ->
                        onUpdateEqualizer { current ->
                            val updated = current.bands.mapIndexed { i, b ->
                                if (i == selectedBandIndex) b.copy(enabled = enabled) else b
                            }
                            current.copy(bands = updated, activePresetName = "Custom")
                        }
                    },
                    colors = SwitchDefaults.colors(checkedThumbColor = checkedSwitchThumbColor, checkedTrackColor = accent),
                )
            }

            Text(strings.eqFilterType, style = MaterialTheme.typography.labelMedium, color = secondaryText)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(
                    EqFilterType.PEAKING to strings.eqFilterPeaking,
                    EqFilterType.LOW_SHELF to strings.eqFilterLowShelf,
                    EqFilterType.HIGH_SHELF to strings.eqFilterHighShelf,
                    EqFilterType.LOW_PASS to strings.eqFilterLowPass,
                    EqFilterType.HIGH_PASS to strings.eqFilterHighPass,
                ).forEach { (filterType, label) ->
                    StudioFilterChip(
                        label = label,
                        selected = selectedBand.type == filterType,
                        accent = accent,
                        cardBg = cardBg,
                        cardBorder = cardBorder,
                        secondaryText = secondaryText,
                        onClick = {
                            onUpdateEqualizer { current ->
                                val updated = current.bands.mapIndexed { i, b ->
                                    if (i == selectedBandIndex) b.copy(type = filterType, enabled = true) else b
                                }
                                current.copy(bands = updated, activePresetName = "Custom")
                            }
                        },
                    )
                }
            }

            // Logarithmic Frequency slider
            val logPos = ((ln(selectedBand.freqHz.coerceIn(EqDefaults.MIN_FREQ_HZ, EqDefaults.MAX_FREQ_HZ)) -
                ln(EqDefaults.MIN_FREQ_HZ)) / (ln(EqDefaults.MAX_FREQ_HZ) - ln(EqDefaults.MIN_FREQ_HZ))).coerceIn(0f, 1f)
            val formattedFreq = if (selectedBand.freqHz >= 1000f) {
                String.format(Locale.US, "%.2f kHz", selectedBand.freqHz / 1000f)
            } else {
                "${selectedBand.freqHz.roundToInt()} Hz"
            }
            StudioLabeledSlider(
                title = strings.eqFrequency,
                valueLabel = formattedFreq,
                value = logPos,
                valueRange = 0f..1f,
                accent = accent,
                primaryText = primaryText,
                secondaryText = secondaryText,
                dividerColor = cardBorder,
                onValueChange = { pos ->
                    val nextFreq = exp(
                        ln(EqDefaults.MIN_FREQ_HZ) + pos * (ln(EqDefaults.MAX_FREQ_HZ) - ln(EqDefaults.MIN_FREQ_HZ)),
                    ).roundToInt().toFloat().coerceIn(EqDefaults.MIN_FREQ_HZ, EqDefaults.MAX_FREQ_HZ)
                    onUpdateEqualizer { current ->
                        val updated = current.bands.mapIndexed { i, b ->
                            if (i == selectedBandIndex) b.copy(freqHz = nextFreq, enabled = true) else b
                        }
                        current.copy(bands = updated, activePresetName = "Custom")
                    }
                },
            )

            if (selectedBand.type != EqFilterType.LOW_PASS && selectedBand.type != EqFilterType.HIGH_PASS) {
                StudioLabeledSlider(
                    title = strings.eqGain,
                    valueLabel = String.format(Locale.US, "%+.1f dB", selectedBand.gainDb),
                    value = selectedBand.gainDb,
                    valueRange = EqDefaults.MIN_DB..EqDefaults.MAX_DB,
                    accent = accent,
                    primaryText = primaryText,
                    secondaryText = secondaryText,
                    dividerColor = cardBorder,
                    onValueChange = { raw ->
                        val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(EqDefaults.MIN_DB, EqDefaults.MAX_DB)
                        onUpdateEqualizer { current ->
                            val updated = current.bands.mapIndexed { i, b ->
                                if (i == selectedBandIndex) b.copy(gainDb = snapped, enabled = true) else b
                            }
                            current.copy(bands = updated, activePresetName = "Custom")
                        }
                    },
                )
            }

            StudioLabeledSlider(
                title = strings.eqQualityQ,
                valueLabel = String.format(Locale.US, "%.2f", selectedBand.q),
                value = selectedBand.q,
                valueRange = EqDefaults.MIN_Q..EqDefaults.MAX_Q,
                accent = accent,
                primaryText = primaryText,
                secondaryText = secondaryText,
                dividerColor = cardBorder,
                onValueChange = { raw ->
                    val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(EqDefaults.MIN_Q, EqDefaults.MAX_Q)
                    onUpdateEqualizer { current ->
                        val updated = current.bands.mapIndexed { i, b ->
                            if (i == selectedBandIndex) b.copy(q = snapped, enabled = true) else b
                        }
                        current.copy(bands = updated, activePresetName = "Custom")
                    }
                },
            )
        }
    }
}

@Composable
private fun ToneAndStageTabContent(
    eqState: EqualizerState,
    settings: SonataSettingsState,
    accent: Color,
    checkedSwitchThumbColor: Color,
    cardBg: Color,
    cardBorder: Color,
    primaryText: Color,
    secondaryText: Color,
    strings: SonataStrings,
    onUpdateEqualizer: ((EqualizerState) -> EqualizerState) -> Unit,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(cardBg)
            .border(0.6.dp, cardBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StudioLabeledSlider(
            title = strings.eqBassTone,
            valueLabel = String.format(Locale.US, "%+.1f dB", eqState.bassToneDb),
            value = eqState.bassToneDb,
            valueRange = EqDefaults.MIN_DB..EqDefaults.MAX_DB,
            accent = accent,
            primaryText = primaryText,
            secondaryText = secondaryText,
            dividerColor = cardBorder,
            onValueChange = { raw ->
                val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(EqDefaults.MIN_DB, EqDefaults.MAX_DB)
                onUpdateEqualizer { it.copy(bassToneDb = snapped, enabled = true) }
            },
        )
        StudioLabeledSlider(
            title = strings.eqTrebleTone,
            valueLabel = String.format(Locale.US, "%+.1f dB", eqState.trebleToneDb),
            value = eqState.trebleToneDb,
            valueRange = EqDefaults.MIN_DB..EqDefaults.MAX_DB,
            accent = accent,
            primaryText = primaryText,
            secondaryText = secondaryText,
            dividerColor = cardBorder,
            onValueChange = { raw ->
                val snapped = ((raw * 2f).roundToInt() / 2f).coerceIn(EqDefaults.MIN_DB, EqDefaults.MAX_DB)
                onUpdateEqualizer { it.copy(trebleToneDb = snapped, enabled = true) }
            },
        )
        HorizontalDivider(color = cardBorder, thickness = 0.5.dp)
        val balText = when {
            eqState.balance <= -0.05f -> "${strings.eqBalanceLeft} ${(abs(eqState.balance) * 100f).roundToInt()}%"
            eqState.balance >= 0.05f -> "${strings.eqBalanceRight} ${(eqState.balance * 100f).roundToInt()}%"
            else -> strings.eqBalanceCenter
        }
        StudioLabeledSlider(
            title = strings.eqStereoBalance,
            valueLabel = balText,
            value = eqState.balance,
            valueRange = -1f..1f,
            accent = accent,
            primaryText = primaryText,
            secondaryText = secondaryText,
            dividerColor = cardBorder,
            onValueChange = { raw ->
                val snapped = ((raw * 20f).roundToInt() / 20f).let {
                    if (abs(it) < 0.04f) 0f else it.coerceIn(-1f, 1f)
                }
                onUpdateEqualizer { it.copy(balance = snapped, enabled = true) }
            },
        )
        StudioLabeledSlider(
            title = strings.eqStereoWidth,
            valueLabel = "${(eqState.stereoWidth * 100f).roundToInt()}%",
            value = eqState.stereoWidth,
            valueRange = 0f..1.5f,
            accent = accent,
            primaryText = primaryText,
            secondaryText = secondaryText,
            dividerColor = cardBorder,
            onValueChange = { raw ->
                val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0f, 1.5f)
                onUpdateEqualizer { it.copy(stereoWidth = snapped, enabled = true) }
            },
        )
        StudioLabeledSlider(
            title = strings.eqHeadphoneCrossfeed,
            valueLabel = "${(eqState.crossfeedLevel * 100f).roundToInt()}%",
            value = eqState.crossfeedLevel,
            valueRange = 0f..1f,
            accent = accent,
            primaryText = primaryText,
            secondaryText = secondaryText,
            dividerColor = cardBorder,
            onValueChange = { raw ->
                val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0f, 1f)
                onUpdateEqualizer { it.copy(crossfeedLevel = snapped, enabled = true) }
            },
        )
        HorizontalDivider(color = cardBorder, thickness = 0.5.dp)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(strings.eqAutoPerDevice, style = MaterialTheme.typography.bodyMedium, color = primaryText)
                Text(strings.eqAutoPerDeviceDesc, style = MaterialTheme.typography.bodySmall, color = secondaryText)
            }
            Switch(
                checked = settings.deviceAutoEqEnabled,
                onCheckedChange = { checked -> onUpdateSettings { it.copy(deviceAutoEqEnabled = checked) } },
                colors = SwitchDefaults.colors(checkedThumbColor = checkedSwitchThumbColor, checkedTrackColor = accent),
            )
        }
    }
}

@Composable
private fun VerticalEqFaderColumn(
    label: String,
    gainDb: Float,
    enabled: Boolean,
    accent: Color,
    primaryText: Color,
    secondaryText: Color,
    cardBorder: Color,
    modifier: Modifier = Modifier,
    onVerticalDragActiveChange: (Boolean) -> Unit,
    onGainChange: (Float) -> Unit,
) {
    val currentOnGainChange by rememberUpdatedState(onGainChange)
    val currentOnVerticalDragActiveChange by rememberUpdatedState(onVerticalDragActiveChange)
    Column(
        modifier = modifier.padding(horizontal = 1.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = String.format(Locale.US, "%+.0f", gainDb),
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = if (abs(gainDb) >= 0.05f && enabled) accent else secondaryText,
            maxLines = 1,
        )
        Box(
            modifier = Modifier
                .height(128.dp)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    var lastTapUptimeMs = 0L
                    fun yToSnappedDb(y: Float): Float {
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        val rel = 1f - (y / h).coerceIn(0f, 1f)
                        val db = EqDefaults.MIN_DB + rel * (EqDefaults.MAX_DB - EqDefaults.MIN_DB)
                        return clampEqGainDb((db * 2f).roundToInt() / 2f)
                    }
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        currentOnVerticalDragActiveChange(true)
                        var dragged = false
                        val startY = down.position.y
                        val slop = viewConfiguration.touchSlop
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    if (!dragged) {
                                        val now = change.uptimeMillis
                                        if (now - lastTapUptimeMs <= viewConfiguration.doubleTapTimeoutMillis) {
                                            lastTapUptimeMs = 0L
                                            currentOnGainChange(0f)
                                        } else {
                                            lastTapUptimeMs = now
                                            currentOnGainChange(yToSnappedDb(change.position.y))
                                        }
                                    }
                                    break
                                }
                                if (change.positionChanged()) {
                                    change.consume()
                                    if (!dragged && abs(change.position.y - startY) >= slop * 0.35f) {
                                        dragged = true
                                    }
                                    if (dragged) {
                                        currentOnGainChange(yToSnappedDb(change.position.y))
                                    }
                                }
                            }
                        } finally {
                            currentOnVerticalDragActiveChange(false)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val norm = ((gainDb - EqDefaults.MIN_DB) / (EqDefaults.MAX_DB - EqDefaults.MIN_DB)).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(cardBorder),
            )
            val zeroNorm = 0.5f
            val fillStart = minOf(norm, zeroNorm)
            val fillEnd = maxOf(norm, zeroNorm)
            Box(
                modifier = Modifier
                    .fillMaxSize(),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cx = size.width * 0.5f
                    val yTop = (1f - fillEnd) * size.height
                    val yBot = (1f - fillStart) * size.height
                    val trackColor = if (enabled) accent else secondaryText.copy(alpha = 0.5f)
                    drawLine(
                        color = trackColor,
                        start = Offset(cx, yTop),
                        end = Offset(cx, yTop + (yBot - yTop).coerceAtLeast(2f)),
                        strokeWidth = 5f,
                        cap = StrokeCap.Round,
                    )
                    val thumbY = ((1f - norm) * size.height).coerceIn(8f, size.height - 8f)
                    drawCircle(
                        color = if (enabled) primaryText else secondaryText,
                        radius = 7f,
                        center = Offset(cx, thumbY),
                    )
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = secondaryText,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

@Composable
private fun StudioLabeledSlider(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    accent: Color,
    primaryText: Color,
    secondaryText: Color,
    dividerColor: Color,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = primaryText)
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = accent,
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = accent,
                activeTrackColor = accent,
                inactiveTrackColor = dividerColor,
            ),
        )
    }
}

@Composable
private fun StudioActionPill(
    label: String,
    cardBg: Color,
    cardBorder: Color,
    primaryText: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(cardBg)
            .border(0.6.dp, cardBorder, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun StudioFilterChip(
    label: String,
    selected: Boolean,
    accent: Color,
    cardBg: Color,
    cardBorder: Color,
    secondaryText: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) accent.copy(alpha = 0.2f) else cardBg)
            .border(0.75.dp, if (selected) accent else cardBorder, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) accent else secondaryText,
            maxLines = 1,
        )
    }
}

private fun freqToX(freqHz: Float, width: Float, padX: Float): Float {
    val minLog = log10(EqDefaults.MIN_FREQ_HZ)
    val maxLog = log10(EqDefaults.MAX_FREQ_HZ)
    val norm = ((log10(freqHz.coerceIn(EqDefaults.MIN_FREQ_HZ, EqDefaults.MAX_FREQ_HZ)) - minLog) /
        (maxLog - minLog)).coerceIn(0f, 1f)
    return padX + norm * (width - padX * 2f).coerceAtLeast(1f)
}

private fun xToFreq(x: Float, width: Float, padX: Float): Float {
    val norm = ((x - padX) / (width - padX * 2f).coerceAtLeast(1f)).coerceIn(0f, 1f)
    val minLog = ln(EqDefaults.MIN_FREQ_HZ)
    val maxLog = ln(EqDefaults.MAX_FREQ_HZ)
    return exp(minLog + norm * (maxLog - minLog)).coerceIn(EqDefaults.MIN_FREQ_HZ, EqDefaults.MAX_FREQ_HZ)
}

private fun dbToY(db: Float, height: Float, padY: Float): Float {
    val clamped = db.coerceIn(-16f, 16f)
    val norm = (16f - clamped) / 32f
    return padY + norm * (height - padY * 2f).coerceAtLeast(1f)
}

private fun yToDb(y: Float, height: Float, padY: Float): Float {
    val rel = ((y - padY) / (height - padY * 2f).coerceAtLeast(1f)).coerceIn(0f, 1f)
    return 16f - rel * 32f
}
