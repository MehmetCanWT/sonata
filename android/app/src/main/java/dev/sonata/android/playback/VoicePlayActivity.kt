package dev.sonata.android.playback

import android.app.Activity
import android.app.SearchManager
import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dev.sonata.android.data.SonataPreferences

/**
 * Translucent, lock-screen-compatible handler for `android.media.action.MEDIA_PLAY_FROM_SEARCH`.
 *
 * Forwards the spoken query and voice extras directly to Sonata's active `MediaLibrarySession`
 * via `RequestMetadata` so failed lookups preserve the current queue instead of clearing it.
 */
class VoicePlayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val query = intent?.getStringExtra(SearchManager.QUERY)?.trim().orEmpty()
        val extras = VoiceSearch.extrasOf(intent?.extras)
        val app = applicationContext
        val theme = runCatching { SonataPreferences(app).ensureLoadedState().designTheme }
            .getOrDefault(dev.sonata.android.data.DesignTheme.BASIC)
        val targetService = PlaybackServices.target(app, theme)
        val future = MediaController.Builder(app, SessionToken(app, ComponentName(app, targetService))).buildAsync()
        future.addListener(
            {
                val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
                val item = MediaItem.Builder()
                    .setRequestMetadata(
                        MediaItem.RequestMetadata.Builder()
                            .setSearchQuery(query)
                            .setExtras(extras)
                            .build(),
                    )
                    .build()
                controller.setMediaItem(item)
                controller.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (isPlaying) controller.release()
                    }
                })
                Handler(app.mainLooper).postDelayed({ runCatching { controller.release() } }, 20_000L)
            },
            ContextCompat.getMainExecutor(app),
        )
        finish()
    }
}
