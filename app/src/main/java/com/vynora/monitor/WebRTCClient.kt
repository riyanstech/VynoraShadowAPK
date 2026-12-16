package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Capturer
import org.webrtc.Camera2Enumerator
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

enum class ShareMode(val wireName: String) {
    SCREEN("screen"),
    CAMERA_FRONT("camera_front"),
    CAMERA_BACK("camera_back");

    companion object {
        fun fromWire(s: String): ShareMode? = values().firstOrNull { it.wireName == s }
    }
}

class WebRTCClient(
    private val context: Context,
    private val deviceId: String,
    private var screenCaptureIntent: Intent? = null
) {
    private val TAG = "VYNORA_WEBRTC"
    private val API_BASE = "https://vynora-shadow.vercel.app"

    private val STANDBY_GRACE_STOP_MS = 15_000L
    private val STANDBY_GRACE_ICE_MS = 60_000L

    private val signalingClient = OkHttpClient.Builder()
        .readTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private val commandClient = OkHttpClient.Builder()
        .readTimeout(15, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null

    private var screenCapturer: VideoCapturer? = null
    private var screenVideoSource: VideoSource? = null
    private var screenSurfaceTextureHelper: SurfaceTextureHelper? = null
    @Volatile private var isScreenCapturerRunning = false
    @Volatile private var screenCapturerGeneration = 0

    private var cameraCapturer: VideoCapturer? = null
    private var cameraVideoSource: VideoSource? = null
    private var cameraSurfaceTextureHelper: SurfaceTextureHelper? = null

    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var audioSender: RtpSender? = null

    @Volatile private var audioEnabled: Boolean = false
    @Volatile private var autoPaused: Boolean = false
    @Volatile private var isAudioTransitioning: Boolean = false

    private var audioManager: AudioManager? = null
    private var recordingCallback: AudioManager.AudioRecordingCallback? = null

    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null

    private var currentMode: ShareMode = ShareMode.CAMERA_FRONT
    @Volatile private var isSwitching = false
    private var answerExecutor: ScheduledExecutorService? = null
    private var iceExecutor: ScheduledExecutorService? = null

    @Volatile private var awaitingScreenPermission = false
    @Volatile private var parentRequestedStream = false
    private var standbyDisposeRunnable: Runnable? = null

    private fun postMain(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post(block)
    }

    fun startStreaming(intent: Intent?) {
        this.screenCaptureIntent = intent
        postMain {
            try {
                if (!factoryInitialized) {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(context)
                            .createInitializationOptions()
                    )
                    factoryInitialized = true
                }

                if (eglBase == null) {
                    eglBase = EglBase.create()
                }

                if (peerConnectionFactory == null) {
                    val adm = try {
                        JavaAudioDeviceModule.builder(context)
                            .setAudioSource(MediaRecorder.AudioSource.MIC)
                            .setSampleRate(48000)
                            .setUseHardwareAcousticEchoCanceler(false)
                            .setUseHardwareNoiseSuppressor(false)
                            .setUseLowLatency(false)
                            .createAudioDeviceModule()
                    } catch (e: Exception) {
                        Log.e(TAG, "ADM setup failed — retry with defaults", e)
                        try {
                            JavaAudioDeviceModule.builder(context).createAudioDeviceModule()
                        } catch (e2: Exception) {
                            Log.e(TAG, "ADM fallback failed", e2)
                            null
                        }
                    }
                    audioDeviceModule = adm

                    val factoryBuilder = PeerConnectionFactory.builder()
                        .setVideoEncoderFactory(
                            DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
                        )
                        .setVideoDecoderFactory(
                            DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
                        )
                    if (adm != null) {
                        factoryBuilder.setAudioDeviceModule(adm)
                    }
                    peerConnectionFactory = factoryBuilder.createPeerConnectionFactory()
                }

                if (intent != null) {
                    parentRequestedStream = true
                    currentMode = ShareMode.SCREEN
                    screenCaptureIntent = intent
                    safeSwitchCapturerAndPC(ShareMode.SCREEN)
                } else {
                    currentMode = ShareMode.CAMERA_FRONT
                    updateDeviceSource(ShareMode.CAMERA_FRONT)
                    Log.d(TAG, "startStreaming standby mode: camera_front")
                }

                startResetPolling()
                startCommandPolling()
                startAutoAudioReleaseDetection()
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR in startStreaming", e)
            }
        }
    }

    fun updateScreenIntent(newIntent: Intent) {
        this.screenCaptureIntent = newIntent
        awaitingScreenPermission = false
        parentRequestedStream = true

        postMain {
            cancelStandbyDispose()
            if (isSwitching) {
                Log.d(TAG, "updateScreenIntent: already switching, posting delayed")
                Handler(Looper.getMainLooper()).postDelayed({
                    safeSwitchCapturerAndPC(ShareMode.SCREEN)
                }, 500)
            } else {
                safeSwitchCapturerAndPC(ShareMode.SCREEN)
            }
        }
    }

    private fun cancelStandbyDispose() {
        standbyDisposeRunnable?.let {
            try { Handler(Looper.getMainLooper()).removeCallbacks(it) } catch (_: Exception) {}
        }
        standbyDisposeRunnable = null
    }

    private fun scheduleStandbyDispose(graceMs: Long) {
        cancelStandbyDispose()
        val r = Runnable {
            Log.d(TAG, "standby grace expired — disposing captures")
            postMain {
                if (peerConnection == null) {
                    val wasScreen = (currentMode == ShareMode.SCREEN)
                    disposeAllCapturers()
                    screenCaptureIntent = null
                    if (wasScreen) dropProjectionFgsType()
                }
            }
        }
        standbyDisposeRunnable = r
        Handler(Looper.getMainLooper()).postDelayed(r, graceMs)
    }

    private fun dropProjectionFgsType() {
        try {
            val intent = Intent(context, ScreenShareService::class.java).apply {
                putExtra("DROP_PROJECTION", true)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (_: Exception) {}
    }

    private fun closePeerConnectionSafely() {
        try { answerExecutor?.shutdownNow() } catch (_: Exception) {}
        answerExecutor = null
        try { iceExecutor?.shutdownNow() } catch (_: Exception) {}
        iceExecutor = null
        try { signalingClient.dispatcher.cancelAll() } catch (_: Exception) {}

        audioEnabled = false
        audioSender = null
        try { audioTrack?.setEnabled(false) } catch (_: Exception) {}
        try { audioTrack?.dispose() } catch (_: Exception) {}
        audioTrack = null
        try { audioSource?.dispose() } catch (_: Exception) {}
        audioSource = null

        val oldVideoSender = videoSender
        if (oldVideoSender != null) {
            try { oldVideoSender.track()?.setEnabled(false) } catch (_: Exception) {}
            try { peerConnection?.removeTrack(oldVideoSender) } catch (_: Exception) {}
            try { oldVideoSender.track()?.dispose() } catch (_: Exception) {}
        }
        videoSender = null

        val pc = peerConnection
        peerConnection = null
        try { pc?.close() } catch (_: Exception) {}
    }

    private fun enterStandby(graceMs: Long, reason: String) {
        Log.d(TAG, "enterStandby ($reason) grace=${graceMs}ms")
        parentRequestedStream = false
        postMain {
            closePeerConnectionSafely()
            if (currentMode == ShareMode.SCREEN || currentMode == ShareMode.CAMERA_FRONT || currentMode == ShareMode.CAMERA_BACK) {
                if (currentMode == ShareMode.SCREEN) {
                    dropProjectionFgsType()
                }
            }
            scheduleStandbyDispose(graceMs)
        }
    }

    private fun requestScreenPermission() {
        if (!parentRequestedStream) {
            Log.d(TAG, "requestScreenPermission: parent not requesting")
            return
        }
        if (awaitingScreenPermission) {
            Log.d(TAG, "requestScreenPermission: already awaiting")
            return
        }
        awaitingScreenPermission = true
        Log.d(TAG, "Launching ScreenPermissionActivity (camera untouched until consent)")
        try {
            val intent = Intent(context, ScreenPermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch ScreenPermissionActivity", e)
            awaitingScreenPermission = false
            return
        }
        Handler(Looper.getMainLooper()).postDelayed(
            { awaitingScreenPermission = false },
            30_000
        )
    }

    private fun handleWakeRequest() {
        parentRequestedStream = true
        postMain {
            cancelStandbyDispose()
            when (currentMode) {
                ShareMode.SCREEN -> {
                    if (screenCapturer != null && restoreScreenCapturer()) {
                        createNewConnection(withDelay = false)
                        updateDeviceSource(ShareMode.SCREEN)
                    } else if (screenCaptureIntent != null) {
                        try {
                            safeSwitchCapturerAndPC(ShareMode.SCREEN)
                        } catch (e: Exception) {
                            Log.e(TAG, "wake screen stored intent failed", e)
                            screenCaptureIntent = null
                            requestScreenPermission()
                        }
                    } else {
                        requestScreenPermission()
                    }
                }
                ShareMode.CAMERA_FRONT, ShareMode.CAMERA_BACK -> {
                    try {
                        if (videoSource == null) {
                            startCapturerForMode(currentMode)
                        }
                        createNewConnection(withDelay = false)
                        updateDeviceSource(currentMode)
                    } catch (e: Exception) {
                        Log.e(TAG, "handleWakeRequest camera failed", e)
                    }
                }
            }
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        if (audioEnabled == enabled) return
        audioEnabled = enabled
        Log.d(TAG, "setAudioEnabled: $enabled (autoPaused=$autoPaused)")

        postMain {
            try {
                if (enabled) {
                    if (!autoPaused) enableAudioInternal()
                    else Log.d(TAG, "Skipping enableAudio — autoPaused")
                } else {
                    disableAudioInternal()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to toggle audio", e)
            }
        }
    }

    fun isAudioEnabled(): Boolean = audioEnabled

    private fun disableAudioInternal() {
        if (isAudioTransitioning) return
        if (audioSource == null && audioTrack == null && audioSender == null) return

        isAudioTransitioning = true
        try {
            val sender = audioSender
            if (sender != null) {
                try { peerConnection?.removeTrack(sender) } catch (_: Exception) {}
            }
            audioSender = null

            try { audioTrack?.setEnabled(false) } catch (_: Exception) {}
            try { audioTrack?.dispose() } catch (_: Exception) {}
            audioTrack = null

            try { audioSource?.dispose() } catch (_: Exception) {}
            audioSource = null

            Log.d(TAG, "Audio disabled — mic released")
            safeCreateOffer()
        } finally {
            isAudioTransitioning = false
        }
    }

    private fun enableAudioInternal() {
        if (isAudioTransitioning) return
        if (audioSource != null || audioTrack != null || audioSender != null) return

        val factory = peerConnectionFactory
        val pc = peerConnection
        if (factory == null || pc == null) {
            Log.e(TAG, "enableAudio: factory/pc null")
            return
        }

        isAudioTransitioning = true
        try {
            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            }
            val newSource = factory.createAudioSource(audioConstraints)
            val newTrack = factory.createAudioTrack("audio0", newSource)
            newTrack.setEnabled(true)

            audioSource = newSource
            audioTrack = newTrack
            audioSender = pc.addTrack(newTrack, listOf("stream0"))
            Log.d(TAG, "Audio track recreated and added: id=${newTrack.id()}")
            safeCreateOffer()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reacquire audio", e)
            try { audioTrack?.dispose() } catch (_: Exception) {}
            try { audioSource?.dispose() } catch (_: Exception) {}
            audioTrack = null
            audioSource = null
            audioSender = null
        } finally {
            isAudioTransitioning = false
        }
    }

    private fun safeCreateOffer(attempts: Int = 5) {
        val pc = peerConnection ?: return
        val iceState = pc.iceConnectionState()
        if (iceState == PeerConnection.IceConnectionState.FAILED ||
            iceState == PeerConnection.IceConnectionState.CLOSED
        ) return
        if (pc.signalingState() != PeerConnection.SignalingState.STABLE) {
            if (attempts > 0) {
                Handler(Looper.getMainLooper()).postDelayed(
                    { safeCreateOffer(attempts - 1) }, 300
                )
            }
            return
        }
        createOffer()
    }

    private fun startAutoAudioReleaseDetection() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am
            val callback = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(
                    configs: MutableList<AudioRecordingConfiguration>?
                ) {
                    val hasOther = configs?.any { cfg ->
                        val pkg = readClientPackageName(cfg)
                        pkg != null &&
                            pkg != context.packageName &&
                            !pkg.startsWith("android") &&
                            !pkg.startsWith("com.android")
                    } ?: false
                    handleOtherRecordingChange(hasOther)
                }
            }
            recordingCallback = callback
            am.registerAudioRecordingCallback(callback, null)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start auto-release monitoring", e)
        }
    }

    private fun readClientPackageName(cfg: AudioRecordingConfiguration): String? {
        return try {
            cfg.javaClass.getMethod("getClientPackageName").invoke(cfg) as? String
        } catch (_: Exception) { null }
    }

    private fun stopAutoAudioReleaseDetection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recordingCallback != null) {
            try { audioManager?.unregisterAudioRecordingCallback(recordingCallback!!) } catch (_: Exception) {}
            recordingCallback = null
        }
    }

    private fun handleOtherRecordingChange(otherAppRecording: Boolean) {
        if (!audioEnabled) return
        if (isSwitching || isAudioTransitioning) return
        if (otherAppRecording && !autoPaused) {
            autoPaused = true
            postMain { disableAudioInternal() }
        } else if (!otherAppRecording && autoPaused) {
            autoPaused = false
            if (audioEnabled) postMain { enableAudioInternal() }
        }
    }

    fun close() {
        cancelStandbyDispose()
        postMain {
            try { stopAutoAudioReleaseDetection() } catch (_: Exception) {}
            closePeerConnectionSafely()
            disposeAllCapturers()
            try { peerConnectionFactory?.dispose() } catch (_: Exception) {}
            peerConnectionFactory = null
            try { audioDeviceModule?.release() } catch (_: Exception) {}
            audioDeviceModule = null
            try { eglBase?.release() } catch (_: Exception) {}
            eglBase = null
        }
        try { executor.shutdownNow() } catch (_: Exception) {}
        try { answerExecutor?.shutdownNow() } catch (_: Exception) {}
        try { iceExecutor?.shutdownNow() } catch (_: Exception) {}
        answerExecutor = null
        iceExecutor = null
        try { signalingClient.dispatcher.cancelAll() } catch (_: Exception) {}
        try { signalingClient.connectionPool.evictAll() } catch (_: Exception) {}
        try { commandClient.dispatcher.cancelAll() } catch (_: Exception) {}
        try { commandClient.connectionPool.evictAll() } catch (_: Exception) {}
    }

    private fun stopScreenCapturerOnly() {
        screenCapturerGeneration++
        isScreenCapturerRunning = false
        try { screenCapturer?.stopCapture() } catch (_: Exception) {}
    }

    private fun disposeScreenCapturerDelayed(delayMs: Long = 400L) {
        screenCapturerGeneration++
        val capturer = screenCapturer
        val source = screenVideoSource
        val helper = screenSurfaceTextureHelper

        if (videoCapturer === capturer) videoCapturer = null
        if (videoSource === source) videoSource = null
        if (surfaceTextureHelper === helper) surfaceTextureHelper = null

        screenCapturer = null
        screenVideoSource = null
        screenSurfaceTextureHelper = null
        isScreenCapturerRunning = false

        if (capturer == null && source == null && helper == null) return

        Handler(Looper.getMainLooper()).postDelayed({
            try { capturer?.dispose() } catch (_: Exception) {}
            try { source?.dispose() } catch (_: Exception) {}
            try { helper?.dispose() } catch (_: Exception) {}
        }, delayMs)
    }

    private fun stopCameraCapturerOnly() {
        try { cameraCapturer?.stopCapture() } catch (_: Exception) {}
    }

    private fun disposeCameraCapturerDelayed(delayMs: Long = 400L) {
        val capturer = cameraCapturer
        val source = cameraVideoSource
        val helper = cameraSurfaceTextureHelper

        if (videoCapturer === capturer) videoCapturer = null
        if (videoSource === source) videoSource = null
        if (surfaceTextureHelper === helper) surfaceTextureHelper = null

        cameraCapturer = null
        cameraVideoSource = null
        cameraSurfaceTextureHelper = null

        if (capturer == null && source == null && helper == null) return

        Handler(Looper.getMainLooper()).postDelayed({
            try { capturer?.dispose() } catch (_: Exception) {}
            try { source?.dispose() } catch (_: Exception) {}
            try { helper?.dispose() } catch (_: Exception) {}
        }, delayMs)
    }

    private fun disposeScreenCapturer() {
        screenCapturerGeneration++
        val capturer = screenCapturer
        val source = screenVideoSource
        val helper = screenSurfaceTextureHelper

        if (videoCapturer === capturer) videoCapturer = null
        if (videoSource === source) videoSource = null
        if (surfaceTextureHelper === helper) surfaceTextureHelper = null

        screenCapturer = null
        screenVideoSource = null
        screenSurfaceTextureHelper = null
        isScreenCapturerRunning = false

        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}
        try { source?.dispose() } catch (_: Exception) {}
        try { helper?.dispose() } catch (_: Exception) {}
    }

    private fun disposeCameraCapturer() {
        val capturer = cameraCapturer
        val source = cameraVideoSource
        val helper = cameraSurfaceTextureHelper

        if (videoCapturer === capturer) videoCapturer = null
        if (videoSource === source) videoSource = null
        if (surfaceTextureHelper === helper) surfaceTextureHelper = null

        cameraCapturer = null
        cameraVideoSource = null
        cameraSurfaceTextureHelper = null

        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}
        try { source?.dispose() } catch (_: Exception) {}
        try { helper?.dispose() } catch (_: Exception) {}
    }

    private fun disposeAllCapturers() {
        disposeCameraCapturer()
        disposeScreenCapturer()
    }

    private fun computeCaptureSize(w: Int, h: Int, maxDim: Int): Pair<Int, Int> {
        val scale = if (maxOf(w, h) > maxDim) maxDim.toFloat() / maxOf(w, h) else 1f
        val rw = ((w * scale).toInt() / 2) * 2
        val rh = ((h * scale).toInt() / 2) * 2
        return Pair(rw, rh)
    }

    private fun startCapturerForMode(mode: ShareMode) {
        if (mode != ShareMode.SCREEN && ContextCompat.checkSelfPermission(
                context, Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IllegalStateException("Camera permission not granted")
        }

        val factory = peerConnectionFactory ?: throw IllegalStateException("PeerConnectionFactory not ready")
        val egl = eglBase ?: throw IllegalStateException("EglBase not ready")

        val newHelper = SurfaceTextureHelper.create(
            if (mode == ShareMode.SCREEN) "VynoraScreenCaptureThread" else "VynoraCameraCaptureThread",
            egl.eglBaseContext
        )
        val newSource = factory.createVideoSource(false)

        var newCapturer: VideoCapturer? = null
        try {
            newCapturer = when (mode) {
                ShareMode.SCREEN -> {
                    val intent = screenCaptureIntent
                        ?: throw IllegalStateException("Screen intent null")
                    val myGeneration = ++screenCapturerGeneration
                    ScreenCapturerAndroid(intent, object : MediaProjection.Callback() {
                        override fun onStop() {
                            if (myGeneration != screenCapturerGeneration) return
                            Log.d(TAG, "MediaProjection stopped externally")
                            postMain {
                                stopScreenCapturerOnly()
                                disposeScreenCapturerDelayed()
                                dropProjectionFgsType()
                            }
                        }
                    })
                }
                ShareMode.CAMERA_FRONT -> {
                    val enum = Camera2Enumerator(context)
                    val name = enum.deviceNames.firstOrNull { enum.isFrontFacing(it) }
                        ?: throw IllegalStateException("No front camera")
                    Camera2Capturer(context, name, null)
                }
                ShareMode.CAMERA_BACK -> {
                    val enum = Camera2Enumerator(context)
                    val name = enum.deviceNames.firstOrNull { enum.isBackFacing(it) }
                        ?: throw IllegalStateException("No back camera")
                    Camera2Capturer(context, name, null)
                }
            }

            newCapturer.initialize(newHelper, context, newSource.capturerObserver)

            when (mode) {
                ShareMode.SCREEN -> {
                    val dm = context.resources.displayMetrics
                    val (w, h) = computeCaptureSize(dm.widthPixels, dm.heightPixels, 1920)
                    newCapturer.startCapture(w, h, 30)
                    screenCapturer = newCapturer
                    screenVideoSource = newSource
                    screenSurfaceTextureHelper = newHelper
                    isScreenCapturerRunning = true
                }
                else -> {
                    newCapturer.startCapture(1280, 720, 30)
                    cameraCapturer = newCapturer
                    cameraVideoSource = newSource
                    cameraSurfaceTextureHelper = newHelper
                }
            }

            videoCapturer = newCapturer
            videoSource = newSource
            surfaceTextureHelper = newHelper
            currentMode = mode
        } catch (e: Exception) {
            try { newCapturer?.stopCapture() } catch (_: Exception) {}
            try { newCapturer?.dispose() } catch (_: Exception) {}
            try { newSource.dispose() } catch (_: Exception) {}
            try { newHelper.dispose() } catch (_: Exception) {}
            if (mode == ShareMode.SCREEN) {
                screenCapturer = null
                screenVideoSource = null
                screenSurfaceTextureHelper = null
                isScreenCapturerRunning = false
            }
            throw e
        }
    }

    private fun restoreScreenCapturer(): Boolean {
        val capturer = screenCapturer ?: return false
        val source = screenVideoSource ?: return false
        val helper = screenSurfaceTextureHelper ?: return false

        videoCapturer = capturer
        videoSource = source
        surfaceTextureHelper = helper
        currentMode = ShareMode.SCREEN

        if (!isScreenCapturerRunning) {
            try {
                val dm = context.resources.displayMetrics
                val (w, h) = computeCaptureSize(dm.widthPixels, dm.heightPixels, 1920)
                capturer.startCapture(w, h, 30)
                isScreenCapturerRunning = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restart screen capture", e)
                disposeScreenCapturer()
                return false
            }
        }
        return true
    }

    private fun safeSwitchCapturerAndPC(targetMode: ShareMode) {
        isSwitching = true
        postMain {
            try {
                cancelStandbyDispose()

                // 1. Tutup PC & track lama terlebih dahulu (tanpa dispose capturer sinkron)
                closePeerConnectionSafely()

                // 2. Hentikan capture lama (stopCapture aman; dispose ditunda 400ms)
                if (targetMode == ShareMode.SCREEN) {
                    stopCameraCapturerOnly()
                    disposeCameraCapturerDelayed(400L)
                    stopScreenCapturerOnly()
                    disposeScreenCapturerDelayed(400L)
                } else {
                    stopScreenCapturerOnly()
                    disposeScreenCapturerDelayed(400L)
                    dropProjectionFgsType()
                    stopCameraCapturerOnly()
                    disposeCameraCapturerDelayed(400L)
                }

                // 3. Tunggu thread native selesai release baru start capturer baru + PC baru
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        if (!parentRequestedStream) {
                            Log.d(TAG, "safeSwitch: parent no longer requesting, abort")
                            return@postDelayed
                        }
                        startCapturerForMode(targetMode)
                        createNewConnection(withDelay = false)
                        updateDeviceSource(targetMode)
                        Log.d(TAG, "safeSwitchCapturerAndPC: switched to ${targetMode.wireName}")
                    } catch (e: Exception) {
                        Log.e(TAG, "safeSwitch start capturer failed", e)
                    } finally {
                        isSwitching = false
                    }
                }, 450L)
            } catch (e: Exception) {
                Log.e(TAG, "safeSwitch outer failed", e)
                isSwitching = false
            }
        }
    }

    private fun switchSource(mode: ShareMode) {
        if (isSwitching) return
        if (mode == currentMode && videoSource != null && peerConnection != null) return

        parentRequestedStream = true
        cancelStandbyDispose()

        when (mode) {
            ShareMode.SCREEN -> {
                if (screenCapturer != null) {
                    safeSwitchCapturerAndPC(ShareMode.SCREEN)
                } else if (screenCaptureIntent != null) {
                    safeSwitchCapturerAndPC(ShareMode.SCREEN)
                } else {
                    // JANGAN sentuh kamera/PC saat minta izin!
                    // Biarkan kamera tetap jalan sampai user klik Start.
                    requestScreenPermission()
                }
            }
            ShareMode.CAMERA_FRONT, ShareMode.CAMERA_BACK -> {
                if (currentMode == mode && cameraCapturer != null && peerConnection == null) {
                    safeSwitchCapturerAndPC(mode)
                } else {
                    safeSwitchCapturerAndPC(mode)
                }
            }
        }
    }

    private fun startCommandPolling() {
        if (executor.isShutdown) return
        try {
            executor.execute(object : Runnable {
                override fun run() {
                    if (executor.isShutdown) return
                    val req = Request.Builder()
                        .url("$API_BASE/api/signaling/command/$deviceId?timeout=8")
                        .build()
                    commandClient.newCall(req).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            scheduleCommandPolling(2)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            var hasData = false
                            response.use { resp ->
                                if (resp.isSuccessful) {
                                    val body = resp.body?.string() ?: ""
                                    try {
                                        val cmdStr = JSONObject(body).optString("command", "")
                                        if (cmdStr.isNotEmpty() && cmdStr != "null") {
                                            hasData = true
                                            when (cmdStr) {
                                                "stop_stream" -> enterStandby(STANDBY_GRACE_STOP_MS, "stop_stream")
                                                "screen" -> switchSource(ShareMode.SCREEN)
                                                "mute_audio" -> setAudioEnabled(false)
                                                "unmute_audio" -> setAudioEnabled(true)
                                                else -> {
                                                    val mode = ShareMode.fromWire(cmdStr)
                                                    if (mode != null) switchSource(mode)
                                                }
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
            if (!executor.isShutdown) {
                executor.schedule(
                    object : Runnable {
                        override fun run() { startCommandPolling() }
                    },
                    delaySeconds,
                    TimeUnit.SECONDS
                )
            }
        } catch (_: RejectedExecutionException) {}
    }

    private fun updateDeviceSource(mode: ShareMode) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("source", mode.wireName)
        }
        val body = json.toString().toRequestBody(JSON_MEDIA)
        signalingClient.newCall(
            Request.Builder().url("$API_BASE/api/devices/source").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun createNewConnection(withDelay: Boolean = false) {
        cancelStandbyDispose()
        closePeerConnectionSafely()

        try { signalingClient.connectionPool.evictAll() } catch (_: Exception) {}

        val delayMs = if (withDelay) 600L else 0L
        Handler(Looper.getMainLooper()).postDelayed({
            val factory = peerConnectionFactory ?: return@postDelayed
            if (videoSource == null) {
                Log.w(TAG, "createNewConnection: videoSource null — abort")
                return@postDelayed
            }

            val iceServers = listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun3.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun4.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80")
                    .setUsername("49e044d156579e73db8bc010")
                    .setPassword("n6/eFZoSEq6DWzEV")
                    .createIceServer(),
                PeerConnection.IceServer.builder("turn:global.relay.metered.ca:443")
                    .setUsername("49e044d156579e73db8bc010")
                    .setPassword("n6/eFZoSEq6DWzEV")
                    .createIceServer()
            )

            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                iceCandidatePoolSize = 10
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
                rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
                enableCpuOveruseDetection = true
            }

            val observer = object : PeerConnection.Observer {
                override fun onIceCandidate(c: IceCandidate?) {
                    c?.let { sendIceCandidate(it) }
                }
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    Log.d(TAG, "ICE State: $s")
                    if (s == PeerConnection.IceConnectionState.FAILED ||
                        s == PeerConnection.IceConnectionState.CLOSED
                    ) {
                        postMain {
                            if (peerConnection != null) {
                                enterStandby(STANDBY_GRACE_ICE_MS, "ICE $s")
                            }
                        }
                    }
                }
                override fun onIceConnectionReceivingChange(r: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            }

            peerConnection = factory.createPeerConnection(rtcConfig, observer)

            val vs = videoSource
            if (vs != null) {
                factory.createVideoTrack("video0", vs)?.let { track ->
                    videoSender = peerConnection?.addTrack(track, listOf("stream0"))
                }
            }

            if (audioEnabled && !autoPaused) {
                try {
                    val audioConstraints = MediaConstraints().apply {
                        mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
                        mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
                        mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                        mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
                    }
                    val newAudioSource = factory.createAudioSource(audioConstraints)
                    val newAudioTrack = factory.createAudioTrack("audio0", newAudioSource)
                    newAudioTrack.setEnabled(true)
                    audioSource = newAudioSource
                    audioTrack = newAudioTrack
                    audioSender = peerConnection?.addTrack(newAudioTrack, listOf("stream0"))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to setup audio track", e)
                }
            }

            createOffer()
        }, delayMs)
    }

    private fun createOffer() {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }
        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                val modifiedSdp = try {
                    enhanceOpusInSdp(sdp.description)
                } catch (e: Exception) { sdp.description }
                val enhancedSdp = SessionDescription(sdp.type, modifiedSdp)
                peerConnection?.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        applyBitrate()
                        sendSdpOffer(enhancedSdp.description)
                    }
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(e: String?) {}
                }, enhancedSdp)
            }
            override fun onCreateFailure(e: String?) { Log.e(TAG, "createOffer failed: $e") }
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }, constraints)
    }

    private fun enhanceOpusInSdp(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        val result = mutableListOf<String>()
        var opusPayload = ""
        for (line in lines) {
            if (line.startsWith("a=rtpmap:") && line.contains("opus/", ignoreCase = true)) {
                val parts = line.substringAfter("a=rtpmap:").split(" ")
                if (parts.isNotEmpty()) opusPayload = parts[0]
                break
            }
        }
        if (opusPayload.isEmpty()) return sdp
        val fmtpPrefix = "a=fmtp:$opusPayload "
        val newFmtp = "$fmtpPrefix minptime=10;useinbandfec=1;maxaveragebitrate=64000;stereo=0;usedtx=0"
        for (line in lines) {
            if (line.startsWith(fmtpPrefix)) result.add(newFmtp) else result.add(line)
        }
        return result.joinToString("\r\n")
    }

    private fun applyBitrate() {
        try {
            val params = videoSender?.parameters
            if (params != null && !params.encodings.isNullOrEmpty()) {
                params.encodings.forEach { enc ->
                    enc.maxBitrateBps = if (currentMode == ShareMode.SCREEN) 4_000_000 else 2_500_000
                    enc.maxFramerate = 30
                }
                params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                videoSender?.setParameters(params)
            }
            val ap = audioSender?.parameters
            if (ap != null && !ap.encodings.isNullOrEmpty()) {
                ap.encodings.forEach { enc ->
                    enc.maxBitrateBps = 64_000
                    enc.minBitrateBps = 32_000
                }
                audioSender?.setParameters(ap)
            }
        } catch (e: Exception) { Log.e(TAG, "applyBitrate error", e) }
    }

    private fun startResetPolling() {
        try {
            executor.scheduleWithFixedDelay(object : Runnable {
                override fun run() {
                    if (executor.isShutdown) return
                    signalingClient.newCall(
                        Request.Builder().url("$API_BASE/api/signaling/reset/$deviceId").build()
                    ).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {}
                        override fun onResponse(call: Call, response: Response) {
                            response.use { resp ->
                                if (resp.isSuccessful && (resp.body?.string()?.contains("true") == true)) {
                                    if (!executor.isShutdown) handleWakeRequest()
                                }
                            }
                        }
                    })
                }
            }, 0, 1, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    private fun sendSdpOffer(sdp: String) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("sdp", sdp)
        }
        val body = json.toString().toRequestBody(JSON_MEDIA)
        signalingClient.newCall(
            Request.Builder().url("$API_BASE/api/signaling/offer").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (resp.isSuccessful) {
                        startPollingAnswer()
                        startPollingIce()
                    }
                }
            }
        })
    }

    private fun sendIceCandidate(candidate: IceCandidate) {
        val json = JSONObject().apply {
            put("device_id", deviceId)
            put("role", "child")
            put("candidate", JSONObject().apply {
                put("candidate", candidate.sdp)
                put("sdpMid", candidate.sdpMid)
                put("sdpMLineIndex", candidate.sdpMLineIndex)
            })
        }
        val body = json.toString().toRequestBody(JSON_MEDIA)
        signalingClient.newCall(
            Request.Builder().url("$API_BASE/api/signaling/ice").post(body).build()
        ).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) { response.close() }
        })
    }

    private fun startPollingAnswer() {
        try { answerExecutor?.shutdownNow() } catch (_: Exception) {}
        answerExecutor = null
        val exec = Executors.newSingleThreadScheduledExecutor()
        answerExecutor = exec
        scheduleAnswerPoll(exec, 0)
    }

    private fun scheduleAnswerPoll(exec: ScheduledExecutorService, delaySeconds: Long) {
        try {
            if (exec.isShutdown) return
            exec.schedule(object : Runnable {
                override fun run() {
                    if (exec.isShutdown) return
                    signalingClient.newCall(
                        Request.Builder()
                            .url("$API_BASE/api/signaling/answer?device_id=$deviceId&timeout=8")
                            .build()
                    ).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            scheduleAnswerPoll(exec, 2)
                        }
                        override fun onResponse(call: Call, response: Response) {
                            var hasData = false
                            response.use { resp ->
                                if (resp.isSuccessful) {
                                    val bodyStr = resp.body?.string() ?: ""
                                    try {
                                        val answer = SessionDescription(
                                            SessionDescription.Type.ANSWER,
                                            JSONObject(bodyStr).getString("sdp")
                                        )
                                        hasData = true
                                        postMain {
                                            peerConnection?.setRemoteDescription(object : SdpObserver {
                                                override fun onCreateSuccess(p0: SessionDescription?) {}
                                                override fun onCreateFailure(p0: String?) {}
                                                override fun onSetSuccess() {}
                                                override fun onSetFailure(e: String?) {
                                                    Log.e(TAG, "setRemoteDescription failed: $e")
                                                }
                                            }, answer)
                                        }
                                    } catch (_: Exception) {}
                                }
                            }
                            if (hasData) exec.shutdown()
                            else if (!exec.isShutdown) scheduleAnswerPoll(exec, 0)
                        }
                    })
                }
            }, delaySeconds, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    private fun startPollingIce() {
        val existing = iceExecutor
        if (existing != null && !existing.isShutdown) return
        val exec = Executors.newSingleThreadScheduledExecutor()
        iceExecutor = exec
        scheduleIcePoll(exec, 0)
    }

    private fun scheduleIcePoll(exec: ScheduledExecutorService, delaySeconds: Long) {
        try {
            if (exec.isShutdown) return
            exec.schedule(object : Runnable {
                override fun run() {
                    if (exec.isShutdown) return
                    signalingClient.newCall(
                        Request.Builder()
                            .url("$API_BASE/api/signaling/ice/$deviceId?role=child&timeout=8")
                            .build()
                    ).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            scheduleIcePoll(exec, 2)
                        }
                        override fun onResponse(call: Call, response: Response) {
                            response.use { resp ->
                                if (resp.isSuccessful) {
                                    val bodyStr = resp.body?.string() ?: ""
                                    try {
                                        val candidates = JSONObject(bodyStr).getJSONArray("candidates")
                                        for (i in 0 until candidates.length()) {
                                            val c = candidates.getJSONObject(i)
                                            val ice = IceCandidate(
                                                c.getString("sdpMid"),
                                                c.getInt("sdpMLineIndex"),
                                                c.getString("candidate")
                                            )
                                            postMain { peerConnection?.addIceCandidate(ice) }
                                        }
                                    } catch (_: Exception) {}
                                }
                            }
                            scheduleIcePoll(exec, 0L)
                        }
                    })
                }
            }, delaySeconds, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    companion object {
        private val JSON_MEDIA = "application/json".toMediaType()
        @Volatile private var factoryInitialized = false
    }
}
