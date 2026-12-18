package com.localconnect

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/** Process-wide EGL context shared by the codecs, the capturer and every SurfaceViewRenderer. */
object Egl {
    val base: EglBase by lazy { EglBase.create() }
}

/**
 * Forwards frames to whichever renderer is currently attached. Tracks are bound to the proxy once,
 * so React Native views can mount/unmount (screen changes, activity recreation) at any time
 * without touching the WebRTC graph.
 */
class ProxySink : VideoSink {
    @Volatile var target: VideoSink? = null
    override fun onFrame(frame: org.webrtc.VideoFrame) {
        target?.onFrame(frame)
    }
}

object VideoSinks {
    val local = ProxySink()
    val remote = ProxySink()
}

interface RtcListener {
    fun onLocalDescription(type: String, sdp: String)
    fun onIceCandidate(c: IceCandidate)
    fun onIceState(state: PeerConnection.IceConnectionState)
    fun onRemoteVideo(present: Boolean)
    fun onFacingChanged(front: Boolean)
    fun onRtcError(message: String)
}

/**
 * One call's worth of native media: camera capturer, mic, PeerConnection. Created when a call is
 * accepted and fully disposed when it ends, so camera/mic/codecs are always released.
 *
 * No STUN/TURN: iceServers is empty, so only host (LAN) candidates are gathered, which is exactly
 * what a same-subnet / hotspot call needs.
 */
class RtcEngine(private val ctx: Context, private val listener: RtcListener) {
    companion object {
        @Volatile private var initialized = false

        @Synchronized
        fun initGlobals(ctx: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions(),
            )
            initialized = true
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var surfaceHelper: SurfaceTextureHelper? = null
    private var pc: PeerConnection? = null
    private var remoteVideoTrack: VideoTrack? = null
    private val pendingCandidates = ArrayList<IceCandidate>()
    private var remoteDescriptionSet = false
    private var released = false

    var frontCamera = true
        private set
    var cameraRunning = false
        private set
    val hasCamera get() = capturer != null
    var micEnabled = true
        private set

    fun start() {
        initGlobals(ctx)
        val egl = Egl.base
        adm = JavaAudioDeviceModule.builder(ctx.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(msg: String) = listener.onRtcError("Microphone init error: $msg")
                override fun onWebRtcAudioRecordStartError(c: JavaAudioDeviceModule.AudioRecordStartErrorCode, msg: String) =
                    listener.onRtcError("Microphone start error: $msg")
                override fun onWebRtcAudioRecordError(msg: String) = listener.onRtcError("Microphone error: $msg")
            })
            .createAudioDeviceModule()
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        factory = f

        // --- microphone
        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        audioSource = f.createAudioSource(audioConstraints)
        audioTrack = f.createAudioTrack("lc-audio", audioSource).also { it.setEnabled(true) }

        // --- camera
        videoSource = f.createVideoSource(false)
        surfaceHelper = SurfaceTextureHelper.create("lc-capture", egl.eglBaseContext)
        // A device without a usable camera still joins the call (audio + receiving video).
        val cap = try { createCapturer(preferFront = true) } catch (_: Exception) { null }
        capturer = cap
        if (cap != null) {
            cap.initialize(surfaceHelper, ctx.applicationContext, videoSource!!.capturerObserver)
            cap.startCapture(1280, 720, 30)
            cameraRunning = true
        }
        videoTrack = f.createVideoTrack("lc-video", videoSource).also {
            it.setEnabled(cap != null)
            it.addSink(VideoSinks.local)
        }

        // --- peer connection (host candidates only)
        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        }
        val conn = f.createPeerConnection(cfg, observer) ?: throw IllegalStateException("Could not create PeerConnection")
        pc = conn
        conn.addTrack(audioTrack, listOf("lc-stream"))
        conn.addTrack(videoTrack, listOf("lc-stream"))
    }

    private fun createCapturer(preferFront: Boolean): CameraVideoCapturer? {
        val en = Camera2Enumerator(ctx)
        val names = en.deviceNames
        val order = names.sortedBy { if (en.isFrontFacing(it) == preferFront) 0 else 1 }
        for (n in order) {
            en.createCapturer(n, cameraEvents)?.let {
                frontCamera = en.isFrontFacing(n)
                return it
            }
        }
        return null
    }

    private val cameraEvents = object : CameraVideoCapturer.CameraEventsHandler {
        override fun onCameraError(errorDescription: String) = listener.onRtcError("Camera error: $errorDescription")
        override fun onCameraDisconnected() = listener.onRtcError("Camera disconnected")
        override fun onCameraFreezed(errorDescription: String) = listener.onRtcError("Camera froze: $errorDescription")
        override fun onCameraOpening(cameraName: String) {}
        override fun onFirstFrameAvailable() {}
        override fun onCameraClosed() {}
    }

    // ---- local media controls ----
    fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
        audioTrack?.setEnabled(enabled)
    }

    fun setCameraEnabled(enabled: Boolean) {
        val cap = capturer ?: return
        if (enabled == cameraRunning) {
            videoTrack?.setEnabled(enabled)
            return
        }
        if (enabled) {
            cap.startCapture(1280, 720, 30)
            cameraRunning = true
            videoTrack?.setEnabled(true)
        } else {
            videoTrack?.setEnabled(false)
            try { cap.stopCapture() } catch (_: InterruptedException) {} // really release the camera
            cameraRunning = false
        }
    }

    fun switchCamera() {
        val cap = capturer ?: return
        if (!cameraRunning) return
        cap.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFrontCamera: Boolean) {
                frontCamera = isFrontCamera
                main.post { listener.onFacingChanged(isFrontCamera) }
            }
            override fun onCameraSwitchError(errorDescription: String) {
                main.post { listener.onRtcError("Camera switch failed: $errorDescription") }
            }
        })
    }

    // ---- negotiation ----
    fun createOffer(iceRestart: Boolean) {
        val c = pc ?: return
        val constraints = MediaConstraints()
        if (iceRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        c.createOffer(object : SimpleSdp("createOffer") {
            override fun onCreateSuccess(d: SessionDescription) {
                c.setLocalDescription(object : SimpleSdp("setLocal(offer)") {
                    override fun onSetSuccess() = listener.onLocalDescription("offer", d.description)
                }, d)
            }
        }, constraints)
    }

    fun handleOffer(sdp: String) {
        val c = pc ?: return
        c.setRemoteDescription(object : SimpleSdp("setRemote(offer)") {
            override fun onSetSuccess() {
                remoteDescriptionSet = true
                drainCandidates()
                c.createAnswer(object : SimpleSdp("createAnswer") {
                    override fun onCreateSuccess(d: SessionDescription) {
                        c.setLocalDescription(object : SimpleSdp("setLocal(answer)") {
                            override fun onSetSuccess() = listener.onLocalDescription("answer", d.description)
                        }, d)
                    }
                }, MediaConstraints())
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    fun handleAnswer(sdp: String) {
        val c = pc ?: return
        c.setRemoteDescription(object : SimpleSdp("setRemote(answer)") {
            override fun onSetSuccess() {
                remoteDescriptionSet = true
                drainCandidates()
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun addRemoteCandidate(c: IceCandidate) {
        // Candidates can overtake the SDP on the wire; hold them until the remote description exists.
        if (!remoteDescriptionSet) pendingCandidates.add(c) else pc?.addIceCandidate(c)
    }

    private fun drainCandidates() {
        pendingCandidates.forEach { pc?.addIceCandidate(it) }
        pendingCandidates.clear()
    }

    private open inner class SimpleSdp(private val what: String) : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) = listener.onRtcError("$what failed: $e")
        override fun onSetFailure(e: String?) = listener.onRtcError("$what failed: $e")
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) = listener.onIceCandidate(c)
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) = listener.onIceState(s)
        override fun onTrack(t: RtpTransceiver) {
            val track = t.receiver.track()
            if (track is VideoTrack) {
                remoteVideoTrack = track
                track.setEnabled(true)
                track.addSink(VideoSinks.remote)
                listener.onRemoteVideo(true)
            }
        }
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: org.webrtc.MediaStream) {}
        override fun onRemoveStream(s: org.webrtc.MediaStream) {}
        override fun onDataChannel(d: org.webrtc.DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    /** Idempotent. Releases camera, microphone, codecs, audio device and the PeerConnection. */
    @Synchronized
    fun release() {
        if (released) return
        released = true
        try { remoteVideoTrack?.removeSink(VideoSinks.remote) } catch (_: Exception) {}
        try { videoTrack?.removeSink(VideoSinks.local) } catch (_: Exception) {}
        try { pc?.close() } catch (_: Exception) {}
        try { pc?.dispose() } catch (_: Exception) {}
        pc = null
        try { capturer?.stopCapture() } catch (_: Exception) {}
        try { capturer?.dispose() } catch (_: Exception) {}
        capturer = null
        cameraRunning = false
        try { surfaceHelper?.dispose() } catch (_: Exception) {}
        surfaceHelper = null
        try { videoTrack?.dispose() } catch (_: Exception) {}
        try { videoSource?.dispose() } catch (_: Exception) {}
        try { audioTrack?.dispose() } catch (_: Exception) {}
        try { audioSource?.dispose() } catch (_: Exception) {}
        videoTrack = null; videoSource = null; audioTrack = null; audioSource = null; remoteVideoTrack = null
        try { factory?.dispose() } catch (_: Exception) {}
        factory = null
        try { adm?.release() } catch (_: Exception) {}
        adm = null
        pendingCandidates.clear()
    }
}
