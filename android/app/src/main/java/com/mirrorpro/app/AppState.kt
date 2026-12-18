package com.mirrorpro.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.security.SecureRandom

/** Small shared state between the service and the screen. Listeners run on the main thread. */
object AppState {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    @Volatile var running = false
        private set
    @Volatile var status = "Stopped"
        private set

    fun set(running: Boolean, status: String) {
        this.running = running
        this.status = status
        main.post { listeners.toList().forEach { it() } }
    }

    fun setStatus(status: String) = set(running, status)

    /** Capture paused (phone locked or sharing stopped) while the link stays up. */
    @Volatile var paused = false
        private set

    fun setPaused(p: Boolean) {
        paused = p
        main.post { listeners.toList().forEach { it() } }
    }

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    // Pairing code: 6 chars, uppercase letters and digits (no 0/O/1/I to avoid misreading).
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val PREFS = "mirrorpro"

    fun code(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return p.getString("code", null) ?: newCode(ctx)
    }

    fun newCode(ctx: Context): String {
        val r = SecureRandom()
        val c = (1..6).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("")
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("code", c).apply()
        return c
    }

    fun peerId(code: String) = "mirrorpro-" + code.lowercase()
}
