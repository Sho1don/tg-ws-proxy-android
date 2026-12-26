package io.sholdon.tgwsproxy.core

import java.net.SocketTimeoutException

object CfWebSocket {
    data class CfConStats(var tls: Int = 0, var noTls: Int = 0)

    private const val COOLDOWN_MS = 30_000L
    private val TIMEOUTS = longArrayOf(3000, 3000, 5000, 5000, 10000)
    private val lock = Any()
    private val timeoutUntil = HashMap<Pair<String, Boolean>, Long>()
    private var conStats = CfConStats()

    private fun now() = System.nanoTime() / 1_000_000

    fun reset() {
        synchronized(lock) {
            timeoutUntil.clear()
            conStats = CfConStats()
        }
    }

    fun prefersTls(): Boolean = synchronized(lock) { conStats.tls >= conStats.noTls }

    fun tlsProven(): Boolean = synchronized(lock) { conStats.tls > 0 }

    fun tlsInCooldown(name: String): Boolean = synchronized(lock) {
        val retryAt = timeoutUntil[name to true] ?: return false
        now() < retryAt
    }

    fun connectCfDomains(
        candidates: List<Pair<String, String>>,
        label: String,
        secure: Boolean,
        path: String = Constants.WS_PATH,
        timeoutMs: Long = 10_000,
    ): Pair<RawWebSocket, String>? {
        val domains = candidates.toMutableList()
        val retrySingleDomain = secure && domains.size == 1
        if (retrySingleDomain) domains.add(domains[0])
        var timeouts = 0
        val tlsFirst = prefersTls()

        for ((index, candidate) in domains.withIndex()) {
            val (name, host) = candidate
            var useTls = secure && (tlsFirst != (timeouts % 2 == 1))
            if (retrySingleDomain && index == 1 && timeouts == 0) useTls = !tlsFirst
            val key = name to useTls

            var retryAt: Long? = null
            val skip: Boolean
            synchronized(lock) {
                val ra = timeoutUntil[key]
                retryAt = ra
                if (ra != null && now() < ra) {
                    skip = true
                } else {
                    if (ra != null) timeoutUntil[key] = Long.MAX_VALUE
                    skip = false
                }
            }
            if (skip) continue

            val attemptTimeout = minOf(timeoutMs, TIMEOUTS[timeouts.coerceAtMost(TIMEOUTS.size - 1)])
            var ws: RawWebSocket? = null
            var timedOut = false
            try {
                ws = RawWebSocket.connect(
                    host = host,
                    domain = host,
                    timeoutMs = attemptTimeout,
                    path = path,
                    secure = useTls,
                    bufferSize = proxyConfig.bufferSize,
                )
            } catch (e: SocketTimeoutException) {
                timedOut = true
                val t = now()
                synchronized(lock) {
                    if (retryAt != null || !timeoutUntil.containsKey(key)) {
                        val it = timeoutUntil.entries.iterator()
                        while (it.hasNext()) {
                            val entry = it.next()
                            if (entry.value != Long.MAX_VALUE && entry.value + COOLDOWN_MS <= t) it.remove()
                        }
                        timeoutUntil[key] = t + COOLDOWN_MS
                        ProxyLogger.warn(
                            "tg-mtproto-proxy",
                            "[$label] CF WebSocket timed out (host=$host tls=$useTls); retry in ${COOLDOWN_MS / 1000}s"
                        )
                    }
                }
                timeouts++
                if (timeouts >= TIMEOUTS.size) break
                continue
            } catch (e: Exception) {
                ProxyLogger.warn(
                    "tg-mtproto-proxy",
                    "[$label] CF WebSocket failed (host=$host tls=$useTls): $e"
                )
                synchronized(lock) {
                    if (retryAt != null && timeoutUntil[key] == Long.MAX_VALUE) timeoutUntil[key] = retryAt
                }
            }

            if (ws != null) {
                synchronized(lock) {
                    timeoutUntil.remove(key)
                    if (useTls) conStats.tls++ else conStats.noTls++
                }
                return ws to name
            }
            synchronized(lock) {
                if (retryAt != null && timeoutUntil[key] == Long.MAX_VALUE) timeoutUntil[key] = retryAt
            }
            if (retrySingleDomain) break
        }
        return null
    }
}
