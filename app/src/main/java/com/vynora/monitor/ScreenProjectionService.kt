package com.vynora.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat

class ScreenProjectionService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = buildNotification()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID_PROJ, notification, fgsType)
            } else {
                startForeground(NOTIFICATION_ID_PROJ, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground MEDIA_PROJECTION failed: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        val screenIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (screenIntent != null) {
            val deviceId = intent?.getStringExtra("DEVICE_ID")
                ?: getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
                    .getString("device_id", null)

            Handler(Looper.getMainLooper()).post {
                val client = ScreenShareService.activeClient
                if (client != null) {
                    Log.d(TAG, "Passing screenIntent to active WebRTCClient")
                    client.updateScreenIntent(screenIntent)
                } else {
                    Log.w(TAG, "activeClient null — storing pendingScreenIntent and starting CoreService")
                    ScreenShareService.pendingScreenIntent = screenIntent
                    if (deviceId != null) {
                        val wakeService = Intent(this, ScreenShareService::class.java).apply {
                            putExtra("DEVICE_ID", deviceId)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            startForegroundService(wakeService)
                        } else {
                            startService(wakeService)
                        }
                    }
                }
            }
        } else {
            Log.e(TAG, "ScreenProjectionService started without DATA intent")
            stopSelf()
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Log.d(TAG, "ScreenProjectionService destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID_PROJ)
            .setContentTitle("Vynora Screen Active")
            .setContentText("Screen is being shared")
            .setSmallIcon(R.drawable.ic_shield)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID_PROJ,
                "Vynora Screen Projection",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "VYNORA_PROJ"
        private const val CHANNEL_ID_PROJ = "VynoraProjectionChannel"
        private const val NOTIFICATION_ID_PROJ = 2
    }
}
