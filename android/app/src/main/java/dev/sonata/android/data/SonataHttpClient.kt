package dev.sonata.android.data

import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit

/**
 * Process-wide OkHttp client factory sharing a single HTTP/2 connection pool and dispatcher.
 *
 * - [httpsOnly]: strictly TLS 1.2+/1.3 (`ConnectionSpec.MODERN_TLS`), blocking cleartext HTTP.
 * - [shared]: allows `MODERN_TLS` plus `CLEARTEXT` for self-hosted LAN/local servers and media streams.
 */
object SonataHttpClient {
    private val sharedPool = ConnectionPool(12, 5, TimeUnit.MINUTES)
    private val sharedDispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }
    private val modernProtocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)

    val shared: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .dispatcher(sharedDispatcher)
            .protocols(modernProtocols)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
            .retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    val httpsOnly: OkHttpClient by lazy {
        shared.newBuilder()
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .build()
    }

    /**
     * Derives a lightweight [OkHttpClient] sharing the global [ConnectionPool] and [Dispatcher].
     */
    fun derived(
        httpsOnly: Boolean = true,
        configure: OkHttpClient.Builder.() -> Unit = {},
    ): OkHttpClient = (if (httpsOnly) this.httpsOnly else this.shared)
        .newBuilder()
        .apply(configure)
        .build()
}
