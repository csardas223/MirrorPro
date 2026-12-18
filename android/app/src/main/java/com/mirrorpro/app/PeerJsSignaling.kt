package com.mirrorpro.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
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
 * All callbacks run on [worker].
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
    private var ws: WebSocket? = null
    private var heartbeat: ScheduledFuture<*>? = null
    private var reconnect: ScheduledFuture<*>? = null
    private var closedByUs = false
    private var attempts = 0
    private var generation = 0

    fun connect() {
        closedByUs = false
        open()
    }

    private fun open() {
        val gen = ++generation
        val token = randomToken()
        val url = "wss://0.peerjs.com:443/peerjs?key=peerjs&id=$id&token=$token&version=1.5.4"
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                worker.execute { if (gen == generation) startHeartbeat() }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                worker.execute {
                    if (gen != generation) return@execute
                    val msg = try { JSONObject(text) } catch (_: Exception) { return@execute }
                    val type = msg.optString("type")
                    when (type) {
                        "OPEN" -> { attempts = 0; listener.onSignalingOpen() }
                        "ID-TAKEN" -> { listener.onSignalingDown("Code still in use on server, retrying"); drop(gen, 5_000) }
                        "INVALID-KEY", "ERROR" -> { listener.onSignalingDown("Server error: " + msg.optJSONObject("payload")?.optString("msg")); drop(gen, null) }
                        else -> listener.onSignalingMessage(type, msg.optString("src").ifEmpty { null }, msg.optJSONObject("payload"))
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                worker.execute { if (gen == generation) drop(gen, null) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                worker.execute { if (gen == generation) drop(gen, null) }
            }
        })
    }

    /** Tear down the current socket and, unless we were stopped, retry with backoff. */
    private fun drop(gen: Int, delayMs: Long?) {
        if (gen != generation) return
        generation++ // ignore anything else from the old socket
        heartbeat?.cancel(false); heartbeat = null
        try { ws?.cancel() } catch (_: Exception) {}
        ws = null
        if (closedByUs) return
        attempts++
        val d = delayMs ?: minOf(30_000L, 1_000L shl minOf(attempts, 5))
        listener.onSignalingDown("Reconnecting to server in ${d / 1000}s")
        reconnect?.cancel(false)
        reconnect = worker.schedule({ if (!closedByUs) open() }, d, TimeUnit.MILLISECONDS)
    }

    private fun startHeartbeat() {
        heartbeat?.cancel(false)
        heartbeat = worker.scheduleWithFixedDelay({
            ws?.send("{\"type\":\"HEARTBEAT\"}")
        }, 5, 5, TimeUnit.SECONDS)
    }

    fun send(type: String, dst: String, payload: JSONObject?) {
        val m = JSONObject().put("type", type).put("dst", dst)
        if (payload != null) m.put("payload", payload)
        ws?.send(m.toString())
    }

    /** Force a fresh connection now (e.g. network changed). */
    fun kick() {
        if (closedByUs) return
        attempts = 0
        drop(generation, 500)
    }

    fun close() {
        closedByUs = true
        reconnect?.cancel(false)
        heartbeat?.cancel(false)
        generation++
        try { ws?.close(1000, "bye") } catch (_: Exception) {}
        ws = null
    }

    private fun randomToken(): String {
        val r = SecureRandom()
        val a = "abcdefghijklmnopqrstuvwxyz0123456789"
        return (1..10).map { a[r.nextInt(a.length)] }.joinToString("")
    }
}
