package dev.sonata.android.playback

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import dev.sonata.android.PlaybackService
import dev.sonata.android.data.DesignTheme

/**
 * Android Auto renders a media app using its `MediaLibraryService`'s own icon rather than the
 * launcher activity-alias icon. Services cannot have aliases, so each app icon has a dedicated
 * subclass declared in `AndroidManifest.xml`, and only the active icon's service is enabled.
 */
class PlaybackServiceCrimson : PlaybackService()
class PlaybackServiceMaterial3 : PlaybackService()

object PlaybackServices {
    @Volatile
    var running: Class<out PlaybackService>? = null

    @Volatile
    private var componentsSynced = false

    fun classFor(theme: DesignTheme): Class<out PlaybackService> = PlaybackService::class.java

    fun sessionIdFor(serviceClass: Class<*>): String = "sonata_${serviceClass.simpleName}"

    /**
     * Resolves the service class to connect to, always keeping the canonical [PlaybackService]
     * enabled and disabling legacy theme subclasses (unless a legacy subclass is still running).
     */
    fun target(context: Context, theme: DesignTheme): Class<out PlaybackService> {
        val active = running
        if (active != null && active != PlaybackService::class.java) {
            return active
        }
        val want = PlaybackService::class.java
        if (componentsSynced) {
            return want
        }
        val result = runCatching {
            val pm = context.packageManager
            val all = listOf(
                PlaybackService::class.java,
                PlaybackServiceCrimson::class.java,
                PlaybackServiceMaterial3::class.java,
            )
            val wantComponent = ComponentName(context, want)
            if (!isEffectivelyEnabled(pm.getComponentEnabledSetting(wantComponent), defaultEnabled = true)) {
                pm.setComponentEnabledSetting(
                    wantComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
            for (cls in all) {
                if (cls == want) continue
                val cn = ComponentName(context, cls)
                if (isEffectivelyEnabled(pm.getComponentEnabledSetting(cn), defaultEnabled = false)) {
                    pm.setComponentEnabledSetting(
                        cn,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                }
            }
        }
        if (result.isSuccess) {
            componentsSynced = true
        }
        return want
    }

    private fun isEffectivelyEnabled(state: Int, defaultEnabled: Boolean): Boolean = when (state) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
        else -> defaultEnabled
    }
}
