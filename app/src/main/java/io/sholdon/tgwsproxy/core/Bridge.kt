package io.sholdon.tgwsproxy.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.pow

class CryptoCtx(
    val cltDec: AesCtr,
    val cltEnc: AesCtr,
    val tgEnc: AesCtr,
    val tgDec: AesCtr,
)

private class ByteBuf {
    private var buf = ByteArray(1024)
    var size = 0
        private set

    fun append(data: ByteArray) {
        if (size + data.size > buf.size) {
            var n = buf.size * 2
            while (n < size + data.size) n *= 2
            buf = buf.copyOf(n)
        }
        System.arraycopy(data, 0, buf, size, data.size)
        size += data.size
    }

    fun get(index: Int): Byte = buf[index]

    fun removeFirst(n: Int) {
        if (n <= 0) return
        if (n >= size) {
            size = 0
            return
        }
        System.arraycopy(buf, n, buf, 0, size - n)
        size -= n
    }

    fun slice(from: Int, to: Int): ByteArray = buf.copyOfRange(from, to)
    fun toByteArray(): ByteArray = buf.copyOf(size)
    fun clear() {
        size = 0
    }
}

class MsgSplitter(private val proto: Int) {
    private val cipherBuf = ByteBuf()
    private val plainBuf = ByteBuf()
    private var disabled = false

    fun split(chunk: ByteArray, plain: ByteArray): List<ByteArray> {
        if (chunk.isEmpty()) return emptyList()
        if (disabled) return listOf(chunk)
        cipherBuf.append(chunk)
        plainBuf.append(plain)
        val parts = ArrayList<ByteArray>()
        var offset = 0
        val bufLen = cipherBuf.size
        while (offset < bufLen) {
            val packetLen = nextPacketLen(offset, bufLen - offset) ?: break
            if (packetLen <= 0) {
                parts.add(if (offset == 0) cipherBuf.toByteArray() else cipherBuf.slice(offset, bufLen))
                offset = bufLen
                disabled = true
                break
            }
            val len = packetLen.toInt()
            parts.add(
                if (offset == 0 && len == bufLen) cipherBuf.toByteArray()
                else cipherBuf.slice(offset, offset + len)
            )
            offset += len
        }
        if (offset > 0) {
            cipherBuf.removeFirst(offset)
            plainBuf.removeFirst(offset)
        }
        return parts
    }

    fun flush(): List<ByteArray> {
        if (cipherBuf.size == 0) return emptyList()
        val tail = cipherBuf.toByteArray()
        cipherBuf.clear()
        plainBuf.clear()
        return listOf(tail)
    }

    private fun nextPacketLen(offset: Int, avail: Int): Long? {
        if (avail <= 0) return null
        if (proto == Constants.PROTO_ABRIDGED_INT) return nextAbridgedLen(offset, avail)
        if (proto == Constants.PROTO_INTERMEDIATE_INT || proto == Constants.PROTO_PADDED_INTERMEDIATE_INT) {
            return nextIntermediateLen(offset, avail)
        }
        return 0L
    }

    private fun nextAbridgedLen(offset: Int, avail: Int): Long? {
        val first = plainBuf.get(offset).toInt() and 0xFF
        val headerLen: Int
        val payloadLen: Long
        if (first == 0x7F || first == 0xFF) {
            if (avail < 4) return null
            payloadLen = ((plainBuf.get(offset + 1).toLong() and 0xFF) or
                ((plainBuf.get(offset + 2).toLong() and 0xFF) shl 8) or
                ((plainBuf.get(offset + 3).toLong() and 0xFF) shl 16)) * 4
            headerLen = 4
        } else {
            payloadLen = ((first and 0x7F) * 4).toLong()
            headerLen = 1
        }
        if (payloadLen <= 0) return 0
        val packetLen = headerLen + payloadLen
        if (avail < packetLen) return null
        return packetLen
    }

    private fun nextIntermediateLen(offset: Int, avail: Int): Long? {
        if (avail < 4) return null
        val b0 = plainBuf.get(offset).toLong() and 0xFF
        val b1 = plainBuf.get(offset + 1).toLong() and 0xFF
        val b2 = plainBuf.get(offset + 2).toLong() and 0xFF
        val b3 = plainBuf.get(offset + 3).toLong() and 0xFF
        val payloadLen = (b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)) and 0x7FFFFFFFL
        if (payloadLen <= 0) return 0
        val packetLen = 4 + payloadLen
        if (avail < packetLen) return null
        return packetLen
    }
}

data class WsBridgeResult(
    val downBytes: Long,
    val closeReason: String,
    val elapsed: Double,
)

internal object DirectRouteHealth {
    private const val SHORT_BYTES = 64L
    private const val SHORT_SECONDS = 0.5
    private const val FAILURE_THRESHOLD = 2
    private const val FAILURE_WINDOW_MS = 5_000L
    private const val COOLDOWN_MS = 60_000L

    private val lock = Any()
    private var failures = 0
    private var windowStart = 0L
    private var openUntil = 0L

    private fun now() = System.nanoTime() / 1_000_000

    fun allow(): Boolean = synchronized(lock) { now() >= openUntil }

    fun report(result: WsBridgeResult) {
        synchronized(lock) {
            val now = now()
            val shortFailure = result.downBytes <= SHORT_BYTES &&
                result.elapsed < SHORT_SECONDS &&
                (result.downBytes > 0 || result.closeReason.startsWith("upstream"))
            if (shortFailure) {
                if (failures == 0 || now - windowStart > FAILURE_WINDOW_MS) {
                    failures = 0
                    windowStart = now
                }
                failures += 1
                if (failures >= FAILURE_THRESHOLD) {
                    openUntil = now + COOLDOWN_MS
                    failures = 0
                }
            } else if (result.downBytes > SHORT_BYTES) {
                failures = 0
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            failures = 0
            windowStart = 0L
            openUntil = 0L
        }
    }
}

private object TcpBackoff {
    private val lock = Any()
    private val failures = HashMap<Pair<String, Int>, Int>()
    private val retryAfter = HashMap<Pair<String, Int>, Long>()
    private val connecting = HashSet<Pair<String, Int>>()

    private fun now() = System.nanoTime() / 1_000_000

    fun canConnect(key: Pair<String, Int>): Boolean = synchronized(lock) {
        key !in connecting && now() >= (retryAfter[key] ?: 0L)
    }

    fun markConnecting(key: Pair<String, Int>) = synchronized(lock) { connecting.add(key) }
    fun doneConnecting(key: Pair<String, Int>) = synchronized(lock) { connecting.remove(key) }

    fun clear(key: Pair<String, Int>) = synchronized(lock) {
        failures.remove(key)
        retryAfter.remove(key)
    }

    fun fail(key: Pair<String, Int>): Long = synchronized(lock) {
        val f = (failures[key] ?: 0) + 1
        failures[key] = f
        val delaySec = min(INITIAL * 2.0.pow(min(f - 1, 7)), MAX).toLong()
        retryAfter[key] = now() + delaySec * 1000
        delaySec
    }

    fun reset() = synchronized(lock) {
        failures.clear()
        retryAfter.clear()
        connecting.clear()
    }

    private const val INITIAL = 30.0
    private const val MAX = 3600.0
}

private fun logDebug(msg: String) = ProxyLogger.debug("tg-mtproto-proxy", msg)
private fun logInfo(msg: String) = ProxyLogger.info("tg-mtproto-proxy", msg)
private fun logWarn(msg: String) = ProxyLogger.warn("tg-mtproto-proxy", msg)

const val CF_FIRST_TIMEOUT_MS = 12_000L

suspend fun doCfRoutes(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    dc: Int,
    isTestDc: Boolean,
    isMedia: Boolean,
    ctx: CryptoCtx,
    splitter: MsgSplitter?,
    h2Pool: CfH2Pool?,
    protoTag: ByteArray?,
    allowWorker: Boolean = true,
    allowH2: Boolean = true,
    allowCfWs: Boolean = true,
    onEstablished: (() -> Unit)? = null,
): Boolean {
    val ipTable = if (isTestDc) Constants.DC_TEST_IPS else Constants.DC_DEFAULT_IPS
    val fallbackDst = ipTable[dc]
    val workerDomains = proxyConfig.cfproxyWorkerDomains
    if (allowWorker && workerDomains.isNotEmpty() && fallbackDst != null) {
        if (cfproxyWorkerFallback(
                io, relayInit, label, ctx, dc, isTestDc, isMedia, fallbackDst, onEstablished
            )
        ) return true
    }
    if (proxyConfig.fallbackCfproxy && !isTestDc) {
        if (allowH2 && isMedia && h2Pool != null && protoTag != null &&
            CfWebSocket.tlsProven() && CfWebSocket.prefersTls()
        ) {
            val channel = h2Pool.open(dc, label)
            if (channel != null) {
                try {
                    currentCoroutineContext().ensureActive()
                } catch (e: CancellationException) {
                    channel.close()
                    throw e
                }
                stats.connectionsH2.incrementAndGet()
                stats.connectionsCfProxy.incrementAndGet()
                onEstablished?.invoke()
                bridgeH2(io, channel, ctx, protoTag)
                return true
            }
        }
        if (allowCfWs && cfproxyFallback(io, relayInit, label, ctx, dc, isMedia, splitter, onEstablished)) return true
    }
    return false
}

suspend fun tryCfWebSocketRoute(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    dc: Int,
    isTestDc: Boolean,
    isMedia: Boolean,
    ctx: CryptoCtx,
    splitter: MsgSplitter?,
): Boolean {
    if (!proxyConfig.fallbackCfproxy || isTestDc) return false
    return cfproxyFallback(io, relayInit, label, ctx, dc, isMedia, splitter, null)
}

suspend fun tryWorkerRoute(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    dc: Int,
    isTestDc: Boolean,
    isMedia: Boolean,
    ctx: CryptoCtx,
): Boolean {
    val ipTable = if (isTestDc) Constants.DC_TEST_IPS else Constants.DC_DEFAULT_IPS
    val fallbackDst = ipTable[dc] ?: return false
    if (proxyConfig.cfproxyWorkerDomains.isEmpty()) {
        logWarn("[$label] CF Worker route selected, but no Worker domains configured")
        return false
    }
    return cfproxyWorkerFallback(io, relayInit, label, ctx, dc, isTestDc, isMedia, fallbackDst, null)
}

suspend fun tryH2Route(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    dc: Int,
    isTestDc: Boolean,
    isMedia: Boolean,
    ctx: CryptoCtx,
    splitter: MsgSplitter?,
    h2Pool: CfH2Pool?,
    protoTag: ByteArray?,
): Boolean {
    if (isMedia && h2Pool != null && protoTag != null) {
        val channel = h2Pool.open(dc, label)
        if (channel != null) {
            try {
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                channel.close()
                throw e
            }
            stats.connectionsH2.incrementAndGet()
            stats.connectionsCfProxy.incrementAndGet()
            bridgeH2(io, channel, ctx, protoTag)
            return true
        }
    }
    if (proxyConfig.fallbackCfproxy && !isTestDc) {
        return cfproxyFallback(io, relayInit, label, ctx, dc, isMedia, splitter, null)
    }
    return false
}

suspend fun tryTcpFallback(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    dc: Int,
    isTestDc: Boolean,
    ctx: CryptoCtx,
): Boolean {
    val ipTable = if (isTestDc) Constants.DC_TEST_IPS else Constants.DC_DEFAULT_IPS
    val dst = ipTable[dc] ?: return false
    return tcpFallback(io, dst, relayInit, label, ctx)
}

private suspend fun cfproxyWorkerFallback(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    ctx: CryptoCtx,
    dc: Int,
    isTestDc: Boolean,
    isMedia: Boolean,
    fallbackDst: String,
    onEstablished: (() -> Unit)?,
): Boolean {
    val mediaTag = if (isMedia) " media" else ""
    val workerDomains = proxyConfig.cfproxyWorkerDomains
    if (workerDomains.isEmpty()) return false
    val workerPool = cfWorkerPool ?: return false
    var ws: RawWebSocket? = null
    var workerDomain: String? = null
    val pooled = if (isTestDc) null else workerPool.get(dc, fallbackDst, workerDomains)
    if (pooled != null) {
        ws = pooled.first
        workerDomain = pooled.second
        logInfo("[$label] DC$dc$mediaTag -> CF worker pool hit via $workerDomain for $fallbackDst")
    } else {
        val connected = workerPool.connectOne(workerDomains, fallbackDst, dc, 10_000)
        if (connected == null) return false
        ws = connected.first
        workerDomain = connected.second
        logInfo("[$label] DC$dc$mediaTag -> CF worker $workerDomain for $fallbackDst")
    }
    val socket = ws
    stats.connectionsCfProxy.incrementAndGet()
    try {
        currentCoroutineContext().ensureActive()
        socket.sendInit(relayInit)
        currentCoroutineContext().ensureActive()
    } catch (e: CancellationException) {
        socket.close()
        throw e
    } catch (e: Exception) {
        logWarn("[$label] CF worker $workerDomain send init failed: $e")
        socket.close()
        return false
    }
    onEstablished?.invoke()
    bridgeWsReencrypt(io, socket, label, ctx, dc = dc, isMedia = isMedia, splitter = null)
    return true
}

private suspend fun cfproxyFallback(
    io: DuplexIo,
    relayInit: ByteArray,
    label: String,
    ctx: CryptoCtx,
    dc: Int,
    isMedia: Boolean,
    splitter: MsgSplitter?,
    onEstablished: (() -> Unit)?,
): Boolean {
    val mediaTag = if (isMedia) " media" else ""
    logInfo("[$label] DC$dc$mediaTag -> trying CF proxy")
    val secure = !proxyConfig.disableSecure
    val candidates = balancer.getDomainsForDc(dc).map { base -> base to "kws$dc.$base" }
    val started = System.nanoTime()
    val result = CfWebSocket.connectCfDomains(candidates, label, secure, Constants.WS_PATH, 10_000)
    if (result == null) return false
    val (ws, chosenDomain) = result
    logDebug("[$label] WS CONNECT DC$dc$mediaTag route=cf setup_ms=${(System.nanoTime() - started) / 1_000_000}")
    if (chosenDomain.isNotEmpty() && balancer.updateDomainForDc(dc, chosenDomain)) {
        logInfo("[$label] Switched active CF domain")
    }
    stats.connectionsCfProxy.incrementAndGet()
    try {
        currentCoroutineContext().ensureActive()
        ws.sendInit(relayInit)
        currentCoroutineContext().ensureActive()
    } catch (e: CancellationException) {
        ws.close()
        throw e
    } catch (e: Exception) {
        logWarn("[$label] CF proxy send init failed: $e")
        ws.close()
        return false
    }
    onEstablished?.invoke()
    bridgeWsReencrypt(io, ws, label, ctx, dc = dc, isMedia = isMedia, splitter = splitter)
    return true
}

private suspend fun tcpFallback(
    io: DuplexIo,
    dst: String,
    relayInit: ByteArray,
    label: String,
    ctx: CryptoCtx,
): Boolean {
    val key = dst to 443
    if (!TcpBackoff.canConnect(key)) {
        logDebug("[$label] TCP fallback to $dst:443 skipped (backoff or connecting)")
        return false
    }
    TcpBackoff.markConnecting(key)
    var remote: Socket? = null
    try {
        try {
            logInfo("[$label] TCP fallback to $dst:443")
            val s = Socket()
            remote = s
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(dst, 443), 10_000)
            s.soTimeout = 10_000
            val out = s.getOutputStream()
            out.write(relayInit)
            out.flush()
            s.soTimeout = 0
        } catch (e: Exception) {
            val delaySec = TcpBackoff.fail(key)
            logWarn("[$label] TCP fallback to $dst:443 failed: $e; retry in ${delaySec}s")
            try {
                remote?.close()
            } catch (_: Exception) {
            }
            return false
        }
        TcpBackoff.clear(key)
        stats.connectionsTcpFallback.incrementAndGet()
        bridgeTcpReencrypt(io, remote!!, label, ctx)
        return true
    } finally {
        TcpBackoff.doneConnecting(key)
    }
}

suspend fun bridgeWsReencrypt(
    io: DuplexIo,
    ws: RawWebSocket,
    label: String,
    ctx: CryptoCtx,
    dc: Int? = null,
    isMedia: Boolean = false,
    splitter: MsgSplitter? = null,
): WsBridgeResult {
    val dcTag = if (dc != null) "DC$dc${if (isMedia) "m" else ""}" else "DC?"
    val upBytes = AtomicLong()
    val downBytes = AtomicLong()
    val upPackets = AtomicLong()
    val downPackets = AtomicLong()
    val closeReason = AtomicReference("normal")
    val closing = java.util.concurrent.atomic.AtomicBoolean(false)
    val start = System.nanoTime()

    coroutineScope {
        val up: Job = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val chunk = io.read(65536)
                    if (chunk.isEmpty()) {
                        if (splitter != null) {
                            val tail = splitter.flush()
                            if (tail.isNotEmpty()) ws.send(tail[0])
                        }
                        break
                    }
                    val n = chunk.size
                    stats.bytesUp.addAndGet(n.toLong())
                    upBytes.addAndGet(n.toLong())
                    upPackets.incrementAndGet()
                    val plain = ctx.cltDec.update(chunk)
                    val encrypted = ctx.tgEnc.update(plain)
                    if (splitter != null) {
                        val parts = splitter.split(encrypted, plain)
                        if (parts.isEmpty()) continue
                        if (parts.size > 1) ws.sendBatch(parts) else ws.send(parts[0])
                    } else {
                        ws.send(encrypted)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!closing.get()) closeReason.compareAndSet("normal", "client: ${e.javaClass.simpleName}")
                logDebug("[$label] tcp->ws ended: $e")
            }
        }
        val down: Job = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val data = ws.recv()
                    if (data == null) {
                        closeReason.compareAndSet("normal", "upstream: ws_close")
                        break
                    }
                    val n = data.size
                    stats.bytesDown.addAndGet(n.toLong())
                    downBytes.addAndGet(n.toLong())
                    downPackets.incrementAndGet()
                    val plain = ctx.tgDec.update(data)
                    val out = ctx.cltEnc.update(plain)
                    io.write(out)
                    io.flush()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!closing.get()) closeReason.compareAndSet("normal", "upstream: ${e.javaClass.simpleName}")
                logDebug("[$label] ws->tcp ended: $e")
            }
        }
        try {
            select<Unit> {
                up.onJoin {}
                down.onJoin {}
            }
        } finally {
            closing.set(true)
            up.cancel()
            down.cancel()
            try {
                ws.close()
            } catch (_: Exception) {
            }
            try {
                io.close()
            } catch (_: Exception) {
            }
        }
    }
    val elapsed = (System.nanoTime() - start) / 1_000_000_000.0
    logInfo(
        "[$label] $dcTag WS session closed (${closeReason.get()}): " +
            "^${Constants.humanBytes(upBytes.get())} (${upPackets.get()} pkts) " +
            "v${Constants.humanBytes(downBytes.get())} (${downPackets.get()} pkts) in ${"%.1f".format(java.util.Locale.US, elapsed)}s"
    )
    return WsBridgeResult(downBytes.get(), closeReason.get(), elapsed)
}

suspend fun bridgeTcpReencrypt(io: DuplexIo, remote: Socket, label: String, ctx: CryptoCtx) {
    val remoteIn = BufferedInputStream(remote.getInputStream(), 65536)
    val remoteOut = BufferedOutputStream(remote.getOutputStream(), 65536)
    coroutineScope {
        val up: Job = launch(Dispatchers.IO) {
            try {
                while (true) {
                    val data = io.read(65536)
                    if (data.isEmpty()) break
                    stats.bytesUp.addAndGet(data.size.toLong())
                    val plain = ctx.cltDec.update(data)
                    val out = ctx.tgEnc.update(plain)
                    remoteOut.write(out)
                    remoteOut.flush()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logDebug("[$label] tcp forward up ended: $e")
            }
        }
        val down: Job = launch(Dispatchers.IO) {
            try {
                val buf = ByteArray(65536)
                while (true) {
                    val n = remoteIn.read(buf)
                    if (n < 0) break
                    val data = buf.copyOf(n)
                    stats.bytesDown.addAndGet(n.toLong())
                    val plain = ctx.tgDec.update(data)
                    val out = ctx.cltEnc.update(plain)
                    io.write(out)
                    io.flush()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logDebug("[$label] tcp forward down ended: $e")
            }
        }
        try {
            select<Unit> {
                up.onJoin {}
                down.onJoin {}
            }
        } finally {
            up.cancel()
            down.cancel()
            try {
                io.close()
            } catch (_: Exception) {
            }
            try {
                remote.close()
            } catch (_: Exception) {
            }
        }
    }
}

fun resetTcpBackoff() = TcpBackoff.reset()
