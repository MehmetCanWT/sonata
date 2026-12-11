package dev.sonata.android.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.sonata.android.PlaybackAudioBridge
import dev.sonata.android.PlaybackQueueBridge

/**
 * Internal (`exported = false`) broadcast receiver handling playback control taps
 * from Sonata home-screen widgets.
 */
class SonataWidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val trackControl = when (action) {
            ACTION_LIKE -> WidgetControl.LIKE
            ACTION_SHUFFLE -> WidgetControl.SHUFFLE
            ACTION_REPEAT -> WidgetControl.REPEAT
            else -> null
        }
        if (trackControl != null) {
            val trackId = intent.getStringExtra(EXTRA_TRACK_ID)?.takeIf { it.isNotBlank() } ?: return
            PlaybackQueueBridge.onWidgetTrackAction?.invoke(trackControl, trackId)
            return
        }

        if (PlaybackQueueBridge.hasActiveCallbacks()) {
            when (action) {
                ACTION_PLAY_PAUSE -> PlaybackQueueBridge.onTogglePlayPause()
                ACTION_NEXT -> PlaybackQueueBridge.onSkipNext()
                ACTION_PREVIOUS -> PlaybackQueueBridge.onSkipPrevious()
            }
        } else if (action == ACTION_PLAY_PAUSE || action == ACTION_NEXT || action == ACTION_PREVIOUS) {
            PlaybackAudioBridge.dispatchWidgetAction(action)
        }
    }

    companion object {
        const val ACTION_PLAY_PAUSE = "dev.sonata.android.widget.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "dev.sonata.android.widget.ACTION_NEXT"
        const val ACTION_PREVIOUS = "dev.sonata.android.widget.ACTION_PREVIOUS"

        internal const val ACTION_LIKE = "dev.sonata.android.widget.ACTION_LIKE"
        internal const val ACTION_SHUFFLE = "dev.sonata.android.widget.ACTION_SHUFFLE"
        internal const val ACTION_REPEAT = "dev.sonata.android.widget.ACTION_REPEAT"
        internal const val EXTRA_TRACK_ID = "dev.sonata.android.widget.EXTRA_TRACK_ID"

        const val EXTRA_OPEN_NOW_PLAYING = "dev.sonata.android.widget.EXTRA_OPEN_NOW_PLAYING"
    }
}
