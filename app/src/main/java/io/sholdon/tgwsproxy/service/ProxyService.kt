package io.sholdon.tgwsproxy.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.sholdon.tgwsproxy.MainActivity
import io.sholdon.tgwsproxy.R
import io.sholdon.tgwsproxy.core.DeviceOem
import io.sholdon.tgwsproxy.core.ProxyConfig
import io.sholdon.tgwsproxy.core.ProxyLogger
import io.sholdon.tgwsproxy.core.TgWsProxyServer
import io.sholdon.tgwsproxy.core.stats
import io.sholdon.tgwsproxy.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException

class ProxyService : Service() {
    companion object {
        const val ACTION_START = "io.sholdon.tgwsproxy.action.START"
        const val ACTION_STOP = "io.sholdon.tgwsproxy.action.STOP"
        const val ACTION_RESTART = "io.sholdon.tgwsproxy.action.RESTART"
        private const val CHANNEL_ID = "proxy_status"
        private const val NOTIF_ID = 1443

        fun start(context: Context) {
            val i = Intent(context, ProxyService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            val i = Intent(context, ProxyService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(i)
            } catch (_: Exception) {
                context.stopService(Intent(context, ProxyService::class.java))
            }
        }

        fun restart(context: Context) {
            val i = Intent(context, ProxyService::class.java).setAction(ACTION_RESTART)
            ContextCompat.startForegroundService(context, i)
        }

    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var server: TgWsProxyServer? = null
    private var tickerJob: Job? = null
    @Volatile
    private var running = false
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var config: ProxyConfig = ProxyConfig.default()
    private var foregroundStarted = false
    private val opLock = Mutex()
    @Volatile
    private var lastStartId = 0
    @Volatile
    private var failed = false

    override fun onCreate() {
        super.onCreate()
        ProxyLogger.init(applicationContext)
        ProxyController.init(applicationContext)
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        when (action) {
            ACTION_START -> {
                if (!running) {
                    startForegroundNow("Запуск…")
                    RunStateStore.setRunning(this, true)
                    ProxyController.publishServiceState(RunState.STARTING)
                    scope.launch { startInternal() }
                }
            }
            ACTION_STOP -> {
                scope.launch {
                    stopInternal()
                    stopForegroundAndSelf()
                }
            }
            ACTION_RESTART -> {
                scope.launch {
                    stopInternal(keepNotification = true)
                    startForegroundNow("Запуск…")
                    RunStateStore.setRunning(this@ProxyService, true)
                    ProxyController.publishServiceState(RunState.STARTING)
                    startInternal()
                }
            }
            null -> {
                if (RunStateStore.isServiceRunning(this)) {
                    startForegroundNow("Запуск…")
                    scope.launch { startInternal() }
                } else {
                    stopSelf()
                }
            }
            else -> {
                if (!running && !RunStateStore.isServiceRunning(this)) stopSelf()
            }
        }
        return START_STICKY
    }

    private suspend fun startInternal() {
        opLock.withLock {
        if (running) return@withLock
        try {
            failed = false
            config = SettingsStore.load(this)
            ProxyLogger.setVerbose(config.verbose)
            ProxyLogger.setMaxBytes((config.logMaxMb * 1024 * 1024).toLong())
            val s = TgWsProxyServer(config, scope)
            s.start()
            server = s
            running = true
            RunStateStore.setRunning(this, true)
            acquireWakeLock()
            ProxyController.publishServiceState(RunState.RUNNING, config)
            updateNotification("Работает: ${config.host}:${config.port}")
            startTicker()
            updateTileState()
        } catch (e: Exception) {
            running = false
            server = null
            failed = true
            RunStateStore.setRunning(this, false)
            val friendly = friendlyError(e)
            ProxyLogger.error("tg-mtproto-proxy", "Failed to start proxy: ${e.message ?: e.javaClass.simpleName}")
            ProxyController.publishServiceState(RunState.ERROR, config, friendly)
            updateNotification("Ошибка: $friendly")
            updateTileState()
            delay(2500)
            stopForegroundAndSelf()
        }
        }
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when (e) {
            is BindException -> "Не удалось запустить прокси: порт ${config.port} уже занят"
            is SecurityException -> "Не удалось запустить прокси: доступ к ${config.host}:${config.port} запрещён"
            else -> "Не удалось запустить прокси: $msg"
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var prevDown = stats.bytesDown.get()
            var prevUp = stats.bytesUp.get()
            var prevTime = System.nanoTime()
            while (isActive && running) {
                delay(1000)
                val now = System.nanoTime()
                val dt = ((now - prevTime) / 1_000_000_000.0).coerceAtLeast(0.001)
                val down = stats.bytesDown.get()
                val up = stats.bytesUp.get()
                val downSpeed = ((down - prevDown) / dt).toLong().coerceAtLeast(0)
                val upSpeed = ((up - prevUp) / dt).toLong().coerceAtLeast(0)
                prevDown = down
                prevUp = up
                prevTime = now
                if (running) {
                    ProxyController.publishRuntime(stats.snapshot(), downSpeed, upSpeed)
                }
            }
        }
    }

    private suspend fun stopInternal(keepNotification: Boolean = false) {
        opLock.withLock {
        running = false
        tickerJob?.cancelAndJoin()
        tickerJob = null
        val s = server
        server = null
        if (s != null) {
            withTimeoutOrNull(3000) { s.stop() }
        }
        releaseWakeLock()
        RunStateStore.setRunning(this, false)
        ProxyController.publishServiceState(RunState.STOPPED, config)
        updateTileState()
        if (!keepNotification) {
            try {
                if (foregroundStarted) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foregroundStarted = false
                }
            } catch (_: Exception) {
            }
        }
        }
    }

    private fun stopForegroundAndSelf() {
        try {
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
        } catch (_: Exception) {
        }
        stopSelf(lastStartId)
    }

    private fun startForegroundNow(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            foregroundStarted = true
        } catch (e: Exception) {
            ProxyLogger.warn("tg-mtproto-proxy", "startForeground failed: $e")
        }
    }

    private fun updateNotification(text: String) {
        if (!foregroundStarted) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(text))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, ProxyService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_proxy)
            .setContentTitle("TG WS Proxy")
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, "Остановить", stopPi)
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID, "Состояние прокси", NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Уведомление о работе локального прокси"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun acquireWakeLock() {
        if (!DeviceOem.needsWakeLock(this)) return
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgWsProxy:proxy").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun updateTileState() {
        try {
            ProxyTileService.requestUpdate(this)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        tickerJob?.cancel()
        running = false
        val s = server
        server = null
        if (s != null) {
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(1500) { s.stop() }
            }
        }
        releaseWakeLock()
        RunStateStore.setRunning(this, false)
        if (!failed) {
            try {
                ProxyController.publishServiceState(RunState.STOPPED, config)
            } catch (_: Exception) {
            }
        }
        failed = false
        scope.cancel()
        super.onDestroy()
    }
}
