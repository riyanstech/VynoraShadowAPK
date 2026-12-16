package com.vynora.monitor

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class ScreenPermissionActivity : AppCompatActivity() {

    private val launcher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val prefs = getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
            val deviceId = prefs.getString("device_id", null)

            // Tandai bahwa service sedang di-restart untuk screen (cegah offline flicker)
            prefs.edit().putBoolean("switching_to_screen", true).apply()

            // Hentikan service standby terlebih dahulu agar tipe FGS bisa berubah bersih
            try {
                stopService(Intent(this, ScreenShareService::class.java))
            } catch (_: Exception) {}

            // Jalankan service baru dengan tipe mediaProjection sejak awal
            val intent = Intent(this, ScreenShareService::class.java).apply {
                putExtra("DEVICE_ID", deviceId)
                putExtra("DATA", result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        launcher.launch(mpm.createScreenCaptureIntent())
    }
}
