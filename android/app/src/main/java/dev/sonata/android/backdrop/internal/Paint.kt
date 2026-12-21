/*
 * Sonata Android Backdrop & Liquid Glass rendering primitives.
 */
package dev.sonata.android.backdrop.internal

import android.graphics.BlurMaskFilter
import android.util.LruCache
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.nativePaint
import dev.sonata.android.backdrop.RuntimeShader
import dev.sonata.android.backdrop.asAndroidRuntimeShader
import kotlin.math.roundToInt

private val BlurMaskFilterCache = LruCache<Int, BlurMaskFilter>(16)

internal fun Paint.blur(radius: Float) {
    val frameworkPaint = this.nativePaint
    if (radius <= 0f) {
        frameworkPaint.maskFilter = null
        return
    }
    val key = (radius * 4f).roundToInt().coerceAtLeast(1)
    val filter = BlurMaskFilterCache.get(key) ?: BlurMaskFilter(key / 4f, BlurMaskFilter.Blur.NORMAL).also {
        BlurMaskFilterCache.put(key, it)
    }
    frameworkPaint.maskFilter = filter
}

internal fun Paint.setRuntimeShader(runtimeShader: RuntimeShader?) {
    this.nativePaint.shader = runtimeShader?.asAndroidRuntimeShader()
}
