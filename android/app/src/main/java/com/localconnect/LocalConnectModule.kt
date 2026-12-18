package com.localconnect

import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.ReactPackage
import com.facebook.react.uimanager.ViewManager
import org.json.JSONObject

/**
 * JS-facing facade. It owns no state: every call is forwarded to [CallController] (which lives for
 * the whole process) and every controller event is forwarded to JS through a single sink, replaced
 * on each module instance, so listeners can never be duplicated after a JS reload.
 */
class LocalConnectModule(private val ctx: ReactApplicationContext) : ReactContextBaseJavaModule(ctx) {

    private val controller = CallController.get(ctx)

    private val mySink: (String, JSONObject) -> Unit = { name, payload ->
        if (ctx.hasActiveReactInstance()) {
            ctx.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit(name, JsonBridge.toMap(payload))
        }
    }

    init {
        controller.sink = mySink
    }

    override fun getName() = "LocalConnect"

    override fun invalidate() {
        if (controller.sink === mySink) controller.sink = null
        super.invalidate()
    }

    private fun run(promise: Promise, block: (Reply) -> Unit) {
        val reply = PromiseReply(promise)
        controller.post {
            try {
                block(reply)
            } catch (e: Exception) {
                reply.fail("E_NATIVE", e.message ?: e.toString())
            }
        }
    }

    // ---- Host
    @ReactMethod fun startLocalServer(port: Int, promise: Promise) = run(promise) { controller.startLocalServer(port, it) }
    @ReactMethod fun stopLocalServer(promise: Promise) = run(promise) { controller.stopLocalServer(it) }

    // ---- Client
    @ReactMethod fun startDiscovery(promise: Promise) = run(promise) { controller.startDiscovery(it) }
    @ReactMethod fun stopDiscovery(promise: Promise) = run(promise) { controller.stopDiscovery(it) }
    @ReactMethod fun connectToHost(ip: String, port: Int, promise: Promise) = run(promise) { controller.connectToHost(ip.trim(), port, it) }
    @ReactMethod fun reconnect(promise: Promise) = run(promise) { controller.reconnect(it) }
    @ReactMethod fun disconnect(promise: Promise) = run(promise) { controller.disconnect(it) }

    // ---- Call
    @ReactMethod fun startVideoCall(promise: Promise) = run(promise) { controller.startVideoCall(it) }
    @ReactMethod fun acceptCall(promise: Promise) = run(promise) { controller.acceptCall(it) }
    @ReactMethod fun rejectCall(promise: Promise) = run(promise) { controller.rejectCall(it) }
    @ReactMethod fun endCall(promise: Promise) = run(promise) { controller.endCall(it) }

    // ---- Media
    @ReactMethod fun switchCamera(promise: Promise) = run(promise) { controller.switchCamera(it) }
    @ReactMethod fun toggleMicrophone(promise: Promise) = run(promise) { controller.toggleMicrophone(it) }
    @ReactMethod fun toggleCamera(promise: Promise) = run(promise) { controller.toggleCamera(it) }
    @ReactMethod fun setSpeakerphone(on: Boolean, promise: Promise) = run(promise) { controller.setSpeakerphone(on, it) }

    // ---- State
    @ReactMethod fun getSnapshot(promise: Promise) = run(promise) { it.ok(controller.snapshot()) }

    // Required by NativeEventEmitter; subscription is managed on the JS side.
    @ReactMethod fun addListener(eventName: String) {}
    @ReactMethod fun removeListeners(count: Int) {}
}

class LocalConnectPackage : ReactPackage {
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> =
        listOf(LocalConnectModule(reactContext))

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
        listOf(RtcVideoViewManager())
}
