package io.sholdon.tgwsproxy.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.net.Socket

interface DuplexIo {
    fun read(max: Int): ByteArray
    fun readExact(n: Int): ByteArray
    fun write(data: ByteArray)
    fun flush()
    fun close()
    fun setTimeout(ms: Int) {}
}

class SocketIo(private val socket: Socket) : DuplexIo {
    private val input = BufferedInputStream(socket.getInputStream(), 65536)
    private val output = BufferedOutputStream(socket.getOutputStream(), 65536)

    override fun read(max: Int): ByteArray {
        val buf = ByteArray(max)
        val n = input.read(buf)
        return if (n <= 0) ByteArray(0) else buf.copyOf(n)
    }

    override fun readExact(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw EOFException("stream closed (${off}/$n)")
            off += r
        }
        return out
    }

    override fun write(data: ByteArray) {
        output.write(data)
    }

    override fun flush() {
        output.flush()
    }

    override fun close() {
        try {
            output.flush()
        } catch (_: Exception) {
        }
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    override fun setTimeout(ms: Int) {
        try {
            socket.soTimeout = ms
        } catch (_: Exception) {
        }
    }
}

class FakeTlsIo(private val raw: SocketIo) : DuplexIo {
    private val readBuf = ByteArray(65536)
    private var readBufStart = 0
    private var readBufEnd = 0
    private var readLeft = 0

    override fun read(max: Int): ByteArray {
        if (readBufStart < readBufEnd) {
            val n = minOf(max, readBufEnd - readBufStart)
            val out = readBuf.copyOfRange(readBufStart, readBufStart + n)
            readBufStart += n
            if (readBufStart >= readBufEnd) {
                readBufStart = 0
                readBufEnd = 0
            }
            return out
        }
        val payload = readTlsPayload()
        if (payload.isEmpty()) return payload
        if (payload.size > max) {
            System.arraycopy(payload, 0, readBuf, 0, payload.size)
            readBufStart = max
            readBufEnd = payload.size
            return payload.copyOfRange(0, max)
        }
        return payload
    }

    override fun readExact(n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val chunk = read(n - off)
            if (chunk.isEmpty()) throw EOFException("fake-tls stream closed (${off}/$n)")
            System.arraycopy(chunk, 0, out, off, chunk.size)
            off += chunk.size
        }
        return out
    }

    private fun readTlsPayload(): ByteArray {
        if (readLeft > 0) {
            val data = raw.read(minOf(readLeft, 65536))
            if (data.isEmpty()) return data
            readLeft -= data.size
            return data
        }
        while (true) {
            val hdr = try {
                raw.readExact(5)
            } catch (e: EOFException) {
                return ByteArray(0)
            }
            val rtype = hdr[0].toInt() and 0xFF
            val recLen = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
            if (rtype == FakeTls.TLS_RECORD_CCS) {
                if (recLen > 0) raw.readExact(recLen)
                continue
            }
            if (rtype != FakeTls.TLS_RECORD_APPDATA) return ByteArray(0)
            if (recLen == 0) continue
            val data = raw.read(minOf(recLen, 65536))
            if (data.isEmpty()) return data
            val remaining = recLen - data.size
            if (remaining > 0) readLeft = remaining
            return data
        }
    }

    override fun write(data: ByteArray) {
        raw.write(FakeTls.wrapTlsRecord(data))
    }

    override fun flush() = raw.flush()
    override fun close() = raw.close()
    override fun setTimeout(ms: Int) = raw.setTimeout(ms)
}
