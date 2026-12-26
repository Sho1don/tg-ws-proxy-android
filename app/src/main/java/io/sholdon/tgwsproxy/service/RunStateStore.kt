package io.sholdon.tgwsproxy.service

import android.content.Context
import android.content.SharedPreferences

object RunStateStore {
    private const val PREFS = "tgws_runtime"
    private const val KEY_RUNNING = "running"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun setRunning(context: Context, running: Boolean) {
        prefs(context).edit().putBoolean(KEY_RUNNING, running).apply()
    }

    fun isServiceRunning(context: Context): Boolean = prefs(context).getBoolean(KEY_RUNNING, false)
}
