package io.sholdon.tgwsproxy.service

import android.app.ActivityManager
import android.content.Context
import io.sholdon.tgwsproxy.core.ProxyConfig
import io.sholdon.tgwsproxy.core.ProxyLogger
import io.sholdon.tgwsproxy.core.StatsSnapshot
import io.sholdon.tgwsproxy.data.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RunState { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

data class ProxyRuntimeState(
    val runState: RunState = RunState.STOPPED,
    val config: ProxyConfig = ProxyConfig.default(),
    val stats: StatsSnapshot = StatsSnapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
    val downSpeed: Long = 0,
    val upSpeed: Long = 0,
    val error: String? = null,
) {
    val isRunning: Boolean get() = runState == RunState.RUNNING || runState == RunState.STARTING

}

object ProxyController {
    private val _state = MutableStateFlow(ProxyRuntimeState(config = ProxyConfig.default()))
    val state: StateFlow<ProxyRuntimeState> = _state.asStateFlow()

    @Volatile
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext
        ProxyLogger.init(app)
        val cfg = SettingsStore.load(app)
        if (!initialized) {
            initialized = true
            _state.value = _state.value.copy(config = cfg)
            if (RunStateStore.isServiceRunning(app) && isServiceAlive(app)) {

                _state.value = _state.value.copy(runState = RunState.RUNNING)
            } else if (RunStateStore.isServiceRunning(app)) {

                RunStateStore.setRunning(app, false)
            }
        }
    }

    private fun isServiceAlive(context: Context): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            @Suppress("DEPRECATION")
            am.getRunningServices(Int.MAX_VALUE).any { it.service.className == ProxyService::class.java.name }
        } catch (_: Exception) {
            false
        }
    }


    fun start(context: Context) {
        val app = context.applicationContext
        _state.value = _state.value.copy(runState = RunState.STARTING, error = null)
        ProxyService.start(app)
    }

    fun stop(context: Context) {
        val app = context.applicationContext
        _state.value = _state.value.copy(runState = RunState.STOPPING)
        ProxyService.stop(app)
    }


    fun restart(context: Context) {
        ProxyService.restart(context.applicationContext)
    }

    fun saveConfig(context: Context, newConfig: ProxyConfig) {
        val app = context.applicationContext
        val cur = _state.value
        val running = cur.runState == RunState.RUNNING || cur.runState == RunState.STARTING
        val coreChanged = coreDiffers(cur.config, newConfig)
        SettingsStore.save(app, newConfig)
        _state.value = cur.copy(config = newConfig)
        if (running && coreChanged) {
            _state.value = _state.value.copy(runState = RunState.STARTING, error = null)
            try {
                ProxyService.restart(app)
            } catch (_: Exception) {
            }
        }
    }

    private fun coreDiffers(a: ProxyConfig, b: ProxyConfig): Boolean {
        return a.host != b.host || a.port != b.port || a.secret != b.secret ||
            a.dcIps != b.dcIps || a.bufferSize != b.bufferSize || a.poolSize != b.poolSize ||
            a.fallbackCfproxy != b.fallbackCfproxy || a.cfproxyUserDomains != b.cfproxyUserDomains ||
            a.cfproxyWorkerDomains != b.cfproxyWorkerDomains || a.cfproxyH2Media != b.cfproxyH2Media ||
            a.disableSecure != b.disableSecure || a.fakeTlsDomain != b.fakeTlsDomain ||
            a.proxyProtocol != b.proxyProtocol || a.forceTestDc != b.forceTestDc ||
            a.autoRoute != b.autoRoute || a.manualRoute != b.manualRoute ||
            a.autoRoutes != b.autoRoutes
    }

    internal fun publishServiceState(state: RunState, config: ProxyConfig? = null, error: String? = null) {
        val cur = _state.value
        _state.value = cur.copy(
            runState = state,
            config = config ?: cur.config,
            error = error ?: if (state == RunState.RUNNING || state == RunState.STOPPED) null else cur.error,
        )
    }

    internal fun publishRuntime(stats: StatsSnapshot, downSpeed: Long, upSpeed: Long) {
        val cur = _state.value
        _state.value = cur.copy(runState = RunState.RUNNING, stats = stats, downSpeed = downSpeed, upSpeed = upSpeed, error = null)
    }

    fun linkFor(config: ProxyConfig): String {
        val linkHost = if (config.host == "0.0.0.0") "127.0.0.1" else config.host
        return if (config.fakeTlsDomain.isNotBlank()) {
            val hex = config.fakeTlsDomain.toByteArray(Charsets.US_ASCII).joinToString("") { "%02x".format(it) }
            "tg://proxy?server=$linkHost&port=${config.port}&secret=ee${config.secret}$hex"
        } else {
            "tg://proxy?server=$linkHost&port=${config.port}&secret=dd${config.secret}"
        }
    }
}
