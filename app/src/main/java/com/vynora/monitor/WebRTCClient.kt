package com.vynora.monitor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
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
// ⭐ FIX: Correct package for JavaAudioDeviceModule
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

    // ===== Capturer LAYAR =====
    private var screenCapturer: VideoCapturer? = null
    private var screenVideoSource: VideoSource? = null
    private var screenSurfaceTextureHelper: SurfaceTextureHelper? = null
    @Volatile private var isScreenCapturerRunning = false
    @Volatile private var screenCapturerGeneration = 0

    // ===== Capturer KAMERA =====
    private var cameraCapturer: VideoCapturer? = null
    private var cameraVideoSource: VideoSource? = null
    private var cameraSurfaceTextureHelper: SurfaceTextureHelper? = null

    // ===== Referensi aktif =====
    private var videoCapturer: VideoCapturer? = null
    private var videoSource: VideoSource? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    // ===== AUDIO =====
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var audioSender: RtpSender? = null
    @Volatile private var audioEnabled: Boolean = true

    private var eglBase: EglBase? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null

    private var currentMode: ShareMode = ShareMode.SCREEN
    @Volatile private var isSwitching = false
    private var answerExecutor: ScheduledExecutorService? = null
    private var iceExecutor: ScheduledExecutorService? = null

    private fun postMain(block: () -> Unit) {
        Handler(Looper.getMainLooper()).post(block)
    }

    // ==========================================
    // LIFECYCLE
    // ==========================================

    fun startStreaming(intent: Intent) {
        this.screenCaptureIntent = intent
        postMain {
            try {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .createInitializationOptions()
                )
                eglBase = EglBase.create()

                // ===== Audio Device Module (mic + AEC/NS) =====
                val adm = try {
                    JavaAudioDeviceModule.builder(context)
                        .setUseHardwareAcousticEchoCanceler(true)
                        .setUseHardwareNoiseSuppressor(true)
                        .createAudioDeviceModule()
                } catch (e: Exception) {
                    Log.e(TAG, "AudioDeviceModule setup failed — continuing without audio", e)
                    null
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

                startCapturerForMode(ShareMode.SCREEN)
                createNewConnection(withDelay = false)
                startResetPolling()
                startCommandPolling()
                updateDeviceSource(ShareMode.SCREEN)
            } catch (e: Exception) {
                Log.e(TAG, "FATAL ERROR in startStreaming", e)
            }
        }
    }

    fun updateScreenIntent(newIntent: Intent) {
        this.screenCaptureIntent = newIntent
        postMain {
            isSwitching = true
            try {
                disposeCameraCapturer()
                disposeScreenCapturer()
                currentMode = ShareMode.SCREEN
                startCapturerForMode(ShareMode.SCREEN)
                createNewConnection(withDelay = true)
                updateDeviceSource(ShareMode.SCREEN)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch to screen via new intent", e)
            } finally {
                isSwitching = false
            }
        }
    }

    // ==========================================
    // AUDIO PUBLIC API
    // ==========================================

    /** Enable/disable the microphone track from remote control. */
    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        postMain {
            try {
                audioTrack?.setEnabled(enabled)
                Log.d(TAG, "Audio ${if (enabled) "enabled" else "muted"}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to toggle audio", e)
            }
        }
    }

    fun isAudioEnabled(): Boolean = audioEnabled

    fun close() {
        postMain {
            disposeAllCapturers()
            try { peerConnection?.close() } catch (_: Exception) {}
            peerConnection = null
            videoSender = null
            audioSender = null
            try { audioTrack?.dispose() } catch (_: Exception) {}
            audioTrack = null
            try { audioSource?.dispose() } catch (_: Exception) {}
            audioSource = null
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

    // ==========================================
    // CAPTURER MANAGEMENT
    // ==========================================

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
        if (mode == currentMode || isSwitching) return
        isSwitching = true

        postMain {
            try {
                if (mode == ShareMode.CAMERA_FRONT || mode == ShareMode.CAMERA_BACK) {
                    if (currentMode == ShareMode.SCREEN) {
                        videoCapturer = null
                        videoSource = null
                        surfaceTextureHelper = null
                    } else {
                        disposeCameraCapturer()
                    }
                    startCapturerForMode(mode)
                    createNewConnection(withDelay = false)
                    updateDeviceSource(mode)
                    isSwitching = false
                } else {
                    disposeCameraCapturer()

                    if (restoreScreenCapturer()) {
                        createNewConnection(withDelay = false)
                        updateDeviceSource(ShareMode.SCREEN)
                    } else {
                        val intent = Intent(context, ScreenPermissionActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                    isSwitching = false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to switch to ${mode.wireName}, fallback to screen", e)
                try {
                    disposeCameraCapturer()
                    if (restoreScreenCapturer()) {
                        createNewConnection(withDelay = false)
                        updateDeviceSource(ShareMode.SCREEN)
                    }
                } catch (e2: Exception) {
                    Log.e(TAG, "Fallback failed", e2)
                }
                isSwitching = false
            }
        }
    }

    // ==========================================
    // POLLING
    // ==========================================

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
                                                "screen" -> {
                                                    if (screenCapturer == null) {
                                                        val intent = Intent(
                                                            context,
                                                            ScreenPermissionActivity::class.java
                                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                        context.startActivity(intent)
                                                    } else {
                                                        switchSource(ShareMode.SCREEN)
                                                    }
                                                }
                                                // ===== AUDIO CONTROL =====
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

    // ==========================================
    // PEER CONNECTION
    // ==========================================

    private fun createNewConnection(withDelay: Boolean = false) {
        try { answerExecutor?.shutdownNow() } catch (_: Exception) {}
        answerExecutor = null
        try { iceExecutor?.shutdownNow() } catch (_: Exception) {}
        iceExecutor = null
        videoSender = null
        audioSender = null

        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null

        try { signalingClient.dispatcher.cancelAll() } catch (_: Exception) {}
        try { signalingClient.connectionPool.evictAll() } catch (_: Exception) {}

        val delayMs = if (withDelay) 600L else 0L
        Handler(Looper.getMainLooper()).postDelayed({
            val factory = peerConnectionFactory ?: return@postDelayed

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

            // ===== VIDEO TRACK =====
            val vs = videoSource
            if (vs != null) {
                factory.createVideoTrack("video0", vs)?.let { track ->
                    videoSender = peerConnection?.addTrack(track, listOf("stream0"))
                }
            }

            // ===== AUDIO TRACK =====
            try {
                val audioConstraints = MediaConstraints()
                val newAudioSource = factory.createAudioSource(audioConstraints)
                val newAudioTrack = factory.createAudioTrack("audio0", newAudioSource)
                audioSource = newAudioSource
                audioTrack = newAudioTrack
                audioSender = peerConnection?.addTrack(newAudioTrack, listOf("stream0"))
                newAudioTrack.setEnabled(audioEnabled)
                Log.d(TAG, "Audio track added to peer connection")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to setup audio track", e)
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
                peerConnection?.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {
                        applyBitrate()
                        sendSdpOffer(sdp.description)
                    }
                    override fun onCreateFailure(p0: String?) {}
                    override fun onSetFailure(e: String?) {}
                }, sdp)
            }
            override fun onCreateFailure(e: String?) {
                Log.e(TAG, "createOffer failed: $e")
            }
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }, constraints)
    }

    private fun applyBitrate() {
        try {
            val params = videoSender?.parameters ?: return
            if (params.encodings.isNullOrEmpty()) return
            params.encodings.forEach { enc ->
                enc.maxBitrateBps = if (currentMode == ShareMode.SCREEN) 4_000_000 else 2_500_000
                enc.maxFramerate = 30
            }
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            videoSender?.setParameters(params)
        } catch (_: Exception) {}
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
                                    if (!executor.isShutdown) {
                                        postMain { createNewConnection(withDelay = false) }
                                    }
                                }
                            }
                        }
                    })
                }
            }, 0, 5, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    // ==========================================
    // SIGNALING
    // ==========================================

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
        val existing = answerExecutor
        if (existing != null && !existing.isShutdown) return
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
                    if (peerConnection?.remoteDescription != null) {
                        exec.shutdown()
                        return
                    }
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
                                                override fun onSetFailure(e: String?) {}
                                            }, answer)
                                        }
                                        exec.shutdown()
                                    } catch (_: Exception) {}
                                }
                            }
                            if (!hasData && !exec.isShutdown) {
                                scheduleAnswerPoll(exec, 0)
                            }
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
                            var hasData = false
                            response.use { resp ->
                                if (resp.isSuccessful) {
                                    val bodyStr = resp.body?.string() ?: ""
                                    try {
                                        val candidates = JSONObject(bodyStr).getJSONArray("candidates")
                                        if (candidates.length() > 0) hasData = true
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
                            val delay = if (hasData) 0L else 1L
                            scheduleIcePoll(exec, delay)
                        }
                    })
                }
            }, delaySeconds, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {}
    }

    companion object {
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
