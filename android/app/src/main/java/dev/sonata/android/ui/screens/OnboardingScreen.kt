/*
 * Two-step first-launch Onboarding & Welcome flow for Sonata Android.
 *
 * Step 1: Atmospheric theme-adapted welcome with Sonata mark, display name input
 *         (for Listen Together & device identity), and high-contrast Next CTA.
 * Step 2: YouTube Music Google sign-in prompt with translucent back navigation and
 *         skip option. Supports replay from Settings.
 */
package dev.sonata.android.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sonata.android.R
import dev.sonata.android.data.DesignTheme
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.ui.SonataIcons
import dev.sonata.android.ui.i18n.LocalSonataStrings
import dev.sonata.android.ui.theme.LocalLunariaColors
import dev.sonata.android.ui.theme.LunariaThemeTokens

/**
 * Full-screen two-step welcome & account onboarding flow.
 *
 * Designed for both first-launch presentation and Settings replay.
 */
@Composable
fun OnboardingScreen(
    initialDisplayName: String = "",
    onCompleteWithSignIn: (displayName: String) -> Unit,
    onSkipSignIn: (displayName: String) -> Unit,
    onBackExit: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalLunariaColors.current
    val strings = LocalSonataStrings.current
    val onboardingStrings = strings.onboarding

    var step by rememberSaveable { mutableIntStateOf(0) }
    var displayName by rememberSaveable(initialDisplayName) {
        mutableStateOf(SonataPreferences.normalizeUserDisplayName(initialDisplayName))
    }

    BackHandler(enabled = step > 0 || onBackExit != null) {
        if (step > 0) {
            step = 0
        } else {
            onBackExit?.invoke()
        }
    }

    val atmosphericModifier = remember(tokens) {
        buildOnboardingAtmosphereModifier(tokens)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .then(atmosphericModifier)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar: translucent back button on Step 2 (or Settings replay exit on Step 1) + step dots
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (step > 0 || onBackExit != null) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(CircleShape)
                            .background(
                                tokens.eclipseCard.copy(alpha = if (tokens.isDark) 0.56f else 0.78f),
                            )
                            .border(
                                width = 0.75.dp,
                                color = tokens.glassRimTopLeft.copy(alpha = if (tokens.isDark) 0.45f else 0.9f),
                                shape = CircleShape,
                            )
                            .clickable {
                                if (step > 0) {
                                    step = 0
                                } else {
                                    onBackExit?.invoke()
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = if (step > 0) SonataIcons.ChevronLeft else Icons.Rounded.Close,
                            contentDescription = strings.back,
                            tint = tokens.onSurfacePrimary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    Spacer(Modifier.size(42.dp))
                }

                OnboardingStepIndicator(
                    currentStep = step,
                    totalSteps = 2,
                    tokens = tokens,
                )

                Spacer(Modifier.size(42.dp))
            }

            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    val forward = targetState > initialState
                    val slideIn = slideInHorizontally(
                        animationSpec = tween(320, easing = FastOutSlowInEasing),
                        initialOffsetX = { full -> if (forward) full / 3 else -full / 3 },
                    ) + fadeIn(tween(240))
                    val slideOut = slideOutHorizontally(
                        animationSpec = tween(260, easing = FastOutSlowInEasing),
                        targetOffsetX = { full -> if (forward) -full / 3 else full / 3 },
                    ) + fadeOut(tween(180))
                    slideIn togetherWith slideOut
                },
                label = "onboarding_step_transition",
                modifier = Modifier.weight(1f),
            ) { activeStep ->
                if (activeStep == 0) {
                    OnboardingNameStep(
                        displayName = displayName,
                        onDisplayNameChange = { raw ->
                            displayName = raw
                                .filter { !it.isISOControl() }
                                .take(SonataPreferences.MAX_USER_DISPLAY_NAME_LENGTH)
                        },
                        onNext = {
                            displayName = SonataPreferences.normalizeUserDisplayName(displayName)
                            step = 1
                        },
                        tokens = tokens,
                    )
                } else {
                    OnboardingConnectStep(
                        onSignInClick = {
                            onCompleteWithSignIn(SonataPreferences.normalizeUserDisplayName(displayName))
                        },
                        onSkipClick = {
                            onSkipSignIn(SonataPreferences.normalizeUserDisplayName(displayName))
                        },
                        tokens = tokens,
                    )
                }
            }
        }
    }
}

@Composable
private fun OnboardingNameStep(
    displayName: String,
    onDisplayNameChange: (String) -> Unit,
    onNext: () -> Unit,
    tokens: LunariaThemeTokens,
) {
    val strings = LocalSonataStrings.current.onboarding
    val commonStrings = LocalSonataStrings.current
    val focusManager = LocalFocusManager.current
    var fieldFocused by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(0.6f))

        OnboardingLogoEmblem(tokens = tokens)

        Spacer(Modifier.height(24.dp))

        Text(
            text = strings.welcomeTitle,
            style = MaterialTheme.typography.displaySmall.copy(
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.5).sp,
            ),
            color = tokens.onSurfacePrimary,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(10.dp))

        Text(
            text = strings.welcomeSubtitle,
            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 23.sp),
            color = tokens.onSurfaceSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 8.dp),
        )

        Spacer(Modifier.weight(0.75f))

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start,
        ) {
            Text(
                text = strings.displayNamePrompt,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.onSurfacePrimary,
                modifier = Modifier.padding(start = 6.dp, bottom = 10.dp),
            )

            val pillShape = RoundedCornerShape(percent = 50)
            val borderColor = if (fieldFocused) {
                tokens.onSurfacePrimary.copy(alpha = 0.55f)
            } else {
                tokens.cardStroke.copy(alpha = if (tokens.isDark) 0.9f else 1f)
            }
            val fieldBg = tokens.eclipseCard.copy(alpha = if (tokens.isDark) 0.72f else 0.92f)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(pillShape)
                    .background(fieldBg)
                    .border(width = 1.dp, color = borderColor, shape = pillShape)
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Person,
                    contentDescription = null,
                    tint = tokens.onSurfaceSecondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (displayName.isEmpty()) {
                        Text(
                            text = strings.displayNamePlaceholder,
                            style = MaterialTheme.typography.bodyLarge,
                            color = tokens.onSurfaceSecondary.copy(alpha = 0.75f),
                            maxLines = 1,
                        )
                    }
                    BasicTextField(
                        value = displayName,
                        onValueChange = onDisplayNameChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = tokens.onSurfacePrimary,
                            fontWeight = FontWeight.Medium,
                        ),
                        cursorBrush = SolidColor(tokens.onSurfacePrimary),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                focusManager.clearFocus()
                                onNext()
                            },
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onFocusChanged { fieldFocused = it.isFocused },
                    )
                }
                if (displayName.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = commonStrings.clear,
                        tint = tokens.onSurfaceSecondary,
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .clickable { onDisplayNameChange("") },
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            Text(
                text = strings.displayNameHelper,
                style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                color = tokens.onSurfaceSecondary,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }

        Spacer(Modifier.height(28.dp))

        val ctaShape = RoundedCornerShape(percent = 50)
        val ctaBg = if (tokens.isDark) Color.White else Color(0xFF141416)
        val ctaFg = if (tokens.isDark) Color(0xFF0C0C0E) else Color.White
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .shadow(
                    elevation = 14.dp,
                    shape = ctaShape,
                    ambientColor = ctaBg.copy(alpha = 0.24f),
                    spotColor = ctaBg.copy(alpha = 0.24f),
                )
                .clip(ctaShape)
                .background(ctaBg)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    focusManager.clearFocus()
                    onNext()
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = strings.nextButton,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                ),
                color = ctaFg,
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun OnboardingConnectStep(
    onSignInClick: () -> Unit,
    onSkipClick: () -> Unit,
    tokens: LunariaThemeTokens,
) {
    val strings = LocalSonataStrings.current.onboarding

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.weight(0.75f))

        OnboardingLogoEmblem(tokens = tokens)

        Spacer(Modifier.height(28.dp))

        Text(
            text = strings.connectYouTubeTitle,
            style = MaterialTheme.typography.headlineMedium.copy(
                fontWeight = FontWeight.ExtraBold,
                fontSize = 27.sp,
                lineHeight = 33.sp,
                letterSpacing = (-0.4).sp,
            ),
            color = tokens.onSurfacePrimary,
            textAlign = TextAlign.Center,
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = strings.connectYouTubeSubtitle,
            style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 23.sp),
            color = tokens.onSurfaceSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 10.dp),
        )

        Spacer(Modifier.weight(1f))

        // Primary Google Sign-In pill
        val pillShape = RoundedCornerShape(percent = 50)
        val googlePillBg = Color.White
        val googlePillFg = Color(0xFF1A1A1E)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp)
                .shadow(
                    elevation = if (tokens.isDark) 16.dp else 8.dp,
                    shape = pillShape,
                    ambientColor = Color.Black.copy(alpha = 0.25f),
                    spotColor = Color.Black.copy(alpha = 0.25f),
                )
                .clip(pillShape)
                .background(googlePillBg)
                .border(
                    width = if (tokens.isDark) 0.dp else 1.dp,
                    color = if (tokens.isDark) Color.Transparent else tokens.cardStroke,
                    shape = pillShape,
                )
                .clickable(onClick = onSignInClick),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GoogleMarkGlyph(modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(
                text = strings.signInWithGoogle,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.5.sp,
                ),
                color = googlePillFg,
            )
        }

        Spacer(Modifier.height(12.dp))

        // Secondary Skip Sign-In pill
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .clip(pillShape)
                .background(tokens.eclipseCard.copy(alpha = if (tokens.isDark) 0.56f else 0.78f))
                .border(
                    width = 1.dp,
                    color = tokens.cardStroke.copy(alpha = 0.85f),
                    shape = pillShape,
                )
                .clickable(onClick = onSkipClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = strings.skipSignIn,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                ),
                color = tokens.onSurfacePrimary,
            )
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun OnboardingLogoEmblem(tokens: LunariaThemeTokens) {
    val haloColor = when (tokens.designTheme) {
        DesignTheme.BASIC -> if (tokens.isDark) Color.White else Color.Black
        DesignTheme.CRIMSON_RELIQUARY -> tokens.petalLavender
        DesignTheme.MATERIAL_3 -> tokens.petalLavender
    }
    Box(
        modifier = Modifier
            .size(96.dp)
            .clip(CircleShape)
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        haloColor.copy(alpha = if (tokens.isDark) 0.20f else 0.12f),
                        haloColor.copy(alpha = 0.03f),
                        Color.Transparent,
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(70.dp)
                .clip(CircleShape)
                .background(tokens.eclipseCard.copy(alpha = if (tokens.isDark) 0.78f else 0.94f))
                .border(
                    width = 1.dp,
                    color = tokens.glassRimTopLeft.copy(alpha = if (tokens.isDark) 0.45f else 0.85f),
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_sonata_moon),
                contentDescription = null,
                tint = tokens.onSurfacePrimary,
                modifier = Modifier.size(34.dp),
            )
        }
    }
}

@Composable
private fun OnboardingStepIndicator(
    currentStep: Int,
    totalSteps: Int,
    tokens: LunariaThemeTokens,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(totalSteps) { index ->
            val active = index == currentStep
            val width by animateDpAsState(
                targetValue = if (active) 22.dp else 7.dp,
                animationSpec = tween(260),
                label = "step_dot_width",
            )
            Box(
                modifier = Modifier
                    .height(7.dp)
                    .width(width)
                    .clip(CircleShape)
                    .background(
                        if (active) {
                            tokens.onSurfacePrimary
                        } else {
                            tokens.onSurfaceSecondary.copy(alpha = 0.35f)
                        },
                    ),
            )
        }
    }
}

@Composable
private fun GoogleMarkGlyph(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val strokeWidth = size.minDimension * 0.20f
        val inset = strokeWidth / 2f
        val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
        val topLeft = Offset(inset, inset)

        // Blue arc (right & bottom-right)
        drawArc(
            color = Color(0xFF4285F4),
            startAngle = -10f,
            sweepAngle = 55f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt),
        )
        // Green arc (bottom)
        drawArc(
            color = Color(0xFF34A853),
            startAngle = 45f,
            sweepAngle = 95f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt),
        )
        // Yellow arc (left)
        drawArc(
            color = Color(0xFFFBBC05),
            startAngle = 140f,
            sweepAngle = 75f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt),
        )
        // Red arc (top)
        drawArc(
            color = Color(0xFFEA4335),
            startAngle = 215f,
            sweepAngle = 105f,
            useCenter = false,
            topLeft = topLeft,
            size = arcSize,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Butt),
        )
        // Horizontal bar of the "G"
        drawLine(
            color = Color(0xFF4285F4),
            start = Offset(size.width * 0.52f, size.height * 0.50f),
            end = Offset(size.width - inset, size.height * 0.50f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Butt,
        )
    }
}

private fun buildOnboardingAtmosphereModifier(tokens: LunariaThemeTokens): Modifier {
    val base = tokens.eclipseBase
    val topAccent = when (tokens.designTheme) {
        DesignTheme.BASIC -> if (tokens.isDark) Color(0xFF23252C) else Color(0xFFE7E9EE)
        DesignTheme.CRIMSON_RELIQUARY -> if (tokens.isDark) {
            Color(0xFF3E1823)
        } else {
            tokens.petalLavender.copy(alpha = 0.16f)
        }
        DesignTheme.MATERIAL_3 -> tokens.petalLavender.copy(alpha = if (tokens.isDark) 0.24f else 0.16f)
    }
    val midAccent = when (tokens.designTheme) {
        DesignTheme.BASIC -> if (tokens.isDark) Color(0xFF131418) else Color(0xFFF3F4F7)
        DesignTheme.CRIMSON_RELIQUARY -> if (tokens.isDark) {
            tokens.moonGlow.copy(alpha = 0.08f)
        } else {
            tokens.moonGlow.copy(alpha = 0.07f)
        }
        DesignTheme.MATERIAL_3 -> tokens.moonGlow.copy(alpha = if (tokens.isDark) 0.14f else 0.10f)
    }

    return Modifier.drawBehind {
        drawRect(color = base)
        drawRect(
            brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to topAccent.copy(alpha = if (tokens.isDark) 0.65f else 0.90f),
                    0.48f to midAccent.copy(alpha = if (tokens.isDark) 0.45f else 0.55f),
                    1.0f to base,
                ),
            ),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    topAccent.copy(alpha = if (tokens.isDark) 0.48f else 0.32f),
                    Color.Transparent,
                ),
                center = Offset(size.width * 0.5f, size.height * 0.18f),
                radius = size.maxDimension * 0.58f,
            ),
            center = Offset(size.width * 0.5f, size.height * 0.18f),
            radius = size.maxDimension * 0.58f,
        )
    }
}
