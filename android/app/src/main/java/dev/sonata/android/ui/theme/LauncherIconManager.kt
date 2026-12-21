package dev.sonata.android.ui.theme

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import dev.sonata.android.data.DesignTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object LauncherIconManager {
    private const val ALIAS_BASIC = "dev.sonata.android.LauncherAliasBasic"
    private const val ALIAS_CRIMSON = "dev.sonata.android.LauncherAliasCrimson"
    private const val ALIAS_MATERIAL3 = "dev.sonata.android.LauncherAliasMaterial3"

    private val ALL_ALIASES = listOf(
        ALIAS_BASIC,
        ALIAS_CRIMSON,
        ALIAS_MATERIAL3,
    )

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    @Volatile
    private var lastSyncedTheme: DesignTheme? = null

    fun syncLauncherIconAsync(context: Context, theme: DesignTheme) {
        if (lastSyncedTheme == theme) return
        val appContext = context.applicationContext ?: context
        syncScope.launch {
            syncLauncherIcon(appContext, theme)
        }
    }

    fun syncLauncherIcon(context: Context, theme: DesignTheme) {
        if (lastSyncedTheme == theme) return
        val result = runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val targetAlias = aliasForTheme(theme)
            val targetComponent = ComponentName(pkg, targetAlias)

            if (!isEffectivelyEnabled(pm.getComponentEnabledSetting(targetComponent), defaultEnabled = targetAlias == ALIAS_BASIC)) {
                pm.setComponentEnabledSetting(
                    targetComponent,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }

            for (alias in ALL_ALIASES) {
                if (alias == targetAlias) continue
                val comp = ComponentName(pkg, alias)
                if (isEffectivelyEnabled(pm.getComponentEnabledSetting(comp), defaultEnabled = alias == ALIAS_BASIC)) {
                    pm.setComponentEnabledSetting(
                        comp,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP,
                    )
                }
            }
            dev.sonata.android.playback.PlaybackServices.target(context, theme)
        }
        if (result.isSuccess) {
            lastSyncedTheme = theme
        }
    }

    private fun aliasForTheme(theme: DesignTheme): String = when (theme) {
        DesignTheme.BASIC -> ALIAS_BASIC
        DesignTheme.CRIMSON_RELIQUARY -> ALIAS_CRIMSON
        DesignTheme.MATERIAL_3 -> ALIAS_MATERIAL3
    }

    private fun isEffectivelyEnabled(state: Int, defaultEnabled: Boolean): Boolean = when (state) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> false
        else -> defaultEnabled
    }
}
