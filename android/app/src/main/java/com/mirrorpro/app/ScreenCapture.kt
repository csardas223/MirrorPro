package com.mirrorpro.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Screen capturer modelled on org.webrtc.ScreenCapturerAndroid, with one key difference:
 * size changes use VirtualDisplay.resize() instead of release + create. On Android 14+
 * a MediaProjection may create only ONE virtual display, so the stock capturer's
 * changeCaptureFormat() would throw after a rotation or fold.
 *
 * Failure cleanup: if anything after getMediaProjection() throws (including a null virtual
 * display), the surface, display, callback and projection are all released before the error
 * is thrown to the caller.
 */
class ScreenCapture(
    private val permissionData: Intent,
    private val callback: MediaProjection.Callback,
) : VideoCapturer, VideoSink {

    private var helper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var context: Context? = null
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var disposed = false

    override fun initialize(helper: SurfaceTextureHelper, ctx: Context, observer: CapturerObserver) {
        this.helper = helper
        this.context = ctx
        this.observer = observer
    }

    @Synchronized
    override fun startCapture(w: Int, h: Int, fps: Int) {
        check(!disposed) { "disposed" }
        val h0 = helper ?: error("not initialized")
        val ctx = context ?: error("not initialized")
        width = w; height = h
        val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = try {
            mpm.getMediaProjection(Activity.RESULT_OK, permissionData)
        } catch (t: Throwable) {
            throw IllegalStateException("MediaProjection was refused: ${t.message}", t)
        } ?: throw IllegalStateException("MediaProjection was refused")
        projection = p
        var registered = false
        var s: Surface? = null
        var d: VirtualDisplay? = null
        try {
            // Android 14: the callback must be registered before createVirtualDisplay.
            p.registerCallback(callback, h0.handler)
            registered = true
            h0.setTextureSize(w, h)
            s = Surface(h0.surfaceTexture)
            surface = s
            d = p.createVirtualDisplay(
                "MirrorPro", w, h, DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null,
            )
            if (d == null) throw IllegalStateException("VirtualDisplay was not created")
            display = d
            observer?.onCapturerStarted(true)
            h0.startListening(this)
        } catch (t: Throwable) {
            // Roll back everything acquired, each step on its own so one failure cannot skip the rest.
            try { h0.stopListening() } catch (_: Throwable) {}
            try { d?.release() } catch (_: Throwable) {}
            display = null
            try { s?.release() } catch (_: Throwable) {}
            surface = null
            if (registered) {
                try { p.unregisterCallback(callback) } catch (_: Throwable) {}
            }
            try { p.stop() } catch (_: Throwable) {}
            projection = null
            width = 0; height = 0
            try { observer?.onCapturerStarted(false) } catch (_: Throwable) {}
            throw t
        }
    }

    /** Resize in place (rotation, fold/unfold, captured-content resize). Safe from any thread. */
    @Synchronized
    fun resize(w: Int, h: Int) {
        if (disposed || (w == width && h == height)) return
        width = w; height = h
        val h0 = helper ?: return
        try {
            h0.handler.post {
                try {
                    h0.setTextureSize(w, h)
                    display?.resize(w, h, DPI)
                    display?.surface = surface
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    override fun stopCapture() {
        val h0 = helper ?: return
        val done = CountDownLatch(1)
        val posted = try {
            h0.handler.post {
                try { releaseAll(h0) } finally { done.countDown() }
            }
        } catch (_: Throwable) {
            false
        }
        if (posted) {
            try { done.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        } else {
            // The helper thread is gone: release what we can directly.
            try { releaseAll(h0) } catch (_: Throwable) {}
        }
    }

    /** Must run on the helper thread (or after it is gone). Every step is guarded separately. */
    private fun releaseAll(h0: SurfaceTextureHelper?) {
        try { h0?.stopListening() } catch (_: Throwable) {}
        val d = display
        display = null
        try { d?.release() } catch (_: Throwable) {}
        val s = surface
        surface = null
        try { s?.release() } catch (_: Throwable) {}
        val p = projection
        projection = null
        if (p != null) {
            try { p.unregisterCallback(callback) } catch (_: Throwable) {}
            try { p.stop() } catch (_: Throwable) {}
        }
        try { observer?.onCapturerStopped() } catch (_: Throwable) {}
        width = 0; height = 0
    }

    override fun changeCaptureFormat(w: Int, h: Int, fps: Int) = resize(w, h)

    /** The live MediaProjection, for playback audio capture (null while paused). */
    @Synchronized
    fun projection(): MediaProjection? = projection

    @Synchronized
    override fun dispose() { disposed = true }

    override fun isScreencast(): Boolean = true

    override fun onFrame(frame: VideoFrame) { observer?.onFrameCaptured(frame) }

    companion object { private const val DPI = 400 }
}
