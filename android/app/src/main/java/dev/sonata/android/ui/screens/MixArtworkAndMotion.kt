/*
 * Localized permanent Mix cover art + seamless Apple Music-style looping Motion Art player
 * for Sonata's 8 personalized mixes (Basic, Crimson Reliquary, and Material 3 themes).
 *
 * Performance & safety:
 * - Static covers load asynchronously via Coil AsyncImage with explicit target-size downsampling
 *   (zero main-thread ImageDecoder stalls).
 * - Looping Motion Art ExoPlayer initializes after a brief frame settle so screen transitions stay
 *   60fps, and binds TextureView directly without installing a competing SurfaceTextureListener.
 */
package dev.sonata.android.ui.screens

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.sonata.android.R
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.resolveEffectiveLanguageCode
import dev.sonata.android.ui.player.BundledMotionBackground
import uniffi.sonata_android.AndroidMixKind
import uniffi.sonata_android.AndroidPersonalMix
import java.util.Locale

internal fun resolveMixSlug(mix: AndroidPersonalMix): String = when (mix.id.trim().lowercase(Locale.ROOT)) {
    "on_repeat" -> "on_repeat"
    "forgotten" -> "forgotten"
    "discovery" -> "discovery"
    "time_of_day" -> "time_of_day"
    "daily_1", "cluster:0" -> "daily_1"
    "daily_2", "cluster:1" -> "daily_2"
    "chill_focus" -> "chill_focus"
    "energy_boost" -> "energy_boost"
    else -> when (mix.kind) {
        AndroidMixKind.ON_REPEAT -> "on_repeat"
        AndroidMixKind.FORGOTTEN_FAVORITES -> "forgotten"
        AndroidMixKind.DISCOVERY -> "discovery"
        AndroidMixKind.TIME_OF_DAY -> "time_of_day"
        AndroidMixKind.TASTE_CLUSTER -> "daily_1"
        AndroidMixKind.CHILL_FOCUS -> "chill_focus"
        AndroidMixKind.ENERGY_BOOST -> "energy_boost"
    }
}

@DrawableRes
internal fun resolveMixCoverDrawableRes(
    mix: AndroidPersonalMix,
    appLanguage: AppLanguage,
    locale: Locale = Locale.getDefault(),
): Int {
    val slug = resolveMixSlug(mix)
    val lang = resolveEffectiveLanguageCode(appLanguage, locale)
    return when (slug) {
        "on_repeat" -> when (lang) {
            "tr" -> R.drawable.mix_cover_on_repeat_tr
            "ru" -> R.drawable.mix_cover_on_repeat_ru
            else -> R.drawable.mix_cover_on_repeat_en
        }
        "forgotten" -> when (lang) {
            "tr" -> R.drawable.mix_cover_forgotten_tr
            "ru" -> R.drawable.mix_cover_forgotten_ru
            else -> R.drawable.mix_cover_forgotten_en
        }
        "discovery" -> when (lang) {
            "tr" -> R.drawable.mix_cover_discovery_tr
            "ru" -> R.drawable.mix_cover_discovery_ru
            else -> R.drawable.mix_cover_discovery_en
        }
        "time_of_day" -> when (lang) {
            "tr" -> R.drawable.mix_cover_time_of_day_tr
            "ru" -> R.drawable.mix_cover_time_of_day_ru
            else -> R.drawable.mix_cover_time_of_day_en
        }
        "daily_1" -> when (lang) {
            "tr" -> R.drawable.mix_cover_daily_1_tr
            "ru" -> R.drawable.mix_cover_daily_1_ru
            else -> R.drawable.mix_cover_daily_1_en
        }
        "daily_2" -> when (lang) {
            "tr" -> R.drawable.mix_cover_daily_2_tr
            "ru" -> R.drawable.mix_cover_daily_2_ru
            else -> R.drawable.mix_cover_daily_2_en
        }
        "chill_focus" -> when (lang) {
            "tr" -> R.drawable.mix_cover_chill_focus_tr
            "ru" -> R.drawable.mix_cover_chill_focus_ru
            else -> R.drawable.mix_cover_chill_focus_en
        }
        else -> when (lang) {
            "tr" -> R.drawable.mix_cover_energy_boost_tr
            "ru" -> R.drawable.mix_cover_energy_boost_ru
            else -> R.drawable.mix_cover_energy_boost_en
        }
    }
}

@RawRes
internal fun resolveMixMotionRawRes(mix: AndroidPersonalMix): Int = when (resolveMixSlug(mix)) {
    "on_repeat" -> R.raw.mix_motion_on_repeat
    "forgotten" -> R.raw.mix_motion_forgotten
    "discovery" -> R.raw.mix_motion_discovery
    "time_of_day" -> R.raw.mix_motion_time_of_day
    "daily_1" -> R.raw.mix_motion_daily_1
    "daily_2" -> R.raw.mix_motion_daily_2
    "chill_focus" -> R.raw.mix_motion_chill_focus
    else -> R.raw.mix_motion_energy_boost
}

internal fun resolveMixTintColors(mix: AndroidPersonalMix): Pair<Color, Color> = when (resolveMixSlug(mix)) {
    "on_repeat" -> Color(0xFF3E1A6B) to Color(0xFF7B1B4B)
    "forgotten" -> Color(0xFF124149) to Color(0xFF6B481B)
    "discovery" -> Color(0xFF172356) to Color(0xFF6A1B56)
    "time_of_day" -> Color(0xFF1A2954) to Color(0xFF6B432C)
    "daily_1" -> Color(0xFF142A54) to Color(0xFF284166)
    "daily_2" -> Color(0xFF4F1323) to Color(0xFF5D4325)
    "chill_focus" -> Color(0xFF13423A) to Color(0xFF362A56)
    else -> Color(0xFF5C2812) to Color(0xFF6A164B)
}

internal fun buildMixCoverRequest(
    context: Context,
    @DrawableRes coverRes: Int,
    targetPx: Int,
): ImageRequest = ImageRequest.Builder(context)
    .data(coverRes)
    .size(targetPx, targetPx)
    .crossfade(false)
    .build()

/**
 * Renders the permanent localized cover asynchronously via Coil and, when [playMotion] is enabled,
 * seamlessly cross-fades into the bundled Apple Music-style looping Motion Art video (`res/raw`).
 *
 * Audio track is disabled and volume is muted so playback never requests audio focus or ducks music.
 */
@Composable
internal fun MixMotionArtworkSurface(
    mix: AndroidPersonalMix,
    appLanguage: AppLanguage,
    contentDescription: String,
    playMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val coverRes = remember(mix.id, mix.kind, appLanguage) {
        resolveMixCoverDrawableRes(mix, appLanguage)
    }
    val rawRes = remember(mix.id, mix.kind) { resolveMixMotionRawRes(mix) }
    val coverRequest = remember(context, coverRes) {
        buildMixCoverRequest(context, coverRes, targetPx = 1024)
    }

    Box(modifier = modifier) {
        AsyncImage(
            model = coverRequest,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )

        if (playMotion) {
            BundledMotionBackground(
                rawRes = rawRes,
                isActive = true,
                settleDelayMs = 140L,
                fallbackAspect = 720f / 840f,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
