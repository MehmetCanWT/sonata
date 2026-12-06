package dev.sonata.android.data

import android.content.Context
import dev.sonata.android.foss.FossPlatformBridge

/**
 * Creates the FOSS-flavor [SonataPlatformBridge] without Google Play Services dependencies.
 */
internal fun createFlavorPlatformBridge(context: Context): SonataPlatformBridge = FossPlatformBridge()
