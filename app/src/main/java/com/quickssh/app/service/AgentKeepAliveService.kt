package com.quickssh.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.quickssh.app.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Optional lightweight foreground service that keeps [AgentBridgeService], [EmbeddedSshServer],
 * and [LanDiscoveryManager] alive while QuickSSH is in the background so a desktop agent can
 * update QuickSSH configurations without reopening the app first.
 */
class AgentKeepAliveService : Service() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var observerStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setKeepAliveEnabled(applicationContext, false)
            _isRunning.value = false
            releaseLocks()
            val tunnelsActive = TunnelForegroundService.tunnelStates.value.any {
                it.status == TunnelStatus.RUNNING || it.status == TunnelStatus.CONNECTING
            }
            if (!tunnelsActive) {
                LanDiscoveryManager.stop()
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundSafely(buildNotification())) {
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        acquireLocks()
        _isRunning.value = true
        ensureEnabledServices(applicationContext)
        startStateObserver()
        updateNotification()
        return START_STICKY
    }

    private fun startStateObserver() {
        if (observerStarted) return
        observerStarted = true
        serviceScope.launch {
            combine(
                EmbeddedSshServer.state,
                AgentBridgeService.state,
                LanPairingManager.state
            ) { ssh, bridge, pair ->
                Triple(ssh.status to ssh.port, bridge.status to bridge.bridgePort, pair.status to pair.port)
            }.collect {
                LanDiscoveryManager.sync(applicationContext)
                updateNotification()
            }
        }
    }

    override fun onDestroy() {
        _isRunning.value = false
        serviceScope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundSafely(notification: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (_: Exception) {
        false
    }

    private fun updateNotification() {
        runCatching {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentKeepAliveService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val detail = notificationSummary(
            bridgeEnabled = AgentBridgeService.isBridgeEnabled(applicationContext),
            bridgePort = AgentBridgeService.configuredBridgePort(applicationContext),
            sshEnabled = EmbeddedSshServer.isEnabled(applicationContext),
            sshPort = EmbeddedSshServer.configuredPort(applicationContext)
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("QuickSSH Agent Bridge")
            .setContentText(detail)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Agent Bridge Background",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps QuickSSH Agent Bridge and Built-in SSH Server reachable in background"
            setShowBadge(false)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.createNotificationChannel(channel)
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quickssh:agent_keep_alive")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager?.createWifiLock(mode, "quickssh:agent_wifi_lock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
            wifiLock = null
        }
    }

    companion object {
        const val PREFS_KEY_KEEP_ALIVE = "agent_background_keep_alive"
        const val ACTION_START = "com.quickssh.app.action.START_AGENT_KEEP_ALIVE"
        const val ACTION_STOP = "com.quickssh.app.action.STOP_AGENT_KEEP_ALIVE"
        private const val CHANNEL_ID = "quickssh_agent_keep_alive"
        private const val NOTIFICATION_ID = 2048

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private fun settings(context: Context) =
            context.applicationContext.getSharedPreferences(KnownHostsVerifier.SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)

        fun isKeepAliveEnabled(context: Context): Boolean =
            settings(context).getBoolean(PREFS_KEY_KEEP_ALIVE, false)

        fun setKeepAliveEnabled(context: Context, enabled: Boolean) {
            settings(context).edit().putBoolean(PREFS_KEY_KEEP_ALIVE, enabled).apply()
        }

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, AgentKeepAliveService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appContext.startForegroundService(intent)
                } else {
                    appContext.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            _isRunning.value = false
            runCatching {
                appContext.stopService(Intent(appContext, AgentKeepAliveService::class.java))
            }
        }

        fun startIfEnabled(context: Context) {
            val appContext = context.applicationContext
            if (!isKeepAliveEnabled(appContext)) return
            if (!AgentBridgeService.isBridgeEnabled(appContext) && !EmbeddedSshServer.isEnabled(appContext)) return
            start(appContext)
        }

        internal fun ensureEnabledServices(context: Context) {
            val appContext = context.applicationContext
            if (AgentBridgeService.isBridgeEnabled(appContext)) {
                AgentBridgeService.start(
                    context = appContext,
                    bridgePort = AgentBridgeService.configuredBridgePort(appContext),
                    termuxSshPort = AgentBridgeService.configuredTermuxSshPort(appContext)
                )
            }
            if (EmbeddedSshServer.isEnabled(appContext)) {
                EmbeddedSshServer.start(appContext, EmbeddedSshServer.configuredPort(appContext))
            }
            LanDiscoveryManager.sync(appContext)
        }

        internal fun notificationSummary(
            bridgeEnabled: Boolean,
            bridgePort: Int,
            sshEnabled: Boolean,
            sshPort: Int
        ): String {
            val parts = mutableListOf<String>()
            if (bridgeEnabled) parts.add("Gateway 127.0.0.1:$bridgePort")
            if (sshEnabled) parts.add("SSH :$sshPort")
            return if (parts.isEmpty()) {
                "Waiting for Agent Bridge or Built-in SSH"
            } else {
                parts.joinToString(" · ")
            }
        }
    }
}
