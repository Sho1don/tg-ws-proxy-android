package io.sholdon.tgwsproxy.data

import android.content.Context
import io.sholdon.tgwsproxy.core.ProxyConfig
import io.sholdon.tgwsproxy.core.ProxyLogger
import io.sholdon.tgwsproxy.core.proxyConfig
import org.json.JSONObject
import java.io.File

object SettingsStore {
    private const val FILE_NAME = "config.json"

    @Synchronized
    fun configFile(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun load(context: Context): ProxyConfig {
        val f = configFile(context)
        var cfg: ProxyConfig
        var persist = false
        if (f.exists()) {
            cfg = try {
                ProxyConfig.fromJson(JSONObject(f.readText()))
            } catch (_: Exception) {
                ProxyConfig.default().also { persist = true }
            }
        } else {
            cfg = ProxyConfig.default()
            persist = true
        }
        if (persist) {
            try {
                f.writeText(cfg.toJson().toString(2))
            } catch (_: Exception) {
            }
        }
        applyLive(cfg)
        return cfg
    }

    @Synchronized
    fun save(context: Context, cfg: ProxyConfig) {
        val f = configFile(context)
        val tmp = File(f.parentFile, "$FILE_NAME.tmp")
        try {
            tmp.writeText(cfg.toJson().toString(2))
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Exception) {
            try {
                f.writeText(cfg.toJson().toString(2))
            } catch (_: Exception) {
            }
        }
        applyLive(cfg)
    }

    private fun applyLive(cfg: ProxyConfig) {
        proxyConfig = cfg
        ProxyLogger.setVerbose(cfg.verbose)
        ProxyLogger.setMaxBytes((cfg.logMaxMb * 1024 * 1024).toLong().coerceAtLeast(64 * 1024))
    }
}
