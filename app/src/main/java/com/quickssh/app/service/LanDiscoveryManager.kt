package com.quickssh.app.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

enum class LanDiscoveryStatus {
    STOPPED,
    REGISTERING,
    REGISTERED,
    ERROR
}

data class LanDiscoveryState(
    val status: LanDiscoveryStatus = LanDiscoveryStatus.STOPPED,
    val serviceName: String? = null,
    val advertisedPort: Int = 0,
    val errorMessage: String? = null
)

data class LanDiscoveryAdvertisement(
    val deviceName: String,
    val sshPort: Int,
    val bridgePort: Int,
    val pairPort: Int,
    val hostKeyFingerprint: String? = null
) {
    /** Port advertised in the mDNS SRV record (prefer SSH port, fall back to pairing port). */
    val primaryPort: Int
        get() = when {
            sshPort in 1024..65535 -> sshPort
            pairPort in 1024..65535 -> pairPort
            else -> 0
        }

    val shouldAdvertise: Boolean
        get() = primaryPort > 0
}

/**
 * Broadcasts QuickSSH's presence on the local Wi-Fi via Android [NsdManager] (mDNS / DNS-SD)
 * under `_quickssh._tcp.` so PC tools can locate the phone's changing LAN IP automatically.
 *
 * Security invariant: TXT records only publish non-sensitive discovery metadata (device name,
 * SSH/bridge/pairing ports, optional host-key fingerprint prefix) and never expose tokens or keys.
 */
object LanDiscoveryManager {
    const val SERVICE_TYPE = "_quickssh._tcp."
    private const val MAX_SERVICE_NAME_LENGTH = 45
    private const val MAX_TXT_VALUE_LENGTH = 48

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "quickssh-nsd").apply { isDaemon = true }
    }

    private val _state = MutableStateFlow(LanDiscoveryState())
    val state: StateFlow<LanDiscoveryState> = _state.asStateFlow()

    private var nsdManager: NsdManager? = null
    private var activeListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var currentSpec: LanDiscoveryAdvertisement? = null

    /**
     * Reconciles the active mDNS advertisement against the current runtime state of
     * [EmbeddedSshServer], [AgentBridgeService], and [LanPairingManager].
     */
    fun sync(context: Context) {
        val appContext = context.applicationContext
        val sshState = EmbeddedSshServer.state.value
        val sshPort = if (sshState.status == EmbeddedSshStatus.RUNNING) sshState.port else 0
        val bridgeState = AgentBridgeService.state.value
        val bridgePort = if (bridgeState.status == AgentBridgeStatus.RUNNING) bridgeState.bridgePort else 0
        val pairState = LanPairingManager.state.value
        val pairPort = if (pairState.isActive && pairState.port in 1024..65535) pairState.port else 0

        val spec = LanDiscoveryAdvertisement(
            deviceName = defaultDeviceName(),
            sshPort = sshPort,
            bridgePort = bridgePort,
            pairPort = pairPort,
            hostKeyFingerprint = sshState.hostKeyFingerprint
        )
        executor.execute {
            applySpecLocked(appContext, spec)
        }
    }

    fun stop() {
        executor.execute {
            unregisterLocked()
            currentSpec = null
            _state.value = LanDiscoveryState(status = LanDiscoveryStatus.STOPPED)
        }
    }

    private fun applySpecLocked(context: Context, spec: LanDiscoveryAdvertisement) {
        if (!spec.shouldAdvertise) {
            if (currentSpec != null || activeListener != null) {
                unregisterLocked()
                currentSpec = null
            }
            _state.value = LanDiscoveryState(status = LanDiscoveryStatus.STOPPED)
            return
        }

        if (spec == currentSpec && activeListener != null &&
            (_state.value.status == LanDiscoveryStatus.REGISTERED || _state.value.status == LanDiscoveryStatus.REGISTERING)
        ) {
            return
        }

        unregisterLocked()
        currentSpec = spec

        val manager = runCatching {
            context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        }.getOrNull()

        if (manager == null) {
            _state.value = LanDiscoveryState(
                status = LanDiscoveryStatus.ERROR,
                errorMessage = "NsdManager unavailable"
            )
            return
        }
        nsdManager = manager
        acquireMulticastLock(context)

        val serviceName = buildServiceName(spec.deviceName)
        val serviceInfo = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = SERVICE_TYPE
            this.port = spec.primaryPort
            buildTxtAttributes(spec).forEach { (key, value) ->
                setAttribute(key, value)
            }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                if (activeListener !== this) return
                _state.value = LanDiscoveryState(
                    status = LanDiscoveryStatus.REGISTERED,
                    serviceName = info.serviceName,
                    advertisedPort = spec.primaryPort
                )
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                if (activeListener !== this) return
                activeListener = null
                releaseMulticastLock()
                _state.value = LanDiscoveryState(
                    status = LanDiscoveryStatus.ERROR,
                    errorMessage = "mDNS registration failed (code $errorCode)"
                )
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                if (activeListener === this) {
                    activeListener = null
                }
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                if (activeListener === this) {
                    activeListener = null
                }
            }
        }

        activeListener = listener
        _state.value = LanDiscoveryState(
            status = LanDiscoveryStatus.REGISTERING,
            serviceName = serviceName,
            advertisedPort = spec.primaryPort
        )
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            activeListener = null
            releaseMulticastLock()
            _state.value = LanDiscoveryState(
                status = LanDiscoveryStatus.ERROR,
                errorMessage = e.localizedMessage ?: e.javaClass.simpleName
            )
        }
    }

    private fun unregisterLocked() {
        val listener = activeListener
        activeListener = null
        if (listener != null) {
            runCatching { nsdManager?.unregisterService(listener) }
        }
        releaseMulticastLock()
    }

    private fun acquireMulticastLock(context: Context) {
        runCatching {
            if (multicastLock == null) {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("quickssh:mdns")?.apply {
                    setReferenceCounted(false)
                }
            }
            multicastLock?.let { lock ->
                if (!lock.isHeld) lock.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { lock ->
                if (lock.isHeld) lock.release()
            }
        }
    }

    internal fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return when {
            model.isEmpty() -> "Android"
            manufacturer.isNotEmpty() && !model.startsWith(manufacturer, ignoreCase = true) -> "$manufacturer $model"
            else -> model
        }
    }

    internal fun buildServiceName(deviceName: String): String {
        val sanitized = deviceName
            .replace(Regex("""[^A-Za-z0-9\-_ ]"""), "")
            .trim()
            .replace(Regex("""\s+"""), "-")
            .ifEmpty { "Android" }
        val base = "QuickSSH-$sanitized"
        return if (base.length <= MAX_SERVICE_NAME_LENGTH) base else base.take(MAX_SERVICE_NAME_LENGTH).trimEnd('-')
    }

    internal fun buildTxtAttributes(spec: LanDiscoveryAdvertisement): Map<String, String> {
        val attrs = linkedMapOf(
            "v" to "1",
            "device" to spec.deviceName.trim().ifEmpty { "Android" }.take(MAX_TXT_VALUE_LENGTH),
            "ssh_port" to spec.sshPort.coerceIn(0, 65535).toString(),
            "bridge_port" to spec.bridgePort.coerceIn(0, 65535).toString(),
            "pair_port" to spec.pairPort.coerceIn(0, 65535).toString()
        )
        spec.hostKeyFingerprint?.trim()?.takeIf { it.isNotEmpty() }?.let { fp ->
            attrs["fp"] = fp.take(MAX_TXT_VALUE_LENGTH)
        }
        return attrs
    }
}
