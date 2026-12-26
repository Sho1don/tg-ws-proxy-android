package io.sholdon.tgwsproxy.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs

object FakeTls {
    const val TLS_RECORD_HANDSHAKE = 0x16
    const val TLS_RECORD_CCS = 0x14
    const val TLS_RECORD_APPDATA = 0x17

    private const val TLS_VERSION_12 = 0x0303
    private const val TLS_VERSION_13 = 0x0304
    private const val CLIENT_RANDOM_OFFSET = 11
    private const val CLIENT_RANDOM_LEN = 32
    private const val SESSION_ID_OFFSET = 44
    private const val SESSION_ID_LEN = 32
    private const val TIMESTAMP_TOLERANCE = 120
    private const val TLS_APPDATA_MAX = 16384
    private const val EXT_SUPPORTED_VERSIONS = 0x002b
    private const val EXT_KEY_SHARE = 0x0033
    private const val GROUP_X25519 = 0x001d
    private const val GROUP_X25519MLKEM768 = 0x11ec
    private const val X25519_KEY_LEN = 32
    private const val MLKEM768_CIPHER_LEN = 1088
    private const val X25519MLKEM768_CLIENT_SHARE_LEN = 1216
    private const val CIPHER_AES_128_GCM = 0x1301
    private const val CIPHER_CHACHA20 = 0x1303
    private const val CIPHER_AES_256_GCM = 0x1302
    private val CIPHER_PREFERENCE = listOf(CIPHER_AES_128_GCM, CIPHER_CHACHA20, CIPHER_AES_256_GCM)
    private val CCS_FRAME = byteArrayOf(0x14, 0x03, 0x03, 0x00, 0x01, 0x01)
    private const val SERVER_RANDOM_OFFSET = 11
    private const val APPDATA_MIN = 64
    private const val FALLBACK_APPDATA_MIN = 64
    private const val FALLBACK_APPDATA_MAX = 160
    private const val PROFILE_PROBE_TIMEOUT_MS = 5000
    private val rng = SecureRandom()

    @Volatile
    private var profiledAppdataLen: Int? = null

    data class VerifiedHello(val clientRandom: ByteArray, val sessionId: ByteArray, val timestamp: Long)
    data class ClientHelloInfo(val cipherSuites: Set<Int> = emptySet(), val keyShares: Map<Int, Int> = emptyMap())

    private val EMPTY_INFO = ClientHelloInfo()

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    private fun u16(data: ByteArray, pos: Int): Int =
        ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)

    private fun putU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun constEq(a: ByteArray, aOff: Int, b: ByteArray, bOff: Int, len: Int): Boolean {
        if (a.size < aOff + len || b.size < bOff + len) return false
        var diff = 0
        for (i in 0 until len) diff = diff or (a[aOff + i].toInt() xor b[bOff + i].toInt())
        return diff == 0
    }

    fun verifyClientHello(data: ByteArray, secret: ByteArray): VerifiedHello? {
        val n = data.size
        if (n < 43) return null
        if ((data[0].toInt() and 0xFF) != TLS_RECORD_HANDSHAKE) return null
        if ((data[5].toInt() and 0xFF) != 0x01) return null
        val clientRandom = data.copyOfRange(CLIENT_RANDOM_OFFSET, CLIENT_RANDOM_OFFSET + CLIENT_RANDOM_LEN)
        val zeroed = data.copyOf()
        java.util.Arrays.fill(zeroed, CLIENT_RANDOM_OFFSET, CLIENT_RANDOM_OFFSET + CLIENT_RANDOM_LEN, 0)
        val expected = hmacSha256(secret, zeroed)
        if (!constEq(expected, 0, clientRandom, 0, 28)) return null
        var ts = 0L
        for (i in 0 until 4) {
            ts = ts or (((clientRandom[28 + i].toInt() xor expected[28 + i].toInt()) and 0xFF).toLong() shl (8 * i))
        }
        val now = System.currentTimeMillis() / 1000
        if (abs(now - ts) > TIMESTAMP_TOLERANCE) return null
        var sessionId = ByteArray(SESSION_ID_LEN)
        if (n >= SESSION_ID_OFFSET + SESSION_ID_LEN && (data[43].toInt() and 0xFF) == 0x20) {
            sessionId = data.copyOfRange(SESSION_ID_OFFSET, SESSION_ID_OFFSET + SESSION_ID_LEN)
        }
        return VerifiedHello(clientRandom, sessionId, ts)
    }

    fun parseClientHello(data: ByteArray): ClientHelloInfo {
        try {
            var pos = 5 + 4 + 2 + CLIENT_RANDOM_LEN
            pos += 1 + (data[pos].toInt() and 0xFF)
            val suitesLen = u16(data, pos)
            pos += 2
            val suitesEnd = pos + suitesLen
            if (suitesEnd > data.size) return EMPTY_INFO
            val suites = HashSet<Int>()
            var off = pos
            while (off + 1 < suitesEnd) {
                suites.add(u16(data, off))
                off += 2
            }
            pos = suitesEnd
            pos += 1 + (data[pos].toInt() and 0xFF)
            val extTotal = u16(data, pos)
            pos += 2
            val extEnd = minOf(pos + extTotal, data.size)
            val keyShares = HashMap<Int, Int>()
            while (pos + 4 <= extEnd) {
                val extType = u16(data, pos)
                val extLen = u16(data, pos + 2)
                pos += 4
                if (extType == EXT_KEY_SHARE && pos + 2 <= extEnd) {
                    val sharesEnd = minOf(pos + 2 + u16(data, pos), extEnd)
                    var s = pos + 2
                    while (s + 4 <= sharesEnd) {
                        val group = u16(data, s)
                        val keyLen = u16(data, s + 2)
                        s += 4 + keyLen
                        if (s <= sharesEnd && !keyShares.containsKey(group)) keyShares[group] = keyLen
                    }
                }
                pos += extLen
            }
            return ClientHelloInfo(suites, keyShares)
        } catch (_: Exception) {
            return EMPTY_INFO
        }
    }

    private fun selectCipherSuite(info: ClientHelloInfo): Int =
        CIPHER_PREFERENCE.firstOrNull { it in info.cipherSuites } ?: CIPHER_AES_128_GCM

    private fun x25519PublicKey(): ByteArray {
        val key = ByteArray(X25519_KEY_LEN)
        rng.nextBytes(key)
        key[X25519_KEY_LEN - 1] = (key[X25519_KEY_LEN - 1].toInt() and 0x7F).toByte()
        return key
    }

    private fun serverKeyShare(info: ClientHelloInfo): Pair<Int, ByteArray> {
        if (info.keyShares[GROUP_X25519MLKEM768] == X25519MLKEM768_CLIENT_SHARE_LEN) {
            val data = ByteArray(MLKEM768_CIPHER_LEN + X25519_KEY_LEN)
            rng.nextBytes(data)
            System.arraycopy(x25519PublicKey(), 0, data, MLKEM768_CIPHER_LEN, X25519_KEY_LEN)
            return GROUP_X25519MLKEM768 to data
        }
        return GROUP_X25519 to x25519PublicKey()
    }

    private fun appdataLen(): Int = profiledAppdataLen ?: (FALLBACK_APPDATA_MIN + rng.nextInt(FALLBACK_APPDATA_MAX - FALLBACK_APPDATA_MIN + 1))

    fun setProfiledAppdataLen(length: Int?) {
        profiledAppdataLen = if (length == null) null else length.coerceIn(APPDATA_MIN, TLS_APPDATA_MAX)
    }

    fun buildServerHello(
        secret: ByteArray,
        clientRandom: ByteArray,
        sessionId: ByteArray,
        info: ClientHelloInfo = EMPTY_INFO,
    ): ByteArray {
        val (group, keyExchange) = serverKeyShare(info)
        val extensions = ByteArrayOutputStream()
        putU16(extensions, EXT_SUPPORTED_VERSIONS)
        putU16(extensions, 2)
        putU16(extensions, TLS_VERSION_13)
        putU16(extensions, EXT_KEY_SHARE)
        putU16(extensions, 4 + keyExchange.size)
        putU16(extensions, group)
        putU16(extensions, keyExchange.size)
        extensions.write(keyExchange)

        val body = ByteArrayOutputStream()
        putU16(body, TLS_VERSION_12)
        body.write(ByteArray(32))
        body.write(sessionId.size)
        body.write(sessionId)
        putU16(body, selectCipherSuite(info))
        body.write(0x00)
        putU16(body, extensions.size())
        body.write(extensions.toByteArray())

        val message = ByteArrayOutputStream()
        message.write(0x02)
        val bodyBytes = body.toByteArray()
        message.write((bodyBytes.size ushr 16) and 0xFF)
        message.write((bodyBytes.size ushr 8) and 0xFF)
        message.write(bodyBytes.size and 0xFF)
        message.write(bodyBytes)

        val serverHelloRecord = ByteArrayOutputStream()
        serverHelloRecord.write(TLS_RECORD_HANDSHAKE)
        putU16(serverHelloRecord, TLS_VERSION_12)
        val msgBytes = message.toByteArray()
        putU16(serverHelloRecord, msgBytes.size)
        serverHelloRecord.write(msgBytes)

        val appLen = appdataLen()
        val appData = ByteArray(appLen)
        rng.nextBytes(appData)
        val appRecord = ByteArrayOutputStream()
        appRecord.write(TLS_RECORD_APPDATA)
        putU16(appRecord, TLS_VERSION_12)
        putU16(appRecord, appLen)
        appRecord.write(appData)

        val response = ByteArrayOutputStream()
        response.write(serverHelloRecord.toByteArray())
        response.write(CCS_FRAME)
        response.write(appRecord.toByteArray())
        val out = response.toByteArray()

        val hmacInput = ByteArray(clientRandom.size + out.size)
        System.arraycopy(clientRandom, 0, hmacInput, 0, clientRandom.size)
        System.arraycopy(out, 0, hmacInput, clientRandom.size, out.size)
        val serverRandom = hmacSha256(secret, hmacInput)
        System.arraycopy(serverRandom, 0, out, SERVER_RANDOM_OFFSET, 32)
        return out
    }

    fun firstAppdataRecordLen(data: ByteArray): Int? {
        var pos = 0
        while (pos + 5 <= data.size) {
            val rtype = data[pos].toInt() and 0xFF
            val recLen = u16(data, pos + 3)
            if (rtype == TLS_RECORD_APPDATA) return recLen
            if (rtype != TLS_RECORD_HANDSHAKE && rtype != TLS_RECORD_CCS) return 0
            pos += 5 + recLen
        }
        return null
    }

    fun probeAppdataLen(domain: String): Int? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROFILE_PROBE_TIMEOUT_MS.toLong())
        var socket: Socket? = null
        try {
            val raw = Socket()
            socket = raw
            val timeout = minOf(PROFILE_PROBE_TIMEOUT_MS, 5000)
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(domain, 443), timeout)
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1).toInt()
            raw.soTimeout = remaining
            val hello = buildProbeClientHello(domain)
            raw.getOutputStream().write(hello)
            raw.getOutputStream().flush()
            val input = BufferedInputStream(raw.getInputStream(), 16384)
            val flight = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val rem = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (rem <= 0) return null
                raw.soTimeout = rem.toInt()
                val n = input.read(buf)
                if (n < 0) return null
                flight.write(buf, 0, n)
                val len = firstAppdataRecordLen(flight.toByteArray()) ?: continue
                return if (len > 0) len else null
            }
        } catch (e: Exception) {
            ProxyLogger.warn("tg-mtproto-proxy", "Fake TLS profile: cannot probe $domain:443: $e")
            return null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun buildProbeClientHello(domain: String): ByteArray {
        val ext = ByteArrayOutputStream()

        val hostBytes = domain.toByteArray(Charsets.US_ASCII)
        val sniEntry = ByteArrayOutputStream().apply {
            putU16(this, hostBytes.size + 3)
            write(0x00)
            putU16(this, hostBytes.size)
            write(hostBytes)
        }.toByteArray()
        putU16(ext, 0x0000); putU16(ext, sniEntry.size); ext.write(sniEntry)

        putU16(ext, 0x000a); putU16(ext, 8); putU16(ext, 6); putU16(ext, 0x001d); putU16(ext, 0x0017); putU16(ext, 0x0018)

        putU16(ext, 0x000d); putU16(ext, 16); putU16(ext, 14)
        for (a in intArrayOf(0x0403, 0x0804, 0x0401, 0x0807, 0x0503, 0x0805, 0x0601)) putU16(ext, a)

        putU16(ext, 0x002b); putU16(ext, 3); ext.write(0x02); putU16(ext, TLS_VERSION_13)

        val keyShare = x25519PublicKey()
        putU16(ext, 0x0033); putU16(ext, 2 + 2 + 2 + keyShare.size)
        putU16(ext, 2 + 2 + keyShare.size)
        putU16(ext, GROUP_X25519); putU16(ext, keyShare.size); ext.write(keyShare)

        val alpnData = byteArrayOf(0x02, 'h'.code.toByte(), '2'.code.toByte())
        putU16(ext, 0x0010); putU16(ext, alpnData.size + 2); putU16(ext, alpnData.size); ext.write(alpnData)

        putU16(ext, 0x000b); putU16(ext, 2); ext.write(0x01); ext.write(0x00)

        val body = ByteArrayOutputStream()
        putU16(body, TLS_VERSION_12)
        val random = ByteArray(32); rng.nextBytes(random); body.write(random)
        body.write(32) 
        val session = ByteArray(32); rng.nextBytes(session); body.write(session)
        putU16(body, 6) 
        putU16(body, 0x1301); putU16(body, 0x1302); putU16(body, 0x1303)
        body.write(0x01); body.write(0x00) 
        val extBytes = ext.toByteArray()
        putU16(body, extBytes.size); body.write(extBytes)

        val hsBody = body.toByteArray()
        val handshake = ByteArrayOutputStream()
        handshake.write(0x01)
        handshake.write((hsBody.size ushr 16) and 0xFF)
        handshake.write((hsBody.size ushr 8) and 0xFF)
        handshake.write(hsBody.size and 0xFF)
        handshake.write(hsBody)

        val hs = handshake.toByteArray()
        val record = ByteArrayOutputStream()
        record.write(TLS_RECORD_HANDSHAKE)
        record.write(0x03); record.write(0x01)
        putU16(record, hs.size)
        record.write(hs)
        return record.toByteArray()
    }

    fun wrapTlsRecord(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 5 * ((data.size + TLS_APPDATA_MAX - 1) / TLS_APPDATA_MAX + 1))
        var offset = 0
        while (offset < data.size) {
            val n = minOf(TLS_APPDATA_MAX, data.size - offset)
            out.write(TLS_RECORD_APPDATA)
            out.write(0x03); out.write(0x03)
            putU16(out, n)
            out.write(data, offset, n)
            offset += n
        }
        return out.toByteArray()
    }

    suspend fun proxyToMaskingDomain(raw: SocketIo, initialData: ByteArray, domain: String, label: String) {
        var upstream: Socket? = null
        try {
            val up = Socket()
            upstream = up
            up.tcpNoDelay = true
            up.connect(InetSocketAddress(domain, 443), 10_000)
            ProxyLogger.debug("", "[$label] masking -> $domain:443")
            stats.connectionsMasked.incrementAndGet()
            val upIn = BufferedInputStream(up.getInputStream(), 16384)
            val upOut = up.getOutputStream()
            if (initialData.isNotEmpty()) {
                upOut.write(initialData)
                upOut.flush()
            }
            raw.setTimeout(0)
            up.soTimeout = 0
            val rawOut = raw
            coroutineScope {
                val a = launch(Dispatchers.IO) {
                    try {
                        while (true) {
                            val chunk = raw.read(16384)
                            if (chunk.isEmpty()) break
                            upOut.write(chunk)
                            upOut.flush()
                        }
                    } catch (_: Exception) {
                    } finally {
                        try {
                            up.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                val b = launch(Dispatchers.IO) {
                    try {
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = upIn.read(buf)
                            if (n < 0) break
                            rawOut.write(buf.copyOf(n))
                            rawOut.flush()
                        }
                    } catch (_: Exception) {
                    } finally {
                        try {
                            raw.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                joinAll(a, b)
            }
        } catch (e: Exception) {
            ProxyLogger.warn("tg-mtproto-proxy", "[$label] masking: cannot connect to $domain:443: $e")
            try {
                raw.close()
            } catch (_: Exception) {
            }
        } finally {
            try {
                upstream?.close()
            } catch (_: Exception) {
            }
        }
    }
}

object FakeTlsReplayCache {
    private const val WINDOW_MS = (2 * 120 + 1) * 1000L
    private const val MAX_SIZE = 65536
    private val entries = LinkedHashMap<String, Long>()

    @Synchronized
    fun firstSeen(clientRandom: ByteArray): Boolean {
        val now = System.nanoTime() / 1_000_000
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= now) it.remove() else break
        }
        val key = Base64.getEncoder().encodeToString(clientRandom)
        if (entries.containsKey(key)) return false
        if (entries.size >= MAX_SIZE) {
            val first = entries.entries.iterator()
            if (first.hasNext()) { first.next(); first.remove() }
        }
        entries[key] = now + WINDOW_MS
        return true
    }
}
