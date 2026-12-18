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
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.os.SystemClock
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
    }

    private val thread = HandlerThread("MirrorProBle").apply { start() }
    val handler = Handler(thread.looper)

    private val manager = ctx.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? = manager?.adapter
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

    private data class Msg(val b: ByteArray, val info: Boolean, val droppable: Boolean)

    // Sending.
    private val msgQueue = ArrayDeque<Msg>()          // INFO notifications, sent before frame chunks
    private val inFlightIsMsg = ArrayDeque<Boolean>()  // per in-flight notification: true = INFO/JSON
    private var chunks: ArrayDeque<ByteArray>? = null  // remaining chunks of the frame in flight
    private var inFlightCount = 0
    private var inFlightAt = 0L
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
        val a = adapter
        if (a == null || !a.isEnabled) { events.onBleStatus("Bluetooth is off. Turn it on and press Start again"); return@post }
        setAdapterName(a)
        val s = manager.openGattServer(ctx, callback)
        if (s == null) { events.onBleStatus("Could not open the Bluetooth server"); return@post }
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
        if (!s.addService(svc)) events.onBleStatus("Could not add the Bluetooth service")
        // Advertising starts in onServiceAdded.
        handler.postDelayed(tick, 250)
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
        val a = adapter ?: return
        val adv = a.bluetoothLeAdvertiser
        if (adv == null) { events.onBleStatus("This phone can't advertise over Bluetooth"); return }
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
        try {
            adv.startAdvertising(settings, data, scan, advCallback)
        } catch (t: Throwable) {
            events.onBleStatus("Bluetooth advertising failed: ${t.message}")
        }
    }

    private val advCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            handler.post {
                advertising = true
                if (device == null) events.onBleStatus("Bluetooth ready. In Chrome press Bluetooth and pick $name")
            }
        }
        override fun onStartFailure(errorCode: Int) {
            handler.post {
                val why = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "data too large"
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "too many advertisers"
                    ADVERTISE_FAILED_ALREADY_STARTED -> "already started"
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "not supported"
                    else -> "error $errorCode"
                }
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) advertising = true
                else events.onBleStatus("Bluetooth advertising failed ($why)")
            }
        }
    }

    fun stop() {
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            closed = true
            handler.removeCallbacks(tick)
            try { if (advertising) advertiser?.stopAdvertising(advCallback) } catch (_: Throwable) {}
            advertising = false
            try { device?.let { server?.cancelConnection(it) } } catch (_: Throwable) {}
            try { server?.close() } catch (_: Throwable) {}
            server = null
            device = null
            restoreName(ctx)
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        thread.quitSafely()
    }

    // ---------------- GATT callbacks ----------------

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService?) {
            handler.post {
                if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
                else events.onBleStatus("Could not add the Bluetooth service ($status)")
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
                    prepared.getOrPut(dev.address) { ByteArrayOutputStream() }.write(v)
                    if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, v)
                    return@post
                }
                if (responseNeeded) s.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, null)
                events.onBleControl(String(v, Charsets.UTF_8))
            }
        }

        override fun onExecuteWrite(dev: BluetoothDevice, requestId: Int, execute: Boolean) {
            handler.post {
                val buf = prepared.remove(dev.address)
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                if (execute && buf != null) events.onBleControl(String(buf.toByteArray(), Charsets.UTF_8))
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
                if (inFlightCount > 0) inFlightCount--
                val wasMsg = if (inFlightIsMsg.isNotEmpty()) inFlightIsMsg.removeFirst() else false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    // Drop the rest of this frame; the browser discards incomplete frames.
                    chunks = null
                    // A lost INFO/reply notification is not silently forgotten: ask for fresh info.
                    if (wasMsg && infoSubscribed && !closed) events.onBleSubscribed()
                }
                pump()
            }
        }
    }

    // ---------------- sending ----------------

    /**
     * Phone -> browser JSON (info, pong, error, send replies, tp events). Any thread.
     * [droppable] marks small cursor-like events that may be dropped when the link is behind.
     * Replies and info are kept (not dropped) when the queue is full; a droppable message is
     * evicted first if needed.
     */
    fun sendJson(json: String, isInfo: Boolean, droppable: Boolean = false) {
        val b = json.toByteArray(Charsets.UTF_8)
        handler.post {
            if (isInfo) infoValue = b
            if (!infoSubscribed || device == null) return@post
            if (b.size > payloadMax()) return@post // too big for one notification; the browser can read INFO instead
            if (isInfo) msgQueue.removeAll { it.info } // only the newest info matters
            if (!isInfo && droppable && msgQueue.size >= 16) return@post
            if (!droppable && msgQueue.size >= 64) {
                var removed = false
                val it = msgQueue.iterator()
                while (it.hasNext()) {
                    if (it.next().droppable) { it.remove(); removed = true; break }
                }
                if (!removed) return@post
            }
            msgQueue.add(Msg(b, isInfo, droppable))
            pump()
        }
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
        msgQueue.clear(); inFlightIsMsg.clear(); chunks = null; inFlightCount = 0
        pendingJpeg = null; lastJpeg = null; lastFrameAt = 0L; requested = false
        prepared.clear()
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
        val maxOut = if (overdrive) OD_WINDOW else 1
        while (inFlightCount < maxOut) {
            val msg = msgQueue.pollFirst()
            if (msg != null) {
                if (!notify(s, dev, infoChar, msg.b, true)) {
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
                val now = SystemClock.uptimeMillis()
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
            val next = q.pollFirst() ?: break
            if (!notify(s, dev, frameChar, next, false)) break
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
    private fun notify(s: BluetoothGattServer, dev: BluetoothDevice, c: BluetoothGattCharacteristic, value: ByteArray, isMsg: Boolean): Boolean {
        val ok = try {
            if (Build.VERSION.SDK_INT >= 33) {
                s.notifyCharacteristicChanged(dev, c, false, value) == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                c.value = value
                s.notifyCharacteristicChanged(dev, c, false)
            }
        } catch (_: Throwable) { false }
        if (ok) {
            inFlightCount++
            inFlightIsMsg.addLast(isMsg)
            inFlightAt = SystemClock.uptimeMillis()
        } else {
            // The stack is busy (or the link dropped). Retry this frame later from the newest image.
            if (c === frameChar) chunks = null
            handler.removeCallbacks(pumpLater)
            handler.postDelayed(pumpLater, 20)
        }
        return ok
    }

    /** Watchdog: recovers from a lost onNotificationSent and refreshes a still screen. */
    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (closed) return
            val now = SystemClock.uptimeMillis()
            if (inFlightCount > 0 && now - inFlightAt > SENT_TIMEOUT_MS) { inFlightCount = 0; inFlightIsMsg.clear(); chunks = null }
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
        if (a.name != orig) a.setName(orig)
        p.edit().remove("btName").apply()
    } catch (_: Throwable) {}
}
