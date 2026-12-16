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
                    Log.d(TAG, "ADM created: ${if (adm != null) "YES" else "NO"}")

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
                    closePeerConnectionSafely()
                    disposeCameraCapturer()
                    disposeScreenCapturer()
                    startCapturerForMode(ShareMode.SCREEN)
                    createNewConnection(withDelay = false)
                    updateDeviceSource(ShareMode.SCREEN)
                    Log.d(TAG, "startStreaming: screen mode active")
                } else {
                    currentMode = ShareMode.CAMERA_FRONT
                    updateDeviceSource(ShareMode.CAMERA_FRONT)
                    Log.d(TAG, "startStreaming: standby mode, default source=camera_front")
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
            isSwitching = true
            try {
                // Tutup PC lama dulu agar VideoTrack tidak crash saat capturer dibuang
                closePeerConnectionSafely()
                disposeCameraCapturer()
                disposeScreenCapturer()
                currentMode = ShareMode.SCREEN
                startCapturerForMode(ShareMode.SCREEN)
                createNewConnection(withDelay = false)
                updateDeviceSource(ShareMode.SCREEN)
                Log.d(TAG, "updateScreenIntent: screen active")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch to screen via new intent", e)
            } finally {
                isSwitching = false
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
                    if (wasScreen) {
                        try {
                            context.stopService(Intent(context, ScreenProjectionService::class.java))
                        } catch (_: Exception) {}
                    }
                }
            }
        }
        standbyDisposeRunnable = r
        Handler(Looper.getMainLooper()).postDelayed(r, graceMs)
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
        Log.d(TAG, "Launching ScreenPermissionActivity")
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

            // Selalu bangun PC baru dengan aman
            closePeerConnectionSafely()

            when (currentMode) {
                ShareMode.SCREEN -> {
                    if (screenCapturer != null && restoreScreenCapturer()) {
                        createNewConnection(withDelay = false)
                        updateDeviceSource(ShareMode.SCREEN)
                    } else if (screenCaptureIntent != null) {
                        try {
                            disposeCameraCapturer()
                            disposeScreenCapturer()
                            startCapturerForMode(ShareMode.SCREEN)
                            createNewConnection(withDelay = false)
                            updateDeviceSource(ShareMode.SCREEN)
                        } catch (e: Exception) {
                            Log.e(TAG, "wake screen with stored intent failed", e)
                            screenCaptureIntent = null
                            disposeScreenCapturer()
                            requestScreenPermission()
                        }
                    } else {
                        disposeCameraCapturer()
                        disposeScreenCapturer()
                        requestScreenPermission()
                    }
                }
                ShareMode.CAMERA_FRONT, ShareMode.CAMERA_BACK -> {
                    try {
                        if (cameraCapturer != null) disposeCameraCapturer()
                        startCapturerForMode(currentMode)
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
            try {
                context.stopService(Intent(context, ScreenProjectionService::class.java))
            } catch (_: Exception) {}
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
                            postMain { disposeScreenCapturer() }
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

    private fun switchSource(mode: ShareMode) {
        if (isSwitching) return
        if (mode == currentMode && videoSource != null && peerConnection != null) return

        isSwitching = true
        parentRequestedStream = true
        postMain {
            try {
                cancelStandbyDispose()

                // Tutup PC lama terlebih dahulu (mencegah native crash saat capturer di-dispose)
                closePeerConnectionSafely()

                when (mode) {
                    ShareMode.SCREEN -> {
                        disposeCameraCapturer()
                        if (screenCapturer != null && restoreScreenCapturer()) {
                            createNewConnection(withDelay = false)
                            updateDeviceSource(ShareMode.SCREEN)
                        } else if (screenCaptureIntent != null) {
                            try {
                                disposeScreenCapturer()
                                startCapturerForMode(ShareMode.SCREEN)
                                createNewConnection(withDelay = false)
                                updateDeviceSource(ShareMode.SCREEN)
                            } catch (e: Exception) {
                                Log.e(TAG, "Start screen with stored intent failed", e)
                                screenCaptureIntent = null
                                disposeScreenCapturer()
                                requestScreenPermission()
                            }
                        } else {
                            disposeScreenCapturer()
                            requestScreenPermission()
                        }
                    }
                    ShareMode.CAMERA_FRONT, ShareMode.CAMERA_BACK -> {
                        disposeScreenCapturer()
                        screenCaptureIntent = null
                        try {
                            context.stopService(Intent(context, ScreenProjectionService::class.java))
                        } catch (_: Exception) {}
                        if (cameraCapturer != null) disposeCameraCapturer()
                        startCapturerForMode(mode)
                        createNewConnection(withDelay = false)
                        updateDeviceSource(mode)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch
