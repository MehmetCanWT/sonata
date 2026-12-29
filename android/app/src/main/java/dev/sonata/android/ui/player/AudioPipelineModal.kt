/*
 * Redesigned vertical signal-path Audio Pipeline ("Ses Hattı") modal, plus Sleep Timer
 * and Audio Controls sheets for Sonata Android.
 */
@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.ui.player

import android.media.AudioManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.data.AudioPipelineInfo
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.formatDspSummaryText
import dev.sonata.android.data.formatMixerSummaryText
import dev.sonata.android.data.formatPcmEncodingLabel
import dev.sonata.android.data.formatPipelineHeroHeadline
import dev.sonata.android.data.pcmEncodingToBitDepth
import dev.sonata.android.playback.AndroidBitPerfectState
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.theme.BasicPalette
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.SonataMotion
import java.util.Locale
import kotlin.math.roundToInt

private data class PipelineFieldRow(
    val label: String,
    val value: String,
)

/**
 * Displays a scannable, zero-overflow Audio Pipeline ("Ses Hattı") modal with a centered
 * hero summary card, 3 full-width signal-path stage cards, and collapsible technical details.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AudioPipelineModal(
    info: AudioPipelineInfo,
    onDismiss: () -> Unit,
    onOpenEqualizerStudio: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val themeTokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val outStrings = strings.audioOutput
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showTechnical by remember { mutableStateOf(false) }

    val sheetSurface = remember(themeTokens) {
        if (themeTokens.isDark) {
            lerp(themeTokens.eclipseSurface, themeTokens.eclipseCard, 0.45f).copy(alpha = 0.94f)
        } else {
            lerp(themeTokens.eclipseSurface, Color.White, 0.35f).copy(alpha = 0.95f)
        }
    }
    val activeAccent = themeTokens.petalLavender
    val hairlineColor = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.12f else 0.09f)
    val cardBg = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.075f else 0.048f)
    val cardBorder = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.11f else 0.08f)

    val deviceOutputRateHz = remember(context) {
        runCatching {
            context.getSystemService(AudioManager::class.java)
                ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull()
        }.getOrNull()?.takeIf { it > 0 }
    }

    val effectiveCodec = info.codec.takeIf { it.isNotBlank() && it != "—" }
    val pcmBitDepth = info.bitDepthBits.takeIf { it > 0 }
        ?: pcmEncodingToBitDepth(info.decoderOutputEncoding).takeIf { it > 0 }
        ?: 16
    val deliveryTag = when {
        info.fromOfflineDownload -> strings.offlineLabel
        info.fromCache -> strings.cachedLabel
        info.sampleRateHz > 0 || effectiveCodec != null -> strings.liveStream
        else -> null
    }
    val localizedSource = localizePipelineSourceLabel(
        info.sourceLabel.ifBlank { "Idle" },
        strings,
    )
    val sourceDisplay = if (deliveryTag != null && info.sourceLabel != "Idle") {
        "$localizedSource · $deliveryTag"
    } else {
        localizedSource
    }

    val formatBitrateDisplay = when {
        effectiveCodec != null && info.bitrateKbps > 0 -> "$effectiveCodec · ${info.bitrateKbps} kbps"
        effectiveCodec != null -> "$effectiveCodec · VBR"
        info.bitrateKbps > 0 -> "${info.bitrateKbps} kbps"
        else -> "—"
    }
    val sampleSpecDisplay = buildList {
        if (info.bitDepthBits > 0) add("${info.bitDepthBits}-bit")
        if (info.sampleRateHz > 0) add(info.sampleRateLabel)
        if (info.channelCount > 0) add(info.channelLabel)
    }.joinToString(" · ").ifBlank { "—" }

    val pcmDataRateDisplay = if (info.sampleRateHz > 0 && info.channelCount > 0) {
        val pcmKbps = ((info.sampleRateHz.toLong() * info.channelCount * pcmBitDepth) / 1000L).toInt()
        "$pcmKbps kbps"
    } else {
        "—"
    }

    val decoderNameDisplay = info.decoderName.takeIf { it.isNotBlank() }
        ?: effectiveCodec?.let { "Media3 ($it)" }
        ?: "—"
    val decoderRateHz = info.audioTrackSampleRateHz.takeIf { it > 0 } ?: info.sampleRateHz
    val outputEncodingLabel = formatPcmEncodingLabel(info.decoderOutputEncoding).ifBlank {
        if (info.bitDepthBits > 0) "${info.bitDepthBits}-bit PCM" else "32-bit Float PCM"
    }
    val pcmOutputDisplay = if (decoderRateHz > 0) {
        "$outputEncodingLabel · ${formatHzDisplay(decoderRateHz)}"
    } else {
        "—"
    }

    val outputRateHz = info.negotiatedMixerSampleRateHz.takeIf { it > 0 }
        ?: deviceOutputRateHz
        ?: decoderRateHz
    val isResampling = !info.usbBitPerfectActive && decoderRateHz > 0 && outputRateHz > 0 && decoderRateHz != outputRateHz
    val rateDisplay = when {
        decoderRateHz <= 0 || outputRateHz <= 0 -> "—"
        isResampling -> "${formatHzDisplay(decoderRateHz)} → ${formatHzDisplay(outputRateHz)}"
        else -> "${formatHzDisplay(decoderRateHz)} · ${outStrings.qualityBitExact}"
    }
    val resamplerTypeDisplay = when {
        decoderRateHz <= 0 -> "—"
        isResampling -> outStrings.resamplerActive
        else -> outStrings.resamplerNative
    }
    val cutoffDisplay = if (decoderRateHz > 0 && outputRateHz > 0) {
        formatHzDisplay(minOf(decoderRateHz, outputRateHz) / 2)
    } else {
        "—"
    }
    val resamplerQualityDisplay = when {
        decoderRateHz <= 0 -> "—"
        isResampling -> outStrings.qualityHighPrecision
        else -> outStrings.qualityBitExact
    }

    val heroHeadline = formatPipelineHeroHeadline(info)
    val mixerSummary = formatMixerSummaryText(
        info = info,
        noUsbLabel = outStrings.pipelineMixerNoUsb,
        bitPerfectReadyLabel = outStrings.pipelineMixerBitPerfectReady,
        bitPerfectActiveLabel = outStrings.bitPerfectActiveLabel,
        rateMatchedLabel = outStrings.bitPerfectRateMatchedLabel,
        halLimitLabel = outStrings.pipelineMixerHalLimit,
    )
    val normLabelForSummary = if (info.normalizationMode != NormalizationMode.OFF) {
        localizedNormalizationLabel(info.normalizationMode, null, strings)
    } else {
        strings.pipelineLoudnessNorm
    }
    val dspSummary = formatDspSummaryText(
        info = info,
        bypassedLabel = outStrings.pipelineDspBypassedBitPerfect,
        cleanLabel = outStrings.pipelineDspClean,
        eqLabel = strings.pipelineEqualizer,
        bandsSuffix = outStrings.pipelineDspBandsCount,
        loudnessNormLabel = normLabelForSummary,
        crossfadeLabel = strings.crossfade,
        skipSilenceLabel = strings.skipSilence,
        speedLabel = outStrings.dspPlaybackSpeed,
    )

    val outputStatePill = when (info.bitPerfectState) {
        AndroidBitPerfectState.ACTIVE -> outStrings.bitPerfectActiveLabel
        AndroidBitPerfectState.RATE_MATCHED_SHARED -> outStrings.bitPerfectRateMatchedLabel
        AndroidBitPerfectState.UNSUPPORTED_BY_DEVICE_OR_OS -> outStrings.bitPerfectUnsupportedLabel
        AndroidBitPerfectState.RESAMPLED -> outStrings.resamplerActive
        AndroidBitPerfectState.BYPASSED_BY_DSP -> outStrings.stageDsp
        AndroidBitPerfectState.DISABLED -> if (decoderRateHz > 0) {
            if (isResampling) outStrings.resamplerActive else outStrings.qualityBitExact
        } else {
            null
        }
    }

    val technicalFields = buildList {
        add(PipelineFieldRow(outStrings.fieldPcmDataRate, pcmDataRateDisplay))
        add(PipelineFieldRow(outStrings.fieldCutoffFrequency, cutoffDisplay))
        add(PipelineFieldRow(outStrings.fieldType, resamplerTypeDisplay))
        add(PipelineFieldRow(outStrings.fieldQuality, resamplerQualityDisplay))
        if (info.outputTransport.isNotBlank()) {
            add(PipelineFieldRow(outStrings.fieldTransport, info.outputTransport))
        }
        if (info.outputHardwareProfile.isNotBlank()) {
            add(PipelineFieldRow(outStrings.fieldOutputCodecHw, info.outputHardwareProfile))
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetSurface,
        contentColor = themeTokens.onSurfacePrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 4.dp)
                    .width(38.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(themeTokens.onSurfacePrimary.copy(alpha = 0.26f)),
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            // Centered Modal Title
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = strings.audioPipeline,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 21.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = themeTokens.onSurfacePrimary,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = outStrings.pipelineSignalPathSubtitle,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = themeTokens.onSurfaceSecondary,
                    textAlign = TextAlign.Center,
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = hairlineColor, thickness = 0.75.dp)
            Spacer(modifier = Modifier.height(16.dp))

            // Hero Summary Card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(cardBg)
                    .border(0.5.dp, cardBorder, RoundedCornerShape(20.dp))
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = heroHeadline,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = themeTokens.onSurfacePrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    StatusBadge(
                        label = sourceDisplay,
                        highlighted = false,
                        accent = activeAccent,
                    )
                    if (outputStatePill != null) {
                        StatusBadge(
                            label = outputStatePill,
                            highlighted = info.bitPerfectState == AndroidBitPerfectState.ACTIVE,
                            accent = activeAccent,
                        )
                    }
                    StatusBadge(
                        label = dspSummary,
                        highlighted = !info.isBitTransparentDsp && !info.usbBitPerfectActive,
                        accent = activeAccent,
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Stage 1: Source & Quality
            PipelineStageCard(
                title = outStrings.stageSourceQuality,
                icon = SonataIcons.MusicNote,
                highlighted = false,
                activeAccent = activeAccent,
                cardBg = cardBg,
                cardBorder = cardBorder,
                fields = listOf(
                    PipelineFieldRow(strings.audioPipelineSource, sourceDisplay),
                    PipelineFieldRow(outStrings.fieldFormat, formatBitrateDisplay),
                    PipelineFieldRow(strings.audioPipelineSampleRate, sampleSpecDisplay),
                ),
            )

            PipelineFlowArrow()

            // Stage 2: Decoder & Output
            PipelineStageCard(
                title = outStrings.stageDecoderOutput,
                icon = DecoderChipGlyph,
                highlighted = isResampling,
                activeAccent = activeAccent,
                cardBg = cardBg,
                cardBorder = cardBorder,
                fields = listOf(
                    PipelineFieldRow(outStrings.fieldDecoderName, decoderNameDisplay),
                    PipelineFieldRow(outStrings.fieldOutputFormat, pcmOutputDisplay),
                    PipelineFieldRow(outStrings.fieldIoRate, rateDisplay),
                    PipelineFieldRow(strings.audioPipelineOutput, info.outputPath.ifBlank { "Media3 AudioTrack" }),
                ),
            )

            PipelineFlowArrow()

            // Stage 3: Mixer & DSP
            PipelineStageCard(
                title = outStrings.stageMixerDsp,
                icon = SonataIcons.GraphicEq,
                highlighted = info.usbBitPerfectActive || !info.isBitTransparentDsp,
                activeAccent = activeAccent,
                cardBg = cardBg,
                cardBorder = cardBorder,
                fields = listOf(
                    PipelineFieldRow(outStrings.pipelineMixerCapability, mixerSummary),
                    PipelineFieldRow(outStrings.pipelineDspStatus, dspSummary),
                ),
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Collapsible Technical Details Card
            val reduceAnimation = LocalReduceAnimation.current
            val chevronRotation by animateFloatAsState(
                targetValue = if (showTechnical) 180f else 0f,
                animationSpec = SonataMotion.snappySpec(reduceAnimation),
                label = "technicalDetailsChevron",
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(cardBg)
                    .border(0.5.dp, cardBorder, RoundedCornerShape(18.dp)),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showTechnical = !showTechnical }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = outStrings.pipelineTechnicalDetails,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = themeTokens.onSurfacePrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = DownArrowGlyph,
                        contentDescription = null,
                        tint = themeTokens.onSurfaceSecondary,
                        modifier = Modifier
                            .size(16.dp)
                            .rotate(chevronRotation),
                    )
                }

                AnimatedVisibility(visible = showTechnical) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HorizontalDivider(color = hairlineColor, thickness = 0.6.dp)
                        Spacer(modifier = Modifier.height(2.dp))
                        technicalFields.forEach { field ->
                            PipelineKeyValueRow(label = field.label, value = field.value)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            if (onOpenEqualizerStudio != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(activeAccent.copy(alpha = 0.14f))
                        .border(0.5.dp, activeAccent.copy(alpha = 0.40f), RoundedCornerShape(16.dp))
                        .clickable { onOpenEqualizerStudio() }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = activeAccent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = strings.eqOpenStudio,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = activeAccent,
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            // Clean Bottom Pill CTA ("Tamam" / "Done")
            val buttonBg = themeTokens.onSurfacePrimary
            val buttonFg = if (buttonBg.luminance() > 0.5f) BasicPalette.OnLuminousCyan else Color.White
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(buttonBg)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = strings.done,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = buttonFg,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

@Composable
private fun PipelineFlowArrow() {
    val themeTokens = LocalLunariaColors.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = DownArrowGlyph,
            contentDescription = null,
            tint = themeTokens.onSurfaceSecondary.copy(alpha = 0.6f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun PipelineStageCard(
    title: String,
    icon: ImageVector,
    highlighted: Boolean,
    activeAccent: Color,
    cardBg: Color,
    cardBorder: Color,
    fields: List<PipelineFieldRow>,
) {
    val themeTokens = LocalLunariaColors.current
    val resolvedBorder = if (highlighted) activeAccent.copy(alpha = 0.42f) else cardBorder
    val badgeBg = if (highlighted) {
        activeAccent.copy(alpha = if (themeTokens.isDark) 0.18f else 0.14f)
    } else {
        themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.09f else 0.06f)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(cardBg)
            .border(0.5.dp, resolvedBorder, RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (highlighted) activeAccent else themeTokens.onSurfacePrimary,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (highlighted) activeAccent else themeTokens.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            fields.forEach { field ->
                PipelineKeyValueRow(label = field.label, value = field.value)
            }
        }
    }
}

@Composable
private fun PipelineKeyValueRow(
    label: String,
    value: String,
) {
    val themeTokens = LocalLunariaColors.current
    if (value.length > 26) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                color = themeTokens.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = themeTokens.onSurfacePrimary,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = themeTokens.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(0.42f),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                ),
                color = themeTokens.onSurfacePrimary,
                textAlign = TextAlign.End,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(0.58f),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SleepTimerSheet(
    remainingMinutes: Int?,
    onSelectMinutes: (Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    val themeTokens = LocalLunariaColors.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val accent = themeTokens.petalLavender
    val sheetSurface = remember(themeTokens) {
        if (themeTokens.isDark) {
            lerp(themeTokens.eclipseSurface, themeTokens.eclipseCard, 0.45f).copy(alpha = 0.94f)
        } else {
            lerp(themeTokens.eclipseSurface, Color.White, 0.35f).copy(alpha = 0.95f)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetSurface,
        contentColor = themeTokens.onSurfacePrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val strings = LocalSonataStrings.current
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = strings.sleepTimer,
                        style = MaterialTheme.typography.titleLarge,
                        color = themeTokens.onSurfacePrimary,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = when {
                            remainingMinutes == null -> strings.sleepOff
                            remainingMinutes == 0 -> strings.sleepEndOfTrack
                            else -> strings.sleepMinutesRemaining(remainingMinutes)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = themeTokens.onSurfaceSecondary,
                    )
                }
                if (remainingMinutes != null) {
                    StatusBadge(
                        label = if (remainingMinutes == 0) strings.sleepEndOfTrack else strings.sleepMinutesRemaining(remainingMinutes),
                        highlighted = true,
                        accent = accent,
                    )
                }
            }

            val options: List<Pair<String, Int?>> = listOf(
                strings.sleepOff to null,
                "15m" to 15,
                "30m" to 30,
                "45m" to 45,
                "60m" to 60,
                strings.sleepEndOfTrack to 0,
            )

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                options.forEach { (label, value) ->
                    val selected = remainingMinutes == value
                    SelectableGlassChip(
                        label = label,
                        selected = selected,
                        accent = accent,
                        onClick = {
                            onSelectMinutes(value)
                            onDismiss()
                        },
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AudioControlsSheet(
    speed: Float,
    skipSilence: Boolean,
    onSpeedChange: (Float) -> Unit,
    onSkipSilenceToggle: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onOpenEqualizerStudio: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val themeTokens = LocalLunariaColors.current
    val accent = themeTokens.petalLavender
    val sheetSurface = remember(themeTokens) {
        if (themeTokens.isDark) {
            lerp(themeTokens.eclipseSurface, themeTokens.eclipseCard, 0.45f).copy(alpha = 0.94f)
        } else {
            lerp(themeTokens.eclipseSurface, Color.White, 0.35f).copy(alpha = 0.95f)
        }
    }
    val cardBg = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.085f else 0.055f)
    val cardBorder = themeTokens.onSurfacePrimary.copy(alpha = if (themeTokens.isDark) 0.12f else 0.09f)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetSurface,
        contentColor = themeTokens.onSurfacePrimary,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val strings = LocalSonataStrings.current
            Text(
                text = strings.audioControls,
                style = MaterialTheme.typography.titleLarge,
                color = themeTokens.onSurfacePrimary,
                fontWeight = FontWeight.Bold,
            )

            // Playback Speed
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(cardBg)
                    .border(
                        width = 0.5.dp,
                        color = cardBorder,
                        shape = RoundedCornerShape(18.dp),
                    )
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = strings.playbackSpeed,
                        style = MaterialTheme.typography.titleSmall,
                        color = themeTokens.onSurfacePrimary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = String.format(Locale.US, "%.2fx", speed),
                        style = MaterialTheme.typography.labelLarge,
                        color = accent,
                        fontWeight = FontWeight.Bold,
                    )
                }

                Slider(
                    value = speed.coerceIn(0.5f, 2.0f),
                    onValueChange = { raw ->
                        val snapped = ((raw * 20f).roundToInt() / 20f).coerceIn(0.5f, 2.0f)
                        onSpeedChange(snapped)
                    },
                    valueRange = 0.5f..2.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = accent,
                        activeTrackColor = accent,
                        inactiveTrackColor = themeTokens.onSurfaceSecondary.copy(alpha = 0.28f),
                    ),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(0.75f, 1.0f, 1.25f, 1.5f).forEach { presetSpeed ->
                        SelectableGlassChip(
                            label = if (presetSpeed == 1.0f) "1.0x" else "${presetSpeed}x",
                            selected = kotlin.math.abs(speed - presetSpeed) < 0.03f,
                            accent = accent,
                            onClick = { onSpeedChange(presetSpeed) },
                        )
                    }
                }
            }

            // Processing Toggles
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(cardBg)
                    .border(
                        width = 0.5.dp,
                        color = cardBorder,
                        shape = RoundedCornerShape(18.dp),
                    )
                    .padding(horizontal = 14.dp, vertical = 6.dp),
            ) {
                ToggleRow(
                    title = strings.skipSilence,
                    subtitle = strings.skipSilenceDesc,
                    checked = skipSilence,
                    onCheckedChange = onSkipSilenceToggle,
                )
            }

            if (onOpenEqualizerStudio != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(accent.copy(alpha = 0.15f))
                        .border(0.5.dp, accent.copy(alpha = 0.40f), RoundedCornerShape(16.dp))
                        .clickable { onOpenEqualizerStudio() }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        imageVector = SonataIcons.GraphicEq,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = strings.eqOpenStudio,
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = accent,
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun StatusBadge(
    label: String,
    highlighted: Boolean,
    accent: Color,
) {
    val bg = if (highlighted) accent.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant
    val fg = if (highlighted) accent else MaterialTheme.colorScheme.onSurfaceVariant
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SelectableGlassChip(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val themeTokens = LocalLunariaColors.current
    val bg = if (selected) accent.copy(alpha = 0.22f) else themeTokens.onSurfacePrimary.copy(alpha = 0.10f)
    val border = if (selected) accent.copy(alpha = 0.70f) else themeTokens.cardStroke
    val fg = if (selected) accent else themeTokens.onSurfacePrimary
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(0.5.dp, border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = fg,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val themeTokens = LocalLunariaColors.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = themeTokens.onSurfacePrimary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = themeTokens.onSurfaceSecondary,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = if (themeTokens.success.luminance() > 0.5f) BasicPalette.OnLuminousCyan else Color.White,
                checkedTrackColor = themeTokens.success,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = themeTokens.onSurfaceSecondary.copy(alpha = 0.35f),
            ),
        )
    }
}

private fun formatHzDisplay(hz: Int): String = when {
    hz <= 0 -> "—"
    hz % 1000 == 0 -> "${hz / 1000} kHz"
    else -> String.format(Locale.US, "%.1f kHz", hz / 1000.0)
}

private fun localizePipelineSourceLabel(raw: String, strings: SonataStrings): String = when (raw) {
    "Offline Download" -> strings.pipelineSourceOfflineDownload
    "Local Music" -> strings.pipelineSourceLocalMusic
    "YouTube Music" -> "YouTube Music"
    "Audio Stream" -> strings.pipelineSourceAudioStream
    "Idle" -> strings.pipelineSourceIdle
    else -> raw
}

private fun localizedNormalizationLabel(
    mode: NormalizationMode,
    gainDb: Float?,
    strings: SonataStrings,
): String {
    val modeName = when (mode) {
        NormalizationMode.OFF -> strings.pipelineNormOff
        NormalizationMode.REPLAYGAIN_TRACK -> strings.pipelineNormReplayGainTrack
        NormalizationMode.REPLAYGAIN_ALBUM -> strings.pipelineNormReplayGainAlbum
        NormalizationMode.DYNAMIC -> strings.pipelineNormDynamic
    }
    if (mode == NormalizationMode.OFF || gainDb == null || !gainDb.isFinite()) {
        return modeName
    }
    return "$modeName (${String.format(Locale.US, "%+.1f dB", gainDb)})"
}

private val DecoderChipGlyph: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "PipelineDecoderChip",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(7.5f, 6.5f)
            horizontalLineTo(16.5f)
            quadTo(17.5f, 6.5f, 17.5f, 7.5f)
            verticalLineTo(16.5f)
            quadTo(17.5f, 17.5f, 16.5f, 17.5f)
            horizontalLineTo(7.5f)
            quadTo(6.5f, 17.5f, 6.5f, 16.5f)
            verticalLineTo(7.5f)
            quadTo(6.5f, 6.5f, 7.5f, 6.5f)
            close()
            moveTo(9.5f, 3.5f)
            verticalLineTo(6.5f)
            moveTo(14.5f, 3.5f)
            verticalLineTo(6.5f)
            moveTo(9.5f, 17.5f)
            verticalLineTo(20.5f)
            moveTo(14.5f, 17.5f)
            verticalLineTo(20.5f)
            moveTo(3.5f, 9.5f)
            horizontalLineTo(6.5f)
            moveTo(3.5f, 14.5f)
            horizontalLineTo(6.5f)
            moveTo(17.5f, 9.5f)
            horizontalLineTo(20.5f)
            moveTo(17.5f, 14.5f)
            horizontalLineTo(20.5f)
        }
    }.build()
}

private val DownArrowGlyph: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    ImageVector.Builder(
        name = "PipelineDownArrow",
        defaultWidth = 16.dp,
        defaultHeight = 16.dp,
        viewportWidth = 16f,
        viewportHeight = 16f,
    ).apply {
        val stroke = SolidColor(Color.Black)
        path(
            stroke = stroke,
            strokeLineWidth = 1.7f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            moveTo(8f, 3f)
            verticalLineTo(12.5f)
            moveTo(4.25f, 8.75f)
            lineTo(8f, 12.5f)
            lineTo(11.75f, 8.75f)
        }
    }.build()
}
