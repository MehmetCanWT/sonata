package dev.sonata.android.ui.wear

import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import dev.sonata.android.ui.SonataIcons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidTrack
import java.util.Locale

internal fun isWatchDevice(context: Context): Boolean =
    context.packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH)

internal fun formatWearDurationMs(ms: Long): String {
    val totalSecs = (ms.coerceAtLeast(0L) / 1000L)
    val mins = totalSecs / 60L
    val secs = totalSecs % 60L
    return String.format(Locale.ROOT, "%d:%02d", mins, secs)
}

internal fun computeWearProgressFraction(positionMs: Long, durationMs: Long): Float {
    if (durationMs <= 0L) return 0f
    return (positionMs.coerceAtLeast(0L).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
}

internal val WearDefaultAccent = Color(0xFFEAECEF)
internal val WearLikedRose = Color(0xFFFF5C8A)
internal val WearConnectedGreen = Color(0xFF5EEAD4)

internal val SonataWearColorScheme = ColorScheme(
    primary = Color(0xFFF5F6FA),
    primaryDim = Color(0xFFD2D6DF),
    primaryContainer = Color(0xFF282B36),
    onPrimary = Color(0xFF090A0D),
    onPrimaryContainer = Color(0xFFF5F6FA),
    secondary = Color(0xFFB8BECB),
    secondaryDim = Color(0xFF8C93A4),
    secondaryContainer = Color(0xFF1D1F26),
    onSecondary = Color(0xFF090A0D),
    onSecondaryContainer = Color(0xFFE6E8EE),
    tertiary = Color(0xFFA7B5D1),
    tertiaryDim = Color(0xFF7B89A6),
    tertiaryContainer = Color(0xFF1A202E),
    onTertiary = Color(0xFF090A0D),
    onTertiaryContainer = Color(0xFFEAF0FB),
    surfaceContainerLow = Color(0xFF111217),
    surfaceContainer = Color(0xFF181A22),
    surfaceContainerHigh = Color(0xFF232631),
    onSurface = Color(0xFFF5F6FA),
    onSurfaceVariant = Color(0xFFA1A7B5),
    outline = Color(0xFF424758),
    outlineVariant = Color(0xFF2A2E3A),
    background = Color.Black,
    onBackground = Color(0xFFF5F6FA),
    error = Color(0xFFFF6B6B),
    errorContainer = Color(0xFF3B1518),
    onError = Color(0xFF1A0406),
    onErrorContainer = Color(0xFFFFDAD8),
)

@Composable
internal fun SonataWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SonataWearColorScheme,
        content = content,
    )
}

/**
 * Extracts a legible, vibrant accent color from [imageUrl] using Palette for dark OLED wear UI.
 */
@Composable
internal fun rememberWearArtworkAccent(imageUrl: String?): Color {
    val context = LocalContext.current
    var accent by remember(imageUrl) { mutableStateOf(WearDefaultAccent) }

    LaunchedEffect(imageUrl) {
        if (imageUrl.isNullOrBlank()) {
            accent = WearDefaultAccent
            return@LaunchedEffect
        }
        val extracted = withContext(Dispatchers.IO) {
            runCatching {
                val loader = SingletonImageLoader.get(context)
                val request = ImageRequest.Builder(context)
                    .data(imageUrl)
                    .size(96)
                    .allowHardware(false)
                    .build()
                val result = loader.execute(request) as? SuccessResult ?: return@runCatching null
                val bitmap = result.image.toBitmap()
                val palette = Palette.from(bitmap).maximumColorCount(12).generate()
                val raw = palette.getLightVibrantColor(
                    palette.getVibrantColor(
                        palette.getLightMutedColor(
                            palette.getDominantColor(WearDefaultAccent.toArgb()),
                        ),
                    ),
                )
                boostAccentForDarkOled(raw)
            }.getOrNull()
        }
        accent = extracted ?: WearDefaultAccent
    }
    return accent
}

private fun boostAccentForDarkOled(rawArgb: Int): Color {
    val hsl = FloatArray(3)
    ColorUtils.colorToHSL(rawArgb, hsl)
    hsl[1] = hsl[1].coerceIn(0.28f, 0.85f)
    hsl[2] = hsl[2].coerceIn(0.66f, 0.84f)
    return Color(ColorUtils.HSLToColor(hsl))
}

@Composable
internal fun WearGlassBadge(
    text: String,
    dotColor: Color? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.56f))
            .border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape)
            .padding(horizontal = 9.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun WearArtworkThumb(
    imageUrl: String?,
    fallbackIcon: ImageVector = SonataIcons.MusicNote,
    modifier: Modifier = Modifier.size(34.dp),
    cornerRadiusDp: Int = 10,
) {
    val shape = RoundedCornerShape(cornerRadiusDp.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, Color.White.copy(alpha = 0.10f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (!imageUrl.isNullOrBlank()) {
            AsyncImage(
                model = imageUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
internal fun TransformingLazyColumnItemScope.WearTrackRow(
    track: AndroidTrack,
    isActive: Boolean,
    transformationSpec: TransformationSpec,
    onClick: () -> Unit,
) {
    val durationSuffix = track.durationSecs?.toLong()?.takeIf { it > 0L }?.let { secs ->
        " · ${formatWearDurationMs(secs * 1000L)}"
    }.orEmpty()
    val subtitleText = buildString {
        if (track.artist.isNotBlank()) append(track.artist)
        if (durationSuffix.isNotEmpty()) {
            if (isEmpty()) append(formatWearDurationMs(track.durationSecs!!.toLong() * 1000L))
            else append(durationSuffix)
        }
    }

    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .transformedHeight(this, transformationSpec)
            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
        transformation = SurfaceTransformation(transformationSpec),
        colors = if (isActive) {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                secondaryContentColor = MaterialTheme.colorScheme.tertiary,
            )
        } else {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = MaterialTheme.colorScheme.onSurface,
                secondaryContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        icon = {
            Box(contentAlignment = Alignment.Center) {
                WearArtworkThumb(
                    imageUrl = track.thumbnailUrl,
                    fallbackIcon = if (isActive) SonataIcons.GraphicEq else SonataIcons.MusicNote,
                    modifier = Modifier.size(34.dp),
                )
                if (isActive && !track.thumbnailUrl.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = SonataIcons.GraphicEq,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        },
        label = {
            Text(
                text = track.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        secondaryLabel = subtitleText.takeIf { it.isNotBlank() }?.let { sub ->
            {
                Text(
                    text = sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}

@Composable
internal fun TransformingLazyColumnItemScope.WearActionRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector,
    imageUrl: String? = null,
    highlighted: Boolean = false,
    transformationSpec: TransformationSpec,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .transformedHeight(this, transformationSpec)
            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
        transformation = SurfaceTransformation(transformationSpec),
        colors = if (highlighted) {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                secondaryContentColor = MaterialTheme.colorScheme.tertiary,
            )
        } else {
            ButtonDefaults.filledTonalButtonColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                contentColor = MaterialTheme.colorScheme.onSurface,
                secondaryContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        icon = {
            if (!imageUrl.isNullOrBlank()) {
                WearArtworkThumb(
                    imageUrl = imageUrl,
                    fallbackIcon = icon,
                    modifier = Modifier.size(34.dp),
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                        .border(1.dp, Color.White.copy(alpha = 0.08f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (highlighted) {
                            WearConnectedGreen
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        },
        label = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        secondaryLabel = subtitle?.takeIf { it.isNotBlank() }?.let { sub ->
            {
                Text(
                    text = sub,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}
