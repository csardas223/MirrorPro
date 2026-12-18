package com.mirrorpro.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.MediaStore
import android.util.Base64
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
import java.io.ByteArrayOutputStream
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
        /** The running service, for ControlService (same pattern as ControlService.instance). */
        @Volatile var instance: MirrorService? = null

        fun trackpad(on: Boolean) { instance?.setTrackpad(on) }
        fun trackpadEvent(o: JSONObject) { instance?.sendToBrowser(o) }

        const val ACTION_START = "com.mirrorpro.app.START"
        const val ACTION_STOP = "com.mirrorpro.app.STOP"
        const val ACTION_RESUME = "com.mirrorpro.app.RESUME"
        const val EXTRA_DATA = "data"
        const val EXTRA_MODE = "mode"
        const val MODE_WIFI = "wifi"
        const val MODE_BLE = "ble"
        private const val BLE_LONG_SIDE = 480     // default until the browser sends its settings
        private const val MAX_CFG_LONG = 1920
        private const val CHANNEL = "mirror"
        private const val NOTIF_ID = 1
        private const val RESUME_NOTIF_ID = 2
        private const val RESUME_CHANNEL = "resume"
        private const val MAX_LONG_SIDE = 1280
        private const val FPS = 30
        private const val MAX_FILE = 64 * 1024 * 1024
    }

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    // Input (taps, keys, typing, hover, trackpad) runs here at high priority, never behind file or audio work.
    private val inputThread = HandlerThread("MirrorProInput", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val inputHandler = Handler(inputThread.looper)

    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var helper: SurfaceTextureHelper? = null
    private var capture: ScreenCapture? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var signaling: PeerJsSignaling? = null

    // Current browser session.
    private var pc: PeerConnection? = null
    @Volatile private var dc: DataChannel? = null          // "ctl": control messages (fast path)
    @Volatile private var dcBulk: DataChannel? = null      // "blk": phone audio and file chunks
    private var remotePeer: String? = null
    private var connectionId: String? = null
    private var connectionType = "media"
    private var remoteDescSet = false
    private val pendingCandidates = mutableListOf<IceCandidate>()

    private var capW = 0
    private var capH = 0
    private var wakeLock: PowerManager.WakeLock? = null
    private var cpuLock: PowerManager.WakeLock? = null
    /** Screen capture stopped (lock, or sharing ended from the system UI) but the link is kept. */
    @Volatile private var paused = false
    @Volatile private var stopping = false
    private var started = false
    private var bleMode = false

    // Live settings from the browser ({t:"cfg"}).
    private var bleLong = BLE_LONG_SIDE
    @Volatile private var jpegQuality = 50
    private var wifiLong = MAX_LONG_SIDE
    private var wifiFps = FPS
    private var wifiBitrate = 2_500_000
    private var wifiAuto = false     // off = MAINTAIN_RESOLUTION, as before settings existed

    // Bluetooth mode.
    private var ble: BleServer? = null
    @Volatile private var jpeg: JpegCapture? = null
    private var bleOverdrive = false

    // Trackpad mode, phone audio (Wi-Fi), file drops.
    @Volatile private var trackpadOn = false
    private var audio: AudioCapture? = null
    private var audioWanted = false
    private val files = HashMap<String, FileSession>()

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
            // Locking the phone (Android 15+) or "stop sharing" in the system UI. Keep the
            // Bluetooth / Wi-Fi link up and wait for the user to resume.
            worker.execute { pauseCapture() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopEverything("Stopped"); return START_NOT_STICKY }
            ACTION_START -> {
                val data = consent(intent)
                if (data == null || started) return START_STICKY
                bleMode = intent.getStringExtra(EXTRA_MODE) == MODE_BLE
                // Must be in the foreground with type mediaProjection BEFORE getMediaProjection (Android 14).
                if (!foreground(true, "Waiting for browser")) { stopSelf(); return START_NOT_STICKY }
                started = true
                AppState.set(true, "Starting")
                sessionOn()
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
            ACTION_RESUME -> {
                val data = consent(intent) ?: return START_STICKY
                if (!started || stopping) return START_STICKY
                if (!foreground(true, "Resuming")) return START_STICKY
                worker.execute { resumeCapture(data) }
            }
            null -> {
                // START_STICKY restart after the system killed us: no screen-capture consent
                // survives, so bring the link back up paused and ask the user to resume.
                if (started) return START_STICKY
                bleMode = getSharedPreferences("mirrorpro", MODE_PRIVATE).getString("mode", MODE_WIFI) == MODE_BLE
                if (!foreground(false, "Paused. Tap Resume")) { stopSelf(); return START_NOT_STICKY }
                started = true
                paused = true
                AppState.set(true, "Restarted. Tap Resume on the phone")
                AppState.setPaused(true)
                sessionOn()
                worker.execute {
                    try {
                        if (bleMode) setupBle(null)
                        else { setupMedia(null); connectSignaling() }
                        showResumeNotification()
                    } catch (t: Throwable) {
                        main.post { stopEverything("Could not restart: ${t.message}") }
                    }
                }
            }
            else -> return START_STICKY
        }
        return START_STICKY
    }

    private fun consent(intent: Intent): Intent? = if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
    } else {
        @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
    }

    /**
     * Foreground with mediaProjection (when capturing) plus connectedDevice, so the service stays
     * in the foreground while capture is paused and the Bluetooth / Wi-Fi link is kept.
     */
    private fun foreground(capturing: Boolean, text: String): Boolean = try {
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (capturing) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        startForeground(NOTIF_ID, buildNotification(text), type)
        true
    } catch (t: Throwable) {
        AppState.setStatus("Could not run in the foreground: ${t.message}")
        false
    }

    /** Swiping the app away from Recents must not end mirroring. */
    override fun onTaskRemoved(rootIntent: Intent?) {}

    override fun onDestroy() {
        if (!stopping) stopEverything("Stopped")
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ---------------- media ----------------

    private fun setupMedia(data: Intent?) {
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
        if (data != null) startScreen(data)
        track = factory!!.createVideoTrack("screen0", src)
        main.post {
            getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main)
            try {
                getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(netCallback)
            } catch (_: Throwable) {}
        }
    }

    /** Wi-Fi: start a ScreenCapture on the existing source (first start and after a pause). */
    private fun startScreen(data: Intent) {
        val h = helper ?: return
        val src = source ?: return
        val cap = ScreenCapture(data, projectionCallback)
        cap.initialize(h, applicationContext, src.capturerObserver)
        val (w, hh) = captureSize(wifiLong)
        capW = w; capH = hh
        cap.startCapture(w, hh, FPS)
        capture = cap
        startAudioFor(cap.projection())
    }

    /** Bluetooth: start a JpegCapture feeding the existing BLE server. */
    private fun startJpeg(data: Intent) {
        val server = ble ?: return
        val (w, h) = captureSize(bleLong)
        capW = w; capH = h
        val cap = JpegCapture(applicationContext, data, projectionCallback) { server.offerFrame(it) }
        cap.quality = jpegQuality
        cap.overdrive = bleOverdrive
        cap.start(w, h)
        jpeg = cap
        server.captureRestarted()
    }

    /** Worker. Screen capture stopped underneath us: drop it, keep the link and the service. */
    private fun pauseCapture() {
        if (!started || stopping || paused) return
        paused = true
        AppState.setPaused(true)
        try { capture?.stopCapture(); capture?.dispose() } catch (_: Throwable) {}
        capture = null
        try { jpeg?.stop() } catch (_: Throwable) {}
        jpeg = null
        stopAudio()
        main.post { if (started && !stopping) foreground(false, "Paused. Tap to resume mirroring") }
        status("Paused: phone locked or sharing stopped. Tap Resume")
        showResumeNotification()
        sendInfo()
    }

    /** Worker. Fresh consent from the Resume tap: restart capture on the same link. */
    private fun resumeCapture(data: Intent) {
        if (!started || stopping) return
        try { capture?.stopCapture(); capture?.dispose() } catch (_: Throwable) {}
        capture = null
        try { jpeg?.stop() } catch (_: Throwable) {}
        jpeg = null
        try {
            if (bleMode) startJpeg(data) else startScreen(data)
        } catch (t: Throwable) {
            status("Resume failed: ${t.message}")
            paused = true
            AppState.setPaused(true)
            main.post { if (started && !stopping) foreground(false, "Paused. Tap to resume mirroring") }
            return
        }
        paused = false
        AppState.setPaused(false)
        if (!bleMode) startAudioFor(capture?.projection())
        try { getSystemService(NotificationManager::class.java).cancel(RESUME_NOTIF_ID) } catch (_: Throwable) {}
        status(if (bleMode) "Mirroring resumed (Bluetooth)" else if (pc != null) "Connected" else "Ready. Enter the code in the browser")
        sendInfo()
    }

    private fun showResumeNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(RESUME_CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(RESUME_CHANNEL, "Resume mirroring", NotificationManager.IMPORTANCE_HIGH))
            }
            val open = PendingIntent.getActivity(
                this, 2, Intent(this, ResumeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(this, RESUME_CHANNEL)
                .setContentTitle("Tap to resume mirroring")
                .setContentText("Mirroring paused when the phone locked. The browser stays connected.")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_CALL)
                .build()
            nm.notify(RESUME_NOTIF_ID, n)
        } catch (_: Throwable) {}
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
            jpegQuality = q
            jpeg?.quality = q
            bleOverdrive = m.optBoolean("od", false)
            jpeg?.overdrive = bleOverdrive
            ble?.configure(q, fps, auto, bleOverdrive)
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

    private fun setupBle(data: Intent?) {
        val name = "MirrorPro-" + AppState.code(this)
        val server = BleServer(applicationContext, name, this)
        ble = server
        server.onQuality = { jpegQuality = it; jpeg?.quality = it }
        if (data != null) startJpeg(data)
        server.start()
        main.post { getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, main) }
        AppState.setStatus("Starting Bluetooth")
    }

    override fun onBleStatus(s: String) { worker.execute { if (started && !stopping) status(s) } }
    override fun onBleControl(text: String) = onControl(text) { o -> ble?.sendJson(o.toString(), false) }
    override fun onBleSubscribed() { worker.execute { sendInfo() } }
    override fun onBleConnected(connected: Boolean) { if (connected) worker.execute { sendInfo() } }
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
                        PeerConnection.PeerConnectionState.CONNECTED -> status(if (paused) "Connected (paused. Tap Resume)" else "Connected")
                        PeerConnection.PeerConnectionState.DISCONNECTED -> status("Connection unstable")
                        PeerConnection.PeerConnectionState.FAILED -> closePeer("Connection failed. Ready")
                        else -> {}
                    }
                }
            }
            override fun onDataChannel(ch: DataChannel) {
                worker.execute {
                    if (connectionId != myConn) return@execute
                    val label = ch.label()
                    if (label == "ctl") {
                        val old = dc
                        dc = null
                        old?.let { try { it.unregisterObserver(); it.close(); it.dispose() } catch (_: Throwable) {} }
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
                    } else if (label == "blk") {
                        // Bulk channel: file chunks from the browser; replies still go on "ctl".
                        val old = dcBulk
                        dcBulk = null
                        old?.let { try { it.unregisterObserver(); it.close(); it.dispose() } catch (_: Throwable) {} }
                        dcBulk = ch
                        ch.registerObserver(object : DataChannel.Observer {
                            override fun onBufferedAmountChange(l: Long) {}
                            override fun onStateChange() {}
                            override fun onMessage(buf: DataChannel.Buffer) {
                                if (buf.binary) return@onMessage
                                val bytes = ByteArray(buf.data.remaining())
                                buf.data.get(bytes)
                                onControl(String(bytes, Charsets.UTF_8)) { o -> send(dc, o) }
                            }
                        })
                    }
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
        stopAudio()
        audioWanted = false
        // Null the fields before disposing so a send from another thread never touches a disposed channel.
        val oldCtl = dc
        dc = null
        oldCtl?.let {
            try { it.unregisterObserver() } catch (_: Throwable) {}
            try { it.close() } catch (_: Throwable) {}
            try { it.dispose() } catch (_: Throwable) {}
        }
        val oldBulk = dcBulk
        dcBulk = null
        oldBulk?.let {
            try { it.unregisterObserver() } catch (_: Throwable) {}
            try { it.close() } catch (_: Throwable) {}
            try { it.dispose() } catch (_: Throwable) {}
        }
        val oldPc = pc
        pc = null
        oldPc?.let {
            try { it.close() } catch (_: Throwable) {}
            try { it.dispose() } catch (_: Throwable) {}
        }
        remotePeer = null
        connectionId = null
        remoteDescSet = false
        pendingCandidates.clear()
        files.clear() // drop partial uploads from the old session
        // The browser left or failed mid-drag: never leave a touch finger stuck down.
        try { ControlService.instance?.cancelDrag() } catch (_: Throwable) {}
        if (newStatus != null) status(newStatus)
    }

    // ---------------- control channel ----------------

    /** Control messages from either transport (WebRTC data channel or Bluetooth CTL/BULK). */
    private fun onControl(text: String, reply: (JSONObject) -> Unit) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        val t = m.optString("t")
        if (t == "send") {
            // Verified Send routine; replies {t:"send", id, ok, how, err} even when control is off.
            inputHandler.post {
                val svc = ControlService.instance
                if (svc == null) {
                    reply(JSONObject().put("t", "send").put("id", m.optString("id")).put("ok", false).put("how", "").put("err", "control_off"))
                } else {
                    svc.handleSend(m, reply)
                }
            }
            return
        }
        if (t == "tap" || t == "long" || t == "swipe" || t == "down" || t == "move" || t == "up" ||
            t == "key" || t == "text" || t == "ime" || t == "hover"
        ) {
            // Input goes straight to the high-priority input thread, never behind file or audio work.
            inputHandler.post {
                val svc = ControlService.instance
                if (svc == null) reply(JSONObject().put("t", "error").put("m", "control_off"))
                else svc.handle(m)
            }
            return
        }
        when (t) {
            "ping" -> reply(JSONObject().put("t", "pong").put("id", m.opt("id")).put("ts", m.opt("ts")))
            "cfg" -> worker.execute { if (started && !stopping) applyCfg(m) }
            "touches" -> worker.execute {
                if (started && !stopping) {
                    val ok = if (m.optBoolean("on", true)) ShowTaps.apply(this) else { ShowTaps.restore(this); true }
                    reply(JSONObject().put("t", "touches").put("phone", ok))
                }
            }
            "audio" -> worker.execute { if (started && !stopping) setAudio(m.optBoolean("on", false), reply) }
            "rotate" -> worker.execute {
                val ok = ScreenRotate.rotate(this, m.optInt("d", 1))
                reply(JSONObject().put("t", "rotate").put("ok", ok))
            }
            "clip" -> worker.execute {
                val s = m.optString("s", "")
                val ok = try {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm.setPrimaryClip(ClipData.newPlainText("Mirror Pro", s))
                    true
                } catch (_: Throwable) { false }
                reply(JSONObject().put("t", "clip_ok").put("ok", ok))
            }
            "clip_get" -> worker.execute {
                var s = ""
                val ok = try {
                    val cm = getSystemService(ClipboardManager::class.java)
                    if (cm.hasPrimaryClip()) s = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
                    s.isNotEmpty()
                } catch (_: Throwable) { false }
                reply(JSONObject().put("t", "clip").put("s", s).put("ok", ok))
            }
            "file" -> worker.execute {
                val id = m.optString("id")
                if (id.isNotEmpty()) {
                    if (files.size >= 4) {
                        // Do not throw away uploads already in progress; reject only this new one.
                        reply(JSONObject().put("t", "file_done").put("id", id).put("ok", false).put("err", "too_many_files"))
                    } else {
                        files[id] = FileSession(sanitizeName(m.optString("name", "file")), m.optString("mime", "application/octet-stream").ifEmpty { "application/octet-stream" })
                    }
                }
            }
            "file_chunk" -> worker.execute {
                val id = m.optString("id")
                val ses = files[id] ?: return@execute
                val bytes = try { Base64.decode(m.optString("d", ""), Base64.DEFAULT) } catch (_: Throwable) { null } ?: return@execute
                if (ses.got + bytes.size > MAX_FILE) { files.remove(id); return@execute }
                ses.out.write(bytes)
                ses.got += bytes.size
            }
            "file_end" -> worker.execute {
                val id = m.optString("id")
                val ses = files.remove(id)
                if (ses == null) {
                    reply(JSONObject().put("t", "file_done").put("id", id).put("ok", false).put("err", "no_file"))
                    return@execute
                }
                val err = saveDownload(ses.name, ses.mime, ses.out.toByteArray())
                reply(JSONObject().put("t", "file_done").put("id", id).put("ok", err == null).put("name", ses.name).put("err", err ?: ""))
            }
            "tp_open" -> worker.execute {
                if (ControlService.instance == null) {
                    reply(JSONObject().put("t", "tp_err").put("m", "control_off"))
                } else {
                    // Trackpad mode only spawns the cursor on the phone screen; no pad screen opens.
                    ControlService.setTrackpadMode(true)
                    reply(JSONObject().put("t", "tp_ok").put("on", true))
                }
            }
            "tp_close" -> worker.execute {
                ControlService.setTrackpadMode(false)
                reply(JSONObject().put("t", "tp").put("on", false))
            }
            else -> {
                val svc = ControlService.instance
                if (svc == null) reply(JSONObject().put("t", "error").put("m", "control_off"))
                else svc.handle(m)
            }
        }
    }

    private fun send(ch: DataChannel?, o: JSONObject) {
        val c = ch ?: return
        try {
            if (c.state() != DataChannel.State.OPEN) return
            c.send(DataChannel.Buffer(ByteBuffer.wrap(o.toString().toByteArray(Charsets.UTF_8)), false))
        } catch (_: Throwable) {
            // Channel closed/disposed between the state check and send (session teardown race).
        }
    }

    private fun sendInfo() {
        val (w, h) = ControlService.displaySize(this)
        val d = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val o = JSONObject()
            .put("t", "info").put("w", w).put("h", h)
            .put("rot", (d?.rotation ?: 0) * 90)
            .put("on", d?.state != Display.STATE_OFF)
            .put("control", ControlService.instance != null)
            .put("paused", paused)
            .put("tp", trackpadOn)
            .put("mtu", if (bleMode) ble?.mtuValue() ?: 0 else 0)
        if (bleMode) ble?.sendJson(o.toString(), true) else send(dc, o)
    }

    // ---------------- trackpad, audio, clipboard, files ----------------

    /** Phone -> browser JSON from outside the worker (trackpad state changes). */
    fun sendToBrowser(o: JSONObject) {
        if (!started || stopping) return
        if (bleMode) ble?.sendJson(o.toString(), false)
        else send(dc, o) // direct: DataChannel.send is thread-safe, so cursor moves skip the worker
    }

    fun setTrackpad(on: Boolean) {
        trackpadOn = on
        sendToBrowser(JSONObject().put("t", "tp").put("on", on))
    }

    private fun startAudioFor(proj: MediaProjection?) {
        if (bleMode || !audioWanted || audio != null || proj == null) return
        val a = AudioCapture(proj) { bytes, n -> sendAudio(bytes, n) }
        audio = if (a.start()) a else null
    }

    private fun stopAudio() {
        try { audio?.stop() } catch (_: Throwable) {}
        audio = null
    }

    private fun setAudio(on: Boolean, reply: (JSONObject) -> Unit) {
        if (bleMode) {
            reply(JSONObject().put("t", "audio").put("on", false).put("err", "audio_wifi_only"))
            return
        }
        if (on) {
            audioWanted = true
            val proj = capture?.projection()
            if (audio == null) startAudioFor(proj)
            if (audio != null) reply(JSONObject().put("t", "audio").put("on", true))
            else reply(JSONObject().put("t", "audio").put("on", false).put("err", if (proj == null) "no_capture" else "audio_failed"))
        } else {
            audioWanted = false
            stopAudio()
            reply(JSONObject().put("t", "audio").put("on", false))
        }
    }

    /** Binary data channel frame on the bulk channel: byte 0 = 1 (PCM16 mono 16 kHz), then the samples. */
    private fun sendAudio(bytes: ByteArray, n: Int) {
        if (n <= 0 || bleMode) return
        val c = dcBulk ?: return
        try {
            if (c.state() != DataChannel.State.OPEN) return
            if (c.bufferedAmount() > 512 * 1024) return
            val out = ByteArray(n + 1)
            out[0] = 1
            System.arraycopy(bytes, 0, out, 1, n)
            c.send(DataChannel.Buffer(ByteBuffer.wrap(out), true))
        } catch (_: Throwable) {}
    }

    private fun sanitizeName(raw: String): String {
        val n = raw.replace(Regex("[/\\\\:*?\"<>|\\u0000-\\u001f]"), "_").trim().take(120)
        return n.ifEmpty { "file" }
    }

    /** Saves into the phone's Downloads folder through MediaStore (no storage permission needed). */
    private fun saveDownload(name: String, mime: String, data: ByteArray): String? {
        val resolver = contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = try { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) } catch (_: Throwable) { null } ?: return "no_store"
        return try {
            val out = resolver.openOutputStream(uri)
            if (out == null) {
                // Do not leave a pending, empty row behind in Downloads.
                try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
                return "no_stream"
            }
            out.use { it.write(data) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            null
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            t.message ?: "write_failed"
        }
    }

    // ---------------- misc ----------------

    /**
     * For the whole session (Start to Stop): keep the screen on so the phone does not auto-lock
     * (locking stops screen capture on newer Android), keep the CPU awake for the Bluetooth /
     * Wi-Fi link, and dim the screen if the user asked for it.
     */
    private fun sessionOn() {
        wake(true)
        if (getSharedPreferences("mirrorpro", MODE_PRIVATE).getBoolean("dim", true)) ScreenDim.apply(this)
    }

    @Suppress("DEPRECATION")
    private fun wake(on: Boolean) {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (on) {
                if (wakeLock?.isHeld != true) {
                    wakeLock = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "MirrorPro:screen"
                    ).also { it.acquire(12 * 60 * 60 * 1000L) }
                }
                if (cpuLock?.isHeld != true) {
                    cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MirrorPro:link")
                        .also { it.acquire(12 * 60 * 60 * 1000L) }
                }
            } else {
                wakeLock?.let { if (it.isHeld) it.release() }
                wakeLock = null
                cpuLock?.let { if (it.isHeld) it.release() }
                cpuLock = null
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
        try { getSystemService(NotificationManager::class.java).cancel(RESUME_NOTIF_ID) } catch (_: Throwable) {}
        wake(false)
        ScreenDim.restore(this)
        ScreenRotate.restore(this)
        ShowTaps.restore(this)
        trackpadOn = false
        try { ControlService.setTrackpadMode(false) } catch (_: Throwable) {}
        try { ControlService.instance?.hideHover() } catch (_: Throwable) {}
        try { ControlService.instance?.cancelDrag() } catch (_: Throwable) {}
        AppState.setPaused(false)
        val done = java.util.concurrent.CountDownLatch(1)
        worker.execute {
            try {
                remotePeer?.let { signaling?.send("LEAVE", it, null) }
                closePeer(null)
                ble?.stop(); ble = null
                jpeg?.stop(); jpeg = null
                stopAudio()
                files.clear()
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
        try { inputHandler.removeCallbacksAndMessages(null); inputThread.quitSafely() } catch (_: Throwable) {}
        started = false
        AppState.set(false, finalStatus)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private class FileSession(val name: String, val mime: String) {
        val out = ByteArrayOutputStream()
        var got = 0
    }

    /** SdpObserver with no-op defaults. */
    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(sd: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) {}
        override fun onSetFailure(e: String?) {}
    }
}
