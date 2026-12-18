package com.mirrorpro.app

import android.content.Context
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
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val onPcm: (ByteArray, Int) -> Unit,
) {
    private val thread = HandlerThread("MirrorProAudio").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var running = false
    private var record: AudioRecord? = null

    fun start(): Boolean {
        var ok = false
        val ready = CountDownLatch(1)
        handler.post {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val min = AudioRecord.getMinBufferSize(
                    RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val rec = AudioRecord.Builder()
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
                    rec.release()
                } else {
                    record = rec
                    running = true
                    rec.startRecording()
                    ok = true
                }
            } catch (_: Throwable) {
                running = false
            } finally {
                ready.countDown()
            }
        }
        try { ready.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
        if (ok) handler.post { loop() } else thread.quitSafely()
        return ok
    }

    private fun loop() {
        val rec = record ?: return
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}
        val buf = ByteArray(1280) // 40 ms at 16 kHz mono 16-bit
        while (running) {
            val n = try { rec.read(buf, 0, buf.size) } catch (_: Throwable) { -1 }
            if (n > 0) {
                try { onPcm(buf, n) } catch (_: Throwable) {}
            } else if (n < 0) {
                break
            }
        }
    }

    fun stop() {
        running = false
        handler.post {
            try { record?.stop() } catch (_: Throwable) {}
            try { record?.release() } catch (_: Throwable) {}
            record = null
        }
        thread.quitSafely()
    }

    companion object {
        const val RATE = 16000
    }
}
