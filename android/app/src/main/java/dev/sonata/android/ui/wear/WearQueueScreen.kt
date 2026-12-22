package dev.sonata.android.ui.wear

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.itemsIndexed
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalWearStrings
import dev.sonata.android.viewmodel.AuthUiState
import dev.sonata.android.viewmodel.PlaybackUiState

@Composable
internal fun WearQueueScreen(
    playbackState: PlaybackUiState,
    authState: AuthUiState,
    onJumpToQueueIndex: (Int) -> Unit,
    onRefreshLibrary: () -> Unit,
    onOpenPhoneSync: () -> Unit,
) {
    val strings = LocalWearStrings.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        edgeButton = {
            EdgeButton(
                onClick = onRefreshLibrary,
                buttonSize = EdgeButtonSize.Small,
                modifier = Modifier.scrollable(
                    state = listState,
                    orientation = Orientation.Vertical,
                    reverseDirection = true,
                    overscrollEffect = rememberOverscrollEffect(),
                ),
            ) {
                Text(text = strings.refreshLibraryAction, maxLines = 1)
            }
        },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(listState),
        ) {
            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(text = strings.queueHeader)
                }
            }

            if (playbackState.queue.isEmpty()) {
                item(key = "wear_q_empty") {
                    Text(
                        text = strings.queueEmptyText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                itemsIndexed(
                    items = playbackState.queue.take(30),
                    key = { index, track -> "wear_q_${index}_${track.id}" },
                ) { index, track ->
                    WearTrackRow(
                        track = track,
                        isActive = index == playbackState.queueIndex,
                        transformationSpec = transformationSpec,
                        onClick = { onJumpToQueueIndex(index) },
                    )
                }
            }

            item {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(text = strings.accountHeader)
                }
            }

            item(key = "wear_account_status") {
                val accountLabel = if (authState.signedIn) {
                    strings.signedInAs(authState.accountProfile?.name ?: "YouTube Music")
                } else {
                    strings.guestModeHint
                }
                Text(
                    text = accountLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            item(key = "wear_phone_sync") {
                WearActionRow(
                    title = strings.syncFromPhoneAction,
                    icon = SonataIcons.Person,
                    highlighted = !authState.signedIn,
                    transformationSpec = transformationSpec,
                    onClick = onOpenPhoneSync,
                )
            }
        }
    }
}
