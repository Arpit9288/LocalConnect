package com.localconnect

import org.json.JSONObject

/**
 * Signaling wire protocol. Every frame is one JSON text message: {"t": <type>, ...}.
 *
 *  client -> host : hello, call-request, call-end, offer, candidate, media
 *  host -> client : welcome, busy, call-accept, call-reject, call-end, answer, candidate, media
 */
object Proto {
    const val HELLO = "hello"
    const val WELCOME = "welcome"
    const val BUSY = "busy"
    const val CALL_REQUEST = "call-request"
    const val CALL_ACCEPT = "call-accept"
    const val CALL_REJECT = "call-reject"
    const val CALL_END = "call-end"
    const val OFFER = "offer"
    const val ANSWER = "answer"
    const val CANDIDATE = "candidate"
    const val MEDIA = "media"

    const val SERVICE_TYPE = "_localconnect._tcp."
    const val DEFAULT_PORT = 8765

    fun msg(type: String, build: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject().put("t", type).apply(build)
}

/** Transport-agnostic view of "the signaling link to the other device". */
interface Channel {
    val alive: Boolean
    fun send(message: JSONObject): Boolean
    fun close()
}
