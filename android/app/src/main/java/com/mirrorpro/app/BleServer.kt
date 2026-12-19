package com.mirrorpro.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.UUID

/**
 * Bluetooth LE peripheral for Bluetooth mode. One central (the Chromebook) at a time.
 *
 *  FRAME (notify)       JPEG frames in chunks. Each notification: frameId u16, chunkIdx u16,
 *                       chunkCount u16 (little endian), then the chunk bytes.
 *  CTL   (write, wwr)   UTF-8 JSON control messages, same protocol as the WebRTC data channel.
 *  BULK  (write, wwr)   Same JSON messages, used only for file chunks so control stays fast.
 *  INFO  (read, notify) UTF-8 JSON from the phone: {t:"info",...}, and also pong/error replies.
 *
 * Notifications are flow controlled: the next one is sent only after onNotificationSent.
 * All state lives on [handler].
 */
@SuppressLint("MissingPermission") // permissions are requested by MainActivity before the service starts
class BleServer(
    private val ctx: Context,
    private val name: String,
    private val events: Events,
) {
    interface Events {
        fun onBleStatus(s: String)
        fun onBleControl(text: String)
        fun onBleSubscribed()
        fun onBleConnected(connected: Boolean)
        fun wantFrame()
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("8a1f0001-4d50-4f52-9a3c-6d6972726f72")
        val FRAME: UUID = UUID.fromString("8a1f0002-4d50-4f52-9a3c-6d6972726f72")
        val CTL: UUID = UUID.fromString("8a1f0003-4d50-4f52-9a3c-6d6972726f72")
        val INFO: UUID = UUID.fromString("8a1f0004-4d50-4f52-9a3c-6d6972726f72")
        val BULK: UUID = UUID.fromString("8a1f0005-4d50-4f52-9a3c-6d6972726f72")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val HEADER = 6
        private const val MAX_ATTR = 512
        private const val REFRESH_MS = 2000L     // resend the last frame when the screen is still
        private const val SENT_TIMEOUT_MS = 1500L
        private const val OD_WINDOW = 4          // overdrive: notifications allowed in flight at once
        private const val PREFS = "mirrorpro"
        // Chunked text envelope from the page (long text/clipboard/send over BLE).
        private const val MAX_TEXT_XFERS = 16
        private const val MAX_TEXT_PARTS = 2048
        private const val MAX_TEXT_CHARS = 65536
        // Long phone -> browser replies (clipboard, long file names) are chunked over INFO.
        private const val MAX_REPLY_PARTS = 4096
        private const val MAX_REPLY_CHARS = 1024 * 1024
        private const val MAX_MSG_QUEUE = 4096
        private const val HARD_MSG_QUEUE = 16384
        /** Minimum ATT MTU the browser accepts for Bluetooth mode (page enforces the same). */
        const val MIN_BLE_MTU = 96
        // Android prepared/long writes: bounded so a peer cannot exhaust memory.
        private const val MAX_PREPARED_BYTES = 256 * 1024
        private const val PREPARED_TTL_MS = 10_000L
    }

    private val thread = HandlerThread("MirrorProBle").apply { start() }
    val handler = Handler(thread.looper)

    private val manager = try { ctx.getSystemService(BluetoothManager::class.java) } catch (_: Throwable) { null }
    private val adapter: BluetoothAdapter? = try { manager?.adapter } catch (_: Throwable) { null }
    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertising = false
    private lateinit var frameChar: BluetoothGattCharacteristic
    private lateinit var infoChar: BluetoothGattCharacteristic

    private var device: BluetoothDevice? = null
    @Volatile private var mtu = 23
    private var frameSubscribed = false
    private var infoSubscribed = false
    private var infoValue = ByteArray(0)
    private val prepared = HashMap<String, ByteArrayOutputStream>()
    private val preparedAt = HashMap<String, Long>()
    private var replyGen = 0

    // Bluetooth adapter on/off and advertising/GATT retry state.
    private var wantRunning = false
    private val receiverRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
    private var gattRetryAt = 0L
    private var advRetryAt = 0L
    private var advTrying = false
    private var advTryingAt = 0L
    private var advRetries = 0
    private var btOffReported = false

    /** One in-progress chunked text transfer from the browser (text_part ... text_end). */
    private class TextXfer(val typ: String, val id: String, val n: Int) {
        val parts = arrayOfNulls<String>(n)
        var got = 0
        var chars = 0
    }
    private val textXfers = HashMap<String, TextXfer>()

    private data class Msg(val b: ByteArray, val info: Boolean, val droppable: Boolean)
    private data class InFlight(val isMsg: Boolean, val data: ByteArray, val info: Boolean, val droppable: Boolean, val at: Long)

    // Sending.
    private val msgQueue = ArrayDeque<Msg>()          // INFO/reply notifications, sent before frame chunks
    private val inFlight = ArrayDeque<InFlight>()      // notifications accepted by the stack, awaiting callback
    private var chunks: ArrayDeque<ByteArray>? = null  // remaining chunks of the frame in flight
    private var inFlightCount = 0
    private var inFlightAt = 0L
    /** Late onNotificationSent callbacks for notifications the watchdog already requeued. */
    private var staleCallbacks = 0
    private var staleAt = 0L
    private var busyCount = 0
    private var busyUntil = 0L
    private var frameId = 0
    private var frameStartedAt = 0L
    private var pendingJpeg: ByteArray? = null         // newest encoded frame waiting to be sent
    private var lastJpeg: ByteArray? = null
    private var lastFrameAt = 0L
    private var requested = false
    private var closed = false

    // Settings from the browser, and adaptive quality (only when auto is on).
    private var fpsWindowStart = 0L
    private var fpsCount = 0
    var onQuality: ((Int) -> Unit)? = null
    private var quality = 50
    private var minFrameMs = 100L   // fps cap (10 fps)
    private var auto = false
    private var overdrive = false

    /** Negotiated ATT MTU, shown to the browser so it can size file chunks. */
    fun mtuValue(): Int = mtu

    /** A new capture replaced the old one (resume after a pause): ask it for a frame. Any thread. */
    fun captureRestarted() = handler.post {
        requested = false
        pump()
    }

    /** Browser settings: JPEG quality 10..95, fps cap 1..30, adaptive step-down, overdrive. Any thread. */
    fun configure(q: Int, fps: Int, autoAdjust: Boolean, overdriveOn: Boolean) = handler.post {
        quality = q.coerceIn(10, 95)
        minFrameMs = 1000L / fps.coerceIn(1, 30)
        auto = autoAdjust
        overdrive = overdriveOn
        busyCount = 0; busyUntil = 0L
        fpsWindowStart = 0L; fpsCount = 0
        // Overdrive re-asserts the 2M PHY (the fastest BLE radio mode) on the active link.
        device?.let { dev ->
            try {
                server?.setPreferredPhy(dev, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
            } catch (_: Throwable) {}
        }
        onQuality?.invoke(quality)
        handler.removeCallbacks(pumpLater)
        pump()
    }

    // ---------------- lifecycle ----------------

    fun start() = handler.post {
        wantRunning = true
        closed = false
        registerBtReceiver()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 250)
        startServer()
    }

    /** Open the GATT server and add the service. Safe to call again after a Bluetooth toggle. */
    private fun startServer() {
        if (!wantRunning || closed) return
        try {
            val m = manager
            if (m == null) {
                events.onBleStatus("Bluetooth is not available on this phone")
                gattRetryAt = SystemClock.uptimeMillis() + 5000L
                return
            }
            val a = adapter
            if (a == null) {
                gattRetryAt = SystemClock.uptimeMillis() + 5000L
                return
            }
            var enabled = false
            try { enabled = a.isEnabled } catch (_: Throwable) {}
            if (!enabled) {
                if (!btOffReported) {
                    btOffReported = true
                    events.onBleStatus("Bluetooth is off. Turn it on to use Bluetooth mode")
                }
                gattRetryAt = SystemClock.uptimeMillis() + 5000L
                return
            }
            btOffReported = false
            // Close any stale server first (Bluetooth toggled off/on, or an earlier addService failed).
            try { server?.close() } catch (_: Throwable) {}
            server = null
            try { advertiser?.stopAdvertising(advCallback) } catch (_: Throwable) {}
            advertising = false
            advTrying = false
            setAdapterName(a)
            val s = try { m.openGattServer(ctx, callback) } catch (_: Throwable) { null }
            if (s == null) {
                events.onBleStatus("Could not open the Bluetooth server")
                gattRetryAt = SystemClock.uptimeMillis() + 5000L
                return
            }
            server = s
            val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            frameChar = BluetoothGattCharacteristic(
                FRAME, BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_READ
            ).apply { addDescriptor(cccd()) }
            val ctl = BluetoothGattCharacteristic(
                CTL,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            infoChar = BluetoothGattCharacteristic(
                INFO,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ).apply { addDescriptor(cccd()) }
            val bulk = BluetoothGattCharacteristic(
                BULK,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            svc.addCharacteristic(frameChar)
            svc.addCharacteristic(ctl)
            svc.addCharacteristic(infoChar)
            svc.addCharacteristic(bulk)
            if (!s.addService(svc)) {
                events.onBleStatus("Could not add the Bluetooth service")
                try { s.close() } catch (_: Throwable) {}
                server = null
                gattRetryAt = SystemClock.uptimeMillis() + 5000L
            }
            // Advertising starts in onServiceAdded.
        } catch (t: Throwable) {
            events.onBleStatus("Could not start Bluetooth: ${t.message ?: "error"}")
            gattRetryAt = SystemClock.uptimeMillis() + 5000L
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            handler.post {
                if (!wantRunning || closed) return@post
                when (state) {
                    BluetoothAdapter.STATE_ON -> {
                        btOffReported = false
                        gattRetryAt = 0L; advRetryAt = 0L; advTrying = false
                        events.onBleStatus("Bluetooth is on. Starting Bluetooth mode")
                        startServer()
                    }
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        closeGattForOff()
                        btOffReported = true
                        events.onBleStatus("Bluetooth is off. Turn it on to use Bluetooth mode")
                        gattRetryAt = SystemClock.uptimeMillis() + 5000L
                    }
                }
            }
        }
    }

    private fun registerBtReceiver() {
        if (receiverRegistered.get()) return
        try {
            val f = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(btReceiver, f, Context.RECEIVER_NOT_EXPORTED)
            else ctx.registerReceiver(btReceiver, f)
            receiverRegistered.set(true)
        } catch (_: Throwable) {}
    }

    private fun unregisterBtReceiver() {
        if (!receiverRegistered.compareAndSet(true, false)) return
        try { ctx.unregisterReceiver(btReceiver) } catch (_: Throwable) {}
    }

    /** Bluetooth is going off: tear down the GATT server and tell the app the central is gone. */
    private fun closeGattForOff() {
        val hadDevice = device != null
        try { if (advertising) advertiser?.stopAdvertising(advCallback) } catch (_: Throwable) {}
        advertising = false; advTrying = false
        try { device?.let { server?.cancelConnection(it) } } catch (_: Throwable) {}
        try { server?.close() } catch (_: Throwable) {}
        server = null
        device = null
        frameSubscribed = false; infoSubscribed = false
        resetSend()
        if (hadDevice) events.onBleConnected(false)
    }

    private fun cccd() = BluetoothGattDescriptor(
        CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
    )

    /**
     * Chrome's device picker shows the advertised name, and Android advertises the adapter name,
     * so the phone's Bluetooth name is "MirrorPro-<code>" while sharing. The original name is
     * saved first and put back on stop (or on the next app start if the app was killed).
     */
    private fun setAdapterName(a: BluetoothAdapter) {
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val cur = a.name
            if (cur != null && !cur.startsWith("MirrorPro-") && p.getString("btName", null) == null) {
                p.edit().putString("btName", cur).apply()
            }
            if (cur != name) a.setName(name)
        } catch (_: Throwable) {}
    }

    private fun startAdvertising() {
        if (!wantRunning || closed || device != null) return
        val a = adapter ?: return
        val adv = try { a.bluetoothLeAdvertiser } catch (_: Throwable) { null }
        if (adv == null) {
            advTrying = false
            advRetryAt = SystemClock.uptimeMillis() + 10_000L
            events.onBleStatus("This phone can't advertise over Bluetooth")
            return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // 31-byte legacy packets: flags + 128-bit UUID in the advert, the name in the scan response.
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).setIncludeDeviceName(false).build()
        val scan = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        advTrying = true
        advTryingAt = SystemClock.uptimeMillis()
        try {
            adv.startAdvertising(settings, data, scan, advCallback)
        } catch (t: Throwable) {
            advTrying = false
            advRetryAt = SystemClock.uptimeMillis() + 2000L
            events.onBleStatus("Bluetooth advertising failed: ${t.message}")
        }
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            handler.post {
                advTrying = false
                advertising = true
                advRetries = 0
                advRetryAt = 0L
                if (device == null && wantRunning && !closed) events.onBleStatus("Bluetooth ready. In Chrome press Bluetooth and pick $name")
            }
        }
        override fun onStartFailure(errorCode: Int) {
            handler.post {
                advTrying = false
                val why = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "data too large"
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                    ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "not supported"
                    else -> "error $errorCode"
                }
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                    advertising = true
                    advRetryAt = 0L
                } else {
                    advertising = false
                    advRetries++
                    val delay = minOf(10_000L, 1000L shl minOf(advRetries, 4))
                    advRetryAt = SystemClock.uptimeMillis() + delay
                    events.onBleStatus("Bluetooth advertising failed ($why); retrying")
                }
            }
        }
    }

    fun stop() {
        val done = java.util.concurrent.CountDownLatch(1)
        var posted = false
        try {
            posted = handler.post {
                try {
                    wantRunning = false
                    closed = true
                    unregisterBtReceiver()
                    handler.removeCallbacks(tick)
                    handler.removeCallbacks(pumpLater)
                    try { if (advertising) advertiser?.stopAdvertising(advCallback) } catch (_: Throwable) {}
                    advertising = false; advTrying = false
                    try { device?.let { server?.cancelConnection(it) } } catch (_: Throwable) {}
                    try { server?.close() } catch (_: Throwable) {}
                    server = null
                    device = null
                    resetSend()
                    textXfers.clear()
                    restoreName(ctx)
                } catch (_: Throwable) {
                } finally {
                    done.countDown()
                }
            }
        } catch (_: Throwable) { posted = false }
        if (posted) { try { done.await(2, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {} }
        if (!posted) unregisterBtReceiver()
        try { thread.quitSafely() } catch (_: Throwable) {}
    }

    // ---------------- GATT callbacks ----------------

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            handler.post {
                if (!wantRunning || closed) return@post
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    startAdvertising()
                } else {
                    events.onBleStatus("Could not add the Bluetooth service ($status); retrying")
                    try { server?.close() } catch (_: Throwable) {}
                    server = null
                    gattRetryAt = SystemClock.uptimeMillis() + 3000L
                }
            }
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                if (closed) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    val old = device
                    if (old != null && old != dev) {
                        try { server?.cancelConnection(old) } catch (_: Throwable) {}
                    }
                    device = dev
                    mtu = 23
                    frameSubscribed = false; infoSubscribed = false
                    resetSend()
                    try {
                        server?.setPreferredPhy(dev, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                    } catch (_: Throwable) {}
                    events.onBleConnected(true)
                    events.onBleStatus("Bluetooth connected")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED && dev == device) {
                    device = null
                    frameSubscribed = false; infoSubscribed = false
                    resetSend()
                    events.onBleConnected(false)
                    events.onBleStatus("Bluetooth ready. In Chrome press Bluetooth and pick $name")
                    // Some stacks stop advertising after a connection; make sure we are visible again.
                    try { advertiser?.stopAdvertising(advCallback) } catch (_: Throwable) {}
                    advertising = false
                    startAdvertising()
                }
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, m: Int) {
            handler.post {
                if (dev == device) {
                    mtu = m
                    if (overdrive) {
                        try {
                            server?.setPreferredPhy(dev, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                        } catch (_: Throwable) {}
                    }
                    // Send fresh info with the negotiated MTU so the browser sizes file chunks correctly.
                    events.onBleSubscribed()
                }
            }
        }

        override fun onCharacteristicReadRequest(dev: BluetoothDevice, requestId: Int, offset: Int, c: BluetoothGattCharacteristic) {
            handler.post {
                val s = server ?: return@post
                if (c.uuid == INFO) {
                    val v = infoValue
                    if (offset > v.size) s.sendResponse(dev, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                    else s.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, v.copyOfRange(offset, v.size))
                } else {
                    s.sendResponse(dev, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val v = value ?: ByteArray(0)
            handler.post {
                val s = server ?: return@post
                if (c.uuid != CTL && c.uuid != BULK) {
                    if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_WRITE_NOT_PERMITTED, offset, null)
                    return@post
                }
                if (preparedWrite) {
                    val key = dev.address
                    var buf = prepared[key]
                    if (buf == null) {
                        if (offset != 0) {
                            if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                            return@post
                        }
                        buf = ByteArrayOutputStream()
                        prepared[key] = buf
                    }
                    // Prepared/long writes arrive in offset order. Reject gaps/overflow and cap memory.
                    if (offset != buf.size() || buf.size() + v.size > MAX_PREPARED_BYTES) {
                        prepared.remove(key); preparedAt.remove(key)
                        if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH, offset, null)
                        return@post
                    }
                    buf.write(v)
                    preparedAt[key] = SystemClock.uptimeMillis()
                    if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, v)
                    return@post
                }
                if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                handleIncoming(dev, String(v, Charsets.UTF_8))
            }
        }

        override fun onExecuteWrite(dev: BluetoothDevice, requestId: Int, execute: Boolean) {
            handler.post {
                val buf = prepared.remove(dev.address)
                preparedAt.remove(dev.address)
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (execute && buf != null) {
                    val bytes = buf.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size <= MAX_PREPARED_BYTES) handleIncoming(dev, String(bytes, Charsets.UTF_8))
                }
            }
        }

        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, d: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            handler.post {
                val s = server ?: return@post
                if (d.uuid == CCCD) {
                    val on = value != null && value.isNotEmpty() && (value[0].toInt() and 0x03) != 0
                    when (d.characteristic.uuid) {
                        FRAME -> {
                            frameSubscribed = on
                            if (on) {
                                // Give a newly subscribed browser a picture right away.
                                lastJpeg?.let { if (pendingJpeg == null) pendingJpeg = it }
                                requestFrame()
                                events.onBleSubscribed()
                            }
                        }
                        INFO -> {
                            infoSubscribed = on
                            if (on) events.onBleSubscribed()
                        }
                    }
                }
                if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                pump()
            }
        }

        override fun onDescriptorReadRequest(dev: BluetoothDevice, requestId: Int, offset: Int, d: BluetoothGattDescriptor) {
            handler.post {
                val on = when (d.characteristic.uuid) { FRAME -> frameSubscribed; INFO -> infoSubscribed; else -> false }
                val v = if (on) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, v)
            }
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            handler.post {
                // Ignore late callbacks from an old central; they must not corrupt this session.
                if (dev != device) return@post
                val now = SystemClock.uptimeMillis()
                // M10: a callback for a notification the watchdog already requeued must not
                // pop the next in-flight entry. Ignore it while the stale window is open.
                if (staleCallbacks > 0) {
                    if (now - staleAt < SENT_TIMEOUT_MS * 2) {
                        staleCallbacks--
                        return@post
                    }
                    staleCallbacks = 0
                }
                if (inFlightCount > 0) inFlightCount--
                val item = if (inFlight.isNotEmpty()) inFlight.removeFirst() else null
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    busyCount++
                    val now = SystemClock.uptimeMillis()
                    val backoff = minOf(250L, 20L * busyCount)
                    busyUntil = now + backoff
                    if (item != null) {
                        if (item.isMsg) {
                            // A reply/INFO notification failed: retry the same data at the front.
                            // Never drop a reply because the queue happens to be full.
                            msgQueue.addFirst(Msg(item.data, item.info, item.droppable))
                        } else {
                            // Busy/congested stack: put the SAME frame chunk back (keep chunks).
                            var q = chunks
                            if (q == null) { q = ArrayDeque(); chunks = q }
                            q.addFirst(item.data)
                        }
                    }
                    handler.removeCallbacks(pumpLater)
                    handler.postDelayed(pumpLater, backoff)
                } else {
                    busyCount = 0
                    busyUntil = 0L
                }
                pump()
            }
        }
    }

    // ---------------- incoming control messages / chunked text ----------------

    /**
     * A complete JSON control message arrived on CTL or BULK (single write or prepared write).
     * Chunked text envelopes (text_part ... text_end) are reassembled here into one normal
     * message: {"t":typ, "s":joined} (plus "id" for send). Everything else passes through.
     * Runs on [handler].
     */
    private fun handleIncoming(dev: BluetoothDevice, text: String) {
        if (text.isEmpty()) return
        // Fast path: ordinary control messages skip the JSON parse (hover can arrive often).
        if (!text.contains("text_part") && !text.contains("text_end")) { events.onBleControl(text); return }
        val obj = try { JSONObject(text) } catch (_: Throwable) { events.onBleControl(text); return }
        when (obj.optString("t")) {
            "text_part" -> onTextPart(dev, obj)
            "text_end" -> onTextEnd(dev, obj)
            else -> events.onBleControl(text)
        }
    }

    private fun onTextPart(dev: BluetoothDevice, o: JSONObject) {
        val g = o.optString("g")
        val typ = o.optString("typ")
        val id = o.optString("id")
        val i = o.optInt("i", -1)
        val n = o.optInt("n", 0)
        val s = o.optString("s")
        if (g.isEmpty() || g.length > 64) return
        if (typ != "text" && typ != "clip" && typ != "send") return
        if (i < 0 || n < 1 || n > MAX_TEXT_PARTS || i >= n) return
        val key = dev.address + "|" + g
        var x = textXfers[key]
        if (x == null) {
            if (textXfers.size >= MAX_TEXT_XFERS) return
            x = TextXfer(typ, id, n)
            textXfers[key] = x
        } else if (x.typ != typ || x.id != id || x.n != n) {
            return
        }
        if (x.parts[i] != null) return
        if (x.chars + s.length > MAX_TEXT_CHARS) {
            textXfers.remove(key)
            return
        }
        x.parts[i] = s
        x.got++
        x.chars += s.length
    }

    private fun onTextEnd(dev: BluetoothDevice, o: JSONObject) {
        val g = o.optString("g")
        if (g.isEmpty() || g.length > 64) return
        val x = textXfers.remove(dev.address + "|" + g) ?: return
        if (x.got != x.n) return
        val sb = StringBuilder(x.chars)
        for (i in 0 until x.n) {
            val p = x.parts[i] ?: return
            sb.append(p)
        }
        val out = JSONObject().put("t", x.typ).put("s", sb.toString())
        if (x.id.isNotEmpty()) out.put("id", x.id)
        events.onBleControl(out.toString())
    }

    // ---------------- sending ----------------

    /**
     * Phone -> browser JSON (info, pong, error, send replies, tp events). Any thread.
     * [droppable] marks small cursor-like events that may be dropped when the link is behind.
     * Replies and info are kept (not dropped) when the queue is full; a droppable message is
     * evicted first if needed.
     */
    private fun minimalInfoBytes(): ByteArray =
        JSONObject().put("t", "info").put("m", mtu).toString().toByteArray(Charsets.UTF_8)

    /** Evict droppable entries first, then replaceable info entries, to make room for [need]. */
    private fun makeRoom(need: Int) {
        while (msgQueue.size + need > MAX_MSG_QUEUE) {
            var removed = false
            val it = msgQueue.iterator()
            while (it.hasNext()) {
                if (it.next().droppable) { it.remove(); removed = true; break }
            }
            if (!removed) {
                val it2 = msgQueue.iterator()
                while (it2.hasNext()) {
                    if (it2.next().info) { it2.remove(); removed = true; break }
                }
            }
            if (!removed) break
        }
    }

    private fun enqueueReplyParts(json: String, max: Int): Boolean {
        if (json.length > MAX_REPLY_CHARS || max < 64) return false
        val g = ++replyGen
        val parts = buildReplyParts(json, g, max) ?: return false
        if (parts.size > MAX_REPLY_PARTS) return false
        makeRoom(parts.size + 1)
        if (msgQueue.size + parts.size + 1 > HARD_MSG_QUEUE) {
            Log.w("MirrorProBle", "Reply queue full; dropping chunked reply")
            return false
        }
        for (p in parts) msgQueue.addLast(Msg(p, false, false))
        val end = JSONObject().put("t", "reply_end").put("g", g).toString().toByteArray(Charsets.UTF_8)
        msgQueue.addLast(Msg(end, false, false))
        return true
    }

    fun sendJson(json: String, isInfo: Boolean, droppable: Boolean = false) {
        val b = json.toByteArray(Charsets.UTF_8)
        handler.post {
            val max = payloadMax()
            if (isInfo) {
                // M9: INFO read/notify must fit the negotiated ATT payload. With a small MTU
                // store a tiny {"t":"info","m":<mtu>} so the browser can read it and refuse
                // Bluetooth mode with a clear message; with a usable MTU chunk the full info.
                infoValue = if (b.size <= max) b else minimalInfoBytes()
            }
            if (!infoSubscribed || device == null) return@post
            if (b.size <= max) {
                if (isInfo) msgQueue.removeAll { it.info } // only the newest info matters
                if (!isInfo && droppable && msgQueue.size >= 16) return@post
                if (!isInfo && !droppable) {
                    makeRoom(1)
                    if (msgQueue.size >= HARD_MSG_QUEUE) {
                        Log.w("MirrorProBle", "Reply queue full; dropping reply")
                        return@post
                    }
                }
                msgQueue.addLast(Msg(b, isInfo, droppable))
                pump()
                return@post
            }
            // Too big for one notification.
            if (isInfo) {
                if (mtu < MIN_BLE_MTU) {
                    // Too small for Bluetooth features: send only the tiny MTU marker.
                    val mini = minimalInfoBytes()
                    if (mini.size <= max) {
                        msgQueue.removeAll { it.info }
                        msgQueue.addLast(Msg(mini, true, false))
                        pump()
                    }
                    return@post
                }
                // Usable MTU but full info is larger than one packet (for example MTU 96):
                // split it into reply_part envelopes; the page reassembles it as normal info.
                if (enqueueReplyParts(json, max)) pump()
                return@post
            }
            // Replies (clipboard text, file_done with a long name, ...) are split into
            // reply_part envelopes. Never silently drop them while below the hard cap.
            if (enqueueReplyParts(json, max)) pump()
        }
    }

    /**
     * Split a long JSON reply into reply_part envelopes that each fit one notification
     * (UTF-8 bytes <= maxBytes). Surrogate pairs are never split. Returns null if it cannot fit
     * (for example an extremely small MTU).
     */
    private fun buildReplyParts(json: String, g: Int, maxBytes: Int): List<ByteArray>? {
        if (json.isEmpty() || json.length > MAX_REPLY_CHARS) return null
        val parts = ArrayList<String>()
        var i = 0
        val len = json.length
        while (i < len) {
            if (parts.size >= MAX_REPLY_PARTS) return null
            // Binary search the largest end > i that fits; measure with worst-case index digits.
            var lo = i + 1
            var hi = len
            var best = -1
            while (lo <= hi) {
                var mid = (lo + hi) ushr 1
                if (mid < len && Character.isHighSurrogate(json[mid - 1]) && Character.isLowSurrogate(json[mid])) mid--
                if (mid <= i) { lo = mid + 1; continue }
                val probe = JSONObject()
                    .put("t", "reply_part").put("g", g)
                    .put("i", MAX_REPLY_PARTS - 1).put("n", MAX_REPLY_PARTS)
                    .put("s", json.substring(i, mid))
                    .toString().toByteArray(Charsets.UTF_8)
                if (probe.size <= maxBytes) { best = mid; lo = mid + 1 } else hi = mid - 1
            }
            if (best <= i) return null
            parts.add(json.substring(i, best))
            i = best
        }
        val n = parts.size
        val out = ArrayList<ByteArray>(n)
        for (idx in 0 until n) {
            val env = JSONObject()
                .put("t", "reply_part").put("g", g).put("i", idx).put("n", n).put("s", parts[idx])
                .toString().toByteArray(Charsets.UTF_8)
            if (env.size > maxBytes) return null
            out.add(env)
        }
        return out
    }

    /** A newly encoded JPEG. Any thread. Replaces any older frame that has not started sending. */
    fun offerFrame(jpeg: ByteArray) {
        handler.post {
            requested = false
            pendingJpeg = jpeg
            pump()
        }
    }

    private fun payloadMax() = minOf(mtu - 3, MAX_ATTR)

    private fun resetSend() {
        msgQueue.clear(); inFlight.clear(); chunks = null; inFlightCount = 0
        busyCount = 0; busyUntil = 0L; inFlightAt = 0L
        staleCallbacks = 0; staleAt = 0L
        pendingJpeg = null; lastJpeg = null; lastFrameAt = 0L; requested = false
        prepared.clear(); preparedAt.clear()
        textXfers.clear()
    }

    private fun requestFrame() {
        if (requested || closed) return
        requested = true
        events.wantFrame()
    }

    private fun pump() {
        if (closed) return
        val dev = device ?: return
        val s = server ?: return
        val now = SystemClock.uptimeMillis()
        if (busyUntil > now) {
            handler.removeCallbacks(pumpLater)
            handler.postDelayed(pumpLater, maxOf(1L, busyUntil - now))
            return
        }
        // After repeated busy callbacks fall back to one notification in flight.
        val maxOut = if (overdrive && busyCount < 3) OD_WINDOW else 1
        while (inFlightCount < maxOut) {
            val msg = msgQueue.pollFirst()
            if (msg != null) {
                if (!notify(s, dev, infoChar, msg.b, true, msg.info, msg.droppable)) {
                    msgQueue.addFirst(msg) // keep it: replies and info must not be lost
                    break
                }
                continue
            }

            var q = chunks
            if (q == null || q.isEmpty()) {
                if (q != null) { chunks = null; frameDone() }
                if (!frameSubscribed) break
                val jpeg = pendingJpeg
                if (jpeg == null) { requestFrame(); break }
                val wait = minFrameMs - (now - frameStartedAt)
                if (wait > 0) { handler.removeCallbacks(pumpLater); handler.postDelayed(pumpLater, wait); break }
                pendingJpeg = null
                q = chunk(jpeg) ?: break
                chunks = q
                frameStartedAt = now
                lastJpeg = jpeg
                // Start encoding the next frame while this one goes out.
                requestFrame()
            }
            // Peek first: the chunk is removed only after the stack accepts it, so a failed
            // (busy) notify retries the SAME chunk instead of dropping the frame.
            val next = q.peekFirst() ?: break
            if (!notify(s, dev, frameChar, next, false, false, false)) break
            q.removeFirst()
        }
    }

    private val pumpLater = Runnable { pump() }

    private fun chunk(jpeg: ByteArray): ArrayDeque<ByteArray>? {
        val per = payloadMax() - HEADER
        if (per < 8) return null
        val count = (jpeg.size + per - 1) / per
        if (count > 0xFFFF) return null
        frameId = (frameId + 1) and 0xFFFF
        val q = ArrayDeque<ByteArray>(count)
        for (i in 0 until count) {
            val from = i * per
            val len = minOf(per, jpeg.size - from)
            val b = ByteArray(HEADER + len)
            b[0] = (frameId and 0xFF).toByte(); b[1] = (frameId shr 8).toByte()
            b[2] = (i and 0xFF).toByte(); b[3] = (i shr 8).toByte()
            b[4] = (count and 0xFF).toByte(); b[5] = (count shr 8).toByte()
            System.arraycopy(jpeg, from, b, HEADER, len)
            q.add(b)
        }
        return q
    }

    private fun frameDone() {
        val now = SystemClock.uptimeMillis()
        lastFrameAt = now
        if (fpsWindowStart == 0L) fpsWindowStart = now
        fpsCount++
        val span = now - fpsWindowStart
        if (span >= 3000 && auto) {
            val fps = fpsCount * 1000.0 / span
            // Overdrive lets auto quality climb higher and reacts a little sooner.
            val low = if (overdrive) 4.0 else 3.0
            val high = if (overdrive) 7.0 else 6.5
            val cap = if (overdrive) 70 else 50
            val q = when {
                fps < low && quality > 25 -> quality - 5
                fps > high && quality < cap -> quality + 5
                else -> quality
            }
            if (q != quality) { quality = q; onQuality?.invoke(q) }
            fpsWindowStart = now; fpsCount = 0
        } else if (span >= 3000) {
            fpsWindowStart = now; fpsCount = 0
        }
    }

    @Suppress("DEPRECATION")
    private fun notify(
        s: BluetoothGattServer, dev: BluetoothDevice, c: BluetoothGattCharacteristic,
        value: ByteArray, isMsg: Boolean, info: Boolean, droppable: Boolean,
    ): Boolean {
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                s.notifyCharacteristicChanged(dev, c, false, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                c.value = value
                s.notifyCharacteristicChanged(dev, c, false)
            }
        } catch (_: Throwable) { false }
        if (ok) {
            val now = SystemClock.uptimeMillis()
            inFlightCount++
            inFlight.addLast(InFlight(isMsg, value, info, droppable, now))
            inFlightAt = now
        } else {
            // Busy stack (or link dropped): keep the frame chunks and retry the same data.
            busyCount++
            val backoff = minOf(250L, 20L * busyCount)
            busyUntil = SystemClock.uptimeMillis() + backoff
            handler.removeCallbacks(pumpLater)
            handler.postDelayed(pumpLater, backoff)
        }
        return ok
    }

    /** Watchdog: recovers from a lost onNotificationSent, retries GATT/advertising, refreshes a still screen. */
    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (closed) return
            val now = SystemClock.uptimeMillis()
            // Expire abandoned prepared/long-write buffers.
            if (preparedAt.isNotEmpty()) {
                val it = preparedAt.entries.iterator()
                while (it.hasNext()) {
                    val e = it.next()
                    if (now - e.value > PREPARED_TTL_MS) {
                        prepared.remove(e.key)
                        it.remove()
                    }
                }
            }
            if (inFlight.isNotEmpty() && inFlight.any { now - it.at > SENT_TIMEOUT_MS }) {
                // M10: requeue timed-out notifications instead of dropping replies/frame chunks,
                // and remember how many late callbacks belong to them.
                val timedOut = ArrayList<InFlight>()
                val keep = ArrayDeque<InFlight>()
                for (e in inFlight) {
                    if (now - e.at > SENT_TIMEOUT_MS) timedOut.add(e) else keep.add(e)
                }
                if (timedOut.isNotEmpty()) {
                    for (e in timedOut.asReversed()) {
                        if (e.isMsg) {
                            msgQueue.addFirst(Msg(e.data, e.info, e.droppable))
                        } else {
                            var q = chunks
                            if (q == null) { q = ArrayDeque(); chunks = q }
                            q.addFirst(e.data)
                        }
                    }
                    inFlight.clear()
                    for (e in keep) inFlight.addLast(e)
                    inFlightCount = inFlight.size
                    inFlightAt = keep.maxOfOrNull { it.at } ?: 0L
                    staleCallbacks += timedOut.size
                    staleAt = now
                    busyCount = 0
                    busyUntil = 0L
                    handler.removeCallbacks(pumpLater)
                    pump()
                }
            }
            if (wantRunning) {
                if (server == null && now >= gattRetryAt) {
                    startServer()
                } else if (server != null && device == null && !advertising && !advTrying && now >= advRetryAt) {
                    startAdvertising()
                } else if (advTrying && now - advTryingAt > 5000L) {
                    // No advertising callback arrived: retry so the phone never stays invisible.
                    advTrying = false
                    advRetryAt = now + 1000L
                }
            }
            val refresh = if (overdrive) 1200L else REFRESH_MS
            if (device != null && frameSubscribed && inFlightCount == 0 && (chunks == null) && pendingJpeg == null &&
                now - lastFrameAt > refresh
            ) {
                lastJpeg?.let { pendingJpeg = it }
                requested = false // the capture side may be waiting for a screen change; that is fine
            }
            pump()
            handler.postDelayed(this, 250)
        }
    }
}

/** Put back the phone's own Bluetooth name if Mirror Pro changed it. */
@SuppressLint("MissingPermission")
fun restoreName(ctx: Context) {
    try {
        val p = ctx.getSharedPreferences("mirrorpro", Context.MODE_PRIVATE)
        val orig = p.getString("btName", null) ?: return
        val a = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val cur = try { a.name } catch (_: Throwable) { null }
        if (cur != orig) {
            // Keep btName unless the adapter is on and actually accepts the restore; otherwise
            // the next start would think MirrorPro-<code> is the user's real name.
            var enabled = false
            try { enabled = a.isEnabled } catch (_: Throwable) {}
            if (!enabled) return
            val ok = try { a.setName(orig) } catch (_: Throwable) { false }
            if (!ok) return // unnamed restore failed: keep btName so the next start can try again
        }
        p.edit().remove("btName").apply()
    } catch (_: Throwable) {}
}
