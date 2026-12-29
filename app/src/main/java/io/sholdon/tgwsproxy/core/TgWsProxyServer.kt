package io.sholdon.tgwsproxy.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs

private data class HandshakeResult(
    val dc: Int,
    val isMedia: Boolean,
    val protoTag: ByteArray,
    val clientDecPrekeyIv: ByteArray,
)

class TgWsProxyServer(
    private val config: ProxyConfig,
    private val scope: CoroutineScope,
) {
    private val wsPool = WsPool(scope)
    private val workerPool = CfWorkerPool(scope)
    @Volatile
    private var cfH2Pool: CfH2Pool? = null

    private var serverSocket: ServerSocket? = null
    @Volatile
    private var stopping = false
    private var acceptJob: Job? = null
    private var statsJob: Job? = null
    private var refreshJob: Job? = null
    private var probeJob: Job? = null

    private val clientJobs: MutableSet<Job> = Collections.newSetFromMap(ConcurrentHashMap())
    private val clientSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    private val secretBytes: ByteArray = Constants.parseHex(config.secret)
    private val random = SecureRandom()

    private fun logD(msg: String) = ProxyLogger.debug("tg-mtproto-proxy", msg)
    private fun logI(msg: String) = ProxyLogger.info("tg-mtproto-proxy", msg)
    private fun logW(msg: String) = ProxyLogger.warn("tg-mtproto-proxy", msg)
    private fun logE(msg: String) = ProxyLogger.error("tg-mtproto-proxy", msg)

    fun start() {
        stopping = false
        resetTcpBackoff()
        DirectRouteHealth.reset()
        CfWebSocket.reset()
        wsPool.reset()
        workerPool.reset()
        cfWorkerPool = workerPool
        cfH2Pool = if (config.h2Enabled) CfH2Pool() else null

        FakeTls.setProfiledAppdataLen(null)
        if (config.fakeTlsDomain.isNotBlank()) {
            probeJob = scope.launch(Dispatchers.IO) {
                val len = FakeTls.probeAppdataLen(config.fakeTlsDomain)
                FakeTls.setProfiledAppdataLen(len)
                if (len == null) {
                    logW("Fake TLS profile unavailable, ServerHello uses random record sizes")
                } else {
                    logI("Fake TLS profile: first encrypted record $len bytes")
                }
            }
        }

        if (config.cfproxyUserDomains.isNotEmpty()) {
            balancer.updateDomainsList(config.cfproxyUserDomains)
        } else {
            balancer.updateDomainsList(CfDomains.DEFAULT_DOMAINS)
            if (config.checkUpdates) startCfproxyDomainRefresh()
        }

        logStartup()

        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(config.host, config.port))
        serverSocket = ss

        acceptJob = scope.launch(Dispatchers.IO) { acceptLoop() }
        statsJob = scope.launch(Dispatchers.IO) { statsLoop() }
        wsPool.warmup()
        workerPool.warmup()
    }

    suspend fun stop() {
        if (stopping) return
        stopping = true
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptJob?.cancel()
        statsJob?.cancel()
        refreshJob?.cancel()
        probeJob?.cancel()
        val jobs = clientJobs.toList()
        val sockets = clientSockets.toList()
        jobs.forEach { it.cancel() }
        sockets.forEach {
            try {
                it.close()
            } catch (_: Exception) {
            }
        }
        withTimeoutOrNull(2500) {
            try {
                jobs.joinAll()
            } catch (_: Exception) {
            }
            try {
                acceptJob?.join()
            } catch (_: Exception) {
            }
        }
        wsPool.reset()
        workerPool.reset()
        if (cfWorkerPool === workerPool) cfWorkerPool = null
        cfH2Pool?.close()
        cfH2Pool = null
    }

    private fun logStartup() {
        val linkHost = getLinkHost(config.host)
        val ftls = config.fakeTlsDomain
        val ddLink = "tg://proxy?server=$linkHost&port=${config.port}&secret=dd${config.secret}"
        val eeLink = if (ftls.isNotBlank()) {
            val hex = ftls.toByteArray(Charsets.US_ASCII).joinToString("") { "%02x".format(it) }
            "tg://proxy?server=$linkHost&port=${config.port}&secret=ee${config.secret}$hex"
        } else ""
        val lines = ArrayList<String>()
        lines.add("=".repeat(60))
        lines.add("  Telegram MTProto WS Bridge Proxy")
        lines.add("  Listening on   ${config.host}:${config.port}")
        lines.add("  Secret:        ${config.secret}")
        if (ftls.isNotBlank()) lines.add("  Fake TLS:      $ftls")
        lines.add("  Target DC IPs:")
        for (dc in config.dcIps.keys.sorted()) lines.add("    DC$dc: ${config.dcIps[dc]}")
        if (config.fallbackCfproxy) {
            val user = if (config.cfproxyUserDomains.isEmpty()) "auto" else config.cfproxyUserDomains.joinToString(", ")
            lines.add("  CF proxy:      enabled ($user)")
        }
        if (config.cfproxyWorkerDomains.isNotEmpty()) {
            lines.add("  CF worker:     enabled (${config.cfproxyWorkerDomains.joinToString(", ")})")
        }
        if (cfH2Pool != null) lines.add("  CF H2 media:   enabled")
        if (config.disableSecure) lines.add("  No secure:     enabled (port 80 for CF proxy/worker)")
        lines.add("  Route:         ${routeDescription()}")
        lines.add("=".repeat(60))
        lines.add("  Connect:")
        lines.add("    ${if (ftls.isNotBlank()) eeLink else ddLink}")
        lines.add("=".repeat(60))
        for (line in lines) logI(line)
    }

    private fun routeDescription(): String {
        if (config.autoRoute) {
            val parts = ArrayList<String>()
            val cfParts = listOf("worker", "cf", "h2").filter { it in config.autoRoutes }
            if (cfParts.isNotEmpty()) parts.add("${cfParts.joinToString("/")} (12s)")
            if ("ws" in config.autoRoutes) parts.add("WS")
            if ("tcp" in config.autoRoutes) parts.add("TCP")
            val prefix = if ("ws" in config.autoRoutes) "WS (ready) / " else ""
            return "auto: " + prefix + parts.joinToString(" -> ").ifEmpty { "no routes selected" }
        }
        return when (config.manualRoute) {
            "ws" -> "manual: WS pool"
            "cf" -> "manual: Cloudflare WebSocket"
            "h2" -> "manual: HTTP/2 for media, CF WS otherwise"
            "worker" -> "manual: Cloudflare Worker"
            "tcp" -> "manual: direct TCP"
            else -> "auto"
        }
    }

    private fun getLinkHost(host: String): String {
        if (host != "0.0.0.0") return host
        try {
            DatagramSocket().use { s ->
                s.connect(InetAddress.getByName("8.8.8.8"), 80)
                val addr = s.localAddress?.hostAddress
                if (!addr.isNullOrBlank()) return addr
            }
        } catch (_: Exception) {
        }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (!a.isLoopbackAddress && a.address.size == 4) return a.hostAddress ?: "127.0.0.1"
                }
            }
        } catch (_: Exception) {
        }
        return "127.0.0.1"
    }

    private fun startCfproxyDomainRefresh() {
        balancer.updateDomainsList(CfDomains.DEFAULT_DOMAINS)
        refreshJob = scope.launch(Dispatchers.IO) {
            refreshCfproxyDomains()
            while (isActive && !stopping) {
                delay(3_600_000)
                refreshCfproxyDomains()
            }
        }
    }

    private fun refreshCfproxyDomains() {
        if (config.cfproxyUserDomains.isNotEmpty()) return
        val raw = fetchDomainListEncoded()
        if (raw.isEmpty()) {
            logW("CF proxy domain refresh failed or empty response; keeping current domain pool")
            return
        }
        val pool = CfDomains.normalize(raw.map { CfDomains.decode(it) })
        if (pool.size >= 3) {
            balancer.updateDomainsList(pool)
            logI("CF proxy domain pool updated from GitHub (${pool.size} domains)")
        } else {
            logW(
                "Ignoring fetched CF proxy domains due to low-quality payload " +
                    "(total=${raw.size}, valid=${pool.size}, required>=3); keeping current domain pool"
            )
        }
    }

    private fun fetchDomainListEncoded(): List<String> {
        val suffix = (1..7).map { ('a' + random.nextInt(26)) }.joinToString("")
        val url = URL("$CFPROXY_DOMAINS_URL?$suffix")
        var conn: HttpsURLConnection? = null
        try {
            conn = url.openConnection() as HttpsURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.setRequestProperty("User-Agent", "tg-ws-proxy")
            if (conn.responseCode !in 200..299) {
                logW("Failed to fetch CF proxy domain list: HTTP ${conn.responseCode}")
                return emptyList()
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val sb = StringBuilder()
                val buf = CharArray(4096)
                while (true) {
                    val n = r.read(buf)
                    if (n < 0) break
                    sb.append(buf, 0, n)
                    if (sb.length > 512 * 1024) break
                }
                sb.toString()
            }
            return text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        } catch (e: Exception) {
            logW("Failed to fetch CF proxy domain list: $e")
            return emptyList()
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun acceptLoop() {
        while (!stopping) {
            val ss = serverSocket ?: break
            val client: Socket = try {
                withContext(Dispatchers.IO) { ss.accept() }
            } catch (e: Exception) {
                if (stopping) break
                logW("Listening socket error: $e; restarting in 1s")
                try {
                    ss.close()
                } catch (_: Exception) {
                }
                delay(1000)
                if (stopping) break
                try {
                    val ns = ServerSocket()
                    ns.reuseAddress = true
                    ns.bind(InetSocketAddress(config.host, config.port))
                    serverSocket = ns
                    logW("Server restored, listening on ${config.host}:${config.port}")
                } catch (e2: Exception) {
                    logE("Failed to restart server: $e2")
                    break
                }
                continue
            }
            if (stopping) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
                break
            }
            try {
                val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        handleClient(client)
                    } finally {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                clientSockets.add(client)
                clientJobs.add(job)
                job.invokeOnCompletion {
                    clientSockets.remove(client)
                    clientJobs.remove(job)
                }
                job.start()
            } catch (e: Exception) {
                try {
                    client.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun statsLoop() {
        while (!stopping) {
            delay(60_000)
            try {
                logI("stats: ${stats.summary()}")
                if (proxyConfig.verbose) cfH2Pool?.logStats()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        stats.connectionsTotal.incrementAndGet()
        stats.connectionsActive.incrementAndGet()
        var peerLabel = try {
            val a = socket.inetAddress?.hostAddress ?: "?"
            "$a:${socket.port}"
        } catch (_: Exception) {
            "?"
        }
        var rawIo: SocketIo? = null
        try {
            socket.tcpNoDelay = true
            try {
                socket.receiveBufferSize = config.bufferSize
                socket.sendBufferSize = config.bufferSize
            } catch (_: Exception) {
            }
            val raw = SocketIo(socket)
            rawIo = raw
            raw.setTimeout(10_000)

            if (config.proxyProtocol) {
                val ppText = try {
                    readLine(raw, 1024)
                } catch (e: Exception) {
                    null
                }
                if (ppText != null && ppText.startsWith("PROXY ")) {
                    val parts = ppText.split(" ")
                    if (parts.size >= 6) {
                        peerLabel = "${parts[2]}:${parts[4]}"
                    }
                    logD("[$peerLabel] PROXY protocol: $ppText")
                } else {
                    logD("[$peerLabel] expected PROXY header, got: ${ppText?.take(60) ?: ""}")
                }
            }

            val firstArr = raw.read(1)
            if (firstArr.isEmpty()) {
                logD("[$peerLabel] client disconnected before handshake")
                return
            }
            val firstByte = firstArr[0].toInt() and 0xFF
            val masking = config.fakeTlsDomain

            var handshake: ByteArray
            val clientIo: DuplexIo
            if (firstByte == FakeTls.TLS_RECORD_HANDSHAKE && masking.isNotBlank()) {
                val hdrRest = raw.readExact(4)
                val tlsHeader = ByteArray(5)
                tlsHeader[0] = firstByte.toByte()
                System.arraycopy(hdrRest, 0, tlsHeader, 1, 4)
                val recordLen = ((hdrRest[2].toInt() and 0xFF) shl 8) or (hdrRest[3].toInt() and 0xFF)
                val recordBody = raw.readExact(recordLen)
                val clientHello = tlsHeader + recordBody
                val tlsResult = FakeTls.verifyClientHello(clientHello, secretBytes)
                val replayed = tlsResult != null && !FakeTlsReplayCache.firstSeen(tlsResult.clientRandom)
                if (tlsResult == null || replayed) {
                    logD(
                        "[$peerLabel] Fake TLS ${if (replayed) "hello replayed" else "verify failed"} " +
                            "(size=${clientHello.size} rec=$recordLen) -> masking"
                    )
                    FakeTls.proxyToMaskingDomain(raw, clientHello, masking, peerLabel)
                    return
                }
                logD("[$peerLabel] Fake TLS handshake ok (ts=${tlsResult.timestamp})")
                raw.setTimeout(10_000)
                val info = FakeTls.parseClientHello(clientHello)
                val serverHello = FakeTls.buildServerHello(secretBytes, tlsResult.clientRandom, tlsResult.sessionId, info)
                delay(8L + random.nextInt(17).toLong())
                raw.write(serverHello)
                raw.flush()
                val tlsStream = FakeTlsIo(raw)
                clientIo = tlsStream
                handshake = try {
                    tlsStream.readExact(Constants.HANDSHAKE_LEN)
                } catch (e: Exception) {
                    logD("[$peerLabel] incomplete obfs2 init inside TLS")
                    return
                }
            } else if (masking.isNotBlank()) {
                logD("[$peerLabel] non-TLS byte 0x%02X -> HTTP redirect".format(firstByte))
                val redirect = "HTTP/1.1 301 Moved Permanently\r\n" +
                    "Location: https://$masking/\r\n" +
                    "Content-Length: 0\r\n" +
                    "Connection: close\r\n\r\n"
                raw.write(redirect.toByteArray(Charsets.US_ASCII))
                raw.flush()
                return
            } else {
                val rest = try {
                    raw.readExact(Constants.HANDSHAKE_LEN - 1)
                } catch (e: Exception) {
                    logD("[$peerLabel] client disconnected before handshake")
                    return
                }
                handshake = ByteArray(Constants.HANDSHAKE_LEN)
                handshake[0] = firstByte.toByte()
                System.arraycopy(rest, 0, handshake, 1, rest.size)
                clientIo = raw
            }
            raw.setTimeout(0)

            val result = tryHandshake(handshake, secretBytes)
            if (result == null) {
                stats.connectionsBad.incrementAndGet()
                logW("[$peerLabel] bad handshake (wrong secret or proto)")
                try {
                    raw.setTimeout(10_000)
                    var remaining = 64 * 1024
                    while (remaining > 0) {
                        val chunk = clientIo.read(minOf(4096, remaining))
                        if (chunk.isEmpty()) break
                        remaining -= chunk.size
                    }
                } catch (_: Exception) {
                }
                return
            }

            var dc = result.dc
            val isTestDc = config.forceTestDc || dc >= 10_000
            if (dc >= 10_000) {
                logI("[$peerLabel] test DC$dc -> DC${dc - 10_000}")
                dc -= 10_000
            }
            val protoTag = result.protoTag
            val protoInt = when {
                protoTag.contentEquals(Constants.PROTO_TAG_ABRIDGED) -> Constants.PROTO_ABRIDGED_INT
                protoTag.contentEquals(Constants.PROTO_TAG_INTERMEDIATE) -> Constants.PROTO_INTERMEDIATE_INT
                else -> Constants.PROTO_PADDED_INTERMEDIATE_INT
            }
            val isMedia = result.isMedia
            val dcIdx = if (isMedia) -dc else dc
            logD(
                "[$peerLabel] handshake ok: DC$dc${if (isMedia) " media" else ""} " +
                    "proto=0x${"%08X".format(protoInt)}"
            )

            val relayInit = generateRelayInit(protoTag, dcIdx)
            val ctx = buildCryptoCtx(result.clientDecPrekeyIv, secretBytes, relayInit)
            val mediaTag = if (isMedia) " media" else ""

            val splitter = runCatching { MsgSplitter(protoInt) }.getOrNull()
            val mode = if (proxyConfig.autoRoute) {
                "auto(${proxyConfig.autoRoutes.joinToString(",")})"
            } else {
                proxyConfig.manualRoute
            }
            logD("[$peerLabel] DC$dc$mediaTag route mode=$mode")
            val ok = when (mode) {
                "ws" -> tryWsPoolRoute(clientIo, relayInit, peerLabel, dc, isTestDc, isMedia, ctx, splitter, waitMs = 3000)
                "cf" -> tryCfWebSocketRoute(clientIo, relayInit, peerLabel, dc, isTestDc, isMedia, ctx, splitter)
                "h2" -> tryH2Route(clientIo, relayInit, peerLabel, dc, isTestDc, isMedia, ctx, splitter, cfH2Pool, protoTag)
                "worker" -> tryWorkerRoute(clientIo, relayInit, peerLabel, dc, isTestDc, isMedia, ctx)
                "tcp" -> tryTcpFallback(clientIo, relayInit, peerLabel, dc, isTestDc, ctx)
                else -> tryAutoRoute(
                    clientIo, relayInit, peerLabel, dc, isTestDc, isMedia, mediaTag,
                    ctx, splitter, protoTag
                )
            }
            if (ok) logI("[$peerLabel] DC$dc$mediaTag session closed")
            else logW("[$peerLabel] DC$dc$mediaTag no route available")
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            logW("[$peerLabel] timeout during handshake")
        } catch (e: EOFException) {
            logD("[$peerLabel] client disconnected")
        } catch (e: SocketException) {
            if (!stopping) logD("[$peerLabel] connection reset: $e")
        } catch (e: IOException) {
            logE("[$peerLabel] unexpected OS error: $e")
        } catch (e: Exception) {
            logE("[$peerLabel] unexpected: $e")
        } finally {
            stats.connectionsActive.decrementAndGet()
            try {
                rawIo?.close()
            } catch (_: Exception) {
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun acquirePooledWs(
        dc: Int,
        isMedia: Boolean,
        isTestDc: Boolean,
        waitMs: Long,
    ): RawWebSocket? {
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        while (true) {
            val ws = wsPool.get(dc, isMedia, isTestDc)
            if (ws != null) return ws
            if (System.nanoTime() >= deadline) return null
            delay(150)
        }
    }

    private suspend fun tryWsPoolRoute(
        io: DuplexIo,
        relayInit: ByteArray,
        label: String,
        dc: Int,
        isTestDc: Boolean,
        isMedia: Boolean,
        ctx: CryptoCtx,
        splitter: MsgSplitter?,
        waitMs: Long = 0L,
    ): Boolean {
        val mediaTag = if (isMedia) " media" else ""
        val ws = acquirePooledWs(dc, isMedia, isTestDc, waitMs)
        if (ws == null) {
            logI("[$label] DC$dc$mediaTag WS pool unavailable")
            return false
        }
        logI("[$label] DC$dc$mediaTag -> WS pool hit")
        stats.connectionsWs.incrementAndGet()
        try {
            currentCoroutineContext().ensureActive()
            ws.sendInit(relayInit)
        } catch (e: CancellationException) {
            ws.close()
            throw e
        } catch (e: Exception) {
            logW("[$label] DC$dc$mediaTag WS init failed: $e")
            ws.close()
            DirectRouteHealth.report(WsBridgeResult(0L, "upstream: init", 0.0))
            return false
        }
        val result = bridgeWsReencrypt(io, ws, label, ctx, dc = dc, isMedia = isMedia, splitter = splitter)
        DirectRouteHealth.report(result)
        return true
    }

    private suspend fun tryAutoRoute(
        io: DuplexIo,
        relayInit: ByteArray,
        label: String,
        dc: Int,
        isTestDc: Boolean,
        isMedia: Boolean,
        mediaTag: String,
        ctx: CryptoCtx,
        splitter: MsgSplitter?,
        protoTag: ByteArray?,
    ): Boolean {
        val allowed = proxyConfig.autoRoutes.toSet()
        val cfAllowed = allowed.any { it == "worker" || it == "h2" || it == "cf" }
        val skipWs = cfAllowed && !DirectRouteHealth.allow()
        if ("ws" in allowed && !skipWs && wsPool.hasReady(dc, isMedia, isTestDc)) {
            if (tryWsPoolRoute(io, relayInit, label, dc, isTestDc, isMedia, ctx, splitter, waitMs = 0L)) {
                return true
            }
            logI("[$label] DC$dc$mediaTag WS pool failed")
        }
        if (cfAllowed) {
            val established = CompletableDeferred<Unit>()
            val failed = CompletableDeferred<Unit>()
            val cfJob = scope.launch(Dispatchers.IO) {
                var ok = false
                try {
                    ok = doCfRoutes(
                        io, relayInit, label, dc, isTestDc, isMedia, ctx, splitter,
                        cfH2Pool, protoTag,
                        allowWorker = "worker" in allowed,
                        allowH2 = "h2" in allowed,
                        allowCfWs = "cf" in allowed,
                    ) { established.complete(Unit) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logW("[$label] CF route error: $e")
                } finally {
                    if (!ok) failed.complete(Unit)
                }
            }
            val started = withTimeoutOrNull(CF_FIRST_TIMEOUT_MS) {
                select<Boolean> {
                    established.onAwait { true }
                    failed.onAwait { false }
                }
            }
            if (started == true) {
                try {
                    cfJob.join()
                } finally {
                    if (!cfJob.isCompleted) cfJob.cancel()
                }
                return true
            }
            cfJob.cancel()
            logI("[$label] DC$dc$mediaTag CF unavailable")
        } else {
            logD("[$label] DC$dc$mediaTag CF stage disabled")
        }
        if ("ws" in allowed) {
            if (tryWsPoolRoute(io, relayInit, label, dc, isTestDc, isMedia, ctx, splitter, waitMs = 1000L)) {
                return true
            }
            logI("[$label] DC$dc$mediaTag WS unavailable")
        } else {
            logD("[$label] DC$dc$mediaTag WS disabled")
        }
        if ("tcp" in allowed) {
            logI("[$label] DC$dc$mediaTag TCP fallback")
            return tryTcpFallback(io, relayInit, label, dc, isTestDc, ctx)
        }
        logW("[$label] DC$dc$mediaTag no enabled route succeeded")
        return false
    }

    private fun readLine(io: DuplexIo, max: Int): String? {
        val out = java.io.ByteArrayOutputStream()
        while (out.size() < max) {
            val b = io.read(1)
            if (b.isEmpty()) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b[0].toInt() == '\n'.code) break
            if (b[0].toInt() != '\r'.code) out.write(b[0].toInt())
        }
        return out.toString("UTF-8").trim()
    }

    private fun tryHandshake(handshake: ByteArray, secret: ByteArray): HandshakeResult? {
        if (handshake.size < Constants.HANDSHAKE_LEN) return null
        val decPrekeyAndIv = handshake.copyOfRange(Constants.SKIP_LEN, Constants.SKIP_LEN + Constants.PREKEY_LEN + Constants.IV_LEN)
        val decPrekey = decPrekeyAndIv.copyOfRange(0, Constants.PREKEY_LEN)
        val decIv = decPrekeyAndIv.copyOfRange(Constants.PREKEY_LEN, Constants.PREKEY_LEN + Constants.IV_LEN)
        val decKey = MessageDigest.getInstance("SHA-256").digest(decPrekey + secret)
        val decrypted = AesCtr(decKey, decIv).update(handshake)
        val protoTag = decrypted.copyOfRange(Constants.PROTO_TAG_POS, Constants.PROTO_TAG_POS + 4)
        if (!protoTag.contentEquals(Constants.PROTO_TAG_ABRIDGED) &&
            !protoTag.contentEquals(Constants.PROTO_TAG_INTERMEDIATE) &&
            !protoTag.contentEquals(Constants.PROTO_TAG_SECURE)
        ) return null
        val dcIdx = ((decrypted[Constants.DC_IDX_POS].toInt() and 0xFF) or
            ((decrypted[Constants.DC_IDX_POS + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
        return HandshakeResult(abs(dcIdx), dcIdx < 0, protoTag, decPrekeyAndIv)
    }

    private fun generateRelayInit(protoTag: ByteArray, dcIdx: Int): ByteArray {
        val rnd = ByteArray(Constants.HANDSHAKE_LEN)
        while (true) {
            random.nextBytes(rnd)
            if ((rnd[0].toInt() and 0xFF) in Constants.RESERVED_FIRST_BYTES) continue
            if (Constants.RESERVED_STARTS.any { Constants.startsWith(rnd, it) }) continue
            var zeroContinue = true
            for (i in 4 until 8) if (rnd[i].toInt() != 0) zeroContinue = false
            if (zeroContinue) continue
            break
        }
        val encKey = rnd.copyOfRange(Constants.SKIP_LEN, Constants.SKIP_LEN + Constants.PREKEY_LEN)
        val encIv = rnd.copyOfRange(Constants.SKIP_LEN + Constants.PREKEY_LEN, Constants.SKIP_LEN + Constants.PREKEY_LEN + Constants.IV_LEN)
        val encryptedFull = AesCtr(encKey, encIv).update(rnd.copyOf())
        val tailPlain = ByteArray(8)
        System.arraycopy(protoTag, 0, tailPlain, 0, 4)
        tailPlain[4] = (dcIdx and 0xFF).toByte()
        tailPlain[5] = ((dcIdx shr 8) and 0xFF).toByte()
        tailPlain[6] = (random.nextInt(256)).toByte()
        tailPlain[7] = (random.nextInt(256)).toByte()
        for (i in 0 until 8) {
            val keystream = (encryptedFull[56 + i].toInt() xor rnd[56 + i].toInt())
            rnd[56 + i] = (tailPlain[i].toInt() xor keystream).toByte()
        }
        return rnd
    }

    private fun buildCryptoCtx(clientDecPrekeyIv: ByteArray, secret: ByteArray, relayInit: ByteArray): CryptoCtx {
        fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
        val cltDecKey = sha256(clientDecPrekeyIv.copyOfRange(0, 32) + secret)
        val cltDecIv = clientDecPrekeyIv.copyOfRange(32, 48)
        val cltDec = AesCtr(cltDecKey, cltDecIv)
        cltDec.advance(64)

        val cltEncPrekeyIv = clientDecPrekeyIv.reversedArray()
        val cltEncKey = sha256(cltEncPrekeyIv.copyOfRange(0, 32) + secret)
        val cltEncIv = cltEncPrekeyIv.copyOfRange(32, 48)
        val cltEnc = AesCtr(cltEncKey, cltEncIv)

        val relayEncKey = relayInit.copyOfRange(Constants.SKIP_LEN, Constants.SKIP_LEN + Constants.PREKEY_LEN)
        val relayEncIv = relayInit.copyOfRange(Constants.SKIP_LEN + Constants.PREKEY_LEN, Constants.SKIP_LEN + Constants.PREKEY_LEN + Constants.IV_LEN)
        val tgEnc = AesCtr(relayEncKey, relayEncIv)
        tgEnc.advance(64)

        val relayDecPrekeyIv = relayInit.copyOfRange(Constants.SKIP_LEN, Constants.SKIP_LEN + Constants.PREKEY_LEN + Constants.IV_LEN).reversedArray()
        val relayDecKey = relayDecPrekeyIv.copyOfRange(0, 32)
        val relayDecIv = relayDecPrekeyIv.copyOfRange(32, 48)
        val tgDec = AesCtr(relayDecKey, relayDecIv)

        return CryptoCtx(cltDec, cltEnc, tgEnc, tgDec)
    }

    companion object {
        private const val CFPROXY_DOMAINS_URL =
            "https://raw.githubusercontent.com/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt"
    }
}
