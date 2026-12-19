package com.tickin.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class HostService : Service() {
    private var gateServer: HostHttpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncLoop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString("state", "Stopped")
                .putString("addresses", "Host service stopped. Start it when ready.")
                .putString("error", "")
                .apply()
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, notification())
        acquireLocks()
        if (gateServer == null) {
            gateServer = HostHttpServer(this) { state, addresses, error ->
                getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                    .putString("state", state)
                    .putString("addresses", addresses)
                    .putString("error", error)
                    .apply()
            }
        }
        val preferences = getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getString("state", "Stopped") != "Running") {
            preferences.edit()
                .putString("state", "Starting")
                .putString("addresses", "Checking host availability…")
                .putString("error", "")
                .apply()
        }
        gateServer?.startServer()
        registerDiscovery()
        startCloudSyncLoop()
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        syncLoop?.cancel()
        syncScope.cancel()
        gateServer?.stopServer()
        gateServer = null
        registrationListener?.let { nsdManager?.unregisterService(it) }
        registrationListener = null
        nsdManager = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (wifiLock?.isHeld == true) wifiLock?.release()
        wakeLock = null
        wifiLock = null
        getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
            .putString("state", "Stopped")
            .apply()
        super.onDestroy()
    }

    private fun acquireLocks() {
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        if (wakeLock?.isHeld != true) {
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Tickin:HostServer")
                .also { it.acquire() }
        }
        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        if (wifiLock?.isHeld != true) {
            @Suppress("DEPRECATION")
            wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Tickin:HostWifi")
                .also { it.acquire() }
        }
    }

    private fun registerDiscovery() {
        if (registrationListener != null) return
        nsdManager = getSystemService(Context.NSD_SERVICE) as NsdManager
        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        val info = NsdServiceInfo().apply {
            serviceName = "Tickin Host"
            serviceType = "_dinnergate._tcp"
            port = 8080
        }
        nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrationListener)
    }

    private fun startCloudSyncLoop() {
        if (syncLoop?.isActive == true) return
        syncLoop = syncScope.launch {
            var failureDelaySeconds = 5L
            while (true) {
                delay(failureDelaySeconds * 1_000L)
                if (!SupabaseSync.hasSavedSession(applicationContext)) continue
                try {
                    SupabaseSync.sync(applicationContext, "", "")
                    failureDelaySeconds = 5L
                    getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                        .putString("error", "")
                        .apply()
                } catch (error: Exception) {
                    failureDelaySeconds = (failureDelaySeconds * 2).coerceAtMost(30L)
                    getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                        .putString("error", "Automatic cloud sync failed: ${error.message ?: "unknown error"}")
                        .apply()
                }
            }
        }
    }

    private fun notification(): Notification {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Gate host", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setContentTitle("Tickin gate host")
            .setContentText("Local gate API is running on port 8080")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    }

    companion object {
        @Volatile
        var isRunning = false
            private set

        const val ACTION_START = "com.tickin.host.START"
        const val ACTION_STOP = "com.tickin.host.STOP"
        const val PREFERENCES = "host_spike"
        private const val CHANNEL_ID = "tickin_gate_host"
        private const val NOTIFICATION_ID = 8080
    }
}
