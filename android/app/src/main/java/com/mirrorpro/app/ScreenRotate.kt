package com.mirrorpro.app

import android.content.Context
import android.provider.Settings

/**
 * "Rotate" buttons: turns the phone's screen by 90 degrees using USER_ROTATION. Auto-rotate
 * has to be off for that to stick, so the original value is saved once and put back on Stop
 * (or on the next app start if the app was killed mid-session). Needs WRITE_SETTINGS, which
 * the app already asks for (dim screen, show taps).
 */
object ScreenRotate {
    private const val PREFS = "mirrorpro"

    /** d: +1 clockwise, -1 counter-clockwise, 0 portrait. */
    fun rotate(ctx: Context, d: Int): Boolean {
        if (!Settings.System.canWrite(ctx)) return false
        return try {
            val cr = ctx.contentResolver
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("rotSaved", false)) {
                p.edit()
                    .putInt("rotAuto", Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1))
                    .putBoolean("rotSaved", true)
                    .commit()
            }
            val cur = Settings.System.getInt(cr, Settings.System.USER_ROTATION, 0)
            val next = if (d == 0) 0 else ((cur + d) % 4 + 4) % 4
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(cr, Settings.System.USER_ROTATION, next)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun restore(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("rotSaved", false)) return
            if (Settings.System.canWrite(ctx)) {
                Settings.System.putInt(
                    ctx.contentResolver,
                    Settings.System.ACCELEROMETER_ROTATION,
                    p.getInt("rotAuto", 1)
                )
            }
            p.edit().remove("rotSaved").apply()
        } catch (_: Throwable) {
        }
    }
}
