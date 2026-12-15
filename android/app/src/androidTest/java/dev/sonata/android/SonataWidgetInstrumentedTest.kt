package dev.sonata.android

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.widget.SonataWidgetActionReceiver
import dev.sonata.android.widget.SonataWidgetUpdater
import dev.sonata.android.widget.WidgetControl
import dev.sonata.android.widget.WidgetFace
import dev.sonata.android.widget.WidgetInstanceConfig
import dev.sonata.android.widget.WidgetPlaybackSnapshot
import dev.sonata.android.widget.WidgetStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class SonataWidgetInstrumentedTest {
    @Test
    fun launcherInflatesEveryFaceAndReappliesTransportControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val track = WidgetPlaybackSnapshot(
            trackId = "test", title = "Принцесса (hoodtrap)", artist = "Sonata",
            previousLyric = "Previous line", lyricLine = "Current line", nextLyric = "Next line",
        )
        instrumentation.runOnMainSync {
            val density = context.resources.displayMetrics.density
            for (style in WidgetStyle.entries) {
                val face = WidgetFace.forStyle(style)
                val options = Bundle().apply {
                    putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES,
                        arrayListOf(SizeF(face.width.toFloat(), face.height.toFloat())))
                }
                val config = WidgetInstanceConfig(WidgetTheme.LIQUID_GLASS, style)
                val root = SonataWidgetUpdater.buildRemoteViews(context, 27, options, config, track, null)
                    .apply(context, FrameLayout(context))
                val width = (face.width * density).toInt()
                val height = (face.height * density).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                assertFalse(root.findViewById<View>(R.id.widget_artwork).isClickable)
                val cover = root.findViewById<View>(R.id.widget_open_player)
                assertTrue(cover.isClickable)
                if (style == WidgetStyle.APPLE_CONTROL) {
                    val lyrics = root.findViewById<View>(R.id.widget_lyrics)
                    assertEquals(View.VISIBLE, lyrics.visibility)
                    val activeLine = root.findViewById<TextView>(R.id.widget_lyric_current)
                    assertEquals("Current line", activeLine.text.toString())
                    SonataWidgetUpdater.buildRemoteViews(
                        context, 27, options, config, track.copy(lyricLine = "Next line"), null,
                    ).reapply(context, root)
                    assertEquals("Next line", activeLine.text.toString())
                }
                for ((control, center) in face.centers) {
                    val target = root.findViewById<View>(control.id)
                    assertEquals(View.VISIBLE, target.visibility)
                    assertTrue(target.isClickable)
                    assertNull(target.background)
                    assertNull(target.foreground)
                    assertFalse(target.contentDescription.isNullOrBlank())
                    assertTrue(target.left <= center.first * density && target.right > center.first * density)
                    assertTrue(target.top <= center.second * density && target.bottom > center.second * density)
                }

                SonataWidgetUpdater.buildRemoteViews(context, 27, options, config, WidgetPlaybackSnapshot(), null)
                    .reapply(context, root)
                assertEquals(View.VISIBLE, root.findViewById<View>(WidgetControl.PLAY.id).visibility)
                assertEquals(View.GONE, root.findViewById<View>(WidgetControl.LIKE.id).visibility)
            }
        }
    }

    @Test
    fun trackControlsDispatchToPlaybackWithoutStartingAnActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val receiver = SonataWidgetActionReceiver()
        val calls = mutableListOf<Pair<WidgetControl, String>>()
        val coordinator = AudioPipelineCoordinator.shared
        val previous = coordinator.queueCallbacks
        try {
            coordinator.updateQueueCallbacks {
                it.copy(onWidgetTrackAction = { control, trackId -> calls += control to trackId })
            }
            instrumentation.runOnMainSync {
                for (action in listOf(
                    SonataWidgetActionReceiver.ACTION_LIKE,
                    SonataWidgetActionReceiver.ACTION_SHUFFLE,
                    SonataWidgetActionReceiver.ACTION_REPEAT,
                )) {
                    receiver.onReceive(context, Intent(action).putExtra(SonataWidgetActionReceiver.EXTRA_TRACK_ID, "track"))
                }
                receiver.onReceive(context, Intent(SonataWidgetActionReceiver.ACTION_LIKE))
            }
            assertEquals(
                listOf(WidgetControl.LIKE, WidgetControl.SHUFFLE, WidgetControl.REPEAT).map { it to "track" },
                calls,
            )
        } finally {
            coordinator.setQueueCallbacks(previous)
        }
    }


    @Test
    fun tallPortraitUsesTheEntireHostAndMovesControlsWithTheFooter() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val options = Bundle().apply {
            putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(SizeF(188f, 530f)))
        }
        instrumentation.runOnMainSync {
            val root = SonataWidgetUpdater.buildRemoteViews(
                context, 27, options,
                WidgetInstanceConfig(WidgetTheme.LIQUID_GLASS, WidgetStyle.PORTRAIT_COVER),
                WidgetPlaybackSnapshot(trackId = "track"), null,
            ).apply(context, FrameLayout(context))
            val density = context.resources.displayMetrics.density
            val width = (188f * density).toInt()
            val height = (530f * density).toInt()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            val face = root.findViewById<View>(R.id.widget_face)
            assertTrue(kotlin.math.abs(height - face.height) <= 1)
            val play = root.findViewById<View>(WidgetControl.PLAY.id)
            assertTrue(play.top > height * 0.8f)
            assertTrue(play.bottom <= height)
            assertTrue(root.findViewById<View>(R.id.widget_open_player).bottom < play.top)
        }
    }

    @Test
    fun allWidgetsFillResizedOneUiHostsAndAlignControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val cases = listOf(
            WidgetStyle.APPLE_CONTROL to SizeF(406f, 218f),
            WidgetStyle.PORTRAIT_COVER to SizeF(188f, 530f),
            WidgetStyle.PORTRAIT_COVER to SizeF(235f, 336f),
            WidgetStyle.STACKED_AMBER to SizeF(406f, 336f),
            WidgetStyle.STACKED_AMBER to SizeF(235f, 336f),
        )
        instrumentation.runOnMainSync {
            val density = context.resources.displayMetrics.density
            for ((style, size) in cases) {
                val options = Bundle().apply {
                    putParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, arrayListOf(size))
                }
                val root = SonataWidgetUpdater.buildRemoteViews(
                    context, 27, options,
                    WidgetInstanceConfig(WidgetTheme.LIQUID_GLASS, style),
                    WidgetPlaybackSnapshot(trackId = "track", title = "Title", artist = "Artist"), null,
                ).apply(context, FrameLayout(context))
                val width = (size.width * density).toInt()
                val height = (size.height * density).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                val faceView = root.findViewById<View>(R.id.widget_face)
                assertTrue(
                    "Width mismatch for $style at $size: host=$width face=${faceView.width}",
                    abs(width - faceView.width) <= 1,
                )
                assertTrue(
                    "Height mismatch for $style at $size: host=$height face=${faceView.height}",
                    abs(height - faceView.height) <= 1,
                )
                val layout = WidgetFace.forStyle(style).layout(size.width, size.height)
                for ((control, center) in layout.centers) {
                    val target = root.findViewById<View>(control.id)
                    assertEquals(View.VISIBLE, target.visibility)
                    assertTrue(target.isClickable)
                    assertNull(target.background)
                    assertNull(target.foreground)
                    assertTrue(
                        "$control out of bounds for $style at $size: target=[${target.left},${target.top},${target.right},${target.bottom}] host=${width}x${height} face=${faceView.width}x${faceView.height}",
                        target.left >= 0 &&
                            target.top >= 0 &&
                            target.right <= maxOf(width, faceView.width) + 1 &&
                            target.bottom <= maxOf(height, faceView.height) + 1,
                    )
                    val cx = center.first * layout.scale * density
                    val cy = center.second * layout.scale * density
                    assertTrue(target.left <= cx && target.right > cx)
                    assertTrue(target.top <= cy && target.bottom > cy)
                }
            }
        }
    }
}
