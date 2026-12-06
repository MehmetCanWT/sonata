package dev.sonata.android.data

import android.content.Context
import dev.sonata.android.gms.GmsPlatformBridge

/**
 * Creates the GMS-flavor [SonataPlatformBridge] backed by Cast Framework and Wear Data Layer.
 */
internal fun createFlavorPlatformBridge(context: Context): SonataPlatformBridge =
    GmsPlatformBridge(context.applicationContext)
