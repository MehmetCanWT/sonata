package dev.sonata.android.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sonata.android.data.AppLanguage
import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import dev.sonata.android.ui.i18n.resolveSonataStrings
import dev.sonata.android.ui.theme.BasicDarkColorScheme
import dev.sonata.android.ui.theme.BasicLightColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Reconfigurable home-screen widget configuration screen allowing users to customize
 * the selected widget face and its available appearance settings.
 */
class SonataWidgetConfigActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setResult(Activity.RESULT_CANCELED)

        val appWidgetId = intent?.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        val providerClass = runCatching {
            AppWidgetManager.getInstance(this).getAppWidgetInfo(appWidgetId)?.provider?.className
        }.getOrNull()
        val defaultTheme = WidgetTheme.LIQUID_GLASS
        val defaultStyle = when (providerClass) {
            SonataAppleControlWidgetProvider::class.java.name -> WidgetStyle.APPLE_CONTROL
            SonataPortraitCoverWidgetProvider::class.java.name -> WidgetStyle.PORTRAIT_COVER
            SonataStackedAmberWidgetProvider::class.java.name -> WidgetStyle.STACKED_AMBER
            else -> WidgetStyle.APPLE_CONTROL
        }

        setContent {
            val isSystemDark = isSystemInDarkTheme()
            val context = LocalContext.current
            var strings by remember { mutableStateOf(resolveSonataStrings(AppLanguage.SYSTEM)) }
            val scope = rememberCoroutineScope()

            var config by remember { mutableStateOf(WidgetInstanceConfig(theme = defaultTheme, style = defaultStyle)) }
            var snapshot by remember { mutableStateOf(WidgetPlaybackSnapshot()) }
            var loadedArtwork by remember { mutableStateOf<Bitmap?>(null) }

            LaunchedEffect(appWidgetId) {
                val (loadedStrings, loadedCfg, loadedSnap, art) = withContext(Dispatchers.IO) {
                    val str = resolveAppSonataStrings(context)
                    val cfg = SonataWidgetStateStore.readWidgetConfig(context, appWidgetId, defaultTheme, defaultStyle)
                    val snap = SonataWidgetUpdater.displaySnapshot(context)
                    val bmp = WidgetArtworkAndSurfaceRenderer.loadArtworkBitmap(context, snap.artworkUrl)
                    WidgetConfigLoadedState(str, cfg, snap, bmp)
                }
                strings = loadedStrings
                config = loadedCfg
                snapshot = loadedSnap
                loadedArtwork = art
            }

            MaterialTheme(
                colorScheme = if (isSystemDark) BasicDarkColorScheme else BasicLightColorScheme,
            ) {
                WidgetConfigContent(
                    strings = strings,
                    config = config,
                    snapshot = snapshot,
                    artwork = loadedArtwork,
                    systemDark = isSystemDark,
                    onConfigChange = { config = it },
                    onApply = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                SonataWidgetStateStore.writeWidgetConfig(context, appWidgetId, config)
                                SonataWidgetUpdater.updateWidgetsNow(
                                    context = context,
                                    appWidgetIds = intArrayOf(appWidgetId),
                                    defaultTheme = config.theme,
                                    defaultStyle = config.style,
                                )
                            }
                            setResult(
                                Activity.RESULT_OK,
                                Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
                            )
                            finish()
                        }
                    },
                    onCancel = { finish() },
                )
            }
        }
    }
}

private data class WidgetConfigLoadedState(
    val strings: SonataStrings,
    val config: WidgetInstanceConfig,
    val snapshot: WidgetPlaybackSnapshot,
    val artwork: Bitmap?,
)

@Composable
private fun WidgetConfigContent(
    strings: SonataStrings,
    config: WidgetInstanceConfig,
    snapshot: WidgetPlaybackSnapshot,
    artwork: Bitmap?,
    systemDark: Boolean,
    onConfigChange: (WidgetInstanceConfig) -> Unit,
    onApply: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val widgetStrings = strings.widget
    val isDarkPreview = resolveWidgetIsDark(config.appearanceMode, systemDark)

    var preview by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(config, snapshot, artwork, isDarkPreview) {
        preview = withContext(Dispatchers.Default) {
            WidgetFaceRenderer(context, config, snapshot, artwork, isDarkPreview, strings).render()
        }
    }
    val face = WidgetFace.forStyle(config.style)

    val canvasBg = MaterialTheme.colorScheme.background
    val cardBg = MaterialTheme.colorScheme.surfaceVariant
    val primaryText = MaterialTheme.colorScheme.onBackground
    val secondaryText = MaterialTheme.colorScheme.onSurfaceVariant

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = widgetStrings.widgetConfigTitle,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = primaryText,
            )
            Text(
                text = strings.cancel,
                style = MaterialTheme.typography.labelLarge,
                color = secondaryText,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onCancel)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }

        // Live preview stage over a neutral atmospheric wallpaper gradient so Liquid Glass translucency is clearly visible
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color(0xFF1F2739),
                            Color(0xFF2D253E),
                            Color(0xFF1B2B2C),
                        ),
                    ),
                )
                .padding(horizontal = 18.dp, vertical = 22.dp),
            contentAlignment = Alignment.Center,
        ) {
            preview?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = widgetStrings.widgetConfigTitle,
                    modifier = Modifier.fillMaxWidth().aspectRatio(face.width.toFloat() / face.height),
                )
            }
        }

        if (config.style != WidgetStyle.PORTRAIT_COVER) {
            // Color Mode segmented control
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = widgetStrings.widgetColorMode,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = primaryText,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(cardBg)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val modes = listOf(
                        WidgetAppearanceMode.SYSTEM to strings.themeModeSystem,
                        WidgetAppearanceMode.LIGHT to strings.themeModeLight,
                        WidgetAppearanceMode.DARK to strings.themeModeDark,
                    )
                    modes.forEach { (mode, label) ->
                        val selected = config.appearanceMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) primaryText else Color.Transparent)
                                .clickable { onConfigChange(config.copy(appearanceMode = mode)) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) canvasBg else secondaryText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

        }

        if (config.style == WidgetStyle.STACKED_AMBER) {
            // Album art tinting switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(cardBg)
                    .clickable { onConfigChange(config.copy(artworkTintEnabled = !config.artworkTintEnabled)) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = widgetStrings.widgetArtworkTint,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = primaryText,
                    )
                    Text(
                        text = widgetStrings.widgetArtworkTintDesc,
                        style = MaterialTheme.typography.bodySmall,
                        color = secondaryText,
                    )
                }
                Switch(
                    checked = config.artworkTintEnabled,
                    onCheckedChange = { enabled ->
                        onConfigChange(config.copy(artworkTintEnabled = enabled))
                    },
                )
            }

        }

        Spacer(Modifier.height(4.dp))

        Button(
            onClick = onApply,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(26.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = primaryText,
                contentColor = canvasBg,
            ),
        ) {
            Text(
                text = widgetStrings.widgetApply,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
