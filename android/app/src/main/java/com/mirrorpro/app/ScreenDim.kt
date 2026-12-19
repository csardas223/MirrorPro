package com.mirrorpro.app

import android.content.Context
import android.provider.Settings

/**
 * "Dim screen while mirroring": low but still readable brightness and the longest screen
 * timeout during a session, using WRITE_SETTINGS. The user's values are saved first and put
 * back on pause (phone locked / capture stopped) and on Stop. On resume the dim values are
 * applied again without overwriting the saved originals. If the user's values cannot be
 * written back (WRITE_SETTINGS revoked), the saved marker is kept so a later start can retry.
 */
object ScreenDim {
    private const val PREFS = "mirrorpro"

    // About 18% of the usual 0..255 brightness scale: dim, but the screen stays readable.
    private const val DIM_BRIGHTNESS = 46

    fun canWrite(ctx: Context) = Settings.System.canWrite(ctx)

    fun apply(ctx: Context) {
        if (!canWrite(ctx)) return
        try {
            val cr = ctx.contentResolver
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("dimSaved", false)) {
                p.edit()
                    .putInt("dimBright", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128))
                    .putInt("dimMode", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
                    .putInt("dimTimeout", Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, 30_000))
                    .putBoolean("dimSaved", true)
                    .commit()
            }
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, DIM_BRIGHTNESS)
            Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, Int.MAX_VALUE)
        } catch (_: Throwable) {}
    }

    /** Put the user's values back while the session is paused; keep the saved originals. */
    fun pause(ctx: Context) {
        restoreValues(ctx, dropSaved = false)
    }

    /** Final restore on Stop: put values back and only then forget the saved originals. */
    fun restore(ctx: Context) {
        restoreValues(ctx, dropSaved = true)
    }

    private fun restoreValues(ctx: Context, dropSaved: Boolean): Boolean {
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("dimSaved", false)) return false
            if (!canWrite(ctx)) return false
            val cr = ctx.contentResolver
            try {
                Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, p.getInt("dimTimeout", 30_000))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, p.getInt("dimBright", 128))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, p.getInt("dimMode", Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
            } catch (_: Throwable) {
                return false // keep dimSaved so the restore can be retried
            }
            if (dropSaved) p.edit().remove("dimSaved").commit()
            return true
        } catch (_: Throwable) {
            return false
        }
    }
}

/**
 * Android "Show taps" (Settings.System show_touches) during a session, so touches made on the
 * phone itself show up in the captured picture. show_touches is not a public setting: on most
 * builds an app with WRITE_SETTINGS is refused, in which case this does nothing (returns false).
 */
object ShowTaps {
    private const val PREFS = "mirrorpro"
    private const val KEY = "show_touches"

    fun apply(ctx: Context): Boolean {
        if (!Settings.System.canWrite(ctx)) return false
        return try {
            val cr = ctx.contentResolver
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("tapsSaved", false)) {
                p.edit().putInt("tapsOrig", Settings.System.getInt(cr, KEY, 0)).putBoolean("tapsSaved", true).commit()
            }
            Settings.System.putInt(cr, KEY, 1)
            Settings.System.getInt(cr, KEY, 0) == 1
        } catch (_: Throwable) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("tapsSaved").apply()
            false
        }
    }

    fun restore(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("tapsSaved", false)) return
            if (Settings.System.canWrite(ctx)) {
                try { Settings.System.putInt(ctx.contentResolver, KEY, p.getInt("tapsOrig", 0)) } catch (_: Throwable) { return }
            } else {
                return
            }
            p.edit().remove("tapsSaved").apply()
        } catch (_: Throwable) {}
    }
}
