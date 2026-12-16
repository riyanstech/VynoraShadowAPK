package com.vynora.monitor

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textview.MaterialTextView
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val API_BASE = "https://vynora-shadow.vercel.app"
    private var deviceId: String? = null

    private lateinit var cardStatus: MaterialCardView
    private lateinit var imgStatusIcon: ImageView
    private lateinit var tvStatusTitle: MaterialTextView
    private lateinit var tvStatusDesc: MaterialTextView
    private lateinit var tvStatusPill: TextView
    private lateinit var btnGrantPermissions: MaterialButton
    private lateinit var btnStartScreenShare: MaterialButton
    private lateinit var etManualCode: EditText
    private lateinit var btnManualConnect: MaterialButton

    private var pendingScreenCaptureAfterPermission = false
    private var hasAutoTriggeredThisSession = false

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val barcodeLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents.isNullOrBlank()) {
            Toast.makeText(this, "Scan cancelled", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        handleScanResult(contents)
    }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
            val denied = permissions.filterValues { !it }.keys
            if (denied.isEmpty()) {
                Toast.makeText(this, "Permissions granted", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(
                    this,
                    "Some permissions were denied — monitoring may not work fully",
                    Toast.LENGTH_LONG
                ).show()
            }
            checkHiddenPermissions()

            // ⭐ Start base service setelah permission request (apapun hasilnya)
            if (deviceId != null && !isServiceRunning()) {
                startBaseService()
            }

            if (pendingScreenCaptureAfterPermission && deviceId != null) {
                pendingScreenCaptureAfterPermission = false
                if (hasCameraPermission() && hasMicPermission()) {
                    launchScreenCapture()
                } else {
                    Toast.makeText(
                        this,
                        "Camera and microphone permissions are required for audio/video streaming",
                        Toast.LENGTH_LONG
                    ).show()
                    updateUIState("paired")
                }
            }
        }

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, ScreenShareService::class.java).apply {
                    putExtra("DEVICE_ID", deviceId)
                    putExtra("DATA", result.data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
                Toast.makeText(this, "Screen sharing started", Toast.LENGTH_SHORT).show()
                updateUIState("active")
            } else {
                Toast.makeText(
                    this,
                    "Screen sharing permission denied — device remains ONLINE with camera mode. Tap 'Start Screen Sharing' to try again",
                    Toast.LENGTH_LONG
                ).show()
                updateUIState("paired")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cardStatus = findViewById(R.id.card_status)
        imgStatusIcon = findViewById(R.id.img_status_icon)
        tvStatusTitle = findViewById(R.id.tv_status_title)
        tvStatusDesc = findViewById(R.id.tv_status_desc)
        tvStatusPill = findViewById(R.id.tv_status_pill)
        btnGrantPermissions = findViewById(R.id.btn_permission)
        btnStartScreenShare = findViewById(R.id.btn_start_share)
        etManualCode = findViewById(R.id.et_manual_code)
        btnManualConnect = findViewById(R.id.btn_manual_connect)

        val prefs = getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
        deviceId = prefs.getString("device_id", null)

        findViewById<MaterialButton>(R.id.btn_start_background)?.visibility = View.GONE

        updateUIState(if (deviceId != null) "paired" else "unpaired")

        btnGrantPermissions.setOnClickListener { requestAllPermissions() }

        findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            val options = ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Point the camera at the QR code")
                setBeepEnabled(false)
                setOrientationLocked(true)
            }
            barcodeLauncher.launch(options)
        }

        btnManualConnect.setOnClickListener {
            handleManualCode(etManualCode.text?.toString().orEmpty())
        }

        etManualCode.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                handleManualCode(etManualCode.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }

        btnStartScreenShare.setOnClickListener {
            if (deviceId == null) {
                Toast.makeText(this, "Please pair the device first", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!isServiceRunning()) startBaseService()

            if (!hasCameraPermission() || !hasMicPermission()) {
                pendingScreenCaptureAfterPermission = true
                requestAllPermissions()
                return@setOnClickListener
            }
            launchScreenCapture()
        }
    }

    override fun onResume() {
        super.onResume()

        // ⭐ FIX: Sinyal APP_FOREGROUND ke service
        // Tujuan:
        // 1. Kalau service sudah jalan (dari BootReceiver dengan DATA_SYNC type),
        //    upgrade FGS type ke CAMERA + MICROPHONE (diizinkan karena app foreground)
        //    → camera mulai bisa diakses
        // 2. Kalau service belum jalan, start fresh
        // 3. Kalau WebRTC sudah ada tapi tidak aktif, force reconnect
        if (deviceId != null) {
            if (isServiceRunning()) {
                try {
                    val intent = Intent(this, ScreenShareService::class.java).apply {
                        action = ScreenShareService.ACTION_APP_FOREGROUND
                    }
                    // startService dari foreground → aman di Android 8+
                    startService(intent)
                    Log.d("MainActivity", "Sent APP_FOREGROUND signal to service")
                } catch (e: Exception) {
                    Log.e("MainActivity", "Failed to send foreground signal: ${e.message}")
                }
            } else {
                // Service belum jalan (setelah reboot, atau habis force-stop)
                startBaseService()
            }
        }

        // Auto-trigger screen capture kalau belum
        if (!hasAutoTriggeredThisSession && deviceId != null && isServiceRunning()) {
            if (hasCameraPermission() && hasMicPermission()) {
                launchScreenCapture()
            }
        }
    }

    private fun requestAllPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissionLauncher.launch(perms.toTypedArray())
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

    private fun checkHiddenPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Toast.makeText(
                    this,
                    "Step 1: Please allow 'All files access'",
                    Toast.LENGTH_LONG
                ).show()
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                intent.data = Uri.parse("package:$packageName")
                startActivity(intent)
                return
            }
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "Step 2: Please allow 'Display over other apps'",
                Toast.LENGTH_LONG
            ).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
    }

    @Suppress("DEPRECATION")
    private fun isServiceRunning(): Boolean {
        val prefs = getSharedPreferences("vynora_prefs", Context.MODE_PRIVATE)
        val flag = prefs.getBoolean("service_running", false)
        if (!flag) return false
        return try {
            val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.getRunningServices(Int.MAX_VALUE).any {
                it.service.className == ScreenShareService::class.java.name
            }
        } catch (_: Exception) {
            flag
        }
    }

    private fun launchScreenCapture() {
        hasAutoTriggeredThisSession = true
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to launch screen capture",
