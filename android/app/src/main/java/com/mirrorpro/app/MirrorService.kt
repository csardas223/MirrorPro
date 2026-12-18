package com.mirrorpro.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.Display
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/**
 * Foreground service (type mediaProjection). Captures the screen once per Start and keeps
 * the video track alive; browser sessions (PeerConnections) come and go on top of it.
 * All state is touched only on [worker].
 */
class MirrorService : Service(), PeerJsSignaling.Listener, BleServer.Events {

    companion object {
        const val ACTION_START = "com.mirrorpro.app.START"
        const val ACTION_STOP = "com.mirrorpro.app.STOP"
        const val EXTRA_DATA = "data"
        const val EXTRA_MODE = "mode"
        const val MODE_WIFI = "wifi"
        const val MODE_BLE = "ble"
        private const val BLE_LONG_SIDE = 480     // default until the browser sends its settings
        private const val MAX_CFG_LONG = 1920
        private const val CHANNEL = "mirror"
        private const val NOTIF_ID = 1
        private const val MAX_LONG_SIDE = 1280
        private const val FPS = 30
    }

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var helper: SurfaceTextureHelper? = null
    private var capture: ScreenCapture? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var signaling: PeerJsSignaling? = null

    // Current browser session.
    private var pc: PeerConnection? = null
    private var dc: DataChannel? = null
    private var remotePeer: String? = null
    private var connectionId: String? = null
    private var connectionType = "media"
    private var remoteDescSet = false
    private val pendingCandidates = mutableListOf<IceCandidate>()

    private var capW = 0
    private var capH = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false
    private var started = false
    private var bleMode = false

    // Live settings from the browser ({t:"cfg"}).
    private var bleLong = BLE_LONG_SIDE
    private var wifiLong = MAX_LONG_SIDE
    private var wifiFps = FPS
    private var wifiBitrate = 2_500_000
    private var wifiAuto = false     // off = MAINTAIN_RESOLUTION, as before settings existed

    // Bluetooth mode.
    private var ble: BleServer? = null
    private var jpeg: JpegCapture? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) worker.execute { onDisplayChangedW() }
        }
    }

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            worker.execute { if (started && !stopping) signaling?.kick() }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // User ended sharing from the system UI.
            main.post { stopEverything("Screen sharing ended") }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopEverything("Stopped"); return START_NOT_STICKY }
            ACTION_START -> {
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
                }
                if (data == null || started) return START_NOT_STICKY
                bleMode = intent.getStringExtra(EXTRA_MODE) == MODE_BLE
                // Must be in the foreground with type mediaProjection BEFORE getMediaProjection (Android 14).
                startForeground(NOTIF_ID, buildNotification("Waiting for browser"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                started = true
                AppState.set(true, "Starting")
                worker.execute {
                    try {
                        if (bleMode) setupBle(data)
                        else {
                            setupMedia(data)
                            connectSignaling()
                        }
                    } catch (t: Throwable) {
                        main.post { stopEverything("Could not start: ${t.message}") }
                    }
                }
            }
            else -> return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (!stopping) stopEverything("Stopped")
        super.onDestroy()
    }

    // ---------------- media ----------------

    private fun setupMedia(data: Intent) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
        )
        val egl = EglBase.create()
        eglBase = egl
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        val src = factory!!.createVideoSource(true)
        source = src
        val h = SurfaceTextureHelper.create("MirrorProCapture", egl.eglBaseContext)
        helper = h
        val cap = ScreenCapture(data, projectionCallback)
        capture = cap
        cap.initialize(h, applicationContext, src.capturerObserver)
        val (w, hh) = captureSize()
        capW = w; capH = hh
        cap.startCapture(w, hh, FPS)
        track = factory!!.createVideoTrack("screen0", src)
        main.post {
            getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
            try {
                getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(netCallback)
            } catch (_: Throwable) {}
        }
    }

    /** Capture size: real display aspect, long side at most MAX_LONG_SIDE, even numbers. */
    private fun captureSize(longSide: Int = MAX_LONG_SIDE): Pair<Int, Int> {
        val (w, h) = ControlService.displaySize(this)
        val scale = minOf(1.0, longSide.toDouble() / maxOf(w, h))
        fun even(v: Double) = maxOf(2, (Math.round(v / 2.0) * 2).toInt())
        return Pair(even(w * scale), even(h * scale))
    }

    private fun onDisplayChangedW() {
        if (bleMode) {
            val (w, h) = captureSize(bleLong)
            if (w != capW || h != capH) { capW = w; capH = h; jpeg?.resize(w, h) }
            sendInfo()
            return
        }
        if (capture == null) return
        val (w, h) = captureSize(wifiLong)
        if (w != capW || h != capH) {
            capW = w; capH = h
            capture?.resize(w, h)
        }
        sendInfo()
    }

    /** {t:"cfg", long, q, fps, auto} from the browser's settings panel. Worker thread. */
    private fun applyCfg(m: JSONObject) {
        val long = m.optInt("long", if (bleMode) bleLong else wifiLong).coerceIn(120, MAX_CFG_LONG)
        val q = m.optInt("q", 50).coerceIn(10, 95)
        val fps = m.optInt("fps", if (bleMode) 10 else FPS).coerceIn(1, 30)
        val auto = m.optBoolean("auto", false)
        if (bleMode) {
            bleLong = long
            val (w, h) = captureSize(bleLong)
            if (w != capW || h != capH) { capW = w; capH = h; jpeg?.resize(w, h) }
            jpeg?.quality = q
            ble?.configure(q, fps, auto)
        } else {
            wifiLong = long
            wifiFps = fps
            wifiAuto = auto
            // Quality 10..95 maps to a max bitrate of about 0.3..8 Mbps.
            wifiBitrate = 300_000 + ((q - 10) * 7_700_000L / 85).toInt()
            val (w, h) = captureSize(wifiLong)
            if (w != capW || h != capH) { capW = w; capH = h; capture?.resize(w, h) }
            try { source?.adaptOutputFormat(w, h, wifiFps) } catch (_: Throwable) {}
            pc?.let { tuneSender(it) }
        }
    }

    // ---------------- Bluetooth mode ----------------

    private fun setupBle(data: Intent) {
        val name = "MirrorPro-" + AppState.code(this)
        val server = BleServer(applicationContext, name, this)
        ble = server
        val (w, h) = captureSize(bleLong)
        capW = w; capH = h
        val cap = JpegCapture(applicationContext, data, projectionCallback) { server.offerFrame(it) }
        jpeg = cap
        server.onQuality = { cap.quality = it }
        cap.start(w, h)
        server.start()
        main.post { getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main) }
        AppState.setStatus("Starting Bluetooth")
    }

    override fun onBleStatus(s: String) { worker.execute { if (started && !stopping) status(s) } }
    override fun onBleControl(text: String) = onControl(text) { o -> ble?.sendJson(o.toString(), false) }
    override fun onBleSubscribed() { worker.execute { sendInfo() } }
    override fun onBleConnected(connected: Boolean) { worker.execute { wake(connected) } }
    override fun wantFrame() { jpeg?.requestFrame() }

    // ---------------- signaling ----------------

    private fun connectSignaling() {
        val id = AppState.peerId(AppState.code(this))
        signaling = PeerJsSignaling(id, worker, this).also { it.connect() }
        AppState.setStatus("Connecting to server")
    }

    override fun onSignalingOpen() {
        status(if (pc != null) "Connected" else "Ready. Enter the code in the browser")
    }

    override fun onSignalingDown(reason: String) {
        if (pc == null) status(reason)
    }

    override fun onSignalingMessage(type: String, src: String?, payload: JSONObject?) {
        when (type) {
            "OFFER" -> if (src != null && payload != null) handleOffer(src, payload)
            "CANDIDATE" -> if (src == remotePeer && payload != null) handleCandidate(payload)
            "LEAVE", "EXPIRE" -> if (src == remotePeer) closePeer("Browser left. Ready")
        }
    }

    private fun iceServers(): List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        // OpenRelay free TURN (best effort; may be unavailable).
        PeerConnection.IceServer.builder(
            listOf(
                "turn:openrelay.metered.ca:80",
                "turn:openrelay.metered.ca:443",
                "turn:openrelay.metered.ca:443?transport=tcp",
            )
        ).setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
    )

    private fun handleOffer(src: String, payload: JSONObject) {
        val f = factory ?: return
        val sdpObj = payload.optJSONObject("sdp") ?: return
        closePeer(null) // one viewer at a time; a new offer replaces the old session
        remotePeer = src
        connectionId = payload.optString("connectionId").ifEmpty { "mc_" + System.nanoTime() }
        connectionType = payload.optString("type").ifEmpty { "media" }
        remoteDescSet = false
        pendingCandidates.clear()

        val cfg = PeerConnection.RTCConfiguration(iceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val myConn = connectionId
        val peer = f.createPeerConnection(cfg, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            override fun onIceCandidate(c: IceCandidate) {
                worker.execute {
                    if (connectionId != myConn) return@execute
                    val cand = JSONObject()
                        .put("candidate", c.sdp)
                        .put("sdpMid", c.sdpMid)
                        .put("sdpMLineIndex", c.sdpMLineIndex)
                    val p = JSONObject().put("candidate", cand).put("type", connectionType).put("connectionId", myConn)
                    remotePeer?.let { signaling?.send("CANDIDATE", it, p) }
                }
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) {
                worker.execute {
                    if (connectionId != myConn) return@execute
                    when (s) {
                        PeerConnection.PeerConnectionState.CONNECTED -> { status("Connected"); wake(true) }
                        PeerConnection.PeerConnectionState.DISCONNECTED -> status("Connection unstable")
                        PeerConnection.PeerConnectionState.FAILED -> closePeer("Connection failed. Ready")
                        else -> {}
                    }
                }
            }
            override fun onDataChannel(ch: DataChannel) {
                worker.execute {
                    if (connectionId != myConn || ch.label() != "ctl") return@execute
                    dc?.dispose()
                    dc = ch
                    ch.registerObserver(object : DataChannel.Observer {
                        override fun onBufferedAmountChange(l: Long) {}
                        override fun onStateChange() {
                            if (ch.state() == DataChannel.State.OPEN) worker.execute { if (dc === ch) sendInfo() }
                        }
                        override fun onMessage(buf: DataChannel.Buffer) {
                            val bytes = ByteArray(buf.data.remaining())
                            buf.data.get(bytes)
                            onControl(String(bytes, Charsets.UTF_8)) { o -> send(ch, o) }
                        }
                    })
                }
            }
        }) ?: return
        pc = peer
        status("Browser connecting")

        val offer = SessionDescription(SessionDescription.Type.OFFER, sdpObj.optString("sdp"))
        peer.setRemoteDescription(object : SdpAdapter() {
            override fun onSetSuccess() = worker.execute {
                if (pc !== peer) return@execute
                remoteDescSet = true
                attachTrack(peer)
                pendingCandidates.forEach { peer.addIceCandidate(it) }
                pendingCandidates.clear()
                peer.createAnswer(object : SdpAdapter() {
                    override fun onCreateSuccess(sd: SessionDescription) = worker.execute {
                        if (pc !== peer) return@execute
                        peer.setLocalDescription(object : SdpAdapter() {
                            override fun onSetSuccess() = worker.execute {
                                if (pc !== peer) return@execute
                                val p = JSONObject()
                                    .put("sdp", JSONObject().put("type", "answer").put("sdp", sd.description))
                                    .put("type", connectionType)
                                    .put("connectionId", connectionId)
                                signaling?.send("ANSWER", src, p)
                                tuneSender(peer)
                            }
                        }, sd)
                    }
                    override fun onCreateFailure(e: String?) = worker.execute { closePeer("Answer failed: $e") }
                }, MediaConstraints())
            }
            override fun onSetFailure(e: String?) = worker.execute { closePeer("Bad offer: $e") }
        }, offer)
    }

    /** Put our screen track on the browser's (recvonly) video transceiver. */
    private fun attachTrack(peer: PeerConnection) {
        val t = track ?: return
        var used = false
        for (tr in peer.transceivers) {
            if (tr.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && !used) {
                tr.sender.setTrack(t, false)
                tr.sender.setStreams(listOf("screen"))
                tr.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)
                used = true
            }
        }
        if (!used) peer.addTrack(t, listOf("screen"))
    }

    private fun tuneSender(peer: PeerConnection) {
        try {
            for (s in peer.senders) {
                if (s.track()?.kind() != "video") continue
                val p = s.parameters
                p.degradationPreference = if (wifiAuto) RtpParameters.DegradationPreference.BALANCED
                    else RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                for (e in p.encodings) { e.maxBitrateBps = wifiBitrate; e.maxFramerate = wifiFps }
                s.parameters = p
            }
        } catch (_: Throwable) {}
    }

    private fun handleCandidate(payload: JSONObject) {
        if (payload.optString("connectionId") != connectionId) return
        val c = payload.optJSONObject("candidate") ?: return
        val sdp = c.optString("candidate")
        if (sdp.isEmpty()) return
        val ice = IceCandidate(c.optString("sdpMid", "0"), c.optInt("sdpMLineIndex", 0), sdp)
        val peer = pc ?: return
        if (remoteDescSet) peer.addIceCandidate(ice) else pendingCandidates.add(ice)
    }

    private fun closePeer(newStatus: String?) {
        dc?.let { try { it.unregisterObserver(); it.close(); it.dispose() } catch (_: Throwable) {} }
        dc = null
        pc?.let { try { it.close(); it.dispose() } catch (_: Throwable) {} }
        pc = null
        remotePeer = null
        connectionId = null
        remoteDescSet = false
        pendingCandidates.clear()
        wake(false)
        if (newStatus != null) status(newStatus)
    }

    // ---------------- control channel ----------------

    /** Control messages from either transport (WebRTC data channel or Bluetooth CTL). */
    private fun onControl(text: String, reply: (JSONObject) -> Unit) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        when (m.optString("t")) {
            "ping" -> reply(JSONObject().put("t", "pong").put("id", m.opt("id")).put("ts", m.opt("ts")))
            "cfg" -> worker.execute { if (started && !stopping) applyCfg(m) }
            else -> {
                val svc = ControlService.instance
                if (svc == null) reply(JSONObject().put("t", "error").put("m", "control_off"))
                else svc.handle(m)
            }
        }
    }

    private fun send(ch: DataChannel?, o: JSONObject) {
        val c = ch ?: return
        if (c.state() != DataChannel.State.OPEN) return
        c.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray(Charsets.UTF_8)), false))
    }

    private fun sendInfo() {
        val (w, h) = ControlService.displaySize(this)
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val o = JSONObject()
            .put("t", "info").put("w", w).put("h", h)
            .put("rot", (d?.rotation ?: 0) * 90)
            .put("on", d?.state != Display.STATE_OFF)
            .put("control", ControlService.instance != null)
        if (bleMode) ble?.sendJson(o.toString(), true) else send(dc, o)
    }

    // ---------------- misc ----------------

    @Suppress("DEPRECATION")
    private fun wake(on: Boolean) {
        try {
            if (on) {
                if (wakeLock?.isHeld == true) return
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "MirrorPro:viewer"
                ).also { it.acquire(4 * 60 * 60 * 1000L) }
            } else {
                wakeLock?.let { if (it.isHeld) it.release() }
                wakeLock = null
            }
        } catch (_: Throwable) {}
    }

    private fun status(s: String) {
        AppState.set(started && !stopping, s)
        if (started && !stopping) {
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(s))
            } catch (_: Throwable) {}
        }
    }

    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Mirroring", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Mirror Pro is sharing your screen")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    /** Main thread. Idempotent. */
    private fun stopEverything(finalStatus: String) {
        if (stopping) return
        stopping = true
        try { getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) } catch (_: Throwable) {}
        try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback) } catch (_: Throwable) {}
        val done = java.util.concurrent.CountDownLatch(1)
        worker.execute {
            try {
                remotePeer?.let { signaling?.send("LEAVE", it, null) }
                closePeer(null)
                ble?.stop(); ble = null
                jpeg?.stop(); jpeg = null
                signaling?.close(); signaling = null
                capture?.stopCapture(); capture?.dispose(); capture = null
                track?.dispose(); track = null
                source?.dispose(); source = null
                helper?.dispose(); helper = null
                factory?.dispose(); factory = null
                eglBase?.release(); eglBase = null
            } catch (_: Throwable) {
            } finally { done.countDown() }
        }
        Thread {
            done.await(4, java.util.concurrent.TimeUnit.SECONDS)
            worker.shutdown()
        }.start()
        started = false
        AppState.set(false, finalStatus)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** SdpObserver with no-op defaults. */
    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sd: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }
}
