package io.sholdon.tgwsproxy.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.sholdon.tgwsproxy.core.ProxyLogger
import io.sholdon.tgwsproxy.data.SettingsStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != "android.intent.action.QUICKBOOT_POWERON") return
        val cfg = SettingsStore.load(context)
        if (!cfg.autostart) return
        try {
            ProxyLogger.init(context.applicationContext)
            ProxyService.start(context.applicationContext)
        } catch (e: Exception) {
            ProxyLogger.warn("tg-mtproto-proxy", "Autostart after boot failed: $e")
        }
    }
}
