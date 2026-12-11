package dev.sonata.android.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import dev.sonata.android.data.WidgetTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Shared `AppWidgetProvider` implementation driving Sonata's home-screen music widgets.
 */
abstract class SonataWidgetBaseProvider(
    private val defaultTheme: WidgetTheme,
    private val defaultStyle: WidgetStyle,
) : AppWidgetProvider() {

    private val providerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        val pendingResult = goAsync()
        providerScope.launch {
            try {
                SonataWidgetUpdater.updateWidgetsNow(context, appWidgetIds, defaultTheme, defaultStyle)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        val pendingResult = goAsync()
        providerScope.launch {
            try {
                SonataWidgetUpdater.updateWidgetsNow(context, intArrayOf(appWidgetId), defaultTheme, defaultStyle)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val pendingResult = goAsync()
        providerScope.launch {
            try {
                for (id in appWidgetIds) {
                    SonataWidgetStateStore.removeWidgetConfig(context, id)
                }
                SonataWidgetUpdater.onWidgetsDeleted(appWidgetIds)
            } finally {
                pendingResult.finish()
            }
        }
    }
}

/**
 * Samsung One UI themed home-screen widget provider.
 */
class SonataAppleControlWidgetProvider : SonataWidgetBaseProvider(WidgetTheme.LIQUID_GLASS, WidgetStyle.APPLE_CONTROL)

/**
 * Liquid Glass themed home-screen widget provider.
 */
class SonataPortraitCoverWidgetProvider : SonataWidgetBaseProvider(WidgetTheme.LIQUID_GLASS, WidgetStyle.PORTRAIT_COVER)

class SonataStackedAmberWidgetProvider : SonataWidgetBaseProvider(WidgetTheme.LIQUID_GLASS, WidgetStyle.STACKED_AMBER)
