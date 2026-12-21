package dev.sonata.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.ui.i18n.LocalSonataStrings
import uniffi.sonata_android.AndroidModelAnalysisCounts
import uniffi.sonata_android.AndroidSonataModelKind
import uniffi.sonata_android.AndroidSonataModelsStatus

/**
 * Inset-grouped section showcasing Sonata's three embedded offline ONNX models:
 * - **Sonata Cadence v2** (4.6 MB): beats, downbeats, tempo, LUFS loudness, vocal activity, section energy & 24-key Camelot harmony
 * - **Sonata Motif v2** (7.0 MB): 64-D acoustic embeddings, 4 moods & 20 genres for Smart Mixes
 * - **Sonata Verse v1** (13.3 MB): multilingual CTC forced alignment for plain lyrics
 */
@Composable
internal fun SettingsAiModelsSection(
    settings: SonataSettingsState,
    modelsStatus: AndroidSonataModelsStatus?,
    analysisCounts: AndroidModelAnalysisCounts?,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
) {
    val strings = LocalSonataStrings.current
    val showCadence = search.matches(
        "AI", "Models", "ONNX", "Cadence", "Automix", "Beat", "Vocal", "Camelot",
        "Model", "Yapay Zeka", "Модели", "Автомикс",
    )
    val showMotif = search.matches(
        "AI", "Models", "ONNX", "Motif", "Mix", "Smart Mix", "Embedding", "Mood", "Genre",
        "Model", "Yapay Zeka", "Модели", "Миксы",
    )
    val showVerse = search.matches(
        "AI", "Models", "ONNX", "Verse", "Lyrics", "Sync", "CTC", "Alignment",
        "Model", "Yapay Zeka", "Söz", "Модели", "Текст",
    )
    if (!showCadence && !showMotif && !showVerse) return

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.aiModelsHeader,
        footer = strings.aiModelsFooter,
        secondaryText = secondaryText,
    ) {
        if (showCadence) {
            val cadenceEntry = modelsStatus?.models?.firstOrNull { it.kind == AndroidSonataModelKind.CADENCE }
            AiModelRow(
                title = strings.aiModelsCadenceTitle,
                badge = strings.aiModelsCadenceBadge,
                description = strings.aiModelsCadenceDesc,
                statusText = resolveModelStatusLabel(cadenceEntry?.verified, strings.aiModelsStatusVerified, strings.aiModelsStatusMissing, strings.aiModelsStatusVerifying),
                statusVerified = cadenceEntry?.verified == true,
                countText = analysisCounts?.let { strings.aiModelsAnalyzedCount(it.cadenceCount.toLong()) },
                checked = settings.automixEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                accentTint = accentTint,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(automixEnabled = enabled) } },
            )
        }
        if (showMotif) {
            val motifEntry = modelsStatus?.models?.firstOrNull { it.kind == AndroidSonataModelKind.MOTIF }
            AiModelRow(
                title = strings.aiModelsMotifTitle,
                badge = strings.aiModelsMotifBadge,
                description = strings.aiModelsMotifDesc,
                statusText = resolveModelStatusLabel(motifEntry?.verified, strings.aiModelsStatusVerified, strings.aiModelsStatusMissing, strings.aiModelsStatusVerifying),
                statusVerified = motifEntry?.verified == true,
                countText = analysisCounts?.let { strings.aiModelsAnalyzedCount(it.motifCount.toLong()) },
                checked = settings.motifEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                accentTint = accentTint,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(motifEnabled = enabled) } },
            )
        }
        if (showVerse) {
            val verseEntry = modelsStatus?.models?.firstOrNull { it.kind == AndroidSonataModelKind.VERSE }
            AiModelRow(
                title = strings.aiModelsVerseTitle,
                badge = strings.aiModelsVerseBadge,
                description = strings.aiModelsVerseDesc,
                statusText = resolveModelStatusLabel(verseEntry?.verified, strings.aiModelsStatusVerified, strings.aiModelsStatusMissing, strings.aiModelsStatusVerifying),
                statusVerified = verseEntry?.verified == true,
                countText = analysisCounts?.let { strings.aiModelsAlignedCount(it.verseCount.toLong()) },
                checked = settings.verseEnabled,
                primaryText = primaryText,
                secondaryText = secondaryText,
                accentTint = accentTint,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(verseEnabled = enabled) } },
            )
        }
    }

    Spacer(Modifier.height(14.dp))
}

private fun resolveModelStatusLabel(
    verified: Boolean?,
    verifiedLabel: String,
    missingLabel: String,
    checkingLabel: String,
): String = when (verified) {
    true -> verifiedLabel
    false -> missingLabel
    null -> checkingLabel
}

@Composable
private fun SettingsGroupScope.AiModelRow(
    title: String,
    badge: String,
    description: String,
    statusText: String,
    statusVerified: Boolean,
    countText: String?,
    checked: Boolean,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onCheckedChange: (Boolean) -> Unit,
) {
    addRow {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = primaryText,
                    )
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(
                                if (statusVerified) accentTint.copy(alpha = 0.16f)
                                else secondaryText.copy(alpha = 0.12f),
                            )
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = if (statusVerified) accentTint else secondaryText,
                        )
                    }
                }
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = secondaryText,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText.copy(alpha = 0.85f),
                    )
                    if (!countText.isNullOrBlank()) {
                        Text(
                            text = "· $countText",
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText.copy(alpha = 0.85f),
                        )
                    }
                }
            }
            MonochromeIosSwitch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                enabled = true,
            )
        }
    }
}
