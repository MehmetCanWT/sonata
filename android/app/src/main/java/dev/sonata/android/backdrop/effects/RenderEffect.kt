/*
 * Sonata Android Backdrop & Liquid Glass rendering primitives.
 */
package dev.sonata.android.backdrop.effects

import androidx.compose.ui.graphics.RenderEffect
import dev.sonata.android.backdrop.BackdropEffectScope
import dev.sonata.android.backdrop.RuntimeShader
import dev.sonata.android.backdrop.internal.RuntimeShaderEffect
import dev.sonata.android.backdrop.internal.chain
import dev.sonata.android.backdrop.isRenderEffectSupported
import dev.sonata.android.backdrop.isRuntimeShaderSupported
import org.intellij.lang.annotations.Language
import kotlin.contracts.ExperimentalContracts

fun BackdropEffectScope.effect(effect: RenderEffect) {
    if (!isRenderEffectSupported()) return

    renderEffect = renderEffect.chain(effect)
}

@OptIn(ExperimentalContracts::class)
fun BackdropEffectScope.runtimeShaderEffect(
    key: String,
    @Language("AGSL") shaderString: String,
    uniformShaderName: String,
    block: RuntimeShader.() -> Unit
) {
    if (!isRuntimeShaderSupported()) return

    val effect =
        RuntimeShaderEffect(
            runtimeShader = obtainRuntimeShader(key, shaderString).apply(block),
            uniformShaderName = uniformShaderName
        )
    renderEffect = renderEffect.chain(effect)
}
