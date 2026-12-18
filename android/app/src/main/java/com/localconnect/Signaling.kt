package com.localconnect

import org.java_websocket.WebSocket
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.handshake.ServerHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/** [Channel] backed by one accepted server-side socket. */
class SocketChannel(val socket: WebSocket) : Channel {
    override val alive get() = socket.isOpen
    override fun send(message: JSONObject) = try {
        if (socket.isOpen) { socket.send(message.toString()); true } else false
    } catch (_: Exception) { false }
    override fun close() { try { socket.close() } catch (_: Exception) {} }
}

/**
 * Host-side local signaling server (a real WebSocket server running inside the app process; no
 * external Node/Python server). Callbacks are invoked on library threads: the owner re-posts them.
 */
class SignalingServer(
    port: Int,
    private val cbStarted: () -> Unit,
    private val cbFailed: (Exception) -> Unit,
    private val cbOpen: (WebSocket) -> Unit,
    private val cbMessage: (WebSocket, JSONObject) -> Unit,
    private val cbClosed: (WebSocket) -> Unit,
) : WebSocketServer(InetSocketAddress(port)) {

    init {
        isReuseAddr = true
        connectionLostTimeout = 8 // ping/pong keep-alive: detects dead peers (Wi-Fi drop) in ~8-16 s
    }

    override fun onStart() = cbStarted()
    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) = cbOpen(conn)
    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) = cbClosed(conn)
    override fun onMessage(conn: WebSocket, message: String) {
        try { cbMessage(conn, JSONObject(message)) } catch (_: Exception) { /* ignore malformed frame */ }
    }
    override fun onError(conn: WebSocket?, ex: Exception) {
        // conn == null => server-level failure (e.g. port already in use). Per-connection errors are
        // followed by onClose, which is where we react.
        if (conn == null) cbFailed(ex)
    }
}

/** Client-side socket to the host's signaling server. */
class SignalingClient(
    host: String,
    port: Int,
    private val cbOpened: () -> Unit,
    private val cbMessage: (JSONObject) -> Unit,
    private val cbClosed: (reason: String) -> Unit,
) : WebSocketClient(URI("ws://$host:$port")), Channel {

    init {
        connectionLostTimeout = 8
    }

    override val alive: Boolean get() = isOpen()
    override fun onOpen(handshake: ServerHandshake) = cbOpened()
    override fun onMessage(message: String) {
        try { cbMessage(JSONObject(message)) } catch (_: Exception) {}
    }
    override fun onClose(code: Int, reason: String?, remote: Boolean) = cbClosed(reason.orEmpty())
    override fun onError(ex: Exception) {
        // A failed connect attempt is reported through onClose as well; nothing extra to do here.
    }
    override fun send(message: JSONObject): Boolean = try {
        if (isOpen()) { send(message.toString()); true } else false
    } catch (_: Exception) { false }

    override fun close() { try { super.close() } catch (_: Exception) {} }

    /** Blocking connect with timeout. Call from a worker thread. */
    fun connectWithTimeout(ms: Long): Boolean = try {
        connectBlocking(ms, TimeUnit.MILLISECONDS)
    } catch (_: Exception) { false }
}
