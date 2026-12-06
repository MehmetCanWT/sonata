package dev.sonata.android.connect

import android.content.Context
import android.os.Build
import dev.sonata.android.data.SonataPlatformBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

const val WEAR_SYNC_DISCOVERY_PORT = 45390
const val WEAR_SYNC_PROTOCOL_ID = "sonata-wear-sync-v1"
const val WEAR_SYNC_TTL_MS = 180_000L
const val WEAR_SYNC_MAX_ATTEMPTS = 5
const val WEAR_SYNC_DATA_LAYER_OFFER_PATH = "/sonata/wear_sync/offer"
const val WEAR_SYNC_DATA_LAYER_CLAIM_PATH = "/sonata/wear_sync/claim"
const val WEAR_SYNC_DATA_LAYER_RESPONSE_PATH = "/sonata/wear_sync/claim_response"
const val WEAR_SYNC_DATA_LAYER_STATE_PATH = "/sonata/wear_sync/state"

enum class WearSyncError {
    INVALID_PIN,
    LOCKED_OUT,
    UNREACHABLE,
    INVALID_RESPONSE,
    NO_LOCAL_SESSION,
}

class WearSyncException(val error: WearSyncError) : Exception(error.name)

data class WearSyncSenderBeacon(
    val deviceName: String,
    val hostAddress: String,
    val port: Int,
    val saltHex: String,
    val wearNodeId: String? = null,
)

data class WearSyncClaimResult(
    val cookieHeader: String,
    val connectSecret: String? = null,
    val peerDeviceId: String? = null,
    val peerDeviceName: String? = null,
    val peerConnectPort: Int = 0,
    val peerHostAddress: String = "",
)

enum class WearSyncServerStatus {
    IDLE,
    WAITING,
    COMPLETED,
    EXPIRED,
    LOCKED_OUT,
    ERROR,
}

data class WearSyncServerState(
    val status: WearSyncServerStatus = WearSyncServerStatus.IDLE,
    val pin: String = "",
    val hostAddress: String = "",
    val port: Int = 0,
    val remainingSeconds: Int = 0,
    val error: WearSyncError? = null,
)

internal object WearSessionSyncCrypto {
    private val secureRandom = SecureRandom()

    fun generateSixDigitPin(): String {
        val code = secureRandom.nextInt(1_000_000)
        return String.format(Locale.ROOT, "%06d", code)
    }

    fun generateRandomHex(bytes: Int = 16): String {
        val buf = ByteArray(bytes)
        secureRandom.nextBytes(buf)
        return buf.joinToString("") { b -> String.format(Locale.ROOT, "%02x", b) }
    }

    fun deriveKey(pin: String, saltHex: String): ByteArray {
        val normalizedPin = pin.filter(Char::isDigit)
        val input = "$WEAR_SYNC_PROTOCOL_ID:$normalizedPin:${saltHex.trim().lowercase(Locale.ROOT)}"
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    }

    fun computeClaimProof(key: ByteArray, nonceHex: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val digest = mac.doFinal("claim:${nonceHex.trim()}".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { b -> String.format(Locale.ROOT, "%02x", b) }
    }

    fun verifyClaimProof(key: ByteArray, nonceHex: String, providedProofHex: String): Boolean {
        val expected = computeClaimProof(key, nonceHex).toByteArray(Charsets.US_ASCII)
        val actual = providedProofHex.trim().lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
        return MessageDigest.isEqual(expected, actual)
    }

    fun encryptPayload(
        key: ByteArray,
        saltHex: String,
        nonceHex: String,
        plaintext: String,
    ): Pair<String, String> {
        val iv = ByteArray(12)
        secureRandom.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$WEAR_SYNC_PROTOCOL_ID:$saltHex:$nonceHex".toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return enc.encodeToString(iv) to enc.encodeToString(ciphertext)
    }

    fun decryptPayload(
        key: ByteArray,
        saltHex: String,
        nonceHex: String,
        ivBase64: String,
        ciphertextBase64: String,
    ): String {
        val dec = Base64.getDecoder()
        val iv = dec.decode(ivBase64)
        val ciphertext = dec.decode(ciphertextBase64)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("$WEAR_SYNC_PROTOCOL_ID:$saltHex:$nonceHex".toByteArray(Charsets.UTF_8))
        val plaintext = cipher.doFinal(ciphertext)
        return String(plaintext, Charsets.UTF_8)
    }
}

/**
 * Reads the locally persisted YouTube Music session cookie from Sonata's private config directory.
 */
internal fun readLocalYtmSessionCookie(context: Context): String? {
    val file = File(context.applicationContext.filesDir, "sonata/ytm_session.cookie")
    if (!file.isFile) return null
    val raw = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
    if (raw.isEmpty()) return null
    return raw
}

internal fun resolveLocalLanIpv4(): String {
    val candidates = mutableListOf<String>()
    runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress.orEmpty()
                    if (SonataConnectClient.isSafeLanPeerHost(ip)) {
                        candidates += ip
                    }
                }
            }
        }
    }
    return candidates.firstOrNull { it.startsWith("192.168.") || it.startsWith("10.") }
        ?: candidates.firstOrNull()
        ?: "127.0.0.1"
}

/**
 * Ephemeral, single-use, AES-256-GCM authenticated LAN server started on the phone to hand off the
 * user's persisted YouTube Music session cookie to a Wear OS watch on the same private Wi-Fi.
 */
class WearSessionSyncServer(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discoveryPort: Int = WEAR_SYNC_DISCOVERY_PORT,
    private val ttlMs: Long = WEAR_SYNC_TTL_MS,
) {
    private val _state = MutableStateFlow(WearSyncServerState())
    val state: StateFlow<WearSyncServerState> = _state.asStateFlow()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptJob: Job? = null
    @Volatile private var beaconJob: Job? = null
    @Volatile private var dataLayerJob: Job? = null
    @Volatile private var countdownJob: Job? = null
    private val stopped = AtomicBoolean(true)

    fun start(
        cookieHeader: String,
        deviceName: String = Build.MODEL?.takeIf { it.isNotBlank() } ?: SonataConnectClient.DEFAULT_DEVICE_NAME,
        hostDeviceId: String = "",
        hostConnectPort: Int = 0,
        onPeerPaired: ((peerDeviceId: String, peerDeviceName: String, sharedSecret: String) -> Unit)? = null,
        bindAddress: InetAddress? = null,
        broadcastDiscovery: Boolean = true,
        platformBridge: SonataPlatformBridge? = null,
    ) {
        stop()
        val cleanCookie = cookieHeader.trim()
        if (cleanCookie.isEmpty()) {
            _state.value = WearSyncServerState(
                status = WearSyncServerStatus.ERROR,
                error = WearSyncError.NO_LOCAL_SESSION,
            )
            return
        }

        val pin = WearSessionSyncCrypto.generateSixDigitPin()
        val saltHex = WearSessionSyncCrypto.generateRandomHex(16)
        val key = WearSessionSyncCrypto.deriveKey(pin, saltHex)
        val failedAttempts = AtomicInteger(0)
        val claimed = AtomicBoolean(false)
        stopped.set(false)

        val sock = runCatching {
            if (bindAddress != null) {
                ServerSocket(0, 8, bindAddress)
            } else {
                ServerSocket(0, 8)
            }.apply {
                soTimeout = 750
            }
        }.getOrElse {
            _state.value = WearSyncServerState(
                status = WearSyncServerStatus.ERROR,
                error = WearSyncError.UNREACHABLE,
            )
            return
        }
        serverSocket = sock
        val listenPort = sock.localPort
        val lanHost = bindAddress?.hostAddress ?: resolveLocalLanIpv4()
        val deadlineMs = System.currentTimeMillis() + ttlMs

        _state.value = WearSyncServerState(
            status = WearSyncServerStatus.WAITING,
            pin = pin,
            hostAddress = lanHost,
            port = listenPort,
            remainingSeconds = (ttlMs / 1000L).toInt().coerceAtLeast(1),
            error = null,
        )

        acceptJob = scope.launch(ioDispatcher) {
            try {
                while (isActive && !stopped.get() && !claimed.get() && System.currentTimeMillis() < deadlineMs) {
                    val client = try {
                        sock.accept()
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Exception) {
                        break
                    }
                    handleClient(
                        client = client,
                        key = key,
                        saltHex = saltHex,
                        cookieHeader = cleanCookie,
                        hostDeviceId = hostDeviceId.trim(),
                        hostDeviceName = deviceName.trim(),
                        hostConnectPort = hostConnectPort,
                        onPeerPaired = onPeerPaired,
                        failedAttempts = failedAttempts,
                        claimed = claimed,
                    )
                }
            } finally {
                key.fill(0)
                runCatching { sock.close() }
                if (!claimed.get() && _state.value.status == WearSyncServerStatus.WAITING) {
                    _state.value = _state.value.copy(
                        status = if (failedAttempts.get() >= WEAR_SYNC_MAX_ATTEMPTS) {
                            WearSyncServerStatus.LOCKED_OUT
                        } else {
                            WearSyncServerStatus.EXPIRED
                        },
                        remainingSeconds = 0,
                    )
                }
            }
        }

        if (broadcastDiscovery) {
            beaconJob = scope.launch(ioDispatcher) {
                val payload = JSONObject().apply {
                    put("proto", WEAR_SYNC_PROTOCOL_ID)
                    put("device_name", deviceName.take(48))
                    put("port", listenPort)
                    put("salt", saltHex)
                }.toString().toByteArray(Charsets.UTF_8)

                runCatching {
                    DatagramSocket().use { udp ->
                        udp.broadcast = true
                        while (isActive && !stopped.get() && !claimed.get() && System.currentTimeMillis() < deadlineMs) {
                            val targets = collectBroadcastAddresses()
                            for (target in targets) {
                                runCatching {
                                    udp.send(DatagramPacket(payload, payload.size, target, discoveryPort))
                                }
                            }
                            delay(1_200L)
                        }
                    }
                }
            }
        }

        if (platformBridge != null && platformBridge.isWearDataLayerSupported) {
            dataLayerJob = scope.launch(ioDispatcher) {
                val offerPayload = JSONObject().apply {
                    put("proto", WEAR_SYNC_PROTOCOL_ID)
                    put("device_name", deviceName.take(48))
                    put("host_address", lanHost)
                    put("port", listenPort)
                    put("salt", saltHex)
                }.toString().toByteArray(Charsets.UTF_8)

                val nodes = runCatching { platformBridge.refreshWearNodes() }.getOrDefault(emptyList())
                for (node in nodes) {
                    platformBridge.sendWearMessage(node.id, WEAR_SYNC_DATA_LAYER_OFFER_PATH, offerPayload)
                }

                platformBridge.observeWearMessages(WEAR_SYNC_DATA_LAYER_CLAIM_PATH).collect { msg ->
                    if (!isActive || stopped.get() || claimed.get() || System.currentTimeMillis() >= deadlineMs) {
                        return@collect
                    }
                    val reqJson = runCatching { JSONObject(String(msg.data, Charsets.UTF_8)) }.getOrNull()
                    if (reqJson == null) {
                        val errBody = JSONObject().apply {
                            put("status", 400)
                            put("error", "invalid_json")
                        }.toString().toByteArray(Charsets.UTF_8)
                        platformBridge.sendWearMessage(msg.sourceNodeId, WEAR_SYNC_DATA_LAYER_RESPONSE_PATH, errBody)
                        return@collect
                    }
                    val (statusCode, jsonBody) = processClaimRequest(
                        reqJson = reqJson,
                        key = key,
                        saltHex = saltHex,
                        cookieHeader = cleanCookie,
                        hostDeviceId = hostDeviceId.trim(),
                        hostDeviceName = deviceName.trim(),
                        hostConnectPort = hostConnectPort,
                        onPeerPaired = onPeerPaired,
                        failedAttempts = failedAttempts,
                        claimed = claimed,
                    )
                    val wrapped = runCatching {
                        JSONObject(jsonBody).put("status", statusCode).toString()
                    }.getOrDefault("""{"status":$statusCode,"error":"invalid_response"}""")
                    platformBridge.sendWearMessage(
                        msg.sourceNodeId,
                        WEAR_SYNC_DATA_LAYER_RESPONSE_PATH,
                        wrapped.toByteArray(Charsets.UTF_8),
                    )
                    if (statusCode == 200) {
                        _state.value = _state.value.copy(
                            status = WearSyncServerStatus.COMPLETED,
                            remainingSeconds = 0,
                            error = null,
                        )
                        stopInternal(keepTerminalState = true)
                    }
                }
            }
        }

        countdownJob = scope.launch(ioDispatcher) {
            while (isActive && !stopped.get() && !claimed.get()) {
                val remMs = deadlineMs - System.currentTimeMillis()
                if (remMs <= 0L) {
                    if (!claimed.get() && _state.value.status == WearSyncServerStatus.WAITING) {
                        _state.value = _state.value.copy(
                            status = WearSyncServerStatus.EXPIRED,
                            remainingSeconds = 0,
                        )
                    }
                    stopInternal(keepTerminalState = true)
                    break
                }
                _state.value = _state.value.copy(remainingSeconds = ((remMs + 999L) / 1000L).toInt())
                delay(1_000L)
            }
        }
    }

    fun getActiveBeaconForTesting(): WearSyncSenderBeacon? {
        val current = _state.value
        if (current.status != WearSyncServerStatus.WAITING || current.port <= 0) return null
        return null
    }

    fun stop() {
        stopInternal(keepTerminalState = false)
    }

    private fun stopInternal(keepTerminalState: Boolean) {
        stopped.set(true)
        acceptJob?.cancel()
        acceptJob = null
        beaconJob?.cancel()
        beaconJob = null
        dataLayerJob?.cancel()
        dataLayerJob = null
        countdownJob?.cancel()
        countdownJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        if (!keepTerminalState) {
            _state.value = WearSyncServerState(status = WearSyncServerStatus.IDLE)
        }
    }

    private fun handleClient(
        client: Socket,
        key: ByteArray,
        saltHex: String,
        cookieHeader: String,
        hostDeviceId: String,
        hostDeviceName: String,
        hostConnectPort: Int,
        onPeerPaired: ((peerDeviceId: String, peerDeviceName: String, sharedSecret: String) -> Unit)?,
        failedAttempts: AtomicInteger,
        claimed: AtomicBoolean,
    ) {
        client.use { socket ->
            socket.soTimeout = 4_000
            val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
            if (!SonataConnectClient.isSafeLanPeerHost(remoteIp)) {
                writeHttpJson(socket, 403, """{"error":"forbidden"}""")
                return
            }
            val parsed = readHttpRequest(socket) ?: run {
                writeHttpJson(socket, 400, """{"error":"bad_request"}""")
                return
            }
            if (parsed.method == "GET" && parsed.path == "/sync/info") {
                val body = JSONObject().apply {
                    put("proto", WEAR_SYNC_PROTOCOL_ID)
                    put("salt", saltHex)
                    put("device_name", Build.MODEL?.takeIf { it.isNotBlank() } ?: SonataConnectClient.DEFAULT_DEVICE_NAME)
                }.toString()
                writeHttpJson(socket, 200, body)
                return
            }
            if (parsed.method != "POST" || parsed.path != "/sync/claim") {
                writeHttpJson(socket, 404, """{"error":"not_found"}""")
                return
            }
            if (claimed.get()) {
                writeHttpJson(socket, 410, """{"error":"already_claimed"}""")
                return
            }
            val reqJson = runCatching { JSONObject(parsed.body) }.getOrNull() ?: run {
                writeHttpJson(socket, 400, """{"error":"invalid_json"}""")
                return
            }
            val (statusCode, respBody) = processClaimRequest(
                reqJson = reqJson,
                key = key,
                saltHex = saltHex,
                cookieHeader = cookieHeader,
                hostDeviceId = hostDeviceId,
                hostDeviceName = hostDeviceName,
                hostConnectPort = hostConnectPort,
                onPeerPaired = onPeerPaired,
                failedAttempts = failedAttempts,
                claimed = claimed,
            )
            writeHttpJson(socket, statusCode, respBody)
            if (statusCode == 200) {
                _state.value = _state.value.copy(
                    status = WearSyncServerStatus.COMPLETED,
                    remainingSeconds = 0,
                    error = null,
                )
                stopInternal(keepTerminalState = true)
            }
        }
    }

    private fun processClaimRequest(
        reqJson: JSONObject,
        key: ByteArray,
        saltHex: String,
        cookieHeader: String,
        hostDeviceId: String,
        hostDeviceName: String,
        hostConnectPort: Int,
        onPeerPaired: ((peerDeviceId: String, peerDeviceName: String, sharedSecret: String) -> Unit)?,
        failedAttempts: AtomicInteger,
        claimed: AtomicBoolean,
    ): Pair<Int, String> {
        val nonce = reqJson.optString("nonce", "").trim()
        val proof = reqJson.optString("proof", "").trim()
        if (nonce.length < 16 || proof.length != 64) {
            return 400 to """{"error":"invalid_fields"}"""
        }
        if (!WearSessionSyncCrypto.verifyClaimProof(key, nonce, proof)) {
            val attempts = failedAttempts.incrementAndGet()
            return if (attempts >= WEAR_SYNC_MAX_ATTEMPTS) {
                _state.value = _state.value.copy(
                    status = WearSyncServerStatus.LOCKED_OUT,
                    remainingSeconds = 0,
                    error = WearSyncError.LOCKED_OUT,
                )
                stopInternal(keepTerminalState = true)
                429 to """{"error":"locked_out"}"""
            } else {
                401 to """{"error":"invalid_pin"}"""
            }
        }
        if (!claimed.compareAndSet(false, true)) {
            return 410 to """{"error":"already_claimed"}"""
        }
        val peerDeviceId = reqJson.optString("device_id", "").trim()
        val peerDeviceName = reqJson.optString("device_name", "").trim().ifBlank { "Wear OS Watch" }
        val connectSecret = if (hostDeviceId.isNotEmpty() && peerDeviceId.isNotEmpty()) {
            WearSessionSyncCrypto.generateRandomHex(32)
        } else {
            ""
        }
        if (connectSecret.isNotEmpty()) {
            onPeerPaired?.invoke(peerDeviceId, peerDeviceName, connectSecret)
        }
        val encryptedEnvelope = JSONObject().apply {
            put("cookie", cookieHeader)
            if (connectSecret.isNotEmpty()) {
                put("connect_secret", connectSecret)
                put("device_id", hostDeviceId)
                put("device_name", hostDeviceName)
                put("connect_port", hostConnectPort)
            }
        }.toString()
        val (ivB64, ctB64) = WearSessionSyncCrypto.encryptPayload(
            key = key,
            saltHex = saltHex,
            nonceHex = nonce,
            plaintext = encryptedEnvelope,
        )
        val resp = JSONObject().apply {
            put("iv", ivB64)
            put("ciphertext", ctB64)
        }.toString()
        return 200 to resp
    }

    private data class SimpleHttpRequest(
        val method: String,
        val path: String,
        val body: String,
    )

    private fun readHttpRequest(socket: Socket): SimpleHttpRequest? {
        val input = BufferedInputStream(socket.getInputStream())
        val headerBuf = ByteArrayOutputStream()
        var prev = -1
        var cur: Int
        var headerEndFound = false
        while (headerBuf.size() < 8_192) {
            cur = input.read()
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
            prev = cur
        }
        if (!headerEndFound && prev == -1) return null
        val headerLines = headerBuf.toString(Charsets.US_ASCII.name()).split("\r\n")
        val requestLine = headerLines.firstOrNull()?.trim()?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val method = requestLine[0].uppercase(Locale.ROOT)
        val path = requestLine[1].substringBefore('?')
        var contentLength = 0
        for (line in headerLines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                contentLength = line.substring(idx + 1).trim().toIntOrNull()?.coerceIn(0, 16_384) ?: 0
            }
        }
        val bodyBytes = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val r = input.read(bodyBytes, readTotal, contentLength - readTotal)
            if (r <= 0) break
            readTotal += r
        }
        return SimpleHttpRequest(
            method = method,
            path = path,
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
            410 -> "Gone"
            429 -> "Too Many Requests"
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

/**
 * Watch-side receiver discovering active phone [WearSessionSyncServer] beacons on the private LAN
 * and claiming the encrypted YouTube Music session cookie with the user-entered 6-digit PIN.
 */
class WearSessionSyncClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .writeTimeout(4, TimeUnit.SECONDS)
        .build(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val discoveryPort: Int = WEAR_SYNC_DISCOVERY_PORT,
    private val platformBridge: SonataPlatformBridge? = null,
) {
    suspend fun discoverSenders(timeoutMs: Long = 3_500L): List<WearSyncSenderBeacon> =
        withContext(ioDispatcher) {
            val found = LinkedHashMap<String, WearSyncSenderBeacon>()
            val clampedTimeout = timeoutMs.coerceIn(500L, 10_000L)

            val dataLayerCollector = if (platformBridge != null && platformBridge.isWearDataLayerSupported) {
                launch {
                    withTimeoutOrNull(clampedTimeout) {
                        platformBridge.observeWearMessages(WEAR_SYNC_DATA_LAYER_OFFER_PATH).collect { msg ->
                            val raw = String(msg.data, Charsets.UTF_8)
                            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@collect
                            if (obj.optString("proto") != WEAR_SYNC_PROTOCOL_ID) return@collect
                            val host = obj.optString("host_address", "").trim()
                            val port = obj.optInt("port", 0)
                            val salt = obj.optString("salt", "").trim()
                            val name = obj.optString("device_name", "").trim().ifBlank { msg.sourceNodeId }
                            if (salt.length >= 16) {
                                synchronized(found) {
                                    found["datalayer:${msg.sourceNodeId}"] = WearSyncSenderBeacon(
                                        deviceName = name,
                                        hostAddress = host,
                                        port = port,
                                        saltHex = salt,
                                        wearNodeId = msg.sourceNodeId,
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                null
            }

            val deadline = System.currentTimeMillis() + clampedTimeout
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(discoveryPort))
                    soTimeout = 450
                }
                val buf = ByteArray(1_024)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val senderIp = packet.address?.hostAddress.orEmpty()
                    if (!SonataConnectClient.isSafeLanPeerHost(senderIp)) continue
                    val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    if (obj.optString("proto") != WEAR_SYNC_PROTOCOL_ID) continue
                    val port = obj.optInt("port", 0)
                    val salt = obj.optString("salt", "").trim()
                    val name = obj.optString("device_name", "").trim().ifBlank { senderIp }
                    if (port in 1..65535 && salt.length >= 16) {
                        synchronized(found) {
                            found["$senderIp:$port"] = WearSyncSenderBeacon(
                                deviceName = name,
                                hostAddress = senderIp,
                                port = port,
                                saltHex = salt,
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Best-effort LAN discovery; caller can retry or connect directly.
            } finally {
                runCatching { socket?.close() }
                dataLayerCollector?.cancel()
            }
            synchronized(found) { found.values.toList() }
        }

    suspend fun fetchSenderInfo(hostAddress: String, port: Int): Result<WearSyncSenderBeacon> =
        withContext(ioDispatcher) {
            if (!SonataConnectClient.isSafeLanPeerHost(hostAddress) || port !in 1..65535) {
                return@withContext Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
            }
            val formattedHost = if (hostAddress.contains(':') && !hostAddress.startsWith("[")) {
                "[$hostAddress]"
            } else {
                hostAddress
            }
            val req = Request.Builder()
                .url("http://$formattedHost:$port/sync/info")
                .get()
                .build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
                    }
                    val body = resp.body?.string().orEmpty()
                    val obj = JSONObject(body)
                    if (obj.optString("proto") != WEAR_SYNC_PROTOCOL_ID) {
                        return@withContext Result.failure(WearSyncException(WearSyncError.INVALID_RESPONSE))
                    }
                    val salt = obj.optString("salt", "").trim()
                    val name = obj.optString("device_name", "").trim().ifBlank { hostAddress }
                    if (salt.length < 16) {
                        return@withContext Result.failure(WearSyncException(WearSyncError.INVALID_RESPONSE))
                    }
                    Result.success(
                        WearSyncSenderBeacon(
                            deviceName = name,
                            hostAddress = hostAddress,
                            port = port,
                            saltHex = salt,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
            }
        }

    suspend fun claimSession(
        beacon: WearSyncSenderBeacon,
        pin: String,
        localDeviceId: String = "",
        localDeviceName: String = "",
    ): Result<WearSyncClaimResult> = withContext(ioDispatcher) {
        val nodeId = beacon.wearNodeId?.trim()?.takeIf { it.isNotEmpty() }
        val bridge = platformBridge?.takeIf { it.isWearDataLayerSupported }
        if ((nodeId == null || bridge == null) && (!SonataConnectClient.isSafeLanPeerHost(beacon.hostAddress) || beacon.port !in 1..65535)) {
            return@withContext Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
        }
        val cleanPin = pin.filter(Char::isDigit)
        if (cleanPin.length != 6) {
            return@withContext Result.failure(WearSyncException(WearSyncError.INVALID_PIN))
        }
        val key = WearSessionSyncCrypto.deriveKey(cleanPin, beacon.saltHex)
        try {
            val nonce = WearSessionSyncCrypto.generateRandomHex(16)
            val proof = WearSessionSyncCrypto.computeClaimProof(key, nonce)
            val payload = JSONObject().apply {
                put("nonce", nonce)
                put("proof", proof)
                if (localDeviceId.isNotBlank()) put("device_id", localDeviceId.trim())
                if (localDeviceName.isNotBlank()) put("device_name", localDeviceName.trim())
            }.toString()

            if (nodeId != null && bridge != null) {
                val sendRes = bridge.sendWearMessage(
                    nodeId = nodeId,
                    path = WEAR_SYNC_DATA_LAYER_CLAIM_PATH,
                    payload = payload.toByteArray(Charsets.UTF_8),
                )
                if (sendRes.isSuccess) {
                    val responseMsg = withTimeoutOrNull(6_000L) {
                        bridge.observeWearMessages(WEAR_SYNC_DATA_LAYER_RESPONSE_PATH)
                            .firstOrNull { it.sourceNodeId == nodeId }
                    }
                    if (responseMsg != null) {
                        val obj = runCatching {
                            JSONObject(String(responseMsg.data, Charsets.UTF_8))
                        }.getOrNull()
                        val status = obj?.optInt("status", 0) ?: 0
                        return@withContext when {
                            obj != null && status == 200 -> decodeClaimEnvelope(
                                obj = obj,
                                key = key,
                                saltHex = beacon.saltHex,
                                nonceHex = nonce,
                                peerHostAddress = beacon.hostAddress,
                            )
                            status == 401 -> Result.failure(WearSyncException(WearSyncError.INVALID_PIN))
                            status == 429 -> Result.failure(WearSyncException(WearSyncError.LOCKED_OUT))
                            else -> Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
                        }
                    }
                }
                if (!SonataConnectClient.isSafeLanPeerHost(beacon.hostAddress) || beacon.port !in 1..65535) {
                    return@withContext Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
                }
            }

            val formattedHost = if (beacon.hostAddress.contains(':') && !beacon.hostAddress.startsWith("[")) {
                "[${beacon.hostAddress}]"
            } else {
                beacon.hostAddress
            }
            val req = Request.Builder()
                .url("http://$formattedHost:${beacon.port}/sync/claim")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> {
                        val raw = resp.body?.string().orEmpty()
                        val obj = JSONObject(raw)
                        decodeClaimEnvelope(
                            obj = obj,
                            key = key,
                            saltHex = beacon.saltHex,
                            nonceHex = nonce,
                            peerHostAddress = beacon.hostAddress,
                        )
                    }
                    401 -> Result.failure(WearSyncException(WearSyncError.INVALID_PIN))
                    429 -> Result.failure(WearSyncException(WearSyncError.LOCKED_OUT))
                    else -> Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            Result.failure(WearSyncException(WearSyncError.UNREACHABLE))
        } finally {
            key.fill(0)
        }
    }

    private fun decodeClaimEnvelope(
        obj: JSONObject,
        key: ByteArray,
        saltHex: String,
        nonceHex: String,
        peerHostAddress: String,
    ): Result<WearSyncClaimResult> {
        val iv = obj.optString("iv", "").trim()
        val ct = obj.optString("ciphertext", "").trim()
        if (iv.isEmpty() || ct.isEmpty()) {
            return Result.failure(WearSyncException(WearSyncError.INVALID_RESPONSE))
        }
        val decrypted = WearSessionSyncCrypto.decryptPayload(
            key = key,
            saltHex = saltHex,
            nonceHex = nonceHex,
            ivBase64 = iv,
            ciphertextBase64 = ct,
        ).trim()
        if (decrypted.isEmpty()) {
            return Result.failure(WearSyncException(WearSyncError.INVALID_RESPONSE))
        }
        val claimResult = runCatching {
            val env = JSONObject(decrypted)
            val cookie = env.optString("cookie", "").trim()
            if (cookie.isEmpty()) return@runCatching null
            WearSyncClaimResult(
                cookieHeader = cookie,
                connectSecret = env.optString("connect_secret", "").trim().takeIf { it.isNotEmpty() },
                peerDeviceId = env.optString("device_id", "").trim().takeIf { it.isNotEmpty() },
                peerDeviceName = env.optString("device_name", "").trim().takeIf { it.isNotEmpty() },
                peerConnectPort = env.optInt("connect_port", 0),
                peerHostAddress = peerHostAddress,
            )
        }.getOrNull() ?: WearSyncClaimResult(
            cookieHeader = decrypted,
            peerHostAddress = peerHostAddress,
        )
        return Result.success(claimResult)
    }
}

/**
 * Flavor-safe helper bridging Wear OS session metadata over GMS `DataClient`/`MessageClient`
 * when [SonataPlatformBridge.isWearDataLayerSupported] is `true`, and safely no-oping in FOSS.
 */
object WearDataLayerSyncBridge {
    suspend fun publishWatchStateSnapshot(
        bridge: SonataPlatformBridge,
        deviceName: String,
        trackTitle: String,
        trackArtist: String,
        isPlaying: Boolean,
    ): Result<Unit> {
        if (!bridge.isWearDataLayerSupported) {
            return Result.success(Unit)
        }
        return bridge.putWearDataItem(
            path = WEAR_SYNC_DATA_LAYER_STATE_PATH,
            dataMap = mapOf(
                "device_name" to deviceName,
                "track_title" to trackTitle,
                "track_artist" to trackArtist,
                "is_playing" to isPlaying.toString(),
                "updated_at_ms" to System.currentTimeMillis().toString(),
            ),
        )
    }
}
