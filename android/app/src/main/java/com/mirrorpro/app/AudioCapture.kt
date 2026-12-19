package com.mirrorpro.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi mode phone audio: captures the phone's own media playback with Android's playback
 * capture (API 29+) and hands 16 kHz mono 16-bit PCM to [onPcm]. The browser plays it with
 * the Web Audio API. Apps that block playback capture (DRM video) stay silent; Bluetooth mode
 * does not use this because a BLE link cannot carry audio.
 *
 * AudioRecord.read() blocks, so the read loop runs on its own thread. stop() sets the running
 * flag and calls AudioRecord.stop() from the caller's thread to unblock read(); the read
 * thread then releases the record. stop() therefore never queues behind the blocking read on
 * the same handler thread.
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val onPcm: (ByteArray, Int) -> Unit,
) {
    private val setupThread = HandlerThread("MirrorProAudioSetup").apply { start() }
    private val setupHandler = Handler(setupThread.looper)
    @Volatile private var running = false
    @Volatile private var record: AudioRecord? = null
    @Volatile private var reader: Thread? = null

    fun start(): Boolean {
        var ok = false
        val ready = CountDownLatch(1)
        val posted = try {
            setupHandler.post {
                var rec: AudioRecord? = null
                try {
                    val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    val min = AudioRecord.getMinBufferSize(
                        RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                    )
                    rec = AudioRecord.Builder()
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(RATE)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(min, 4096) * 2)
                        .setAudioPlaybackCaptureConfig(config)
                        .build()
                    if (rec.state != AudioRecord.STATE_INITIALIZED) {
                        try { rec.release() } catch (_: Throwable) {}
                        rec = null
                    } else {
                        record = rec
                        running = true
                        rec.startRecording()
                        ok = true
                    }
                } catch (_: Throwable) {
                    running = false
                    try { rec?.release() } catch (_: Throwable) {}
                } finally {
                    ready.countDown()
                }
            }
        } catch (_: Throwable) {
            false
        }
        if (!posted) {
            try { setupThread.quitSafely() } catch (_: Throwable) {}
            return false
        }
        try { ready.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        try { setupThread.quitSafely() } catch (_: Throwable) {}
        if (!ok) return false
        val rec = record
        if (rec == null) {
            running = false
            return false
        }
        val t = Thread({ readLoop(rec) }, "MirrorProAudioRead").apply {
            isDaemon = true
            start()
        }
        reader = t
        return true
    }

    private fun readLoop(rec: AudioRecord) {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
        val buf = ByteArray(1280) // 40 ms at 16 kHz mono 16-bit
        try {
            while (running) {
                val n = try { rec.read(buf, 0, buf.size) } catch (_: Throwable) { -1 }
                if (n > 0) {
                    if (running) {
                        try { onPcm(buf, n) } catch (_: Throwable) {}
                    }
                } else if (n < 0) {
                    break
                } else {
                    // 0 can be returned after stop(); avoid a busy spin if a stack keeps returning 0.
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                }
            }
        } finally {
            try { rec.stop() } catch (_: Throwable) {}
            try { rec.release() } catch (_: Throwable) {}
            if (record === rec) record = null
        }
    }

    fun stop() {
        running = false
        val rec = record
        // AudioRecord.stop() is thread-safe and unblocks a pending read() on the read thread.
        try { rec?.stop() } catch (_: Throwable) {}
        val t = reader
        reader = null
        val cur = Thread.currentThread()
        if (t != null && t !== cur) {
            try { t.join(1000) } catch (_: InterruptedException) {}
            if (t.isAlive) {
                // Last resort if the stack did not unblock read(): release under it and let it exit.
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
        try { setupThread.quitSafely() } catch (_: Throwable) {}
    }

    companion object {
        const val RATE = 16000
    }
}
