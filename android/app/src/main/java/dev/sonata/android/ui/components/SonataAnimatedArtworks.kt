package dev.sonata.android.ui.components

import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.sonata.android.LocalAnimatedArtwork
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.R
import dev.sonata.android.ui.player.BundledMotionBackground
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Zero-recomposition scroll state tracker updated by scrollable list containers.
 *
 * Read synchronously inside [dev.sonata.android.ui.player.CardCanvasSurface] and
 * [BundledMotionBackground] without triggering Compose recomposition or churn on swipe start/stop.
 */
object ScrollActivityTracker {
    private val activeLists = MutableStateFlow(0)
    val isScrolling = activeLists.map { it > 0 }.distinctUntilChanged()

    fun setScrolling(active: Boolean) {
        activeLists.update { count -> if (active) count + 1 else (count - 1).coerceAtLeast(0) }
    }
}

@Composable
private fun FlowStationArtwork(
    @DrawableRes posterRes: Int,
    @RawRes motionRawRes: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val motionEnabled = !LocalReduceAnimation.current && LocalAnimatedArtwork.current
    val posterRequest = remember(context, posterRes) {
        ImageRequest.Builder(context)
            .data(posterRes)
            .size(540, 720)
            .crossfade(false)
            .build()
    }
    Box(modifier = modifier.fillMaxSize().clipToBounds()) {
        AsyncImage(
            model = posterRequest,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (motionEnabled) {
            BundledMotionBackground(
                rawRes = motionRawRes,
                isActive = true,
                fallbackAspect = 0.75f,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Animated personal station artwork backed by Sonata studio Motion Art and a matching WebP poster.
 */
@Composable
fun SonataPersonalStationArt(
    @Suppress("UNUSED_PARAMETER") title: String,
    modifier: Modifier = Modifier,
) {
    FlowStationArtwork(
        posterRes = R.drawable.station_poster_personal,
        motionRawRes = R.raw.station_motion_personal,
        modifier = modifier,
    )
}

/**
 * Animated discovery station artwork backed by Sonata studio Motion Art and a matching WebP poster.
 */
@Composable
fun SonataDiscoveryStationArt(
    modifier: Modifier = Modifier,
) {
    FlowStationArtwork(
        posterRes = R.drawable.station_poster_discovery,
        motionRawRes = R.raw.station_motion_discovery,
        modifier = modifier,
    )
}

