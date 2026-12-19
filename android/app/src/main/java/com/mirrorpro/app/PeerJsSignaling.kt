package com.mirrorpro.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Minimal PeerJS signaling client (wire protocol of peerjs 1.5.x, lib/socket.ts):
 *  - connect wss://0.peerjs.com:443/peerjs?key=peerjs&id=ID&token=TOKEN&version=1.5.4
 *  - server sends {"type":"OPEN"} once the id is registered
 *  - client sends {"type":"HEARTBEAT"} every 5 s over the same socket
 *  - client sends {"type":"OFFER"|"ANSWER"|"CANDIDATE"|"LEAVE","dst":peer,"payload":{...}}
 *  - server delivers the same with "src" set
 * All callbacks run on [worker]. Submissions are guarded: OkHttp callbacks can arrive after
 * the worker has been shut down (Stop / service death) and must never crash the process.
 *
 * The token is created ONCE per instance and reused for every reconnect. peerjs-server
 * treats the same id + same token as a reattach and replaces the old socket at once
 * (a new token would get ID-TAKEN for up to alive_timeout, about 60 s, after a network
 * drop). On such a same-token reattach the server does not send a fresh OPEN, so a
 * successful WebSocket open is treated as ready.
 */
class PeerJsSignaling(
    private val id: String,
    private val worker: ScheduledExecutorService,
    private val listener: Listener,
) {
    interface Listener {
        fun onSignalingOpen()
        fun onSignalingMessage(type: String, src: String?, payload: JSONObject?)
        fun onSignalingDown(reason: String)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val token = randomToken()
    private var ws: WebSocket? = null
    private var heartbeat: ScheduledFuture<*>? = null
    private var reconnect: ScheduledFuture<*>? = null
    private var closedByUs = false
    private var attempts = 0
    private var generation = 0
    private var ready = false

    private fun alive(): Boolean = !closedByUs && !worker.isShutdown && !worker.isTerminated

    /** Run [task] on the worker unless it is shut down or the client is closed. Never throws. */
    private fun submit(task: () -> Unit) {
        if (!alive()) return
        try {
            worker.execute {
                if (closedByUs) return@execute
                try { task() } catch (_: Throwable) {}
            }
        } catch (_: RejectedExecutionException) {
        } catch (_: Throwable) {
        }
    }

    fun connect() {
        closedByUs = false
        open()
    }

    private fun notifyReady() {
        if (ready) return
        ready = true
        attempts = 0
        listener.onSignalingOpen()
    }

    private fun open() {
        val gen = ++generation
        ready = false
        val url = "wss://0.peerjs.com:443/peerjs?key=peerjs&id=$id&token=$token&version=1.5.4"
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                submit {
                    if (gen != generation) return@submit
                    startHeartbeat()
                    // Same id + same token is a reattach: the server replaces the old socket
                    // and may not send another OPEN, so the accepted WebSocket is ready now.
                    notifyReady()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                submit {
                    if (gen != generation) return@submit
                    val msg = try { JSONObject(text) } catch (_: Exception) { return@submit }
                    val type = msg.optString("type")
                    when (type) {
                        "OPEN" -> notifyReady()
                        "ID-TAKEN" -> {
                            ready = false
                            listener.onSignalingDown("Code still in use on server, retrying")
                            drop(gen, 5_000)
                        }
                        "INVALID-KEY", "ERROR" -> {
                            ready = false
                            listener.onSignalingDown("Server error: " + msg.optJSONObject("payload")?.optString("msg"))
                            drop(gen, null)
                        }
                        else -> listener.onSignalingMessage(type, msg.optString("src").ifEmpty { null }, msg.optJSONObject("payload"))
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try { webSocket.close(1000, null) } catch (_: Throwable) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                submit { if (gen == generation) drop(gen, null) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                submit { if (gen == generation) drop(gen, null) }
            }
        })
    }

    /** Tear down the current socket and, unless we were stopped, retry with backoff. */
    private fun drop(gen: Int, delayMs: Long?) {
        if (gen != generation) return
        generation++ // ignore anything else from the old socket
        ready = false
        heartbeat?.cancel(false); heartbeat = null
        try { ws?.cancel() } catch (_: Exception) {}
        ws = null
        if (!alive()) return
        attempts++
        val d = delayMs ?: minOf(30_000L, 1_000L shl minOf(attempts, 5))
        listener.onSignalingDown("Reconnecting to server in ${d / 1000}s")
        reconnect?.cancel(false)
        reconnect = try {
            if (!alive()) null
            else worker.schedule({ if (alive()) open() }, d, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun startHeartbeat() {
        heartbeat?.cancel(false)
        heartbeat = null
        if (!alive()) return
        heartbeat = try {
            worker.scheduleWithFixedDelay({
                if (closedByUs) return@scheduleWithFixedDelay
                try { ws?.send("{\"type\":\"HEARTBEAT\"}") } catch (_: Throwable) {}
            }, 5, 5, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun send(type: String, dst: String, payload: JSONObject?) {
        val m = JSONObject().put("type", type).put("dst", dst)
        if (payload != null) m.put("payload", payload)
        try { ws?.send(m.toString()) } catch (_: Throwable) {}
    }

    /** Force a fresh connection now (e.g. network changed). Keeps the same id + token. */
    fun kick() {
        if (!alive()) return
        attempts = 0
        try {
            drop(generation, 500)
        } catch (_: RejectedExecutionException) {
        } catch (_: Throwable) {
        }
    }

    fun close() {
        closedByUs = true
        generation++
        ready = false
        reconnect?.cancel(false); reconnect = null
        heartbeat?.cancel(false); heartbeat = null
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        ws = null
    }

    private fun randomToken(): String {
        val r = SecureRandom()
        val a = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (1..10).map { a[r.nextInt(a.length)] }.joinToString("")
    }
}
