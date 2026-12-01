/*
 * Shared Android UI navigation tab, playback clock state, pinned/saved collection entries,
 * and self-hosted server browser models.
 */
package dev.sonata.android

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import uniffi.sonata_android.AndroidHomeCard
import uniffi.sonata_android.AndroidPlaylist
import uniffi.sonata_android.AndroidServerLibrary
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidServerSearchResult
import uniffi.sonata_android.AndroidTrack

enum class AndroidTab { Home, Explore, Radio, Library, Search }

@Stable
class PlaybackClockState {
    var positionMs: Long by mutableLongStateOf(0L)
        internal set
    var sampledAtNanos: Long by mutableLongStateOf(0L)
        internal set
    var durationMs: Long by mutableLongStateOf(0L)
        internal set
    var seekDiscontinuity: Long by mutableLongStateOf(0L)
        internal set

    internal fun sync(
        positionMs: Long,
        durationMs: Long,
        sampledAtNanos: Long = System.nanoTime(),
    ) {
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = durationMs.coerceAtLeast(0L)
        if (kotlin.math.abs(safePos - this.positionMs) < 15L &&
            (safeDur <= 0L || this.durationMs == safeDur) &&
            sampledAtNanos - this.sampledAtNanos < 150_000_000L
        ) {
            return
        }
        Snapshot.withMutableSnapshot {
            this.positionMs = safePos
            this.sampledAtNanos = sampledAtNanos
            if (safeDur > 0L && this.durationMs != safeDur) {
                this.durationMs = safeDur
            }
        }
    }

    internal fun onSeek(
        positionMs: Long,
        sampledAtNanos: Long = System.nanoTime(),
    ) {
        val safePos = positionMs.coerceAtLeast(0L)
        Snapshot.withMutableSnapshot {
            this.positionMs = safePos
            this.sampledAtNanos = sampledAtNanos
            this.seekDiscontinuity += 1L
        }
    }

    internal fun resetForTrack(
        durationMs: Long,
        sampledAtNanos: Long = System.nanoTime(),
    ) {
        val safeDur = durationMs.coerceAtLeast(0L)
        Snapshot.withMutableSnapshot {
            this.positionMs = 0L
            this.sampledAtNanos = sampledAtNanos
            this.durationMs = safeDur
            this.seekDiscontinuity += 1L
        }
    }
}

@Immutable
data class PinnedCollectionEntry(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val coverUrl: String? = null,
    val kindLabel: String = "",
    val isAlbum: Boolean = false,
    val pinnedAtMs: Long = 0L,
)

@Immutable
data class SavedExternalPlaylist(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val coverUrl: String? = null,
    val kindLabel: String = "",
    val savedAtMs: Long = 0L,
)

internal fun isSelfHostedId(id: String?): Boolean {
    if (id.isNullOrBlank()) return false
    return id.startsWith("jellyfin:") ||
        id.startsWith("subsonic:") ||
        id.startsWith("smb:") ||
        id.startsWith("webdav:")
}

internal fun selfHostedKindTag(id: String?): String? = when {
    id == null -> null
    id.startsWith("jellyfin:") -> "JFN"
    id.startsWith("subsonic:") -> "SUB"
    id.startsWith("smb:") -> "SMB"
    id.startsWith("webdav:") -> "DAV"
    else -> null
}

@Immutable
data class ServerSourceSummary(
    val serverId: String,
    val albums: List<AndroidHomeCard> = emptyList(),
    val playlists: List<AndroidPlaylist> = emptyList(),
    val artists: List<AndroidHomeCard> = emptyList(),
    val tracks: List<AndroidTrack> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

@Immutable
data class ServerBrowserState(
    val activeServer: AndroidServerProfile? = null,
    val libraries: List<AndroidServerLibrary> = emptyList(),
    val selectedLibraryId: String? = null,
    val playlists: List<AndroidPlaylist> = emptyList(),
    val albums: List<AndroidHomeCard> = emptyList(),
    val artists: List<AndroidHomeCard> = emptyList(),
    val selectedArtistName: String? = null,
    val artistAlbums: List<AndroidHomeCard> = emptyList(),
    val webdavPathStack: List<Pair<String?, String>> = emptyList(),
    val webdavFolders: List<AndroidServerLibrary> = emptyList(),
    val webdavTracks: List<AndroidTrack> = emptyList(),
    val serverSearchQuery: String = "",
    val serverSearchResult: AndroidServerSearchResult? = null,
    val loading: Boolean = false,
    val testingConnection: Boolean = false,
    val testResultMessage: String? = null,
    val testResultIsError: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
)
