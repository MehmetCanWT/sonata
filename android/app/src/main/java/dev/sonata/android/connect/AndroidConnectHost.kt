package dev.sonata.android.connect

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

private const val HOST_MAX_SKEW_SECS = 120L

/**
 * Lightweight Sonata Connect v1 LAN host embedded inside the Android/Wear OS app.
 *
 * Allows a paired phone and Wear OS watch (or desktop/TUI peer) on the same private Wi-Fi to
 * discover each other over UDP `45389`, read live playback state (`GET /connect/state`), and send
 * HMAC-SHA1 signed transport/queue commands (`POST /connect/command`) in both directions.
 */
class AndroidConnectHost(
    private val scope: CoroutineScope,
    private val deviceIdProvider: () -> String,
    private val deviceNameProvider: () -> String,
    private val platform: String,
    private val appVersionProvider: () -> String,
    private val secretStore: ConnectSecretStore,
    private val stateSnapshotProvider: () -> ConnectStateSnapshot,
    private val onCommand: (ConnectCommand) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discoveryPort: Int = CONNECT_DISCOVERY_PORT,
) {
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptJob: Job? = null
    @Volatile private var beaconJob: Job? = null
    @Volatile var listenPort: Int = 0
        private set

    private val running = AtomicBoolean(false)
    private val seenNonces = ConcurrentHashMap<String, Long>()

    fun start(
        bindAddress: InetAddress? = null,
        broadcastDiscovery: Boolean = true,
    ): Int {
        if (running.get() && listenPort > 0) return listenPort
        stop()

        val sock = runCatching {
            if (bindAddress != null) {
                ServerSocket(0, 12, bindAddress)
            } else {
                ServerSocket(0, 12)
            }.apply {
                soTimeout = 750
            }
        }.getOrNull() ?: return 0

        serverSocket = sock
        listenPort = sock.localPort
        running.set(true)

        acceptJob = scope.launch(ioDispatcher) {
            try {
                while (isActive && running.get()) {
                    val client = try {
                        sock.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    launch(ioDispatcher) {
                        handleClient(client)
                    }
                }
            } finally {
                runCatching { sock.close() }
                running.set(false)
                listenPort = 0
            }
        }

        if (broadcastDiscovery) {
            beaconJob = scope.launch(ioDispatcher) {
                runCatching {
                    DatagramSocket().use { udp ->
                        udp.broadcast = true
                        while (isActive && running.get()) {
                            val port = listenPort
                            if (port > 0) {
                                val beacon = ConnectBeacon(
                                    deviceId = deviceIdProvider(),
                                    deviceName = deviceNameProvider().ifBlank { SonataConnectClient.DEFAULT_DEVICE_NAME },
                                    platform = platform,
                                    httpPort = port,
                                    protocolVersion = 1,
                                )
                                val bytes = beacon.toJson().toByteArray(Charsets.UTF_8)
                                for (target in collectBroadcastAddresses()) {
                                    runCatching {
                                        udp.send(DatagramPacket(bytes, bytes.size, target, discoveryPort))
                                    }
                                }
                            }
                            delay(2_500L)
                        }
                    }
                }
            }
        }

        return listenPort
    }

    fun stop() {
        running.set(false)
        acceptJob?.cancel()
        acceptJob = null
        beaconJob?.cancel()
        beaconJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        listenPort = 0
        seenNonces.clear()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 4_000
            val remoteIp = client.inetAddress?.hostAddress.orEmpty()
            if (!SonataConnectClient.isSafeLanPeerHost(remoteIp)) {
                writeHttpJson(client, 403, """{"error":"forbidden"}""")
                return
            }
            val req = readHttpRequest(client) ?: run {
                writeHttpJson(client, 400, """{"error":"bad_request"}""")
                return
            }
            val callerId = req.headers[SonataConnectClient.HEADER_DEVICE_ID.lowercase(Locale.ROOT)]?.trim().orEmpty()

            when {
                req.method == "GET" && req.path == "/connect/info" -> {
                    val info = ConnectDeviceInfo(
                        deviceId = deviceIdProvider(),
                        deviceName = deviceNameProvider().ifBlank { SonataConnectClient.DEFAULT_DEVICE_NAME },
                        platform = platform,
                        version = appVersionProvider().ifBlank { "1.0.0" },
                        paired = callerId.isNotEmpty() && !secretStore.getSecret(callerId).isNullOrBlank(),
                        protocolVersion = 1,
                    )
                    writeHttpJson(client, 200, info.toJson())
                }

                req.method == "GET" && req.path == "/connect/trust" -> {
                    val trusted = verifySignedRequest(req, callerId)
                    if (!trusted) {
                        writeHttpJson(client, 401, """{"trusted":false}""")
                        return
                    }
                    val body = JSONObject().apply {
                        put("trusted", true)
                        put("device_id", deviceIdProvider())
                        put("device_name", deviceNameProvider().ifBlank { SonataConnectClient.DEFAULT_DEVICE_NAME })
                    }.toString()
                    writeHttpJson(client, 200, body)
                }

                req.method == "GET" && req.path == "/connect/state" -> {
                    if (!verifySignedRequest(req, callerId)) {
                        writeHttpJson(client, 401, """{"error":"unauthorized"}""")
                        return
                    }
                    val snapshot = stateSnapshotProvider()
                    writeHttpJson(client, 200, snapshot.toJson())
                }

                req.method == "POST" && req.path == "/connect/command" -> {
                    if (!verifySignedRequest(req, callerId)) {
                        writeHttpJson(client, 401, """{"error":"unauthorized"}""")
                        return
                    }
                    val command = ConnectCommand.fromJson(req.body) ?: run {
                        writeHttpJson(client, 400, """{"error":"invalid_command"}""")
                        return
                    }
                    onCommand(command)
                    writeHttpJson(client, 200, """{"status":"ok"}""")
                }

                else -> writeHttpJson(client, 404, """{"error":"not_found"}""")
            }
        }
    }

    private fun verifySignedRequest(req: ParsedHttpRequest, callerId: String): Boolean {
        if (callerId.isBlank()) return false
        val secret = secretStore.getSecret(callerId)?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val timestamp = req.headers[SonataConnectClient.HEADER_TIMESTAMP.lowercase(Locale.ROOT)]?.trim().orEmpty()
        val nonce = req.headers[SonataConnectClient.HEADER_NONCE.lowercase(Locale.ROOT)]?.trim().orEmpty()
        val signature = req.headers[SonataConnectClient.HEADER_SIGNATURE.lowercase(Locale.ROOT)]?.trim().orEmpty()
        val tsSecs = timestamp.toLongOrNull() ?: return false
        val nowSecs = System.currentTimeMillis() / 1000L
        if (abs(nowSecs - tsSecs) > HOST_MAX_SKEW_SECS) return false
        if (nonce.length < 8) return false

        val ok = SonataConnectCrypto.verifyRequestSignature(
            secret = secret,
            method = req.method,
            path = req.path,
            timestamp = timestamp,
            nonce = nonce,
            body = req.body,
            signatureHex = signature,
        )
        if (!ok) return false

        pruneOldNonces(nowSecs)
        val nonceKey = "$callerId:$nonce"
        return seenNonces.putIfAbsent(nonceKey, nowSecs) == null
    }

    private fun pruneOldNonces(nowSecs: Long) {
        if (seenNonces.size < 64) return
        val cutoff = nowSecs - HOST_MAX_SKEW_SECS - 30L
        val it = seenNonces.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
    }

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readHttpRequest(socket: Socket): ParsedHttpRequest? {
        val input = BufferedInputStream(socket.getInputStream())
        val headerBuf = ByteArrayOutputStream()
        var headerEndFound = false
        while (headerBuf.size() < 16_384) {
            val cur = input.read()
            if (cur == -1) break
            headerBuf.write(cur)
            val bytes = headerBuf.toByteArray()
            val n = bytes.size
            if (n >= 4 &&
                bytes[n - 4] == '\r'.code.toByte() &&
                bytes[n - 3] == '\n'.code.toByte() &&
                bytes[n - 2] == '\r'.code.toByte() &&
                bytes[n - 1] == '\n'.code.toByte()
            ) {
                headerEndFound = true
                break
            }
        }
        if (!headerEndFound) return null
        val headerLines = headerBuf.toString(Charsets.US_ASCII.name()).split("\r\n")
        val requestLine = headerLines.firstOrNull()?.trim()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase(Locale.ROOT)
        val path = requestLine[1].substringBefore('?')
        val headers = HashMap<String, String>()
        var contentLength = 0
        for (line in headerLines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = line.substring(idx + 1).trim()
                headers[key] = value
                if (key == "content-length") {
                    contentLength = value.toIntOrNull()?.coerceIn(0, 262_144) ?: 0
                }
            }
        }
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val r = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (r <= 0) break
            readTotal += r
        }
        return ParsedHttpRequest(
            method = method,
            path = path,
            headers = headers,
            body = String(bodyBytes, 0, readTotal, Charsets.UTF_8),
        )
    }

    private fun writeHttpJson(socket: Socket, statusCode: Int, jsonBody: String) {
        val reason = when (statusCode) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.US_ASCII)
        runCatching {
            val out = BufferedOutputStream(socket.getOutputStream())
            out.write(header)
            out.write(bodyBytes)
            out.flush()
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifAddr in iface.interfaceAddresses) {
                    ifAddr.broadcast?.let { result.add(it) }
                }
            }
        }
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        return result.toList()
    }
}
