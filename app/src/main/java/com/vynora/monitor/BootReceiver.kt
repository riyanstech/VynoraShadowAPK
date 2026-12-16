package com.vynora.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        // Handle BOOT_COMPLETED, LOCKED_BOOT_COMPLETED, dan MY_PACKAGE_REPLACED (update APK)
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED ||
                     action == "android.intent.action.LOCKED_BOOT_COMPLETED" ||
                     action == Intent.ACTION_MY_PACKAGE_REPLACED

        if (!isBoot) return

        val prefs = context.getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
        val deviceId = prefs.getString("device_id", null)
        if (deviceId == null) {
            Log.d(TAG, "No device_id — skip auto-start")
            return
        }

        val serviceIntent = Intent(context, ScreenShareService::class.java).apply {
            putExtra("DEVICE_ID", deviceId)
            // ⭐ TIDAK kirim DATA extra → service akan start base mode (camera)
            // Tapi tidak persist fgs_type, jadi service akan recompute
            // FGS type sesuai kondisi (Android 14+ → DATA_SYNC only)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.d(TAG, "Service start requested after $action (deviceId=$deviceId)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start service: ${e.message}", e)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
