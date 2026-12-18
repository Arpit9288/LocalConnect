package com.localconnect

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import org.json.JSONArray
import org.json.JSONObject

object JsonBridge {
    fun toMap(o: JSONObject): WritableMap {
        val m = Arguments.createMap()
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = o.get(k)) {
                is JSONObject -> m.putMap(k, toMap(v))
                is JSONArray -> m.putArray(k, toArray(v))
                is Boolean -> m.putBoolean(k, v)
                is Int -> m.putInt(k, v)
                is Long -> m.putDouble(k, v.toDouble())
                is Double -> m.putDouble(k, v)
                is String -> m.putString(k, v)
                else -> m.putNull(k)
            }
        }
        return m
    }

    fun toArray(a: JSONArray): WritableArray {
        val out = Arguments.createArray()
        for (i in 0 until a.length()) {
            when (val v = a.get(i)) {
                is JSONObject -> out.pushMap(toMap(v))
                is JSONArray -> out.pushArray(toArray(v))
                is Boolean -> out.pushBoolean(v)
                is Int -> out.pushInt(v)
                is Long -> out.pushDouble(v.toDouble())
                is Double -> out.pushDouble(v)
                is String -> out.pushString(v)
                else -> out.pushNull()
            }
        }
        return out
    }
}

class PromiseReply(private val p: Promise) : Reply {
    override fun ok(value: Any?) {
        when (value) {
            is JSONObject -> p.resolve(JsonBridge.toMap(value))
            else -> p.resolve(value)
        }
    }

    override fun fail(code: String, message: String) = p.reject(code, message)
}
