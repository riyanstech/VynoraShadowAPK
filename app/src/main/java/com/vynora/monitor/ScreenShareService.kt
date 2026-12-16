package com.vynora.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class ScreenShareService : Service() {

    private var webRTCClient: WebRTCClient? = null
    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var currentDeviceId: String? = null

    private val heartbeatExecutor = Executors.newSingleThreadScheduledExecutor()
    private val commandExecutor = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var heartbeatStarted = false

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val statusClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private fun prefs() = getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)

    private fun getDeviceDisplayName(): String {
        val settingsName = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
            } else null
        } catch (_: Exception) { null }

        val manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }

        if (!settingsName.isNullOrBlank()) {
            val trimmed = settingsName.trim()
            if (!trimmed.lowercase().contains(manufacturer.lowercase())) {
                return "$manufacturer $trimmed"
            }
            return trimmed
        }
        return "$manufacturer ${Build.MODEL}"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // ⭐ Handle sinyal dari MainActivity.onResume → upgrade FGS type + start camera
        if (intent?.action == ACTION_APP_FOREGROUND) {
            Log.d(TAG, "APP_FOREGROUND signal received")
            handleAppForeground()
            return START_STICKY
        }

        try {
            createNotificationChannel()
            val notification = buildNotification()

            val p = prefs()
            val newDeviceId = intent?.getStringExtra("DEVICE_ID")
            if (newDeviceId != null) currentDeviceId = newDeviceId
            if (currentDeviceId == null) {
                currentDeviceId = p.getString("device_id", null)
            }

            val screenIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent?.getParcelableExtra("DATA", Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra("DATA")
            }

            if (currentDeviceId == null) {
                Log.w(TAG, "No device_id — cannot start service")
                stopSelf()
                return START_NOT_STICKY
            }

            // ⭐ FIX #1: RECOMPUTE FGS type setiap kali — JANGAN pakai saved value
            // Saved value bisa berisi MEDIA_PROJECTION/CAMERA/MICROPHONE dari sesi
            // sebelumnya yang tidak valid setelah reboot → throw SecurityException
            val fgsType = computeFgsType(screenIntent)

            Log.d(TAG, "Computing FGS type=$fgsType (screen=${screenIntent != null})")

            // ⭐ FIX #2: 3-level fallback chain
            // Level 1: full type (bisa gagal di Android 14+ kalau dari background)
            // Level 2: DATA_SYNC only (diizinkan dari BOOT_COMPLETED di Android 14+)
            // Level 3: plain (fallback terakhir — bisa gagal juga di Android 14+)
            if (!startForegroundWithFallback(fgsType, notification)) {
                Log.e(TAG, "All startForeground levels failed — stopping service")
                stopSelf()
                return START_NOT_STICKY
            }

            p.edit().putBoolean("service_running", true).apply()

            if (!heartbeatStarted) {
                updateStatus("online")
                startHeartbeat()
                startCommandPolling()
                startNetworkMonitoring()
            }

            // ⭐ FIX #3: WebRTC lifecycle
            // - screenIntent ada → screen mode
            // - screenIntent null → camera mode (default setelah reboot)
            if (screenIntent != null) {
                if (webRTCClient == null) {
                    webRTCClient = WebRTCClient(this, currentDeviceId!!, screenIntent)
                    webRTCClient?.startStreaming(screenIntent)
                } else {
                    webRTCClient?.updateScreenIntent(screenIntent)
                }
            } else if (webRTCClient == null) {
                // Base service — start WebRTC with CAMERA mode
                // (Bisa gagal di Android 14+ karena FGS type tidak include CAMERA,
                //  tapi heartbeat + shell commands tetap jalan → device ONLINE)
                webRTCClient = WebRTCClient(this, currentDeviceId!!, null)
                webRTCClient?.startStreaming(null)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fatal error in onStartCommand: ${e.message}", e)
        }

        return START_STICKY
    }

    // ⭐ FIX: Recompute FGS type setiap kali, berdasarkan kondisi aktual
    // Tidak pakai saved value dari prefs (bisa stale)
    private fun computeFgsType(screenIntent: Intent?): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0

        val hasCameraPerm = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        val hasMicPerm = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (screenIntent != null) {
            // Screen flow: butuh MEDIA_PROJECTION
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (hasCameraPerm) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (hasMicPerm) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            return t
        }

        // Base service (no screen)
        // Android 14+: CAMERA + MICROPHONE tidak bisa dari background
        // Android 13-: bisa (BOOT_COMPLETED exemption)
        var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

        val isAndroid14Plus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        if (!isAndroid14Plus) {
            if (hasCameraPerm) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (hasMicPerm) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }

        return t
    }

    // ⭐ 3-level fallback untuk startForeground
    private fun startForegroundWithFallback(fgsType: Int, notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                startForeground(NOTIFICATION_ID, notification)
                Log.d(TAG, "startForeground (pre-Q) succeeded")
                true
            } catch (e: Exception) {
                Log.e(TAG, "startForeground (pre-Q) failed: ${e.message}")
                false
            }
        }

        // Level 1: full computed type
        if (fgsType != 0) {
            try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
                Log.d(TAG, "startForeground Level 1 succeeded: type=$fgsType")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "Level 1 failed (type=$fgsType): ${e.message}")
            }
        }

        // Level 2: DATA_SYNC only (aman di semua versi Android Q+)
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            Log.d(TAG, "startForeground Level 2 (DATA_SYNC) succeeded")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Level 2 (DATA_SYNC) failed: ${e.message}")
        }

        // Level 3: plain startForeground (deprecated API 34+, tapi masih jalan)
        try {
            startForeground(NOTIFICATION_ID, notification)
            Log.d(TAG, "startForeground Level 3 (plain) succeeded")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Level 3 (plain) failed: ${e.message}")
            return false
        }
    }

    // ⭐ Dipanggil saat MainActivity.onResume (app foreground)
    // Upgrade FGS type ke CAMERA + MICROPHONE (diizinkan karena app foreground)
    // + start WebRTC camera mode kalau belum jalan
    private fun handleAppForeground() {
        Log.d(TAG, "handleAppForeground — upgrading FGS type")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasCameraPerm = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            val hasMicPerm = ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (hasCameraPerm) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (hasMicPerm) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

            try {
                startForeground(NOTIFICATION_ID, buildNotification(), t)
                Log.d(TAG, "FGS type upgraded to $t")
            } catch (e: Exception) {
                Log.e(TAG, "FGS upgrade failed: ${e.message}")
            }
        }

        // Start WebRTC camera mode kalau belum ada
        if (webRTCClient == null && currentDeviceId != null) {
            val hasCameraPerm = ContextCompat.checkSelfPermission(
                this, Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (hasCameraPerm) {
                Log.d(TAG, "Starting WebRTC camera mode after foreground signal")
                webRTCClient = WebRTCClient(this, currentDeviceId!!, null)
                webRTCClient?.startStreaming(null)
            }
        } else if (webRTCClient != null) {
            // Force reconnect untuk memastikan camera aktif
            webRTCClient?.forceReconnect("foreground-upgrade")
        }

        // Immediate heartbeat
        sendHeartbeatNow()
    }

    // ⭐ Network monitoring: force reconnect saat network berubah
    private fun startNetworkMonitoring() {
        if (connectivityManager != null) return
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm

            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()

            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d(TAG, "Network available — forcing reconnect")
                    sendHeartbeatNow()
                    webRTCClient?.forceReconnect("network-available")
                }
                override fun onLost(network: Network) {
                    Log.d(TAG, "Network lost")
                }
            }
            networkCallback = callback
            cm.registerNetworkCallback(request, callback)
            Log.d(TAG, "Network monitoring started")
        } catch (e: Exception) {
            Log.e(TAG, "Network monitoring failed: ${e.message}")
        }
    }

    private fun stopNetworkMonitoring() {
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null
        connectivityManager = null
    }

    private fun sendHeartbeatNow() {
        val deviceId = currentDeviceId ?: return
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("status", "online")
            put("device_name", getDeviceDisplayName())
        }
        val body = json.toString().toRequestBody(JSON_MEDIA)
        statusClient.newCall(
            Request.Builder().url("$API_BASE/api/devices/ping").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    // ⭐ onTaskRemoved: user swipe app dari recents → service tetap jalan
    // START_STICKY + foreground service = OS tidak kill service
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(TAG, "onTaskRemoved — app swipe detected, service continues")
        super.onTaskRemoved(rootIntent)
    }

    private fun startCommandPolling() {
        if (commandExecutor.isShutdown) return

        try {
            commandExecutor.execute(object : Runnable {
                override fun run() {
                    if (commandExecutor.isShutdown) return

                    val deviceId = currentDeviceId ?: return
                    val req = Request.Builder()
                        .url("$API_BASE/api/terminal/poll/$deviceId?timeout=8")
                        .build()

                    statusClient.newCall(req).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            scheduleCommandPolling(5)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            var hasData = false
                            response.use { resp ->
                                if (resp.isSuccessful) {
                                    val body = resp.body?.string() ?: ""
                                    try {
                                        val json = JSONObject(body)
                                        if (json.optBoolean("has_command", false)) {
                                            hasData = true
                                            val data = json.getJSONObject("data")
                                            val action = data.getString("action")

                                            if (action == "shell" &&
                                                data.optJSONObject("payload")
                                                    ?.optString("command") == "screen"
                                            ) {
                                                val intent = Intent(
                                                    applicationContext,
                                                    ScreenPermissionActivity::class.java
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                applicationContext.startActivity(intent)
                                            } else {
                                                CommandExecutor.execute(
                                                    applicationContext,
                                                    deviceId,
                                                    action,
                                                    data.optJSONObject("payload") ?: JSONObject()
                                                )
                                            }
                                        }
                                    } catch (_: Exception) {}
                                }
                            }

                            val delay = if (hasData) 1L else 0L
                            scheduleCommandPolling(delay)
                        }
                    })
                }
            })
        } catch (_: RejectedExecutionException) {}
    }

    private fun scheduleCommandPolling(delaySeconds: Long) {
        try {
            if (!commandExecutor.isShutdown) {
                commandExecutor.schedule(
                    object : Runnable {
                        override fun run() { startCommandPolling() }
                    },
                    delaySeconds,
                    TimeUnit.SECONDS
                )
            }
        } catch (_: RejectedExecutionException) {}
    }

    private fun buildNotification(): Notification {
        // Tap notifikasi → buka MainActivity → trigger APP_FOREGROUND signal
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Vynora Active")
            .setContentText("Device is under Vynora protection")
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun startHeartbeat() {
        if (heartbeatStarted) return
        heartbeatStarted = true
        val deviceName = getDeviceDisplayName()

        heartbeatExecutor.scheduleWithFixedDelay({
            val deviceId = currentDeviceId ?: return@scheduleWithFixedDelay
            val json = JSONObject().apply {
                put("device_id", deviceId)
                put("status", "online")
                put("device_name", deviceName)
            }
            val body = json.toString().toRequestBody(JSON_MEDIA)

            statusClient.newCall(
                Request.Builder().url("$API_BASE/api/devices/ping").post(body).build()
            ).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) {
                    response.close()
                }
            })
        }, 0, 15, TimeUnit.SECONDS)
    }

    private fun updateStatus(status: String) {
        val deviceId = currentDeviceId ?: return
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("status", status)
            put("device_name", getDeviceDisplayName())
        }
        val body = json.toString().toRequestBody(JSON_MEDIA)

        statusClient.newCall(
            Request.Builder().url("$API_BASE/api/devices/status").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Vynora Service",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        // ⭐ FIX: JANGAN panggil updateStatus("offline") di sini
        // Alasannya:
        // 1. Kalau service restart karena START_STICKY, onDestroy dipanggil
        //    lalu onStartCommand dipanggil lagi — kalau kita mark offline,
        //    device tampil offline sebentar (false offline)
        // 2. Kalau OS kill service karena memory pressure, onDestroy dipanggil
        //    tapi kita tetap akan restart via STICKY — false offline
        // 3. Server-side timeout (45s) sudah handle offline detection otomatis
        //
        // Jadi cukup skip — biarkan server timeout yang handle.

        Log.d(TAG, "onDestroy — NOT marking offline (server timeout will handle)")

        heartbeatStarted = false
        try { stopNetworkMonitoring() } catch (_: Exception) {}

        // Note: JANGAN hapus "fgs_type" dari prefs, tapi juga JANGAN pakai lagi.
        // Kita selalu recompute fgs_type di computeFgsType().

        try { heartbeatExecutor.shutdownNow() } catch (_: Exception) {}
        try { commandExecutor.shutdownNow() } catch (_: Exception) {}
        try { webRTCClient?.close() } catch (_: Exception) {}
        webRTCClient = null

        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_APP_FOREGROUND = "com.vynora.monitor.APP_FOREGROUND"
        private const val CHANNEL_ID = "VynoraChannel"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "VYNORA_SERVICE"
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
