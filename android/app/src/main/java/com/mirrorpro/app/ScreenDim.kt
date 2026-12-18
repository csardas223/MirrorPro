package com.mirrorpro.app

import android.content.Context
import android.provider.Settings

/**
 * "Dim screen while mirroring": minimum brightness and the longest screen timeout during a
 * session, using WRITE_SETTINGS. The user's values are saved first and put back on Stop, or on
 * the next app start if the app was killed mid-session.
 */
object ScreenDim {
    private const val PREFS = "mirrorpro"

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
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 1)
            Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, Int.MAX_VALUE)
        } catch (_: Throwable) {}
    }

    fun restore(ctx: Context) {
        try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean("dimSaved", false)) return
            if (canWrite(ctx)) {
                val cr = ctx.contentResolver
                Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, p.getInt("dimTimeout", 30_000))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, p.getInt("dimBright", 128))
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, p.getInt("dimMode", Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL))
            }
            p.edit().remove("dimSaved").apply()
        } catch (_: Throwable) {}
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
                try { Settings.System.putInt(ctx.contentResolver, KEY, p.getInt("tapsOrig", 0)) } catch (_: Throwable) {}
            }
            p.edit().remove("tapsSaved").apply()
        } catch (_: Throwable) {}
    }
}
