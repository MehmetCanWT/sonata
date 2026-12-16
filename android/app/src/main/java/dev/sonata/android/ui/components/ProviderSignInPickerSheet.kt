/*
 * Floating Liquid Glass Platform Sign-In Picker for Sonata Android.
 *
 * Shown whenever the user taps a generic "Sign In" button (Account menu, Home,
 * Library, Followed Artists, Settings) so they can choose between Deezer, TIDAL,
 * Qobuz, and YouTube Music instead of being sent straight to YouTube Music.
 */
package dev.sonata.android.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sonata.android.LocalAppBackdrop
import dev.sonata.android.LocalLiquidGlassEnabled
import dev.sonata.android.LocalReduceDynamicBlur
import dev.sonata.android.backdrop.Backdrop
import dev.sonata.android.isGlassSupported
import dev.sonata.android.liquidGlass
import dev.sonata.android.ui.CircleGlyph
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.screens.ProviderBrandGlyph
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.sonataSpecularRim
import dev.sonata.android.viewmodel.displayName
import uniffi.sonata_android.AndroidCatalogProvider
import uniffi.sonata_android.AndroidProviderAccountStatus

private data class SignInPlatformOption(
    val provider: AndroidCatalogProvider,
    val accent: Color,
)

private val SIGN_IN_PLATFORM_OPTIONS = listOf(
    SignInPlatformOption(
        provider = AndroidCatalogProvider.DEEZER,
        accent = Color(0xFFA238FF),
    ),
    SignInPlatformOption(
        provider = AndroidCatalogProvider.TIDAL,
        accent = Color(0xFF00D4FF),
    ),
    SignInPlatformOption(
        provider = AndroidCatalogProvider.QOBUZ,
        accent = Color(0xFF2B8AFF),
    ),
    SignInPlatformOption(
        provider = AndroidCatalogProvider.YOU_TUBE_MUSIC,
        accent = Color(0xFFFF0033),
    ),
)

@Composable
fun ProviderSignInPickerSheet(
    visible: Boolean,
    providerAccounts: List<AndroidProviderAccountStatus>,
    backdrop: Backdrop? = null,
    onSelectProvider: (provider: AndroidCatalogProvider, alreadySignedIn: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { it / 8 } + scaleIn(
            initialScale = 0.95f,
            transformOrigin = TransformOrigin(0.5f, 1f),
        ),
        exit = fadeOut() + slideOutVertically { it / 8 } + scaleOut(
            targetScale = 0.95f,
            transformOrigin = TransformOrigin(0.5f, 1f),
        ),
        modifier = modifier.fillMaxSize(),
    ) {
        val targetBackdrop = backdrop ?: LocalAppBackdrop.current
        val tokens = LocalLunariaColors.current
        val strings = LocalSonataStrings.current
        val outsideInteraction = remember { MutableInteractionSource() }
        val sheetShape = remember { RoundedCornerShape(28.dp) }
        val rowShape = remember { RoundedCornerShape(18.dp) }
        val pillShape = remember { RoundedCornerShape(percent = 50) }
        val innerCardBg = tokens.onSurfacePrimary.copy(alpha = if (tokens.isDark) 0.07f else 0.05f)
        val innerCardBorder = tokens.cardStroke

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Transparent)
                .clickable(
                    interactionSource = outsideInteraction,
                    indication = null,
                    onClick = onDismiss,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            contentAlignment = Alignment.BottomCenter,
        ) {
            CompositionLocalProvider(LocalAppBackdrop provides targetBackdrop) {
                val glassOn = LocalLiquidGlassEnabled.current &&
                    isGlassSupported() &&
                    !LocalReduceDynamicBlur.current
                val containerModifier = if (glassOn) {
                    Modifier
                        .fillMaxWidth()
                        .widthIn(max = 460.dp)
                        .shadow(24.dp, sheetShape, clip = false, ambientColor = tokens.glassShadowColor, spotColor = tokens.glassShadowColor)
                        .liquidGlass(shape = sheetShape, surfaceTint = dev.sonata.android.glassMenuSurfaceTint())
                        .sonataSpecularRim(shape = sheetShape, strokeWidth = 0.75.dp)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .widthIn(max = 460.dp)
                        .shadow(24.dp, sheetShape, clip = false, ambientColor = tokens.glassShadowColor, spotColor = tokens.glassShadowColor)
                        .clip(sheetShape)
                        .background(tokens.eclipseSurface.copy(alpha = 0.94f), sheetShape)
                        .border(0.75.dp, tokens.cardStroke, sheetShape)
                }

                Column(
                    modifier = containerModifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = strings.providerAuthChoosePlatformTitle,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = tokens.onSurfacePrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = strings.providerAuthChoosePlatformSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = tokens.onSurfaceSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        CircleGlyph(
                            icon = SonataIcons.Close,
                            contentDescription = strings.close,
                            onClick = onDismiss,
                        )
                    }

                    SIGN_IN_PLATFORM_OPTIONS.forEach { option ->
                        val account = providerAccounts.firstOrNull { it.provider == option.provider }
                        val connected = account?.signedIn == true
                        val subtitle = when (option.provider) {
                            AndroidCatalogProvider.DEEZER -> strings.providerAuthDeezerSubtitle
                            AndroidCatalogProvider.TIDAL -> strings.providerAuthTidalSubtitle
                            AndroidCatalogProvider.QOBUZ -> strings.providerAuthQobuzSubtitle
                            AndroidCatalogProvider.YOU_TUBE_MUSIC -> strings.providerAuthYtmSubtitle
                        }
                        val secondaryLine = if (connected && !account?.profile?.name.isNullOrBlank()) {
                            "${account?.profile?.name} · $subtitle"
                        } else {
                            subtitle
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .background(innerCardBg)
                                .border(0.75.dp, innerCardBorder, rowShape)
                                .clickable {
                                    onDismiss()
                                    onSelectProvider(option.provider, connected)
                                }
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(option.accent.copy(alpha = if (tokens.isDark) 0.16f else 0.12f))
                                    .border(1.dp, option.accent.copy(alpha = 0.42f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                ProviderBrandGlyph(
                                    provider = option.provider,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = option.provider.displayName(),
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = tokens.onSurfacePrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = secondaryLine,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = tokens.onSurfaceSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (connected) {
                                Box(
                                    modifier = Modifier
                                        .clip(pillShape)
                                        .background(option.accent.copy(alpha = 0.16f))
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text(
                                        text = strings.providerAuthConnectedBadge,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = option.accent,
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = SonataIcons.ChevronRight,
                                    contentDescription = null,
                                    tint = tokens.onSurfaceSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
