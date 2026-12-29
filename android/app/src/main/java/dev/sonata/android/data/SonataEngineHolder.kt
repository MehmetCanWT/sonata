package dev.sonata.android.data

import android.content.Context
import uniffi.sonata_android.SonataAndroidEngine

/**
 * Process-wide holder for the single shared [SonataAndroidEngine] instance.
 *
 * `SonataAndroidEngine` is thread-safe (`Send + Sync` in Rust), so sharing one instance across
 * the UI ViewModel and transient background services avoids duplicate HTTP pools, TLS root sets,
 * and competing SQLite `CacheDb` connections. Callers must not call `.close()` on the shared engine.
 */
object SonataEngineHolder {
    private val lock = Any()

    @Volatile
    private var sharedEngine: SonataAndroidEngine? = null

    @Volatile
    private var sharedGateway: NativeSonataEngineGateway? = null

    fun getOrCreate(context: Context): SonataAndroidEngine {
        sharedEngine?.let { return it }
        val appCtx = context.applicationContext ?: context
        return synchronized(lock) {
            sharedEngine ?: SonataAndroidEngine(
                configDir = appCtx.filesDir.absolutePath,
                cacheDir = appCtx.cacheDir.absolutePath,
            ).also { sharedEngine = it }
        }
    }

    fun getOrCreateGateway(context: Context): NativeSonataEngineGateway {
        sharedGateway?.let { return it }
        val engine = getOrCreate(context)
        return synchronized(lock) {
            sharedGateway ?: NativeSonataEngineGateway(engine).also { sharedGateway = it }
        }
    }
}
