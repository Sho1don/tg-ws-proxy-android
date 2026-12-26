package io.sholdon.tgwsproxy.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import kotlin.math.min
import kotlin.math.pow

private fun nowMs(): Long = System.nanoTime() / 1_000_000

private suspend fun quietClose(ws: RawWebSocket) {
    try {
        ws.close()
    } catch (_: Exception) {
    }
}

class WsPool(private val scope: CoroutineScope) {
    private data class Key(val dc: Int, val isMedia: Boolean, val isTestDc: Boolean)

    private val lock = Any()
    private val idle = HashMap<Key, ArrayDeque<Pair<RawWebSocket, Long>>>()
    private val refilling = HashMap<Key, Job>()
    private val rotating = HashMap<Key, Job>()
    private val refillFailures = HashMap<Key, Int>()
    private val refillAfter = HashMap<Key, Long>()

    @Volatile
    private var tryFrontingFirst = false

    private fun logDebug(msg: String) = ProxyLogger.debug("tg-mtproto-proxy", msg)
    private fun logInfo(msg: String) = ProxyLogger.info("tg-mtproto-proxy", msg)
    private fun logWarn(msg: String) = ProxyLogger.warn("tg-mtproto-proxy", msg)

    private fun isStale(ws: RawWebSocket, created: Long, now: Long): Boolean =
        now - created >= WS_POOL_MAX_AGE || ws.isClosed || !ws.probeIdle()

    private fun targetIpFor(cfg: ProxyConfig, dc: Int): String? {
        cfg.dcIps[dc]?.let { return it }
        val fallback = when (dc) {
            2 -> cfg.dcIps[4] ?: cfg.dcIps[2]
            4 -> cfg.dcIps[2] ?: cfg.dcIps[4]
            else -> null
        }
        return fallback ?: Constants.DC_DEFAULT_IPS[dc]
    }

    fun get(dc: Int, isMedia: Boolean, isTestDc: Boolean = false): RawWebSocket? {
        val cfg = proxyConfig
        val targetIp = targetIpFor(cfg, dc) ?: return null
        if (cfg.poolSize <= 0) return null
        val key = Key(dc, isMedia, isTestDc)
        val domains = Constants.wsDomains(dc, isMedia)
        val stale = ArrayList<RawWebSocket>()
        var hit: RawWebSocket? = null
        synchronized(lock) {
            val bucket = idle.getOrPut(key) { ArrayDeque() }
            val now = nowMs()
            while (bucket.isNotEmpty()) {
                val (ws, created) = bucket.removeFirst()
                if (isStale(ws, created, now)) {
                    stale.add(ws)
                    continue
                }
                stats.poolHits.incrementAndGet()
                logDebug(
                    "WS pool hit DC$dc${if (isTestDc) "t" else ""}${if (isMedia) "m" else ""} " +
                        "(age=${(now - created) / 1000.0}s, left=${bucket.size})"
                )
                hit = ws
                scheduleRefillLocked(key, targetIp, domains)
                break
            }
            if (hit == null) {
                stats.poolMisses.incrementAndGet()
                scheduleRefillLocked(key, targetIp, domains)
            }
        }
        stale.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
        return hit
    }

    fun hasReady(dc: Int, isMedia: Boolean, isTestDc: Boolean = false): Boolean {
        if (proxyConfig.poolSize <= 0) return false
        val key = Key(dc, isMedia, isTestDc)
        val now = nowMs()
        val stale = ArrayList<RawWebSocket>()
        var ready = false
        synchronized(lock) {
            val bucket = idle[key] ?: return false
            while (bucket.isNotEmpty()) {
                val pair = bucket.removeFirst()
                if (isStale(pair.first, pair.second, now)) {
                    stale.add(pair.first)
                } else {
                    bucket.addFirst(pair)
                    ready = true
                    break
                }
            }
        }
        stale.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
        return ready
    }

    private fun scheduleRefillLocked(key: Key, targetIp: String, domains: List<String>) {
        if (proxyConfig.poolSize <= 0) return
        scheduleRotationLocked(key, targetIp, domains)
        if (refilling.containsKey(key) || nowMs() < refillAfter[key] ?: 0L) return
        val job = scope.launch(Dispatchers.IO) { refill(key, targetIp, domains) }
        refilling[key] = job
    }

    private suspend fun refill(key: Key, targetIp: String, domains: List<String>) {
        val self = currentCoroutineContext()[Job]
        val adopted = HashSet<RawWebSocket>()
        val path = if (key.isTestDc) Constants.WS_PATH_TEST else Constants.WS_PATH
        try {
            val needed = synchronized(lock) {
                val bucket = idle.getOrPut(key) { ArrayDeque() }
                proxyConfig.poolSize - bucket.size
            }
            if (needed <= 0) return
            var connected = 0
            coroutineScope {
                val tasks = (0 until needed).map {
                    async(Dispatchers.IO) { connectOne(targetIp, domains, path) }
                }
                for (task in tasks) {
                    val ws = try {
                        task.await()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logDebug("WS pool connect failed: $e")
                        null
                    }
                    if (ws == null) continue
                    val stillOwner = synchronized(lock) {
                        if (refilling[key] != self) {
                            false
                        } else {
                            idle.getOrPut(key) { ArrayDeque() }.addLast(ws to nowMs())
                            true
                        }
                    }
                    if (stillOwner) {
                        adopted.add(ws)
                        connected++
                    } else {
                        quietClose(ws)
                        return@coroutineScope
                    }
                }
            }
            if (connected > 0) {
                synchronized(lock) {
                    refillFailures.remove(key)
                    refillAfter.remove(key)
                }
            } else if (synchronized(lock) { refilling[key] == self }) {
                var delaySec = 0.0
                synchronized(lock) {
                    val failures = (refillFailures[key] ?: 0) + 1
                    refillFailures[key] = failures
                    delaySec = min(
                        REFILL_BACKOFF_INITIAL * 2.0.pow(min(failures - 1, 12)),
                        REFILL_BACKOFF_MAX
                    )
                    refillAfter[key] = nowMs() + (delaySec * 1000).toLong()
                }
                logInfo(
                    "WS pool refill failed for DC${key.dc}${if (key.isTestDc) "t" else ""}" +
                        "${if (key.isMedia) "m" else ""}, retry in ${delaySec.toLong()}s"
                )
            }
            val size = synchronized(lock) { idle[key]?.size ?: 0 }
            logDebug(
                "WS pool refilled DC${key.dc}${if (key.isTestDc) "t" else ""}" +
                    "${if (key.isMedia) "m" else ""}: $size ready"
            )
        } finally {
            synchronized(lock) {
                if (refilling[key] == self) refilling.remove(key)
            }
        }
    }

    private fun scheduleRotationLocked(key: Key, targetIp: String, domains: List<String>) {
        if (rotating.containsKey(key)) return
        val job = scope.launch(Dispatchers.IO) { rotate(key, targetIp, domains) }
        rotating[key] = job
    }

    private suspend fun rotate(key: Key, targetIp: String, domains: List<String>) {
        val self = currentCoroutineContext()[Job]
        try {
            while (proxyConfig.poolSize > 0) {
                val expired = ArrayList<RawWebSocket>()
                var wakeAt: Long
                synchronized(lock) {
                    val bucket = idle.getOrPut(key) { ArrayDeque() }
                    val now = nowMs()
                    val ready = ArrayDeque<Pair<RawWebSocket, Long>>()
                    while (bucket.isNotEmpty()) {
                        val pair = bucket.removeFirst()
                        if (isStale(pair.first, pair.second, now)) expired.add(pair.first) else ready.addLast(pair)
                    }
                    bucket.addAll(ready)
                    if (bucket.size < proxyConfig.poolSize) scheduleRefillLocked(key, targetIp, domains)
                    wakeAt = now + WS_POOL_CHECK_INTERVAL
                    if (bucket.isNotEmpty()) {
                        wakeAt = min(wakeAt, bucket.minOf { it.second } + WS_POOL_MAX_AGE)
                    }
                    if (!refilling.containsKey(key)) {
                        val ra = refillAfter[key] ?: 0L
                        if (ra > now) wakeAt = min(wakeAt, ra)
                    }
                }
                if (expired.isNotEmpty()) {
                    logDebug(
                        "WS pool rotated DC${key.dc}${if (key.isTestDc) "t" else ""}" +
                            "${if (key.isMedia) "m" else ""}: ${expired.size} stale"
                    )
                    expired.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
                }
                delay((wakeAt - nowMs()).coerceAtLeast(0))
            }
        } catch (_: CancellationException) {
            throw CancellationException()
        } finally {
            synchronized(lock) {
                if (rotating[key] == self) rotating.remove(key)
            }
        }
    }

    private suspend fun connectOne(targetIp: String, domains: List<String>, path: String): RawWebSocket? {
        for (domain in domains) {
            val modes = if (tryFrontingFirst) listOf(true, false) else listOf(false, true)
            for (fronted in modes) {
                try {
                    val ws = RawWebSocket.connect(
                        host = targetIp,
                        domain = domain,
                        timeoutMs = if (fronted) 7000 else 8000,
                        path = path,
                        sni = if (fronted) "sprinthost.ru" else null,
                        secure = true,
                        bufferSize = proxyConfig.bufferSize,
                    )
                    try {
                        currentCoroutineContext().ensureActive()
                    } catch (e: CancellationException) {
                        quietClose(ws)
                        throw e
                    }
                    tryFrontingFirst = fronted
                    if (fronted) stats.connectionsFronting.incrementAndGet()
                    logDebug("WS pool connected $domain via $targetIp (fronting=$fronted)")
                    return ws
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    stats.wsErrors.incrementAndGet()
                    logDebug("WS pool connect $domain via $targetIp (fronting=$fronted): $e")
                }
            }
        }
        return null
    }

    fun warmup() {
        val cfg = proxyConfig
        val entries = ArrayList<Pair<Int, String>>()
        val dcs = LinkedHashSet<Int>()
        dcs.addAll(cfg.dcIps.keys)
        dcs.addAll(ProxyConfig.default().dcIps.keys)
        synchronized(lock) {
            for (dc in dcs) {
                val ip = targetIpFor(cfg, dc) ?: continue
                if (ip.isBlank()) continue
                entries.add(dc to ip)
                for (isMedia in listOf(false, true)) {
                    val domains = Constants.wsDomains(dc, isMedia)
                    val key = Key(dc, isMedia, cfg.forceTestDc)
                    scheduleRefillLocked(key, ip, domains)
                }
            }
        }
        logInfo("WS pool warmup started for ${entries.size} DC(s)")
    }

    fun reset() {
        val jobs = ArrayList<Job>()
        val sockets = ArrayList<RawWebSocket>()
        synchronized(lock) {
            jobs.addAll(rotating.values)
            jobs.addAll(refilling.values)
            for (bucket in idle.values) for ((ws, _) in bucket) sockets.add(ws)
            idle.clear()
            refilling.clear()
            rotating.clear()
            refillFailures.clear()
            refillAfter.clear()
            tryFrontingFirst = false
        }
        jobs.forEach { it.cancel() }
        sockets.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
    }

    companion object {
        private const val WS_POOL_MAX_AGE = 120_000L
        private const val WS_POOL_CHECK_INTERVAL = 5_000L
        private const val REFILL_BACKOFF_INITIAL = 1.0
        private const val REFILL_BACKOFF_MAX = 3600.0
    }
}

class CfWorkerPool(private val scope: CoroutineScope) {
    private val lock = Any()
    private val idle = HashMap<Int, ArrayDeque<Triple<RawWebSocket, Long, String>>>()
    private val refilling = HashMap<Int, Job>()
    private val rotating = HashMap<Int, Job>()
    private val refillFailures = HashMap<Int, Int>()
    private val refillAfter = HashMap<Int, Long>()
    private val exhaustedUntil = HashMap<String, Long>()

    @Volatile
    private var trySecureFirst = true

    private fun logDebug(msg: String) = ProxyLogger.debug("tg-mtproto-proxy", msg)
    private fun logInfo(msg: String) = ProxyLogger.info("tg-mtproto-proxy", msg)
    private fun logWarn(msg: String) = ProxyLogger.warn("tg-mtproto-proxy", msg)

    private fun isStale(ws: RawWebSocket, created: Long, now: Long): Boolean =
        now - created >= WS_POOL_MAX_AGE || ws.isClosed || !ws.probeIdle()

    fun get(dc: Int, fallbackDst: String, workerDomains: List<String>): Pair<RawWebSocket, String>? {
        if (proxyConfig.poolSize <= 0 || workerDomains.isEmpty()) return null
        val stale = ArrayList<RawWebSocket>()
        var hit: Pair<RawWebSocket, String>? = null
        synchronized(lock) {
            val bucket = idle.getOrPut(dc) { ArrayDeque() }
            val now = nowMs()
            while (bucket.isNotEmpty()) {
                val (ws, created, domain) = bucket.removeFirst()
                if (isStale(ws, created, now)) {
                    stale.add(ws)
                    continue
                }
                stats.cfPoolHits.incrementAndGet()
                logDebug("CF worker pool hit DC$dc via $domain (age=${(now - created) / 1000.0}s, left=${bucket.size})")
                hit = ws to domain
                scheduleRefillLocked(dc, fallbackDst, workerDomains)
                break
            }
            if (hit == null) {
                stats.cfPoolMisses.incrementAndGet()
                scheduleRefillLocked(dc, fallbackDst, workerDomains)
            }
        }
        stale.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
        return hit
    }

    private fun deferIfAllPausedLocked(dc: Int, workerDomains: List<String>, now: Long): Boolean {
        var firstAvailable = Long.MAX_VALUE
        for (domain in workerDomains) {
            val until = exhaustedUntil[domain] ?: now
            firstAvailable = min(firstAvailable, until)
        }
        if (firstAvailable <= now) return false
        refillAfter[dc] = firstAvailable
        return true
    }

    private fun scheduleRefillLocked(dc: Int, fallbackDst: String, workerDomains: List<String>) {
        if (proxyConfig.poolSize <= 0 || workerDomains.isEmpty()) return
        scheduleRotationLocked(dc, fallbackDst, workerDomains)
        val now = nowMs()
        if (refilling.containsKey(dc) || deferIfAllPausedLocked(dc, workerDomains, now) ||
            now < (refillAfter[dc] ?: 0L)
        ) return
        val job = scope.launch(Dispatchers.IO) { refill(dc, fallbackDst, workerDomains.toList()) }
        refilling[dc] = job
    }

    private suspend fun refill(dc: Int, fallbackDst: String, workerDomains: List<String>) {
        val self = currentCoroutineContext()[Job]
        try {
            val targetSize = min(proxyConfig.poolSize, PER_DC_LIMIT)
            val needed = synchronized(lock) { targetSize - (idle[dc]?.size ?: 0) }
            if (needed <= 0) return
            var connected = 0
            for (i in 0 until needed) {
                val result = try {
                    connectOne(workerDomains, fallbackDst, dc, 8000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDebug("CF worker connect DC$dc failed: $e")
                    null
                }
                if (result == null) break
                val (ws, domain) = result
                val stillOwner = synchronized(lock) {
                    if (refilling[dc] != self) {
                        false
                    } else {
                        idle.getOrPut(dc) { ArrayDeque() }.addLast(Triple(ws, nowMs(), domain))
                        true
                    }
                }
                if (!stillOwner) {
                    quietClose(ws)
                    return
                }
                connected++
            }
            if (connected > 0) {
                synchronized(lock) {
                    refillFailures.remove(dc)
                    refillAfter.remove(dc)
                }
            } else {
                var defer = false
                var delaySec = 0.0
                synchronized(lock) {
                    val now = nowMs()
                    if (refilling[dc] != self) return
                    if (deferIfAllPausedLocked(dc, workerDomains, now)) {
                        defer = true
                    } else {
                        val failures = (refillFailures[dc] ?: 0) + 1
                        refillFailures[dc] = failures
                        delaySec = min(
                            REFILL_BACKOFF_INITIAL * 2.0.pow(min(failures - 1, 12)),
                            REFILL_BACKOFF_MAX
                        )
                        refillAfter[dc] = now + (delaySec * 1000).toLong()
                    }
                }
                if (!defer) logInfo("CF worker pool refill failed for DC$dc, retry in ${delaySec.toLong()}s")
            }
            val size = synchronized(lock) { idle[dc]?.size ?: 0 }
            logDebug("CF worker pool refilled DC$dc: $size ready")
        } finally {
            synchronized(lock) {
                if (refilling[dc] == self) refilling.remove(dc)
            }
        }
    }

    private fun scheduleRotationLocked(dc: Int, fallbackDst: String, workerDomains: List<String>) {
        if (rotating.containsKey(dc)) return
        val job = scope.launch(Dispatchers.IO) { rotate(dc, fallbackDst, workerDomains) }
        rotating[dc] = job
    }

    private suspend fun rotate(dc: Int, fallbackDst: String, workerDomains: List<String>) {
        val self = currentCoroutineContext()[Job]
        try {
            while (proxyConfig.poolSize > 0) {
                val expired = ArrayList<RawWebSocket>()
                var wakeAt: Long
                synchronized(lock) {
                    val bucket = idle.getOrPut(dc) { ArrayDeque() }
                    val now = nowMs()
                    val ready = ArrayDeque<Triple<RawWebSocket, Long, String>>()
                    while (bucket.isNotEmpty()) {
                        val item = bucket.removeFirst()
                        if (isStale(item.first, item.second, now)) expired.add(item.first) else ready.addLast(item)
                    }
                    bucket.addAll(ready)
                    if (bucket.size < min(proxyConfig.poolSize, PER_DC_LIMIT)) {
                        scheduleRefillLocked(dc, fallbackDst, workerDomains)
                    }
                    wakeAt = now + WS_POOL_CHECK_INTERVAL
                    if (bucket.isNotEmpty()) {
                        wakeAt = min(wakeAt, bucket.minOf { it.second } + WS_POOL_MAX_AGE)
                    }
                    if (!refilling.containsKey(dc)) {
                        val ra = refillAfter[dc] ?: 0L
                        if (ra > now) wakeAt = min(wakeAt, ra)
                    }
                }
                if (expired.isNotEmpty()) {
                    logDebug("CF worker pool rotated DC$dc: ${expired.size} stale")
                    expired.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
                }
                delay((wakeAt - nowMs()).coerceAtLeast(0))
            }
        } catch (_: CancellationException) {
            throw CancellationException()
        } finally {
            synchronized(lock) {
                if (rotating[dc] == self) rotating.remove(dc)
            }
        }
    }

    suspend fun connectOne(
        workerDomains: List<String>,
        fallbackDst: String,
        dc: Int,
        timeoutMs: Long = 8000,
    ): Pair<RawWebSocket, String>? {
        val query = "dst=${URLEncoder.encode(fallbackDst, "UTF-8")}&dc=$dc"
        val path = "/apiws?$query"
        val modes = if (proxyConfig.disableSecure) listOf(false) else listOf(trySecureFirst, !trySecureFirst)
        for (workerDomain in availableDomains(workerDomains)) {
            for ((idx, secure) in modes.withIndex()) {
                try {
                    val ws = RawWebSocket.connect(
                        host = workerDomain,
                        domain = workerDomain,
                        timeoutMs = timeoutMs,
                        path = path,
                        secure = secure,
                        bufferSize = proxyConfig.bufferSize,
                    )
                    try {
                        currentCoroutineContext().ensureActive()
                    } catch (e: CancellationException) {
                        quietClose(ws)
                        throw e
                    }
                    trySecureFirst = secure
                    return ws to workerDomain
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logDebug("CF worker connect DC$dc via $workerDomain for $fallbackDst failed (tls=$secure): $e")
                    if (idx + 1 < modes.size && e is SocketTimeoutException) continue
                    reportFailure(workerDomain, e)
                    break
                }
            }
        }
        return null
    }

    private fun availableDomains(workerDomains: List<String>): List<String> {
        val now = nowMs()
        val out = ArrayList<String>()
        synchronized(lock) {
            for (domain in workerDomains) {
                if (domain in out) continue
                val until = exhaustedUntil[domain] ?: 0L
                if (until > now) continue
                if (until != 0L) exhaustedUntil.remove(domain)
                out.add(domain)
            }
        }
        out.shuffle()
        return out
    }

    private fun reportFailure(workerDomain: String, exc: Exception) {
        val now = nowMs()
        var until: Long? = null
        var reason: String? = null
        if (exc is WsHandshakeError) {
            if (exc.statusCode == 429) {
                until = now + (86_400_000L - System.currentTimeMillis() % 86_400_000L)
                reason = "daily request limit"
            } else if (exc.statusCode >= 500) {
                until = now + FAILURE_COOLDOWN_MS
                reason = "HTTP ${exc.statusCode}"
            } else return
        } else if (exc is IOException) {
            until = now + FAILURE_COOLDOWN_MS
            reason = exc.toString()
        } else return
        synchronized(lock) {
            if ((exhaustedUntil[workerDomain] ?: 0L) > now) return
            exhaustedUntil[workerDomain] = until
            logWarn(
                "CF worker $workerDomain disabled for ${((until - now) / 1000).coerceAtLeast(1)} seconds: $reason"
            )
        }
    }

    fun warmup() {
        val cfg = proxyConfig
        val cfFallbacks = Constants.DC_DEFAULT_IPS.filterKeys { it !in cfg.dcIps.keys }
        if (cfg.poolSize <= 0 || cfFallbacks.isEmpty() || cfg.cfproxyWorkerDomains.isEmpty()) return
        val workerDomains = cfg.cfproxyWorkerDomains
        synchronized(lock) {
            for ((dc, fallbackDst) in cfFallbacks) {
                scheduleRefillLocked(dc, fallbackDst, workerDomains)
            }
        }
        logInfo("CF worker pool warmup started for ${cfFallbacks.size} DC(s)")
    }

    fun reset() {
        val jobs = ArrayList<Job>()
        val sockets = ArrayList<RawWebSocket>()
        synchronized(lock) {
            jobs.addAll(rotating.values)
            jobs.addAll(refilling.values)
            for (bucket in idle.values) for ((ws, _, _) in bucket) sockets.add(ws)
            idle.clear()
            refilling.clear()
            rotating.clear()
            refillFailures.clear()
            refillAfter.clear()
            exhaustedUntil.clear()
            trySecureFirst = true
        }
        jobs.forEach { it.cancel() }
        sockets.forEach { ws -> scope.launch(Dispatchers.IO) { quietClose(ws) } }
    }

    companion object {
        private const val WS_POOL_MAX_AGE = 100_000L
        private const val WS_POOL_CHECK_INTERVAL = 5_000L
        private const val PER_DC_LIMIT = 1
        private const val REFILL_BACKOFF_INITIAL = 1.0
        private const val REFILL_BACKOFF_MAX = 3600.0
        private const val FAILURE_COOLDOWN_MS = 60_000L
    }
}

@Volatile
var cfWorkerPool: CfWorkerPool? = null
