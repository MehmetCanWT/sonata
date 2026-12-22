package dev.sonata.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.playback.HF_KIND_BEAT_THIS
import dev.sonata.android.playback.HF_KIND_CLAP_AUDIO
import dev.sonata.android.playback.HF_KIND_SILERO_VAD
import dev.sonata.android.playback.statusFor
import dev.sonata.android.ui.i18n.LocalSonataStrings
import uniffi.sonata_android.AndroidHfModelStatus
import uniffi.sonata_android.AndroidModelAnalysisCounts

/**
 * Inset-grouped section for Sonata's three direct Hugging Face auto-updating ONNX models:
 * - **CLAP Audio** (Apache-2.0, ~34 MB): 512-D audio embeddings for smart recommendations & mixes
 * - **Beat This! small0** (MIT, ~10 MB): beat & downbeat tracking for Automix
 * - **Silero VAD** (MIT, ~0.6 MB): voice activity detection for vocal-aware transitions
 */
@Composable
internal fun SettingsAiModelsSection(
    settings: SonataSettingsState,
    hfModelsStatus: List<AndroidHfModelStatus>,
    analysisCounts: AndroidModelAnalysisCounts?,
    hfModelsSyncing: Boolean = false,
    hfModelsMessage: String? = null,
    search: SettingsSearchMatcher,
    cardBg: Color,
    dividerColor: Color,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onUpdateSettings: ((SonataSettingsState) -> SonataSettingsState) -> Unit,
    onSyncHfModels: (Boolean) -> Unit = {},
    onDownloadHfModel: (String) -> Unit = {},
) {
    val strings = LocalSonataStrings.current
    val showClap = search.matches(
        "AI", "Models", "ONNX", "CLAP", "Audio", "Mix", "Discovery", "Embedding", "Hugging Face",
        "Model", "Yapay Zeka", "Модели", "Миксы",
    )
    val showBeatThis = search.matches(
        "AI", "Models", "ONNX", "Beat", "Beat This", "Automix", "Tempo", "Downbeat", "Hugging Face",
        "Model", "Yapay Zeka", "Модели", "Автомикс",
    )
    val showSilero = search.matches(
        "AI", "Models", "ONNX", "Silero", "VAD", "Vocal", "Voice", "Automix", "Hugging Face",
        "Model", "Yapay Zeka", "Vokal", "Модели", "Вокал",
    )
    if (!showClap && !showBeatThis && !showSilero) return

    SettingsGroup(
        cardBg = cardBg,
        dividerColor = dividerColor,
        header = strings.aiModelsHeader,
        footer = strings.aiModelsFooter,
        secondaryText = secondaryText,
    ) {
        if (showClap) {
            val status = hfModelsStatus.statusFor(HF_KIND_CLAP_AUDIO)
            HfModelRow(
                title = strings.aiModelsClapTitle,
                badge = strings.aiModelsClapBadge,
                description = strings.aiModelsClapDesc,
                status = status,
                statusVerifiedLabel = strings.aiModelsStatusVerified,
                statusInstalledLabel = strings.aiModelsStatusInstalled,
                statusMissingLabel = strings.aiModelsStatusNotInstalled,
                revisionPrefix = strings.aiModelsRevisionPrefix,
                downloadLabel = strings.aiModelsDownload,
                countText = analysisCounts?.let { strings.aiModelsAnalyzedCount(it.clapCount.toLong()) },
                checked = settings.clapEnabled,
                syncing = hfModelsSyncing,
                primaryText = primaryText,
                secondaryText = secondaryText,
                accentTint = accentTint,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(clapEnabled = enabled) } },
                onDownloadClick = { onDownloadHfModel(HF_KIND_CLAP_AUDIO) },
            )
        }
        if (showBeatThis) {
            val status = hfModelsStatus.statusFor(HF_KIND_BEAT_THIS)
            HfModelRow(
                title = strings.aiModelsBeatThisTitle,
                badge = strings.aiModelsBeatThisBadge,
                description = strings.aiModelsBeatThisDesc,
                status = status,
                statusVerifiedLabel = strings.aiModelsStatusVerified,
                statusInstalledLabel = strings.aiModelsStatusInstalled,
                statusMissingLabel = strings.aiModelsStatusNotInstalled,
                revisionPrefix = strings.aiModelsRevisionPrefix,
                downloadLabel = strings.aiModelsDownload,
                countText = analysisCounts?.let { strings.aiModelsAnalyzedCount(it.analyzedTrackCount.toLong()) },
                checked = settings.automixEnabled,
                syncing = hfModelsSyncing,
                primaryText = primaryText,
                secondaryText = secondaryText,
                accentTint = accentTint,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(automixEnabled = enabled) } },
                onDownloadClick = { onDownloadHfModel(HF_KIND_BEAT_THIS) },
            )
        }
        if (showSilero) {
            val status = hfModelsStatus.statusFor(HF_KIND_SILERO_VAD)
            HfModelRow(
                title = strings.aiModelsSileroTitle,
                badge = strings.aiModelsSileroBadge,
                description = strings.aiModelsSileroDesc,
                status = status,
                statusVerifiedLabel = strings.aiModelsStatusVerified,
                statusInstalledLabel = strings.aiModelsStatusInstalled,
                statusMissingLabel = strings.aiModelsStatusNotInstalled,
                revisionPrefix = strings.aiModelsRevisionPrefix,
                downloadLabel = strings.aiModelsDownload,
                countText = analysisCounts?.let { strings.aiModelsDiscoveryCount(it.discoveryCandidateCount.toLong()) },
                checked = settings.automixEnabled,
                syncing = hfModelsSyncing,
                primaryText = primaryText,
                secondaryText = secondaryText,
                accentTint = accentTint,
                onCheckedChange = { enabled -> onUpdateSettings { it.copy(automixEnabled = enabled) } },
                onDownloadClick = { onDownloadHfModel(HF_KIND_SILERO_VAD) },
            )
        }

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
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = strings.aiModelsAutoUpdateTitle,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                        color = primaryText,
                    )
                    Text(
                        text = strings.aiModelsAutoUpdateDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                    )
                }
                MonochromeIosSwitch(
                    checked = settings.hfAutoUpdateModels,
                    onCheckedChange = { enabled -> onUpdateSettings { it.copy(hfAutoUpdateModels = enabled) } },
                    enabled = true,
                )
            }
        }

        addRow {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !hfModelsSyncing) { onSyncHfModels(true) }
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (hfModelsSyncing) strings.aiModelsChecking else strings.aiModelsCheckUpdates,
                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = if (hfModelsSyncing) secondaryText else accentTint,
                    )
                    if (!hfModelsMessage.isNullOrBlank()) {
                        Text(
                            text = hfModelsMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = secondaryText,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (hfModelsSyncing) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        color = accentTint,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }

    Spacer(Modifier.height(14.dp))
}

@Composable
private fun SettingsGroupScope.HfModelRow(
    title: String,
    badge: String,
    description: String,
    status: AndroidHfModelStatus?,
    statusVerifiedLabel: String,
    statusInstalledLabel: String,
    statusMissingLabel: String,
    revisionPrefix: String,
    downloadLabel: String,
    countText: String?,
    checked: Boolean,
    syncing: Boolean,
    primaryText: Color,
    secondaryText: Color,
    accentTint: Color,
    onCheckedChange: (Boolean) -> Unit,
    onDownloadClick: () -> Unit,
) {
    val isVerified = status?.installed == true && status.verified
    val isInstalled = status?.installed == true
    val statusText = when {
        isVerified -> statusVerifiedLabel
        isInstalled -> statusInstalledLabel
        else -> statusMissingLabel
    }
    val shortSha = status?.revisionSha?.takeIf { it.isNotBlank() }?.take(8)
    val errorText = status?.error?.takeIf { it.isNotBlank() }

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
                                if (isVerified) accentTint.copy(alpha = 0.16f)
                                else secondaryText.copy(alpha = 0.12f),
                            )
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                            color = if (isVerified) accentTint else secondaryText,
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
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = secondaryText.copy(alpha = 0.85f),
                    )
                    if (!shortSha.isNullOrBlank()) {
                        Text(
                            text = "· $revisionPrefix $shortSha",
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText.copy(alpha = 0.85f),
                        )
                    }
                    if (!countText.isNullOrBlank()) {
                        Text(
                            text = "· $countText",
                            style = MaterialTheme.typography.labelSmall,
                            color = secondaryText.copy(alpha = 0.85f),
                        )
                    }
                }
                if (!isInstalled && !syncing) {
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(accentTint.copy(alpha = 0.14f))
                            .clickable(onClick = onDownloadClick)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = downloadLabel,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = accentTint,
                        )
                    }
                }
                if (errorText != null) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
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
