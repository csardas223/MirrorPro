package com.mirrorpro.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Bluetooth-mode capture: MediaProjection into an ImageReader-backed VirtualDisplay, encoded to
 * small JPEGs on demand. Same projection rules as [ScreenCapture]: the callback is registered
 * before createVirtualDisplay, and size changes resize the ONE virtual display in place
 * (Android 14+ allows a single virtual display per MediaProjection).
 *
 * Only the newest screen image is kept. A JPEG is encoded only when [requestFrame] is called,
 * i.e. when the Bluetooth link is ready for another frame, so stale frames are never encoded.
 * A failed start releases everything it acquired and throws to the caller; [stop] quits the
 * encoder thread.
 */
class JpegCapture(
    private val ctx: Context,
    private val permissionData: Intent,
    private val callback: MediaProjection.Callback,
    private val onJpeg: (ByteArray) -> Unit,
) {
    private val thread = HandlerThread("MirrorProJpeg").apply { start() }
    private val handler = Handler(thread.looper)

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var held: Image? = null       // newest image not yet encoded
    private var wanted = false            // link is idle and waiting for a frame
    private var width = 0
    private var height = 0
    private var bitmap: Bitmap? = null
    private val out = ByteArrayOutputStream(32 * 1024)
    @Volatile private var stopped = false

    /** JPEG quality (10..95), set from the browser's settings or by adaptive step-down. */
    @Volatile var quality = 50

    /** Overdrive: encode on a high-priority thread so frames are ready as soon as the link is. */
    @Volatile var overdrive = false

    /** Must be called while the service is already in the foreground (type mediaProjection). */
    fun start(w: Int, h: Int) {
        val done = CountDownLatch(1)
        var err: Throwable? = null
        var finished = false
        val posted = try {
            handler.post {
                try {
                    val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val p = mpm.getMediaProjection(Activity.RESULT_OK, permissionData)
                        ?: error("MediaProjection was refused")
                    projection = p
                    p.registerCallback(callback, handler)
                    width = w; height = h
                    val r = newReader(w, h)
                    reader = r
                    val d = p.createVirtualDisplay(
                        "MirrorProBle", w, h, DPI,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
                    )
                    if (d == null) error("VirtualDisplay was not created")
                    display = d
                } catch (t: Throwable) {
                    err = t
                    stopped = true
                    releaseLocked()
                } finally {
                    finished = true
                    done.countDown()
                }
            }
        } catch (_: Throwable) {
            false
        }
        if (!posted) {
            try { thread.quitSafely() } catch (_: Throwable) {}
            throw IllegalStateException("Could not start the Bluetooth capture thread")
        }
        try { done.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        if (!finished) err = IllegalStateException("Bluetooth capture start timed out")
        err?.let {
            // The caller never gets this object on failure, so quit the thread here (no leak).
            stopped = true
            try { handler.post { try { releaseLocked() } catch (_: Throwable) {} } } catch (_: Throwable) {}
            try { thread.quitSafely() } catch (_: Throwable) {}
            throw it
        }
    }

    private fun newReader(w: Int, h: Int): ImageReader {
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ rd -> onImage(rd) }, handler)
        return r
    }

    private fun onImage(rd: ImageReader) {
        if (rd !== reader || stopped) return
        val img = try { rd.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        held?.close()
        held = img
        if (wanted) encodeHeld()
    }

    /** Ask for one JPEG of the newest screen image. Delivered via onJpeg as soon as one exists. */
    fun requestFrame() {
        try {
            handler.post {
                if (stopped) return@post
                wanted = true
                if (held != null) encodeHeld()
            }
        } catch (_: Throwable) {}
    }

    private fun encodeHeld() {
        if (stopped) return
        val img = held ?: return
        held = null
        wanted = false
        if (overdrive) {
            try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
        }
        val jpeg = try { encode(img) } catch (_: Throwable) { null } finally {
            try { img.close() } catch (_: Throwable) {}
        }
        if (jpeg != null) {
            try { onJpeg(jpeg) } catch (_: Throwable) { wanted = true }
        } else wanted = true
    }

    private fun encode(img: Image): ByteArray {
        val plane = img.planes[0]
        val ps = plane.pixelStride
        val rowW = plane.rowStride / ps
        val w = img.width
        val h = img.height
        var bmp = bitmap
        if (bmp == null || bmp.width != rowW || bmp.height != h) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(rowW, h, Bitmap.Config.ARGB_8888)
            bitmap = bmp
        }
        val buf = plane.buffer
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        val src = if (rowW == w) bmp else Bitmap.createBitmap(bmp, 0, 0, w, h)
        out.reset()
        src.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (src !== bmp) src.recycle()
        return out.toByteArray()
    }

    /**
     * Rotation, fold, or a new resolution from the browser: resize the single virtual display
     * (never recreate it) and swap in a new reader of the new size.
     */
    fun resize(w: Int, h: Int) {
        try {
            handler.post {
                if (stopped || (w == width && h == height)) return@post
                width = w; height = h
                try {
                    val old = reader
                    val r = newReader(w, h)
                    reader = r
                    display?.resize(w, h, DPI)
                    display?.surface = r.surface
                    try { held?.close() } catch (_: Throwable) {}
                    held = null
                    try { old?.close() } catch (_: Throwable) {}
                    try { bitmap?.recycle() } catch (_: Throwable) {}
                    bitmap = null
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {}
    }

    fun stop() {
        stopped = true
        val done = CountDownLatch(1)
        val posted = try {
            handler.post {
                try { releaseLocked() } finally { done.countDown() }
            }
        } catch (_: Throwable) {
            false
        }
        if (posted) {
            try { done.await(2, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        } else {
            try { releaseLocked() } catch (_: Throwable) {}
        }
        try { thread.quitSafely() } catch (_: Throwable) {}
    }

    /** Release every resource; each step has its own try/catch so one failure cannot skip the rest. */
    private fun releaseLocked() {
        val h = held
        held = null
        try { h?.close() } catch (_: Throwable) {}
        val d = display
        display = null
        try { d?.release() } catch (_: Throwable) {}
        val r = reader
        reader = null
        try { r?.close() } catch (_: Throwable) {}
        val p = projection
        projection = null
        if (p != null) {
            try { p.unregisterCallback(callback) } catch (_: Throwable) {}
            try { p.stop() } catch (_: Throwable) {}
        }
        try { bitmap?.recycle() } catch (_: Throwable) {}
        bitmap = null
        width = 0; height = 0
    }

    companion object { private const val DPI = 160 }
}
