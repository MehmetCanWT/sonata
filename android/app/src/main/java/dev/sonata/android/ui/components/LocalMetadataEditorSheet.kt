/*
 * Modal editor for local audio file tags and embedded front cover art (backed by Rust `lofty`).
 */
package dev.sonata.android.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.sonata.android.ui.i18n.LocalSonataStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidLocalTrackTags
import uniffi.sonata_android.AndroidTrack

@Composable
fun LocalMetadataEditorDialog(
    track: AndroidTrack,
    onLoadTags: suspend (AndroidTrack) -> AndroidLocalTrackTags?,
    onSaveTags: suspend (
        track: AndroidTrack,
        tags: AndroidLocalTrackTags,
        coverBytes: ByteArray?,
        removeCover: Boolean,
    ) -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    val strings = LocalSonataStrings.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var loading by remember(track.id) { mutableStateOf(true) }
    var saving by remember(track.id) { mutableStateOf(false) }
    var title by remember(track.id) { mutableStateOf(track.title) }
    var artist by remember(track.id) { mutableStateOf(track.artist) }
    var album by remember(track.id) { mutableStateOf(track.album) }
    var albumArtist by remember(track.id) { mutableStateOf("") }
    var year by remember(track.id) { mutableStateOf("") }
    var genre by remember(track.id) { mutableStateOf("") }
    var trackNumber by remember(track.id) { mutableStateOf("") }
    var comment by remember(track.id) { mutableStateOf("") }
    var hasCover by remember(track.id) { mutableStateOf(false) }
    var pendingCoverBytes by remember(track.id) { mutableStateOf<ByteArray?>(null) }
    var removeCover by remember(track.id) { mutableStateOf(false) }
    var discNumber by remember(track.id) { mutableStateOf<UInt?>(null) }
    var errorText by remember(track.id) { mutableStateOf<String?>(null) }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    }.getOrNull()
                }
                if (bytes != null && bytes.isNotEmpty()) {
                    pendingCoverBytes = bytes
                    removeCover = false
                    hasCover = true
                }
            }
        }
    }

    LaunchedEffect(track.id) {
        loading = true
        val loaded = onLoadTags(track)
        if (loaded != null) {
            title = loaded.title.ifBlank { track.title }
            artist = loaded.artist.ifBlank { track.artist }
            album = loaded.album.ifBlank { track.album }
            albumArtist = loaded.albumArtist
            year = loaded.year?.toString().orEmpty()
            genre = loaded.genre
            trackNumber = loaded.trackNumber?.toString().orEmpty()
            discNumber = loaded.discNumber
            comment = loaded.comment
            hasCover = loaded.hasCover
        } else {
            errorText = strings.metadataReadFailed
        }
        loading = false
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(strings.editLocalMetadata) },
        text = {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.padding(16.dp).size(28.dp))
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!errorText.isNullOrBlank()) {
                        Text(errorText.orEmpty())
                    }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(strings.metadataTitle) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = artist,
                        onValueChange = { artist = it },
                        label = { Text(strings.metadataArtist) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = album,
                        onValueChange = { album = it },
                        label = { Text(strings.metadataAlbum) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = albumArtist,
                        onValueChange = { albumArtist = it },
                        label = { Text(strings.metadataAlbumArtist) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = year,
                            onValueChange = { year = it.filter(Char::isDigit).take(4) },
                            label = { Text(strings.metadataYear) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = trackNumber,
                            onValueChange = { trackNumber = it.filter(Char::isDigit).take(4) },
                            label = { Text(strings.metadataTrackNumber) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = genre,
                        onValueChange = { genre = it },
                        label = { Text(strings.metadataGenre) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = comment,
                        onValueChange = { comment = it },
                        label = { Text(strings.metadataComment) },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { imagePicker.launch("image/*") },
                            enabled = !saving,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(strings.metadataChooseCover)
                        }
                        if (hasCover) {
                            OutlinedButton(
                                onClick = {
                                    pendingCoverBytes = null
                                    removeCover = true
                                    hasCover = false
                                },
                                enabled = !saving,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(strings.metadataRemoveCover)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !loading && !saving,
                onClick = {
                    saving = true
                    errorText = null
                    val updated = AndroidLocalTrackTags(
                        title = title.trim(),
                        artist = artist.trim(),
                        album = album.trim(),
                        albumArtist = albumArtist.trim(),
                        genre = genre.trim(),
                        year = year.toUIntOrNull(),
                        trackNumber = trackNumber.toUIntOrNull(),
                        discNumber = discNumber,
                        comment = comment.trim(),
                        hasCover = hasCover,
                    )
                    scope.launch {
                        onSaveTags(track, updated, pendingCoverBytes, removeCover)
                            .onSuccess { onDismiss() }
                            .onFailure { err ->
                                errorText = err.message ?: strings.metadataSaveFailed
                                saving = false
                            }
                    }
                },
            ) {
                Text(strings.save)
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) {
                Text(strings.cancel)
            }
        },
    )
}
