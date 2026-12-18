package com.localconnect

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import androidx.core.content.ContextCompat
import org.java_websocket.WebSocket
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors

/** Minimal promise-like callback so the controller stays independent of React Native. */
interface Reply {
    fun ok(value: Any? = null)
    fun fail(code: String, message: String)
}

/**
 * Single owner of all native session state: role, signaling link, reconnection, the call state
 * machine, and the WebRTC/audio resources. Every mutation happens on one HandlerThread, so there
 * are no data races between socket threads, WebRTC threads and React Native calls.
 *
 * It outlives the React context / Activity (it is a process singleton), which is what lets a call
 * survive screen rotation, JS reloads and background/foreground transitions; the UI just re-syncs
 * via [snapshot].
 */
class CallController private constructor(private val app: Context) {

    companion object {
        private const val MAX_RECONNECT = 10
        private const val CALL_REQUEST_TIMEOUT_MS = 45_000L
        private const val RING_TIMEOUT_MS = 60_000L
        private const val MEDIA_CONNECT_TIMEOUT_MS = 30_000L
        private const val ICE_LOSS_TIMEOUT_MS = 30_000L
        private const val ICE_RETRY_MS = 5_000L

        @Volatile private var instance: CallController? = null
        fun get(ctx: Context): CallController =
            instance ?: synchronized(this) { instance ?: CallController(ctx.applicationContext).also { instance = it } }
    }

    private val thread = HandlerThread("lc-controller").apply { start() }
    private val h = Handler(thread.looper)
    private val io = Executors.newCachedThreadPool()

    /** Set by the React module; receives (eventName, payload). Always called on the controller thread. */
    @Volatile var sink: ((String, JSONObject) -> Unit)? = null

    fun post(block: () -> Unit) { h.post { try { block() } catch (e: Exception) { emitError("INTERNAL", e.message ?: e.toString()) } } }

    // ---------------------------------------------------------------- state
    private var role = "none" // none | host | client

    // host
    private var server: SignalingServer? = null
    private var serverRunning = false
    private var roomId = ""
    private var serverPort = 0
    private var serverAddresses: List<String> = emptyList()
    private var pendingStart: Reply? = null

    // link (both roles)
    private var channel: Channel? = null
    private var peerClientId: String? = null
    private var peerName: String? = null
    private var peerAddress: String? = null

    // client link
    private val clientId = UUID.randomUUID().toString()
    private var target: Pair<String, Int>? = null
    private var connState = "idle"
    private var connReason: String? = null
    private var connRoom: String? = null
    private var reconnectAttempt = 0
    private var userDisconnected = false
    private var connectGen = 0
    private var pendingConnect: Reply? = null
    private var welcomeTimeout: Runnable? = null

    // call
    private var callState = "idle"
    private var callReason: String? = null
    private var rtc: RtcEngine? = null
    private var iceConnected = false
    private var micMuted = false
    private var cameraOff = false
    private var facing = "front"
    private var speakerOn = true
    private var remoteVideoOn = true
    private var remoteAudioOn = true
    private var hasRemoteVideo = false
    private var interruptedMic = false

    private var discovering = false
    private val hosts = LinkedHashMap<String, JSONObject>()

    private var net = Triple(true, "other", emptyList<String>())

    private val audio = AudioController(app) { lost, transient -> h.post { onAudioFocus(lost, transient) } }
    private val monitor = NetworkMonitor(app) { c, t, a -> h.post { onNetwork(c, t, a) } }
    private val nsd = NsdHelper(
        app,
        onFound = { name, ip, port, room -> h.post { onHostFound(name, ip, port, room) } },
        onLost = { name -> h.post { hosts.remove(name); emit("hostLost", JSONObject().put("name", name)) } },
        onError = { msg -> h.post { emitError("NSD", msg) } },
    )

    private val callActive get() = callState in setOf("connecting", "connected", "reconnecting")

    // ---------------------------------------------------------------- JSON views
    private fun serverJson() = JSONObject()
        .put("running", serverRunning).put("roomId", roomId).put("port", serverPort)
        .put("addresses", JSONArray(serverAddresses))

    private fun connectionJson() = JSONObject().put("state", connState).apply {
        connReason?.let { put("reason", it) }
        target?.let { put("host", it.first).put("port", it.second) }
        connRoom?.let { put("roomId", it) }
        if (connState == "reconnecting") put("attempt", reconnectAttempt).put("maxAttempts", MAX_RECONNECT)
    }

    private fun peerJson() = JSONObject().put("connected", channel?.alive == true && role == "host").apply {
        peerName?.let { put("name", it) }
        peerAddress?.let { put("address", it) }
    }

    private fun callJson() = JSONObject().put("state", callState).apply { callReason?.let { put("reason", it) } }

    private fun mediaJson() = JSONObject()
        .put("micMuted", micMuted).put("cameraOff", cameraOff).put("facing", facing)
        .put("speakerOn", speakerOn).put("remoteVideoOn", remoteVideoOn).put("remoteAudioOn", remoteAudioOn)
        .put("hasRemoteVideo", hasRemoteVideo)

    private fun networkJson() = JSONObject()
        .put("connected", net.first).put("type", net.second).put("addresses", JSONArray(net.third))

    fun snapshot(): JSONObject = JSONObject()
        .put("role", role).put("server", serverJson()).put("connection", connectionJson())
        .put("peer", peerJson()).put("call", callJson()).put("media", mediaJson())
        .put("network", networkJson()).put("discovering", discovering)
        .put("hosts", JSONArray(hosts.values.toList()))

    private fun emit(name: String, payload: JSONObject) { sink?.invoke(name, payload) }
    private fun emitError(code: String, message: String) = emit("error", JSONObject().put("code", code).put("message", message))
    private fun emitServer() = emit("serverState", serverJson())
    private fun emitPeer() = emit("peerState", peerJson())
    private fun emitMedia() = emit("mediaState", mediaJson())

    private fun setConn(state: String, reason: String? = null) {
        connState = state; connReason = reason
        emit("connectionState", connectionJson())
        updateService()
    }

    private fun setCall(state: String, reason: String? = null) {
        callState = state; callReason = reason
        emit("callState", callJson())
        updateService()
    }

    private fun hasMediaPermissions() =
        ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // ---------------------------------------------------------------- HOST: server
    fun startLocalServer(port: Int, reply: Reply) {
        if (serverRunning) { reply.ok(serverJson()); return }
        if (role == "client") { reply.fail("E_ROLE", "Disconnect the client first"); return }
        if (pendingStart != null) { reply.fail("E_BUSY", "Server is already starting"); return }
        net = monitor.current().let { Triple(it.first, it.second, it.third) }
        monitor.start()
        roomId = newRoomId()
        pendingStart = reply
        val s = SignalingServer(
            port,
            cbStarted = { h.post { onServerStarted() } },
            cbFailed = { e -> h.post { onServerFailed(e) } },
            cbOpen = { },
            cbMessage = { conn, json -> h.post { onServerMessage(conn, json) } },
            cbClosed = { conn -> h.post { onServerSocketClosed(conn) } },
        )
        server = s
        s.start()
    }

    private fun onServerStarted() {
        val s = server ?: return
        serverPort = s.port
        serverRunning = true
        role = "host"
        serverAddresses = NetworkUtils.localIpv4Addresses()
        nsd.register(roomId, serverPort)
        emitServer()
        updateService()
        pendingStart?.ok(serverJson()); pendingStart = null
    }

    private fun onServerFailed(e: Exception) {
        val reply = pendingStart
        pendingStart = null
        val msg = if (e is java.net.BindException) "Port is already in use. Try again in a moment." else (e.message ?: "Server error")
        teardownServer()
        if (reply != null) reply.fail("E_SERVER", msg) else emitError("SERVER", msg)
    }

    fun stopLocalServer(reply: Reply) {
        if (callState != "idle") endCall("Server stopped", notify = true)
        teardownServer()
        reply.ok()
    }

    private fun teardownServer() {
        val s = server
        server = null
        channel?.let { c -> channel = null; io.execute { c.close() } }
        peerClientId = null; peerName = null; peerAddress = null
        nsd.unregister()
        serverRunning = false
        role = if (role == "host") "none" else role
        roomId = ""; serverPort = 0; serverAddresses = emptyList()
        if (s != null) io.execute { try { s.stop(500) } catch (_: Exception) {} }
        emitServer(); emitPeer()
        if (role == "none" && connState == "idle") monitor.stop()
        updateService()
    }

    private fun onServerMessage(conn: WebSocket, json: JSONObject) {
        if (server == null) return
        if (json.optString("t") == Proto.HELLO) { onHello(conn, json); return }
        val ch = channel
        if (ch is SocketChannel && ch.socket === conn) onMessage(json)
    }

    private fun onHello(conn: WebSocket, json: JSONObject) {
        val id = json.optString("clientId")
        val name = json.optString("name", "Client")
        val current = channel
        val currentAlive = current != null && current.alive
        if (currentAlive && peerClientId != id) {
            // One client at a time: a second device gets a clear "busy" answer.
            conn.send(Proto.msg(Proto.BUSY).toString())
            io.execute { try { conn.close() } catch (_: Exception) {} }
            return
        }
        val resumed = peerClientId == id
        channel = SocketChannel(conn)
        if (current is SocketChannel && current.socket !== conn) io.execute { current.close() } // stale socket of same client
        peerClientId = id; peerName = name
        peerAddress = conn.remoteSocketAddress?.address?.hostAddress
        channel!!.send(Proto.msg(Proto.WELCOME) {
            put("roomId", roomId); put("hostName", Build.MODEL); put("resumed", resumed)
        })
        emitPeer()
    }

    private fun onServerSocketClosed(conn: WebSocket) {
        val ch = channel
        if (ch is SocketChannel && ch.socket === conn) {
            channel = null
            emitPeer()
            if (callState == "incoming") endCall("Caller disconnected", notify = false)
            // An established call keeps running over the direct media path; the ICE watchdog ends it if
            // the path is really gone, and the client may resume signaling within that window.
        }
    }

    // ---------------------------------------------------------------- CLIENT: connect / reconnect
    fun startDiscovery(reply: Reply) {
        hosts.clear()
        discovering = true
        nsd.startDiscovery()
        reply.ok()
    }

    fun stopDiscovery(reply: Reply?) {
        nsd.stopDiscovery()
        discovering = false
        reply?.ok()
    }

    private fun onHostFound(name: String, ip: String, port: Int, room: String) {
        if (!discovering) return
        val j = JSONObject().put("name", name).put("ip", ip).put("port", port).put("roomId", room)
        hosts[name] = j
        emit("hostFound", j)
    }

    fun connectToHost(ip: String, port: Int, reply: Reply) {
        if (role == "host") { reply.fail("E_ROLE", "Stop the host server first"); return }
        if (port !in 1..65535) { reply.fail("E_ARGS", "Invalid port"); return }
        resetClientLink()
        role = "client"
        target = ip to port
        userDisconnected = false
        reconnectAttempt = 0
        connRoom = null
        net = monitor.current().let { Triple(it.first, it.second, it.third) }
        monitor.start()
        pendingConnect = reply
        setConn("connecting")
        attemptConnect()
    }

    private fun resetClientLink() {
        h.removeCallbacks(reconnectRunnable)
        welcomeTimeout?.let { h.removeCallbacks(it) }
        connectGen++
        pendingConnect?.fail("E_CANCELLED", "Superseded by a new connection attempt"); pendingConnect = null
        channel?.let { c -> channel = null; io.execute { c.close() } }
    }

    /** One connection attempt; result is delivered back on the controller thread. */
    private fun attemptConnect() {
        val (ip, port) = target ?: return
        val gen = ++connectGen
        io.execute {
            val client = try {
                SignalingClient(
                    ip, port,
                    cbOpened = {},
                    cbMessage = { m -> h.post { if (gen == connectGen) onMessage(m) } },
                    cbClosed = { r -> h.post { if (gen == connectGen) onClientClosed(r) } },
                )
            } catch (e: Exception) {
                h.post { if (gen == connectGen) onAttemptFailed("Invalid address") }
                return@execute
            }
            val ok = client.connectWithTimeout(5_000)
            h.post {
                if (gen != connectGen) { io.execute { client.close() }; return@post }
                if (!ok) {
                    io.execute { client.close() }
                    onAttemptFailed("Could not reach $ip:$port. Check the IP and that both devices share a network.")
                    return@post
                }
                channel = client
                client.send(Proto.msg(Proto.HELLO) { put("clientId", clientId); put("name", Build.MODEL) })
                val t = Runnable { if (gen == connectGen && connState != "connected") { dropLinkAndFail("Host did not answer") } }
                welcomeTimeout = t
                h.postDelayed(t, 5_000)
            }
        }
    }

    private fun onAttemptFailed(msg: String) {
        val reply = pendingConnect
        if (reply != null) { // first, user-initiated attempt
            pendingConnect = null
            setConn("failed", msg)
            reply.fail("E_CONNECT", msg)
        } else {
            scheduleReconnect()
        }
    }

    private fun dropLinkAndFail(msg: String) {
        val c = channel; channel = null; connectGen++
        if (c != null) io.execute { c.close() }
        onAttemptFailed(msg)
    }

    private fun onClientClosed(reason: String) {
        channel = null
        if (userDisconnected || role != "client") return
        if (pendingConnect != null) { onAttemptFailed("Connection closed during handshake"); return }
        if (connState == "connected" || connState == "reconnecting") {
            if (callState == "outgoing") endCall("Connection lost before the host answered", notify = false)
            reconnectAttempt = 0
            scheduleReconnect()
        }
    }

    private val reconnectRunnable = Runnable { if (!userDisconnected && role == "client") attemptConnect() }

    private fun scheduleReconnect(immediate: Boolean = false) {
        if (userDisconnected || target == null || role != "client") return
        h.removeCallbacks(reconnectRunnable)
        if (reconnectAttempt >= MAX_RECONNECT) {
            setConn("failed", "Could not reconnect to the host")
            return
        }
        reconnectAttempt++
        setConn("reconnecting")
        val delay = if (immediate) 0L else minOf(1_000L shl (reconnectAttempt - 1), 8_000L)
        h.postDelayed(reconnectRunnable, delay)
    }

    fun reconnect(reply: Reply) {
        if (target == null || role == "host") { reply.fail("E_STATE", "No host to reconnect to"); return }
        role = "client"
        userDisconnected = false
        reconnectAttempt = 0
        resetClientLink()
        scheduleReconnect(immediate = true)
        reply.ok()
    }

    fun disconnect(reply: Reply) {
        if (callState != "idle") endCall("Disconnected", notify = true)
        userDisconnected = true
        resetClientLink()
        if (role == "client") role = "none"
        connRoom = null
        setConn("idle")
        if (!serverRunning) monitor.stop()
        reply.ok()
    }

    private fun onWelcome(m: JSONObject) {
        welcomeTimeout?.let { h.removeCallbacks(it) }
        reconnectAttempt = 0
        connRoom = m.optString("roomId")
        setConn("connected")
        pendingConnect?.ok(); pendingConnect = null
        // Signaling is back while a call exists: media may need a fresh ICE exchange.
        if (m.optBoolean("resumed") && callActive && !iceConnected) requestIceRestart()
    }

    // ---------------------------------------------------------------- shared message dispatch
    private fun onMessage(m: JSONObject) {
        when (m.optString("t")) {
            Proto.WELCOME -> if (role == "client") onWelcome(m)
            Proto.BUSY -> if (role == "client") {
                userDisconnected = true
                val reply = pendingConnect; pendingConnect = null
                resetClientLink()
                setConn("failed", "Host is busy with another client")
                reply?.fail("E_BUSY", "Host is busy with another client")
            }
            Proto.CALL_REQUEST -> if (role == "host") onCallRequest()
            Proto.CALL_ACCEPT -> if (role == "client" && callState == "outgoing") onCallAccepted()
            Proto.CALL_REJECT -> if (role == "client" && callState == "outgoing") {
                endCall(if (m.optString("reason") == "busy") "Host is busy" else "Call rejected by host", notify = false)
            }
            Proto.CALL_END -> if (callState != "idle") {
                endCall(if (role == "host") "Call ended by client" else "Call ended by host", notify = false)
            }
            Proto.OFFER -> rtc?.handleOffer(m.optString("sdp"))
            Proto.ANSWER -> rtc?.handleAnswer(m.optString("sdp"))
            Proto.CANDIDATE -> rtc?.addRemoteCandidate(
                IceCandidate(m.optString("sdpMid"), m.optInt("sdpMLineIndex"), m.optString("candidate")),
            )
            Proto.MEDIA -> {
                remoteVideoOn = m.optBoolean("video", true)
                remoteAudioOn = m.optBoolean("audio", true)
                emitMedia()
            }
        }
    }

    private fun send(m: JSONObject) { channel?.send(m) }

    // ---------------------------------------------------------------- calls
    fun startVideoCall(reply: Reply) {
        if (role != "client" || connState != "connected") { reply.fail("E_STATE", "Connect to a host first"); return }
        if (callState != "idle") { reply.fail("E_STATE", "A call is already in progress"); return }
        if (!hasMediaPermissions()) { reply.fail("E_PERMISSION", "Camera and microphone permission are required"); return }
        setCall("outgoing")
        send(Proto.msg(Proto.CALL_REQUEST))
        h.postDelayed(requestTimeout, CALL_REQUEST_TIMEOUT_MS)
        reply.ok()
    }

    private val requestTimeout = Runnable { if (callState == "outgoing") endCall("No answer from host", notify = true) }
    private val ringTimeout = Runnable { if (callState == "incoming") rejectCallInternal("Missed call") }

    private fun onCallRequest() {
        if (callState != "idle") { send(Proto.msg(Proto.CALL_REJECT) { put("reason", "busy") }); return }
        setCall("incoming")
        CallService.showIncoming(app)
        h.postDelayed(ringTimeout, RING_TIMEOUT_MS)
    }

    fun acceptCall(reply: Reply) {
        if (callState != "incoming") { reply.fail("E_STATE", "No incoming call"); return }
        if (!hasMediaPermissions()) { reply.fail("E_PERMISSION", "Camera and microphone permission are required"); return }
        h.removeCallbacks(ringTimeout)
        CallService.cancelIncoming(app)
        send(Proto.msg(Proto.CALL_ACCEPT))
        setCall("connecting")
        startSession(caller = false)
        reply.ok()
    }

    fun rejectCall(reply: Reply) {
        if (callState != "incoming") { reply.fail("E_STATE", "No incoming call"); return }
        rejectCallInternal("You rejected the call")
        reply.ok()
    }

    private fun rejectCallInternal(reason: String) {
        send(Proto.msg(Proto.CALL_REJECT) { put("reason", "rejected") })
        endCall(reason, notify = false)
    }

    private fun onCallAccepted() {
        h.removeCallbacks(requestTimeout)
        setCall("connecting")
        startSession(caller = true)
    }

    private fun startSession(caller: Boolean) {
        try {
            resetMedia()
            updateService() // upgrade the foreground service to camera|microphone while the UI is visible
            audio.start(speaker = true)
            speakerOn = audio.speakerOn
            iceConnected = false
            val engine = RtcEngine(app, rtcListener)
            rtc = engine
            engine.start()
            if (!engine.hasCamera) {
                cameraOff = true
                emitError("CAMERA", "No camera available: joining with audio only")
            }
            sendMedia()
            emitMedia()
            h.postDelayed(mediaConnectTimeout, MEDIA_CONNECT_TIMEOUT_MS)
            if (caller) engine.createOffer(false)
        } catch (e: SecurityException) {
            endCall("Camera/microphone permission denied", notify = true)
        } catch (e: Exception) {
            endCall("Could not start the call: ${e.message}", notify = true)
        }
    }

    private val mediaConnectTimeout = Runnable {
        if (callState == "connecting") endCall("Could not establish the media connection", notify = true)
    }

    fun endCall(reply: Reply) {
        if (callState == "idle") { reply.ok(); return }
        endCall(if (callState == "incoming") "You rejected the call" else "Call ended", notify = true)
        reply.ok()
    }

    /** Single exit path for every way a call can finish; releases everything exactly once. */
    private fun endCall(reason: String, notify: Boolean) {
        if (callState == "idle") return
        if (notify) send(Proto.msg(Proto.CALL_END))
        h.removeCallbacks(requestTimeout); h.removeCallbacks(ringTimeout); h.removeCallbacks(mediaConnectTimeout)
        h.removeCallbacks(iceLossTimeout); h.removeCallbacks(iceRetry); h.removeCallbacks(iceDisconnectedCheck)
        CallService.cancelIncoming(app)
        val engine = rtc
        rtc = null
        try { engine?.release() } catch (_: Exception) {}
        audio.stop()
        iceConnected = false
        resetMedia()
        setCall("ended", reason)
        setCall("idle")
        emitMedia()
    }

    private fun resetMedia() {
        micMuted = false; cameraOff = false; facing = "front"; remoteVideoOn = true; remoteAudioOn = true
        hasRemoteVideo = false; interruptedMic = false
    }

    // ---------------------------------------------------------------- ICE / media path
    private val rtcListener = object : RtcListener {
        override fun onLocalDescription(type: String, sdp: String) {
            h.post { send(Proto.msg(type) { put("sdp", sdp) }) }
        }
        override fun onIceCandidate(c: IceCandidate) {
            h.post {
                send(Proto.msg(Proto.CANDIDATE) {
                    put("sdpMid", c.sdpMid); put("sdpMLineIndex", c.sdpMLineIndex); put("candidate", c.sdp)
                })
            }
        }
        override fun onIceState(state: PeerConnection.IceConnectionState) { h.post { this@CallController.onIceState(state) } }
        override fun onRemoteVideo(present: Boolean) { h.post { hasRemoteVideo = present; emitMedia() } }
        override fun onFacingChanged(front: Boolean) { h.post { facing = if (front) "front" else "back"; emitMedia() } }
        override fun onRtcError(message: String) { h.post { emitError("RTC", message) } }
    }

    private fun onIceState(s: PeerConnection.IceConnectionState) {
        if (rtc == null) return // stale callback from a released engine
        when (s) {
            PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                iceConnected = true
                h.removeCallbacks(iceLossTimeout); h.removeCallbacks(iceRetry)
                h.removeCallbacks(iceDisconnectedCheck); h.removeCallbacks(mediaConnectTimeout)
                if (callState == "connecting" || callState == "reconnecting") setCall("connected")
            }
            PeerConnection.IceConnectionState.DISCONNECTED -> {
                iceConnected = false
                if (callState == "connected") setCall("reconnecting")
                armIceLossTimer()
                // DISCONNECTED often self-heals within seconds; only force a restart if it does not.
                h.removeCallbacks(iceDisconnectedCheck); h.postDelayed(iceDisconnectedCheck, 4_000)
            }
            PeerConnection.IceConnectionState.FAILED -> {
                iceConnected = false
                if (callState == "connected") setCall("reconnecting")
                armIceLossTimer()
                requestIceRestart()
            }
            else -> {}
        }
    }

    private val iceDisconnectedCheck = Runnable { if (!iceConnected && callActive) requestIceRestart() }
    private val iceLossTimeout = Runnable {
        if (callActive && !iceConnected) endCall("Network connection lost", notify = true)
    }
    private val iceRetry = Runnable { if (callActive && !iceConnected) requestIceRestart() }

    private fun armIceLossTimer() {
        if (callState == "connecting") return // governed by mediaConnectTimeout
        h.removeCallbacks(iceLossTimeout)
        h.postDelayed(iceLossTimeout, ICE_LOSS_TIMEOUT_MS)
    }

    /** The caller (client) is always the offerer, so it alone drives ICE restarts. */
    private fun requestIceRestart() {
        if (role != "client" || !callActive) return
        h.removeCallbacks(iceRetry)
        h.postDelayed(iceRetry, ICE_RETRY_MS) // keep trying while the path is down and signaling is up
        if (channel?.alive == true) rtc?.createOffer(iceRestart = true)
    }

    // ---------------------------------------------------------------- local media controls
    private fun requireCall(): RtcEngine = rtc ?: throw IllegalStateException("No active call")

    fun toggleMicrophone(reply: Reply) {
        val e = requireCall()
        micMuted = !micMuted
        interruptedMic = false
        e.setMicEnabled(!micMuted)
        sendMedia(); emitMedia()
        reply.ok(micMuted)
    }

    fun toggleCamera(reply: Reply) {
        val e = requireCall()
        if (!e.hasCamera) { reply.fail("E_CAMERA", "No camera available on this device"); return }
        cameraOff = !cameraOff
        e.setCameraEnabled(!cameraOff)
        sendMedia(); emitMedia()
        reply.ok(cameraOff)
    }

    fun switchCamera(reply: Reply) {
        val e = requireCall()
        if (cameraOff) { reply.fail("E_STATE", "Turn the camera on first"); return }
        e.switchCamera() // result arrives through RtcListener.onFacingChanged
        reply.ok(if (facing == "front") "back" else "front")
    }

    fun setSpeakerphone(on: Boolean, reply: Reply) {
        audio.setSpeaker(on)
        speakerOn = on
        emitMedia()
        reply.ok()
    }

    private fun sendMedia() = send(Proto.msg(Proto.MEDIA) { put("video", !cameraOff); put("audio", !micMuted) })

    // ---------------------------------------------------------------- audio interruption
    private fun onAudioFocus(lost: Boolean, transient: Boolean) {
        emit("audioInterruption", JSONObject().put("kind", if (lost) "lost" else "gained").put("transient", transient))
        val e = rtc ?: return
        if (lost) {
            if (!micMuted) { // a phone call (or other app) owns the mic now: mute and tell the peer
                interruptedMic = true; micMuted = true
                e.setMicEnabled(false)
                sendMedia(); emitMedia()
            }
        } else if (interruptedMic) {
            interruptedMic = false; micMuted = false
            audio.requestFocus()
            e.setMicEnabled(true)
            sendMedia(); emitMedia()
        }
    }

    // ---------------------------------------------------------------- network
    private fun onNetwork(connected: Boolean, type: String, addresses: List<String>) {
        val before = net
        net = Triple(connected, type, addresses)
        emit("networkState", networkJson())
        if (role == "host" && serverRunning && before.third != addresses) {
            serverAddresses = addresses
            emitServer()
            nsd.register(roomId, serverPort) // advertise on the new interface
        }
        if (role == "client" && !userDisconnected && target != null) {
            if (!connected && connState == "connected") {
                // Don't wait for ping timeouts (~16 s): the LAN is gone, show "reconnecting" now.
                val c = channel; channel = null; connectGen++
                if (c != null) io.execute { c.close() }
                if (callState == "outgoing") endCall("Network lost before the host answered", notify = false)
                reconnectAttempt = 0
                scheduleReconnect()
            } else if (connected && (connState == "reconnecting" || connState == "failed")) {
                reconnectAttempt = 0
                scheduleReconnect(immediate = true) // network is back: retry immediately, skip the backoff
            }
        }
    }

    // ---------------------------------------------------------------- foreground service
    private fun updateService() {
        val sessionActive = serverRunning || (role == "client" && connState in setOf("connecting", "connected", "reconnecting"))
        val mode = when {
            callState in setOf("connecting", "connected", "reconnecting") -> "call"
            sessionActive -> "session"
            else -> "stop"
        }
        val text = when {
            mode == "call" -> "Video call in progress"
            serverRunning -> "Hosting room $roomId"
            else -> "Connected to host"
        }
        CallService.apply(app, mode, text)
    }

    // ---------------------------------------------------------------- misc
    private fun newRoomId(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // no 0/O/1/I
        val r = SecureRandom()
        return (1..6).map { alphabet[r.nextInt(alphabet.length)] }.joinToString("")
    }

    /** Called when the app is being torn down: nothing should outlive the process by accident. */
    fun shutdownAll() {
        post {
            if (callState != "idle") endCall("App closed", notify = true)
            stopDiscovery(null)
            teardownServer()
            userDisconnected = true
            resetClientLink()
            monitor.stop()
        }
    }
}
