/*
 * Animated mood cover artwork backed by ImageDecoder + AnimatedImageDrawable (WebP)
 * with static poster placeholder, Dispatchers.IO decoding, and lifecycle pause/resume.
 */
package dev.sonata.android.ui.components

import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.annotation.RawRes
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.sonata.android.LocalReduceAnimation
import dev.sonata.android.R
import dev.sonata.android.ui.TopPickMood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

private data class MoodArtworkAssets(
    @param:DrawableRes val posterResId: Int,
    @param:RawRes val rawWebpResId: Int,
)

private val ALL_MOOD_ASSETS = arrayOf(
    MoodArtworkAssets(R.drawable.mood_energy, R.raw.mood_energy),
    MoodArtworkAssets(R.drawable.mood_workout, R.raw.mood_workout),
    MoodArtworkAssets(R.drawable.mood_party, R.raw.mood_party),
    MoodArtworkAssets(R.drawable.mood_feel_good, R.raw.mood_feel_good),
    MoodArtworkAssets(R.drawable.mood_romance, R.raw.mood_romance),
    MoodArtworkAssets(R.drawable.mood_relax, R.raw.mood_relax),
    MoodArtworkAssets(R.drawable.mood_focus, R.raw.mood_focus),
    MoodArtworkAssets(R.drawable.mood_blue, R.raw.mood_blue),
    MoodArtworkAssets(R.drawable.mood_heartbreak, R.raw.mood_heartbreak),
    MoodArtworkAssets(R.drawable.mood_sleep, R.raw.mood_sleep),
    MoodArtworkAssets(R.drawable.mood_commute, R.raw.mood_commute),
    MoodArtworkAssets(R.drawable.mood_gaming, R.raw.mood_gaming),
    MoodArtworkAssets(R.drawable.mood_festive, R.raw.mood_festive),
    MoodArtworkAssets(R.drawable.mood_hiphop, R.raw.mood_hiphop),
    MoodArtworkAssets(R.drawable.mood_rock, R.raw.mood_rock),
    MoodArtworkAssets(R.drawable.mood_pop, R.raw.mood_pop),
)

private val RADIO_MOOD_ASSETS = mapOf(
    TopPickMood.ENERGY to MoodArtworkAssets(R.drawable.radio_mood_energy, R.raw.radio_mood_energy),
    TopPickMood.RELAX to MoodArtworkAssets(R.drawable.radio_mood_relax, R.raw.radio_mood_relax),
    TopPickMood.FEEL_GOOD to MoodArtworkAssets(R.drawable.radio_mood_feel_good, R.raw.radio_mood_feel_good),
    TopPickMood.BLUE to MoodArtworkAssets(R.drawable.radio_mood_blue, R.raw.radio_mood_blue),
    TopPickMood.FOCUS to MoodArtworkAssets(R.drawable.radio_mood_focus, R.raw.radio_mood_focus),
    TopPickMood.HEARTBREAK to MoodArtworkAssets(R.drawable.radio_mood_heartbreak, R.raw.radio_mood_heartbreak),
    TopPickMood.ROMANCE to MoodArtworkAssets(R.drawable.radio_mood_romance, R.raw.radio_mood_romance),
)

private fun resolveMoodArtworkAssets(titleOrId: String, slotIndex: Int = -1): MoodArtworkAssets {
    val norm = titleOrId.trim().lowercase(Locale.ROOT)
    return when {
        "energ" in norm || "enerji" in norm || "энерг" in norm || "patlama" in norm -> ALL_MOOD_ASSETS[0]
        "workout" in norm || "antrenman" in norm || "egzersiz" in norm || "fitness" in norm ||
            "тренир" in norm || "спорт" in norm -> ALL_MOOD_ASSETS[1]
        "party" in norm || "parti" in norm || "вечерин" in norm -> ALL_MOOD_ASSETS[2]
        "commute" in norm || "yolculuk" in norm || "işe gidip" in norm || "дорог" in norm -> ALL_MOOD_ASSETS[10]
        "gaming" in norm || "oyun" in norm || "игр" in norm -> ALL_MOOD_ASSETS[11]
        "hanukkah" in norm || "holiday" in norm || "festiv" in norm || "christmas" in norm ||
            "bayram" in norm || "yılbaşı" in norm || "праздн" in norm -> ALL_MOOD_ASSETS[12]
        "hip" in norm || "rap" in norm || "trap" in norm || "r&b" in norm -> ALL_MOOD_ASSETS[13]
        "rock" in norm || "metal" in norm || "indie" in norm || "punk" in norm || "рок" in norm -> ALL_MOOD_ASSETS[14]
        "pop" in norm || "dance" in norm || "elektronik" in norm || "electronic" in norm ||
            "edm" in norm || "поп" in norm -> ALL_MOOD_ASSETS[15]
        "feel good" in norm || "feel_good" in norm || "iyi hisset" in norm || "havam" in norm ||
            "хорош" in norm -> ALL_MOOD_ASSETS[3]
        "romanc" in norm || "romant" in norm || "романт" in norm || "love" in norm || "aşk" in norm -> ALL_MOOD_ASSETS[4]
        "relax" in norm || "chill" in norm || "rahatla" in norm || "dinlen" in norm || "gevşe" in norm ||
            "расслаб" in norm || "отдых" in norm || "спокой" in norm -> ALL_MOOD_ASSETS[5]
        "focus" in norm || "odak" in norm || "konsantr" in norm || "концентр" in norm ||
            "фокус" in norm || "study" in norm -> ALL_MOOD_ASSETS[6]
        "heartbreak" in norm || "kalp" in norm || "ayrılık" in norm || "разбит" in norm -> ALL_MOOD_ASSETS[8]
        "blue" in norm || "sad" in norm || "hüzün" in norm || "üzgün" in norm ||
            "груст" in norm || "печал" in norm -> ALL_MOOD_ASSETS[7]
        "sleep" in norm || "uyku" in norm || "сон" in norm || "ночь" in norm -> ALL_MOOD_ASSETS[9]
        else -> {
            val idx = if (slotIndex >= 0) {
                slotIndex % ALL_MOOD_ASSETS.size
            } else {
                (titleOrId.hashCode() and Int.MAX_VALUE) % ALL_MOOD_ASSETS.size
            }
            ALL_MOOD_ASSETS[idx]
        }
    }
}

/**
 * Renders bespoke mood cover artwork, decoding and looping an animated WebP drawable on
 * [Dispatchers.IO] when [animated] is enabled and [LocalReduceAnimation] is false.
 */
@Composable
fun MoodCoverArtwork(
    titleOrId: String,
    animated: Boolean = true,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    slotIndex: Int = -1,
) {
    val assets = remember(titleOrId, slotIndex) { resolveMoodArtworkAssets(titleOrId, slotIndex) }
    AnimatedWebpPosterView(
        assets = assets,
        animated = animated,
        modifier = modifier,
        contentDescription = contentDescription,
    )
}

/**
 * Renders dedicated animated station artwork for the Radio & Mixes mood stations.
 */
@Composable
internal fun RadioMoodStationArtwork(
    mood: TopPickMood,
    animated: Boolean = true,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
) {
    val assets = remember(mood) {
        RADIO_MOOD_ASSETS[mood] ?: ALL_MOOD_ASSETS[mood.ordinal % ALL_MOOD_ASSETS.size]
    }
    AnimatedWebpPosterView(
        assets = assets,
        animated = animated,
        modifier = modifier,
        contentDescription = contentDescription,
    )
}

@Composable
private fun AnimatedWebpPosterView(
    assets: MoodArtworkAssets,
    animated: Boolean,
    modifier: Modifier,
    contentDescription: String?,
) {
    val reduceAnimation = LocalReduceAnimation.current

    if (!animated || reduceAnimation) {
        Image(
            painter = painterResource(assets.posterResId),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
        return
    }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var decodedDrawable by remember(assets.rawWebpResId) { mutableStateOf<Drawable?>(null) }

    LaunchedEffect(context, assets.rawWebpResId) {
        decodedDrawable = null
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val source = ImageDecoder.createSource(context.resources, assets.rawWebpResId)
                ImageDecoder.decodeDrawable(source) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()
        }
        decodedDrawable = loaded
    }

    DisposableEffect(decodedDrawable, lifecycleOwner) {
        val anim = decodedDrawable as? AnimatedImageDrawable
        if (anim != null) {
            anim.repeatCount = AnimatedImageDrawable.REPEAT_INFINITE
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                anim.start()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (anim == null) return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_START -> anim.start()
                Lifecycle.Event.ON_STOP -> anim.stop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            anim?.stop()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageResource(assets.posterResId)
            }
        },
        update = { imageView ->
            imageView.contentDescription = contentDescription
            imageView.importantForAccessibility = if (contentDescription == null) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_YES
            }
            val target = decodedDrawable
            if (target != null) {
                if (imageView.drawable !== target) {
                    imageView.setImageDrawable(target)
                }
                if (
                    target is AnimatedImageDrawable &&
                    !target.isRunning &&
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                ) {
                    target.start()
                }
            } else {
                imageView.setImageResource(assets.posterResId)
            }
        },
    )
}
