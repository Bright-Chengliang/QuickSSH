package com.quickssh.app.service

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.sshd.common.config.keys.KeyUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

enum class LanPairingStatus {
    IDLE,
    WAITING_FOR_CLIENT,
    PENDING_APPROVAL,
    APPROVED_WAITING_PICKUP,
    COMPLETED,
    FAILED
}

data class PendingPairingRequest(
    val requestId: String,
    val clientName: String,
    val remoteAddress: String,
    val publicKey: String?,
    val publicKeyFingerprint: String?,
    val createdAtMillis: Long
)

data class PairingGrant(
    val deviceName: String,
    val sshPort: Int,
    val sshUser: String,
    val bridgePort: Int,
    val bridgeToken: String,
    val hostKeyFingerprint: String?,
    val lanAddresses: List<String>,
    val publicKeyInstalled: Boolean
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceName", deviceName)
        put("sshPort", sshPort)
        put("sshUser", sshUser)
        put("bridgePort", bridgePort)
        put("bridgeToken", bridgeToken)
        put("hostKeyFingerprint", hostKeyFingerprint ?: JSONObject.NULL)
        put("lanAddresses", JSONArray(lanAddresses))
        put("publicKeyInstalled", publicKeyInstalled)
    }
}

data class LanPairingState(
    val status: LanPairingStatus = LanPairingStatus.IDLE,
    val pairingCode: String = "",
    val port: Int = 0,
    val expiresAtMillis: Long = 0L,
    val failedAttempts: Int = 0,
    val pendingRequest: PendingPairingRequest? = null,
    val message: String? = null
) {
    val isActive: Boolean
        get() = status == LanPairingStatus.WAITING_FOR_CLIENT ||
            status == LanPairingStatus.PENDING_APPROVAL ||
            status == LanPairingStatus.APPROVED_WAITING_PICKUP
}

/**
 * Pure, unit-testable state machine for a short-lived LAN pairing window.
 *
 * Flow:
 * 1. Phone starts a session with a 6-digit code (TTL = 180s, max 5 failed code guesses).
 * 2. PC POSTs `/pair/request` with `{code, clientName, publicKey?}` -> enters `PENDING_APPROVAL`
 *    and receives `{requestId, requestSecret}` to poll `/pair/status`.
 * 3. Phone user taps "Allow" in a confirmation dialog -> session installs the public key,
 *    ensures gateway + SSH server are running, and stores a one-time [PairingGrant].
 * 4. PC polls `GET /pair/status?id=...&secret=...` -> retrieves the grant exactly once, after
 *    which the grant is wiped from memory and the pairing server shuts down.
 */
internal class LanPairingSession(
    val pairingCode: String,
    val deviceName: String,
    val port: Int,
    val expiresAtMillis: Long,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val randomBytesHex: (Int) -> String = ::secureRandomHex,
    private val validatePublicKey: (String) -> String = LanPairingManager::validateAndFingerprintPublicKey
) {
    private val lock = Any()
    private var status: LanPairingStatus = LanPairingStatus.WAITING_FOR_CLIENT
    private var failedAttempts: Int = 0
    private var pendingRequest: PendingPairingRequest? = null
    private var pendingSecret: String? = null
    private var pendingGrant: PairingGrant? = null
    private var rejectedRequestId: String? = null
    private var terminalMessage: String? = null

    fun snapshot(): LanPairingState = synchronized(lock) {
        expireIfNeededLocked()
        LanPairingState(
            status = status,
            pairingCode = pairingCode,
            port = port,
            expiresAtMillis = expiresAtMillis,
            failedAttempts = failedAttempts,
            pendingRequest = pendingRequest,
            message = terminalMessage
        )
    }

    fun isExpired(): Boolean = synchronized(lock) {
        expireIfNeededLocked()
        !snapshotStatusActiveLocked()
    }

    fun handleRequest(
        request: AgentBridgeService.BridgeRequest,
        remoteAddress: String
    ): Pair<AgentBridgeService.HttpResponse, Boolean> {
        val cleanPath = request.rawPath.substringBefore("?")
        val query = parseQuery(request.rawPath.substringAfter("?", ""))

        if (request.method == "GET" && cleanPath == "/pair/info") {
            val snap = snapshot()
            if (!snap.isActive) {
                return jsonResponse(410, "Gone", JSONObject().put("ok", false).put("error", "Pairing session is no longer active")) to false
            }
            val body = JSONObject()
                .put("ok", true)
                .put("app", "QuickSSH")
                .put("deviceName", deviceName)
                .put("expiresAt", expiresAtMillis)
                .put("status", snap.status.name.lowercase())
            return jsonResponse(200, "OK", body) to false
        }

        if (request.method == "POST" && cleanPath == "/pair/request") {
            return handlePairSubmit(request.body, remoteAddress)
        }

        if (request.method == "GET" && cleanPath == "/pair/status") {
            return handlePairPoll(query["id"].orEmpty(), query["secret"].orEmpty())
        }

        return jsonResponse(404, "Not Found", JSONObject().put("ok", false).put("error", "Not found")) to false
    }

    private fun handlePairSubmit(body: String, remoteAddress: String): Pair<AgentBridgeService.HttpResponse, Boolean> {
        val payload = runCatching { JSONObject(body) }.getOrNull()
            ?: return jsonResponse(400, "Bad Request", JSONObject().put("ok", false).put("error", "Invalid JSON body")) to false

        val presentedCode = payload.optString("code", "").replace(Regex("""\s+"""), "")
        val clientName = payload.optString("clientName", "").trim().ifEmpty { "Unknown PC" }.take(64)
        val rawPublicKey = payload.optString("publicKey", "").trim().takeIf { it.isNotEmpty() }

        val keyFingerprint = if (rawPublicKey != null) {
            try {
                validatePublicKey(rawPublicKey)
            } catch (e: IllegalArgumentException) {
                return jsonResponse(
                    400,
                    "Bad Request",
                    JSONObject().put("ok", false).put("error", "Invalid SSH public key: ${e.message}")
                ) to false
            }
        } else {
            null
        }

        synchronized(lock) {
            expireIfNeededLocked()
            if (status == LanPairingStatus.FAILED || status == LanPairingStatus.COMPLETED || status == LanPairingStatus.IDLE) {
                return jsonResponse(410, "Gone", JSONObject().put("ok", false).put("error", terminalMessage ?: "Pairing session closed")) to false
            }
            if (status == LanPairingStatus.PENDING_APPROVAL || status == LanPairingStatus.APPROVED_WAITING_PICKUP) {
                return jsonResponse(
                    409,
                    "Conflict",
                    JSONObject().put("ok", false).put("error", "Another pairing request is already awaiting approval on the phone")
                ) to false
            }

            val codeMatches = presentedCode.length == pairingCode.length && MessageDigest.isEqual(
                presentedCode.toByteArray(StandardCharsets.UTF_8),
                pairingCode.toByteArray(StandardCharsets.UTF_8)
            )
            if (!codeMatches) {
                failedAttempts += 1
                val lockedOut = failedAttempts >= LanPairingManager.MAX_FAILED_ATTEMPTS
                if (lockedOut) {
                    status = LanPairingStatus.FAILED
                    terminalMessage = "配对码连续输错次数过多，已自动关闭"
                }
                val err = if (lockedOut) {
                    "Too many invalid pairing codes; session locked"
                } else {
                    "Invalid pairing code (${LanPairingManager.MAX_FAILED_ATTEMPTS - failedAttempts} attempts remaining)"
                }
                return jsonResponse(403, "Forbidden", JSONObject().put("ok", false).put("error", err)) to lockedOut
            }

            val requestId = randomBytesHex(12)
            val requestSecret = randomBytesHex(24)
            pendingRequest = PendingPairingRequest(
                requestId = requestId,
                clientName = clientName,
                remoteAddress = remoteAddress,
                publicKey = rawPublicKey,
                publicKeyFingerprint = keyFingerprint,
                createdAtMillis = nowMillis()
            )
            pendingSecret = requestSecret
            rejectedRequestId = null
            status = LanPairingStatus.PENDING_APPROVAL

            val reply = JSONObject()
                .put("ok", true)
                .put("status", "pending")
                .put("requestId", requestId)
                .put("requestSecret", requestSecret)
                .put("deviceName", deviceName)
                .put("expiresAt", expiresAtMillis)
            return jsonResponse(202, "Accepted", reply) to false
        }
    }

    private fun handlePairPoll(requestId: String, secret: String): Pair<AgentBridgeService.HttpResponse, Boolean> {
        synchronized(lock) {
            expireIfNeededLocked()
            val expectedSecret = pendingSecret
            val secretValid = !expectedSecret.isNullOrEmpty() &&
                secret.length == expectedSecret.length &&
                MessageDigest.isEqual(
                    secret.toByteArray(StandardCharsets.UTF_8),
                    expectedSecret.toByteArray(StandardCharsets.UTF_8)
                )

            if (!secretValid || requestId.isEmpty()) {
                return jsonResponse(401, "Unauthorized", JSONObject().put("ok", false).put("error", "Invalid pairing session credentials")) to false
            }

            if (rejectedRequestId == requestId) {
                pendingSecret = null
                rejectedRequestId = null
                return jsonResponse(
                    403,
                    "Forbidden",
                    JSONObject().put("ok", false).put("status", "rejected").put("error", "Pairing rejected on the phone")
                ) to false
            }

            val currentPending = pendingRequest
            if (status == LanPairingStatus.PENDING_APPROVAL && currentPending?.requestId == requestId) {
                return jsonResponse(200, "OK", JSONObject().put("ok", true).put("status", "pending")) to false
            }

            if (status == LanPairingStatus.APPROVED_WAITING_PICKUP && pendingGrant != null && currentPending?.requestId == requestId) {
                val grant = pendingGrant!!
                // One-time consumption: erase grant and secret immediately upon delivery.
                pendingGrant = null
                pendingSecret = null
                pendingRequest = null
                status = LanPairingStatus.COMPLETED
                terminalMessage = "已配对：${currentPending.clientName}"
                val reply = JSONObject()
                    .put("ok", true)
                    .put("status", "approved")
                    .put("grant", grant.toJson())
                return jsonResponse(200, "OK", reply) to true
            }

            return jsonResponse(410, "Gone", JSONObject().put("ok", false).put("status", "expired").put("error", terminalMessage ?: "Pairing expired")) to false
        }
    }

    fun approve(requestId: String, grant: PairingGrant): Boolean = synchronized(lock) {
        expireIfNeededLocked()
        if (status != LanPairingStatus.PENDING_APPROVAL || pendingRequest?.requestId != requestId) {
            return false
        }
        pendingGrant = grant
        status = LanPairingStatus.APPROVED_WAITING_PICKUP
        terminalMessage = "已允许 ${pendingRequest?.clientName}，等待电脑接收凭据…"
        true
    }

    fun reject(requestId: String): Boolean = synchronized(lock) {
        expireIfNeededLocked()
        if (status != LanPairingStatus.PENDING_APPROVAL || pendingRequest?.requestId != requestId) {
            return false
        }
        rejectedRequestId = requestId
        pendingRequest = null
        pendingGrant = null
        status = LanPairingStatus.WAITING_FOR_CLIENT
        terminalMessage = "已拒绝上一次配对请求"
        true
    }

    fun expireNow(reason: String = "配对窗口已过期") = synchronized(lock) {
        pendingRequest = null
        pendingSecret = null
        pendingGrant = null
        if (status != LanPairingStatus.COMPLETED) {
            status = LanPairingStatus.FAILED
            terminalMessage = reason
        }
    }

    private fun expireIfNeededLocked() {
        if (snapshotStatusActiveLocked() && nowMillis() >= expiresAtMillis) {
            pendingRequest = null
            pendingSecret = null
            pendingGrant = null
            status = LanPairingStatus.FAILED
            terminalMessage = "配对已超时关闭"
        }
    }

    private fun snapshotStatusActiveLocked(): Boolean =
        status == LanPairingStatus.WAITING_FOR_CLIENT ||
            status == LanPairingStatus.PENDING_APPROVAL ||
            status == LanPairingStatus.APPROVED_WAITING_PICKUP

    private fun jsonResponse(code: Int, text: String, json: JSONObject): AgentBridgeService.HttpResponse =
        AgentBridgeService.HttpResponse(statusCode = code, statusText = text, body = json.toString())

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split("&").mapNotNull { entry ->
            val idx = entry.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val k = java.net.URLDecoder.decode(entry.substring(0, idx), "UTF-8")
            val v = java.net.URLDecoder.decode(entry.substring(idx + 1), "UTF-8")
            k to v
        }.toMap()
    }

    companion object {
        internal fun secureRandomHex(byteCount: Int): String {
            val bytes = ByteArray(byteCount)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Manages the short-lived LAN pairing HTTP listener on an ephemeral TCP port (`0.0.0.0:0`).
 * Never runs unless the user explicitly taps "Pair Computer" in QuickSSH Settings, and
 * automatically shuts down after [PAIRING_TTL_MS], after 5 invalid attempts, or immediately
 * after the approved PC retrieves its one-time credential grant.
 */
object LanPairingManager {
    const val PAIRING_TTL_MS = 180_000L
    const val MAX_FAILED_ATTEMPTS = 5

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val _state = MutableStateFlow(LanPairingState())
    val state: StateFlow<LanPairingState> = _state.asStateFlow()

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var timeoutJob: Job? = null
    @Volatile
    private var activeSession: LanPairingSession? = null

    internal fun newPairingCode(): String {
        val number = SecureRandom().nextInt(1_000_000)
        return "%06d".format(number)
    }

    /** Validates a single OpenSSH public key line and returns its SHA-256 fingerprint. */
    internal fun validateAndFingerprintPublicKey(publicKeyLine: String): String {
        val cleaned = publicKeyLine.trim()
        if (cleaned.contains('\n') || cleaned.contains('\r')) {
            throw IllegalArgumentException("Expected a single public key line")
        }
        val parsed = EmbeddedSshServer.parseAuthorizedKeys(cleaned)
        if (parsed.size != 1) {
            throw IllegalArgumentException("Expected exactly one SSH public key")
        }
        return KeyUtils.getFingerPrint(parsed.first())
    }

    /** Appends [publicKeyLine] into [existingText] unless an equivalent public key is already present. */
    internal fun mergeAuthorizedKey(existingText: String, publicKeyLine: String): Pair<String, Boolean> {
        val incoming = EmbeddedSshServer.parseAuthorizedKeys(publicKeyLine.trim()).single()
        val existingKeys = runCatching { EmbeddedSshServer.parseAuthorizedKeys(existingText) }.getOrDefault(emptyList())
        if (existingKeys.any { KeyUtils.compareKeys(it, incoming) }) {
            return existingText to false
        }
        val trimmed = existingText.trimEnd()
        val merged = if (trimmed.isEmpty()) "${publicKeyLine.trim()}\n" else "$trimmed\n${publicKeyLine.trim()}\n"
        return merged to true
    }

    @Synchronized
    fun startPairing(context: Context): Boolean {
        val appContext = context.applicationContext
        stopInternal(resetToIdle = false, notifyDiscoveryContext = null)

        return try {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", 0))
            }
            val port = socket.localPort
            val code = newPairingCode()
            val expiresAt = System.currentTimeMillis() + PAIRING_TTL_MS
            val session = LanPairingSession(
                pairingCode = code,
                deviceName = LanDiscoveryManager.defaultDeviceName(),
                port = port,
                expiresAtMillis = expiresAt
            )
            serverSocket = socket
            activeSession = session
            _state.value = session.snapshot()
            LanDiscoveryManager.sync(appContext)

            timeoutJob = scope.launch {
                delay(PAIRING_TTL_MS)
                val current = activeSession
                if (current === session && !session.isExpired()) {
                    session.expireNow("配对已超时自动关闭")
                    _state.value = session.snapshot()
                }
                closeSocketAndRefreshDiscovery(appContext, session)
            }

            acceptJob = scope.launch {
                while (isActive && !socket.isClosed) {
                    try {
                        val client = socket.accept()
                        launch { handleClient(appContext, session, client) }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
            true
        } catch (e: Exception) {
            _state.value = LanPairingState(
                status = LanPairingStatus.FAILED,
                message = "无法启动配对服务：${e.localizedMessage ?: e.javaClass.simpleName}"
            )
            LanDiscoveryManager.sync(appContext)
            false
        }
    }

    /**
     * Approves the pending request, automatically installs its SSH public key, ensures both
     * [AgentBridgeService] and [EmbeddedSshServer] are enabled, and stages the one-time grant.
     */
    fun approvePending(
        context: Context,
        requestId: String,
        onServersEnsured: (bridgePort: Int, sshPort: Int, updatedAuthorizedKeys: String) -> Unit = { _, _, _ -> }
    ): Result<PairingGrant> {
        val appContext = context.applicationContext
        val session = activeSession ?: return Result.failure(IllegalStateException("没有进行中的配对会话"))
        val pending = session.snapshot().pendingRequest
            ?.takeIf { it.requestId == requestId }
            ?: return Result.failure(IllegalStateException("配对请求已失效"))

        return runCatching {
            val prefs = appContext.getSharedPreferences(KnownHostsVerifier.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)
            val bridgePort = AgentBridgeService.configuredBridgePort(appContext)
            val termuxSshPort = AgentBridgeService.configuredTermuxSshPort(appContext)
            val sshPort = EmbeddedSshServer.configuredPort(appContext)

            prefs.edit()
                .putBoolean(AgentBridgeService.PREFS_KEY_BRIDGE_ENABLED, true)
                .putBoolean(EmbeddedSshServer.PREFS_KEY_ENABLED, true)
                .commit()

            var publicKeyInstalled = false
            var authorizedKeysText = EmbeddedSshServer.readAuthorizedKeys(appContext)
            pending.publicKey?.let { keyLine ->
                val (merged, added) = mergeAuthorizedKey(authorizedKeysText, keyLine)
                if (added) {
                    EmbeddedSshServer.saveAuthorizedKeys(appContext, merged)
                    authorizedKeysText = EmbeddedSshServer.readAuthorizedKeys(appContext)
                }
                publicKeyInstalled = true
            }

            AgentBridgeService.start(appContext, bridgePort, termuxSshPort)
            EmbeddedSshServer.start(appContext, sshPort)
            val token = AgentBridgeService.bridgeToken(appContext)

            val grant = PairingGrant(
                deviceName = LanDiscoveryManager.defaultDeviceName(),
                sshPort = sshPort,
                sshUser = EmbeddedSshServer.LOGIN_USER,
                bridgePort = bridgePort,
                bridgeToken = token,
                hostKeyFingerprint = EmbeddedSshServer.state.value.hostKeyFingerprint,
                lanAddresses = EmbeddedSshServer.lanAddresses(),
                publicKeyInstalled = publicKeyInstalled
            )

            check(session.approve(requestId, grant)) { "配对状态已变更，无法批准" }
            _state.value = session.snapshot()
            onServersEnsured(bridgePort, sshPort, authorizedKeysText)
            LanDiscoveryManager.sync(appContext)
            grant
        }
    }

    fun rejectPending(requestId: String) {
        val session = activeSession ?: return
        if (session.reject(requestId)) {
            _state.value = session.snapshot()
        }
    }

    fun stopPairing(context: Context) {
        stopInternal(resetToIdle = true, notifyDiscoveryContext = context.applicationContext)
    }

    @Synchronized
    private fun stopInternal(resetToIdle: Boolean, notifyDiscoveryContext: Context?) {
        timeoutJob?.cancel()
        timeoutJob = null
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        activeSession = null
        if (resetToIdle) {
            _state.value = LanPairingState(status = LanPairingStatus.IDLE)
        }
        notifyDiscoveryContext?.let { LanDiscoveryManager.sync(it) }
    }

    private fun closeSocketAndRefreshDiscovery(context: Context, session: LanPairingSession) {
        synchronized(this) {
            if (activeSession !== session) return
            timeoutJob?.cancel()
            timeoutJob = null
            acceptJob?.cancel()
            acceptJob = null
            runCatching { serverSocket?.close() }
            serverSocket = null
            activeSession = null
        }
        LanDiscoveryManager.sync(context)
    }

    private suspend fun handleClient(
        context: Context,
        session: LanPairingSession,
        socket: Socket
    ) = withContext(Dispatchers.IO) {
        var shouldShutdown = false
        socket.use { s ->
            runCatching {
                s.soTimeout = 5_000
                val request = AgentBridgeService.readRequest(BufferedInputStream(s.getInputStream())) ?: return@use
                val remoteIp = s.inetAddress?.hostAddress ?: "unknown"
                val (response, closeAfter) = session.handleRequest(request, remoteIp)
                shouldShutdown = closeAfter
                _state.value = session.snapshot()

                val writer = OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8)
                val payload = if (response.body.endsWith("\n")) response.body else response.body + "\n"
                writer.write("HTTP/1.1 ${response.statusCode} ${response.statusText}\r\n")
                writer.write("Content-Type: ${response.contentType}\r\n")
                writer.write("Content-Length: ${payload.toByteArray(StandardCharsets.UTF_8).size}\r\n")
                writer.write("Connection: close\r\n\r\n")
                writer.write(payload)
                writer.flush()
            }
        }
        if (shouldShutdown) {
            delay(350)
            closeSocketAndRefreshDiscovery(context, session)
        }
    }
}
