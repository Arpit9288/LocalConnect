package com.localconnect

import android.content.Context
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.annotations.ReactProp
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/** Native UI component: renders the local or remote WebRTC video via a SurfaceViewRenderer. */
class RtcVideoView(ctx: Context) : SurfaceViewRenderer(ctx) {
    var streamType: String = "remote"
        set(value) {
            if (field != value) {
                val wasAttached = initialized
                if (wasAttached) detachSink()
                field = value
                if (wasAttached) attachSink()
            }
        }

    private var initialized = false

    private fun sink() = if (streamType == "local") VideoSinks.local else VideoSinks.remote

    private fun attachSink() {
        sink().target = this
    }

    private fun detachSink() {
        val s = sink()
        if (s.target === this) s.target = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!initialized) {
            init(Egl.base.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
            initialized = true
        }
        attachSink()
    }

    override fun onDetachedFromWindow() {
        detachSink()
        if (initialized) {
            release() // frees the renderer's GL thread/surface; re-init on next attach
            initialized = false
        }
        super.onDetachedFromWindow()
    }
}

class RtcVideoViewManager : SimpleViewManager<RtcVideoView>() {
    override fun getName() = "LCVideoView"

    override fun createViewInstance(ctx: ThemedReactContext) = RtcVideoView(ctx)

    @ReactProp(name = "streamType")
    fun setStreamType(view: RtcVideoView, type: String?) {
        view.streamType = if (type == "local") "local" else "remote"
    }

    @ReactProp(name = "mirror", defaultBoolean = false)
    fun setMirror(view: RtcVideoView, mirror: Boolean) = view.setMirror(mirror)

    @ReactProp(name = "zOrderOnTop", defaultBoolean = false)
    fun setZOrder(view: RtcVideoView, onTop: Boolean) = view.setZOrderMediaOverlay(onTop)
}
