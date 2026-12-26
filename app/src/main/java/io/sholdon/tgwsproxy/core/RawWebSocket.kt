package io.sholdon.tgwsproxy.core

import android.os.Build
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

class WsHandshakeError(
    val statusCode: Int,
    val statusLine: String,
) : IOException("HTTP $statusCode: $statusLine")

object TlsUtil {
    private val sslContext: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply { init(null, null, null) }
    }

    fun connectTls(
        raw: Socket,
        tlsName: String,
        verifyHostname: Boolean,
        timeoutMs: Int,
        alpn: List<String>? = null,
    ): SSLSocket {
        val factory = sslContext.socketFactory
        val ssl = factory.createSocket(raw, tlsName, raw.port, true) as SSLSocket
        try {
            val params = ssl.sslParameters
            if (verifyHostname) {
                params.endpointIdentificationAlgorithm = "HTTPS"
            } else {
                params.endpointIdentificationAlgorithm = null
            }
            try {
                params.serverNames = listOf(SNIHostName(tlsName))
            } catch (_: Exception) {
            }
            if (alpn != null && Build.VERSION.SDK_INT >= 29) {
                try {
                    params.applicationProtocols = alpn.toTypedArray()
                } catch (_: Exception) {
                }
            }
            ssl.sslParameters = params
            ssl.soTimeout = timeoutMs
            ssl.startHandshake()
            ssl.soTimeout = 0
            return ssl
        } catch (e: Exception) {
            try {
                ssl.close()
            } catch (_: Exception) {
            }
            try {
                raw.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }
}

class RawWebSocket private constructor(
    private val socket: Socket,
    input: InputStream,
    output: OutputStream,
) {
    private val input = BufferedInputStream(input, 65536)
    private val output = BufferedOutputStream(output, 65536)
    private val writeLock = Any()
    private val random = SecureRandom()
    private val frag = ByteArrayOutputStream()

    @Volatile
    var closed: Boolean = false
        private set

    val isClosed: Boolean get() = closed || socket.isClosed

    fun probeIdle(): Boolean {
        if (isClosed) return false
        val oldTimeout = try {
            socket.soTimeout
        } catch (_: Exception) {
            0
        }
        return try {
            socket.soTimeout = 1
            input.mark(8)
            val b = input.read()
            if (b < 0) {
                false
            } else {
                input.reset()
                true
            }
        } catch (_: SocketTimeoutException) {
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                if (!socket.isClosed) socket.soTimeout = oldTimeout
            } catch (_: Exception) {
            }
        }
    }

    fun sendInit(data: ByteArray) {
        try {
            send(data)
        } catch (e: Exception) {
            closed = true
            abort()
            throw e
        }
    }

    fun send(data: ByteArray) {
        if (closed) throw IOException("WebSocket closed")
        val frame = buildFrame(OP_BINARY, data)
        synchronized(writeLock) {
            output.write(frame)
            output.flush()
        }
    }

    fun sendBatch(parts: List<ByteArray>) {
        if (closed) throw IOException("WebSocket closed")
        synchronized(writeLock) {
            for (part in parts) output.write(buildFrame(OP_BINARY, part))
            output.flush()
        }
    }

    fun recv(): ByteArray? {
        while (!closed) {
            val (opcode, payload, fin) = try {
                readFrame()
            } catch (e: EOFException) {
                closed = true
                return null
            }
            when (opcode) {
                OP_CLOSE -> {
                    closed = true
                    try {
                        val reply = if (payload.size >= 2) payload.copyOfRange(0, 2) else ByteArray(0)
                        synchronized(writeLock) {
                            output.write(buildFrame(OP_CLOSE, reply))
                            output.flush()
                        }
                    } catch (_: Exception) {
                    }
                    return null
                }
                OP_PING -> {
                    try {
                        synchronized(writeLock) {
                            output.write(buildFrame(OP_PONG, payload))
                            output.flush()
                        }
                    } catch (_: Exception) {
                    }
                }
                OP_PONG -> {}
                OP_CONT, 0x1, OP_BINARY -> {
                    if (fin && frag.size() == 0) return payload
                    frag.write(payload)
                    if (frag.size() > MAX_MESSAGE_LEN) {
                        throw IOException("WS message too large: ${frag.size()} bytes")
                    }
                    if (fin) {
                        val message = frag.toByteArray()
                        frag.reset()
                        return message
                    }
                }
            }
        }
        return null
    }

    private fun readFrame(): Triple<Int, ByteArray, Boolean> {
        val hdr = readExact(input, 2)
        val fin = (hdr[0].toInt() and 0x80) != 0
        val opcode = hdr[0].toInt() and 0x0F
        var length = (hdr[1].toInt() and 0x7F).toLong()
        if (length == 126L) {
            val ext = readExact(input, 2)
            length = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (length == 127L) {
            val ext = readExact(input, 8)
            length = 0
            for (b in ext) length = (length shl 8) or (b.toLong() and 0xFF)
        }
        if (length > MAX_MESSAGE_LEN) throw IOException("WS frame too large: $length bytes")
        val masked = (hdr[1].toInt() and 0x80) != 0
        val maskKey = if (masked) readExact(input, 4) else null
        val payload = readExact(input, length.toInt())
        if (maskKey != null) xorMaskInPlace(payload, maskKey)
        return Triple(opcode, payload, fin)
    }

    fun close() {
        if (!closed) {
            closed = true
            try {
                synchronized(writeLock) {
                    output.write(buildFrame(OP_CLOSE, ByteArray(0)))
                    output.flush()
                }
            } catch (_: Exception) {
            }
        }
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun abort() {
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    private fun buildFrame(opcode: Int, data: ByteArray): ByteArray {
        val length = data.size
        val out = ByteArrayOutputStream(length + 14)
        out.write(0x80 or opcode)
        when {
            length < 126 -> out.write(0x80 or length)
            length < 65536 -> {
                out.write(0x80 or 126)
                out.write((length ushr 8) and 0xFF)
                out.write(length and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                var l = length.toLong()
                val b = ByteArray(8)
                for (i in 7 downTo 0) {
                    b[i] = (l and 0xFF).toByte()
                    l = l ushr 8
                }
                out.write(b)
            }
        }
        val maskKey = ByteArray(4)
        random.nextBytes(maskKey)
        out.write(maskKey)
        val masked = data.copyOf()
        xorMaskInPlace(masked, maskKey)
        out.write(masked)
        return out.toByteArray()
    }

    companion object {
        const val OP_CONT = 0x0
        const val OP_BINARY = 0x2
        const val OP_CLOSE = 0x8
        const val OP_PING = 0x9
        const val OP_PONG = 0xA
        const val MAX_MESSAGE_LEN = 16 * 1024 * 1024

        private fun readExact(input: InputStream, n: Int): ByteArray {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = input.read(buf, off, n - off)
                if (r < 0) throw EOFException("ws: stream ended (${off}/$n)")
                off += r
            }
            return buf
        }

        private fun xorMaskInPlace(data: ByteArray, mask: ByteArray) {
            for (i in data.indices) {
                data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
        }

        private fun readLine(input: BufferedInputStream, deadlineNanos: Long): String? {
            val out = ByteArrayOutputStream(64)
            while (true) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                if (remaining <= 0) throw SocketTimeoutException("ws: response timeout")
                val b = input.read()
                if (b < 0) {
                    if (out.size() == 0) return null
                    break
                }
                if (b == '\n'.code) break
                if (b == '\r'.code) continue
                out.write(b)
                if (out.size() > 8192) break
            }
            return out.toString("UTF-8")
        }

        fun connect(
            host: String,
            domain: String,
            timeoutMs: Long = 10_000,
            path: String = Constants.WS_PATH,
            sni: String? = null,
            secure: Boolean = true,
            bufferSize: Int = 256 * 1024,
        ): RawWebSocket {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            val port = if (secure) 443 else 80
            val raw = Socket()
            var socket: Socket = raw
            try {
                val connectTimeout = minOf(timeoutMs, 10_000L).toInt().coerceAtLeast(1)
                raw.tcpNoDelay = true
                try {
                    raw.receiveBufferSize = bufferSize
                    raw.sendBufferSize = bufferSize
                } catch (_: Exception) {
                }
                raw.connect(InetSocketAddress(host, port), connectTimeout)

                if (secure) {
                    val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1).toInt()
                    val tlsName = sni ?: domain
                    socket = TlsUtil.connectTls(raw, tlsName, verifyHostname = sni == null, timeoutMs = remaining)
                    try {
                        socket.receiveBufferSize = bufferSize
                        socket.sendBufferSize = bufferSize
                    } catch (_: Exception) {
                    }
                }

                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remaining <= 0) throw SocketTimeoutException("ws: timeout before upgrade")
                socket.soTimeout = remaining.toInt()

                val input = BufferedInputStream(socket.getInputStream(), 65536)
                val output = BufferedOutputStream(socket.getOutputStream(), 65536)

                val keyBytes = ByteArray(16)
                SecureRandom().nextBytes(keyBytes)
                val wsKey = Base64.getEncoder().encodeToString(keyBytes)
                val request = "GET $path HTTP/1.1\r\n" +
                    "Host: $domain\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $wsKey\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "Sec-WebSocket-Protocol: binary\r\n\r\n"
                output.write(request.toByteArray(Charsets.UTF_8))
                output.flush()

                val lines = ArrayList<String>()
                while (true) {
                    val rem = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (rem <= 0) throw SocketTimeoutException("ws: upgrade timeout")
                    socket.soTimeout = rem.toInt()
                    val line = readLine(input, deadline) ?: break
                    if (line.isEmpty()) break
                    lines.add(line)
                }
                if (lines.isEmpty()) throw WsHandshakeError(0, "empty response")
                val first = lines[0]
                val parts = first.split(" ", limit = 3)
                val statusCode = parts.getOrNull(1)?.toIntOrNull() ?: 0
                if (statusCode == 101) {
                    socket.soTimeout = 0
                    return RawWebSocket(socket, input, output)
                }
                throw WsHandshakeError(statusCode, first)
            } catch (e: Exception) {
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                try {
                    raw.close()
                } catch (_: Exception) {
                }
                throw e
            }
        }
    }
}
