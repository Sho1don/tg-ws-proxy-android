package io.sholdon.tgwsproxy.core

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket

class H2ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)
class H2TimeoutException(message: String, cause: Throwable? = null) : IOException(message, cause)
class H2BufferExceededException(message: String) : IOException(message)

private const val FRAME_DATA = 0x0
private const val FRAME_HEADERS = 0x1
private const val FRAME_PRIORITY = 0x2
private const val FRAME_RST_STREAM = 0x3
private const val FRAME_SETTINGS = 0x4
private const val FRAME_PUSH_PROMISE = 0x5
private const val FRAME_PING = 0x6
private const val FRAME_GOAWAY = 0x7
private const val FRAME_WINDOW_UPDATE = 0x8
private const val FRAME_CONTINUATION = 0x9

private const val FLAG_END_STREAM = 0x1
private const val FLAG_ACK = 0x1
private const val FLAG_END_HEADERS = 0x4
private const val FLAG_PADDED = 0x8
private const val FLAG_PRIORITY = 0x20

private const val ERROR_CANCEL = 0x8

private const val STREAM_RECEIVE_WINDOW = 256 * 1024
private const val CONNECTION_RECEIVE_WINDOW = 4 * 1024 * 1024
private const val IO_BATCH_SIZE = 64 * 1024
private const val DEFAULT_MAX_FRAME_SIZE = 16384
private const val MAX_FRAME_SIZE_LIMIT = 16777215
private const val WAIT_SLICE_NANOS = 50_000_000L

internal class H2Chunk(val data: ByteArray, val flowLen: Int)

internal class H2Stream(
    val id: Int,
    var sendWindow: Long,
    val onResponseStarted: (() -> Unit)?,
) {
    var headers: Map<String, String>? = null
    var status: Int = 0
    val chunks = ArrayDeque<H2Chunk>()
    var ended: Boolean = false
    var remoteReset: Boolean = false
    var localReset: Boolean = false
    var localEnded: Boolean = false
    var closed: Boolean = false
    var error: Throwable? = null
    var consumedCredit: Int = 0
}

class H2ResponseStream internal constructor(
    private val connection: H2Connection,
    internal val stream: H2Stream,
    val status: Int,
    val headers: Map<String, String>,
    private val timeoutMs: Long,
) {
    private var released = false

    suspend fun readChunk(): ByteArray? = connection.readChunk(stream, timeoutMs)

    fun release() {
        if (!released) {
            released = true
            connection.releaseStream(stream)
        }
    }
}

class H2Connection private constructor(
    private val host: String,
    private val socket: SSLSocket,
    input: InputStream,
    output: OutputStream,
    private val maxStreams: Int,
) {
    private val input = BufferedInputStream(input, 65536)
    private val output = BufferedOutputStream(output, 65536)
    private val lock = Any()
    private val writeLock = Any()
    private val encoder = HpackEncoder()
    private val decoder = HpackDecoder()

    private val streams = HashMap<Int, H2Stream>()
    private var nextStreamId = 1
    private var settingsReceived = false
    private var peerMaxConcurrentStreams = Int.MAX_VALUE
    private var peerInitialWindowSize = 65535L
    private var peerMaxFrameSize = DEFAULT_MAX_FRAME_SIZE
    private var connectionSendWindow = 65535L
    @Volatile
    private var error: Throwable? = null

    private val continuationBuf = ByteArrayOutputStream()
    private var continuationStreamId = 0
    private var continuationEndStream = false

    private var readerThread: Thread? = null

    companion object {
        fun connect(
            host: String,
            port: Int = 443,
            connectTimeoutMs: Int = 8000,
            maxStreams: Int = 64,
        ): H2Connection {
            if (Build.VERSION.SDK_INT < 29) {
                throw IOException("HTTP/2 ALPN requires Android 10+")
            }
            val raw = Socket()
            try {
                raw.tcpNoDelay = true
                raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
                val ssl = TlsUtil.connectTls(
                    raw = raw,
                    tlsName = host,
                    verifyHostname = true,
                    timeoutMs = connectTimeoutMs,
                    alpn = listOf("h2"),
                )
                val proto = try {
                    ssl.applicationProtocol
                } catch (_: Exception) {
                    null
                }
                if (proto != "h2") {
                    try {
                        ssl.close()
                    } catch (_: Exception) {
                    }
                    throw IOException("CF origin did not negotiate h2")
                }
                val conn = H2Connection(host, ssl, ssl.inputStream, ssl.outputStream, maxStreams)
                conn.start()
                return conn
            } catch (e: Exception) {
                try {
                    raw.close()
                } catch (_: Exception) {
                }
                throw (if (e is IOException) e else IOException(e.message ?: e.toString(), e))
            }
        }
    }

    fun isFailed(): Boolean = error != null

    private fun start() {
        val preface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val settings = ByteArray(12)
        putSetting(settings, 0, 0x2, 0) 
        putSetting(settings, 6, 0x4, STREAM_RECEIVE_WINDOW) 
        val out = ByteArrayOutputStream()
        out.write(preface)
        out.write(buildFrame(FRAME_SETTINGS, 0, 0, settings))
        val windowUpdate = ByteArray(4)
        putInt32(windowUpdate, 0, CONNECTION_RECEIVE_WINDOW - 65535)
        out.write(buildFrame(FRAME_WINDOW_UPDATE, 0, 0, windowUpdate))
        synchronized(writeLock) {
            output.write(out.toByteArray())
            output.flush()
        }
        val t = Thread({ runReader() }, "h2-reader-$host")
        t.isDaemon = true
        readerThread = t
        t.start()
    }

    private fun runReader() {
        try {
            var pendingConnCredit = 0L
            val header = ByteArray(9)
            while (error == null) {
                if (pendingConnCredit > 0) {
                    val inc = minOf(pendingConnCredit, 0x7FFFFFFFL.toLong()).toInt()
                    pendingConnCredit -= inc
                    val p = ByteArray(4)
                    putInt32(p, 0, inc)
                    writeFrames(buildFrame(FRAME_WINDOW_UPDATE, 0, 0, p))
                    continue
                }
                readFully(input, header, 9)
                val len = ((header[0].toInt() and 0xFF) shl 16) or
                    ((header[1].toInt() and 0xFF) shl 8) or
                    (header[2].toInt() and 0xFF)
                val type = header[3].toInt() and 0xFF
                val flags = header[4].toInt() and 0xFF
                val streamId = readInt32(header, 5) and 0x7FFFFFFF
                val payload = ByteArray(len)
                if (len > 0) readFully(input, payload, len)
                val out = ByteArrayOutputStream()
                var connCredit = 0
                synchronized(lock) {
                    error?.let { throw asIOException(it) }
                    connCredit = handleFrame(type, flags, streamId, payload, out)
                }
                if (out.size() > 0) writeFrames(out.toByteArray())
                if (connCredit > 0) pendingConnCredit += connCredit
            }
        } catch (e: Throwable) {
            fail(e)
        }
    }

    private fun handleFrame(
        type: Int,
        flags: Int,
        streamId: Int,
        payload: ByteArray,
        out: ByteArrayOutputStream,
    ): Int {
        when (type) {
            FRAME_SETTINGS -> {
                if (streamId != 0) throw H2ProtocolException("SETTINGS on non-zero stream")
                if ((flags and FLAG_ACK) != 0) {
                    if (payload.size != 0) throw H2ProtocolException("SETTINGS ACK with payload")
                    return 0
                }
                if (payload.size % 6 != 0) throw H2ProtocolException("invalid SETTINGS length")
                var i = 0
                while (i < payload.size) {
                    val id = ((payload[i].toInt() and 0xFF) shl 8) or (payload[i + 1].toInt() and 0xFF)
                    val value = readInt32(payload, i + 2).toLong() and 0xFFFFFFFFL
                    when (id) {
                        0x3 -> peerMaxConcurrentStreams =
                            if (value > Int.MAX_VALUE.toLong()) Int.MAX_VALUE else value.toInt()
                        0x4 -> {
                            if (value > 0x7FFFFFFFL) throw H2ProtocolException("invalid INITIAL_WINDOW_SIZE")
                            val delta = value - peerInitialWindowSize
                            peerInitialWindowSize = value
                            if (delta != 0L) {
                                for (s in streams.values) s.sendWindow += delta
                            }
                        }
                        0x5 -> {
                            if (value < 16384L || value > MAX_FRAME_SIZE_LIMIT.toLong()) {
                                throw H2ProtocolException("invalid MAX_FRAME_SIZE $value")
                            }
                            peerMaxFrameSize = value.toInt()
                        }
                        else -> {

                        }
                    }
                    i += 6
                }
                settingsReceived = true
                out.write(buildFrame(FRAME_SETTINGS, FLAG_ACK, 0, ByteArray(0)))
                notifyAllLocked()
            }
            FRAME_PING -> {
                if (streamId != 0) throw H2ProtocolException("PING on non-zero stream")
                if (payload.size != 8) throw H2ProtocolException("invalid PING length")
                if ((flags and FLAG_ACK) == 0) {
                    out.write(buildFrame(FRAME_PING, FLAG_ACK, 0, payload))
                }
            }
            FRAME_WINDOW_UPDATE -> {
                if (payload.size != 4) throw H2ProtocolException("invalid WINDOW_UPDATE length")
                val inc = readInt32(payload, 0) and 0x7FFFFFFF
                if (inc == 0) throw H2ProtocolException("zero WINDOW_UPDATE increment")
                if (streamId == 0) {
                    connectionSendWindow += inc.toLong()
                } else {
                    streams[streamId]?.let { it.sendWindow += inc.toLong() }
                }
                notifyAllLocked()
            }
            FRAME_HEADERS -> {
                if (streamId == 0) throw H2ProtocolException("HEADERS on stream 0")
                var p = 0
                var padLen = 0
                if ((flags and FLAG_PADDED) != 0) {
                    if (payload.isEmpty()) throw H2ProtocolException("truncated padded HEADERS")
                    padLen = payload[p++].toInt() and 0xFF
                }
                if ((flags and FLAG_PRIORITY) != 0) {
                    if (payload.size - p < 5) throw H2ProtocolException("truncated HEADERS priority")
                    p += 5
                }
                val end = payload.size - padLen
                if (end < p) throw H2ProtocolException("invalid HEADERS padding")
                continuationBuf.reset()
                continuationStreamId = streamId
                continuationEndStream = (flags and FLAG_END_STREAM) != 0
                continuationBuf.write(payload, p, end - p)
                if ((flags and FLAG_END_HEADERS) != 0) {
                    finishHeaders(streamId)
                }
            }
            FRAME_CONTINUATION -> {
                if (streamId == 0 || streamId != continuationStreamId) {
                    throw H2ProtocolException("unexpected CONTINUATION")
                }
                continuationBuf.write(payload)
                if ((flags and FLAG_END_HEADERS) != 0) {
                    val sid = continuationStreamId
                    continuationStreamId = 0
                    finishHeaders(sid)
                }
            }
            FRAME_DATA -> {
                if (streamId == 0) throw H2ProtocolException("DATA on stream 0")
                val frameLen = payload.size
                var dataStart = 0
                var dataEnd = frameLen
                if ((flags and FLAG_PADDED) != 0) {
                    if (frameLen == 0) throw H2ProtocolException("truncated padded DATA")
                    val padLen = payload[0].toInt() and 0xFF
                    dataStart = 1
                    dataEnd = frameLen - padLen
                    if (dataEnd < dataStart) throw H2ProtocolException("invalid DATA padding")
                }
                val data = if (dataEnd > dataStart) payload.copyOfRange(dataStart, dataEnd) else ByteArray(0)
                val stream = streams[streamId]
                if (stream != null && !stream.closed) {
                    if (data.isNotEmpty()) {
                        stream.chunks.addLast(H2Chunk(data, frameLen))
                    } else {
                        consumedFrameLocked(stream, frameLen)?.let { out.write(it) }
                    }
                    if ((flags and FLAG_END_STREAM) != 0) stream.ended = true
                }
                notifyAllLocked()
                return frameLen
            }
            FRAME_RST_STREAM -> {
                if (streamId == 0) throw H2ProtocolException("RST_STREAM on stream 0")
                if (payload.size != 4) throw H2ProtocolException("invalid RST_STREAM length")
                val code = readInt32(payload, 0)
                streams[streamId]?.let { s ->
                    s.remoteReset = true
                    s.error = H2ProtocolException("H2 stream ${s.id} reset: $code")
                }
                notifyAllLocked()
            }
            FRAME_GOAWAY -> {
                if (streamId != 0) throw H2ProtocolException("GOAWAY on non-zero stream")
                if (payload.size < 8) throw H2ProtocolException("invalid GOAWAY length")
                val lastStream = readInt32(payload, 0) and 0x7FFFFFFF
                val code = readInt32(payload, 4)
                throw H2ProtocolException("H2 GOAWAY error=$code last_stream=$lastStream")
            }
            FRAME_PUSH_PROMISE -> {
                throw H2ProtocolException("H2 server push is not enabled")
            }
            FRAME_PRIORITY -> {
                if (streamId == 0 || payload.size != 5) throw H2ProtocolException("invalid PRIORITY frame")
            }
            else -> {

            }
        }
        return 0
    }

    private fun finishHeaders(streamId: Int) {
        val block = continuationBuf.toByteArray()
        continuationBuf.reset()
        val endStream = continuationEndStream
        val headerList = try {
            decoder.decode(block)
        } catch (e: HpackException) {
            throw H2ProtocolException("HPACK decode failed: ${e.message}")
        }
        val stream = streams[streamId] ?: return
        if (stream.headers == null) {
            var status: Int? = null
            val map = LinkedHashMap<String, String>()
            for ((n, v) in headerList) {
                if (n == ":status") {
                    status = v.toIntOrNull()
                } else if (!n.startsWith(":")) {
                    map[n] = v
                }
            }
            if (status == null) {
                stream.error = H2ProtocolException("H2 response missing or invalid :status")
                stream.ended = true
                notifyAllLocked()
                return
            }
            stream.status = status
            stream.headers = map
            try {
                stream.onResponseStarted?.invoke()
            } catch (_: Throwable) {
            }
        }
        if (endStream) stream.ended = true
        notifyAllLocked()
    }

    private fun consumedFrameLocked(stream: H2Stream, credit: Int): ByteArray? {
        if (credit > 0 && !stream.ended && !stream.closed && error == null) {
            stream.consumedCredit += credit
            if (stream.chunks.isEmpty() || stream.consumedCredit >= IO_BATCH_SIZE) {
                val inc = stream.consumedCredit
                stream.consumedCredit = 0
                val p = ByteArray(4)
                putInt32(p, 0, inc)
                return buildFrame(FRAME_WINDOW_UPDATE, 0, stream.id, p)
            }
        }
        return null
    }

    private suspend fun reserve(timeoutMs: Long, job: Job?, onResponseStarted: (() -> Unit)?): H2Stream {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (true) {
                job?.ensureActive()
                error?.let { throw asIOException(it) }
                val limit = minOf(maxStreams, peerMaxConcurrentStreams)
                if (settingsReceived && streams.size < limit) {
                    if (nextStreamId > 0x7FFFFFFF - 1) throw H2ProtocolException("H2 stream ids exhausted")
                    val id = nextStreamId
                    nextStreamId += 2
                    return H2Stream(id, peerInitialWindowSize, onResponseStarted).also { streams[id] = it }
                }
                val rem = deadline - System.nanoTime()
                if (rem <= 0) throw H2TimeoutException("H2 stream capacity exhausted")
                waitLocked(minOf(rem, WAIT_SLICE_NANOS))
            }
        }
    }

    suspend fun startRequest(
        method: String,
        authority: String,
        path: String,
        extraHeaders: List<Pair<String, String>>,
        body: ByteArray,
        timeoutMs: Long,
        onRequestSent: (() -> Unit)? = null,
        onResponseStarted: (() -> Unit)? = null,
    ): H2ResponseStream = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        val active = reserve(timeoutMs, job, onResponseStarted)
        try {
            job?.ensureActive()
            val headers = ArrayList<Pair<String, String>>(4 + extraHeaders.size)
            headers.add(":method" to method)
            headers.add(":scheme" to "https")
            headers.add(":authority" to authority)
            headers.add(":path" to path)
            headers.addAll(extraHeaders)
            val block = encoder.encode(headers)
            writeFrames(buildFrame(FRAME_HEADERS, FLAG_END_HEADERS, active.id, block))
            sendBody(active, body, timeoutMs, job)
            writeFrames(buildFrame(FRAME_DATA, FLAG_END_STREAM, active.id, ByteArray(0)))
            synchronized(lock) {
                active.localEnded = true
                notifyAllLocked()
            }
            try {
                onRequestSent?.invoke()
            } catch (_: Throwable) {
            }
            waitHeaders(active, timeoutMs, job)
            var status = 0
            var headersMap: Map<String, String> = emptyMap()
            synchronized(lock) {
                active.error?.let { throw asIOException(it) }
                error?.let { throw asIOException(it) }
                val h = active.headers ?: throw H2ProtocolException("H2 response missing headers")
                status = active.status
                headersMap = h
            }
            H2ResponseStream(this@H2Connection, active, status, headersMap, timeoutMs)
        } catch (e: Throwable) {
            releaseStream(active)
            throw e
        }
    }

    private suspend fun sendBody(stream: H2Stream, body: ByteArray, timeoutMs: Long, job: Job?) {
        var offset = 0
        while (offset < body.size) {
            var toSend = 0
            var lastObservedWindow = Long.MIN_VALUE
            var deadline = 0L
            while (toSend == 0) {
                job?.ensureActive()
                synchronized(lock) {
                    error?.let { throw asIOException(it) }
                    stream.error?.let { throw asIOException(it) }
                    val window = minOf(connectionSendWindow, stream.sendWindow)
                    if (window != lastObservedWindow) {
                        lastObservedWindow = window
                        deadline = System.nanoTime() + timeoutMs * 1_000_000L
                    }
                    if (window > 0) {
                        val remaining = (body.size - offset).toLong()
                        val count = minOf(remaining, IO_BATCH_SIZE.toLong(), window).toInt()
                        if (count > 0) {
                            connectionSendWindow -= count
                            stream.sendWindow -= count
                            toSend = count
                        }
                    }
                    if (toSend == 0) {
                        val rem = deadline - System.nanoTime()
                        if (rem <= 0) throw H2TimeoutException("H2 upload flow control timed out")
                        waitLocked(minOf(rem, WAIT_SLICE_NANOS))
                    }
                }
            }
            val maxFrame = synchronized(lock) { peerMaxFrameSize }
            val frames = ByteArrayOutputStream(toSend + 9 * (toSend / maxFrame + 1))
            var p = offset
            val end = offset + toSend
            while (p < end) {
                val n = minOf(end - p, maxFrame)
                frames.write(buildFrame(FRAME_DATA, 0, stream.id, body.copyOfRange(p, p + n)))
                p += n
            }
            writeFrames(frames.toByteArray())
            offset = end
        }
    }

    private suspend fun waitHeaders(stream: H2Stream, timeoutMs: Long, job: Job?) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (stream.headers == null) {
                job?.ensureActive()
                stream.error?.let { throw asIOException(it) }
                error?.let { throw asIOException(it) }
                val rem = deadline - System.nanoTime()
                if (rem <= 0) {
                    val to = H2TimeoutException("Timed out waiting for H2 stream ${stream.id}")
                    val others = streams.values.any { it !== stream && !it.ended }
                    if (!others) fail(to)
                    throw to
                }
                waitLocked(minOf(rem, WAIT_SLICE_NANOS))
            }
        }
    }

    internal suspend fun readChunk(stream: H2Stream, timeoutMs: Long): ByteArray? {
        val job = currentCoroutineContext()[Job]
        var chunk: ByteArray? = null
        var ended = false
        var wuFrame: ByteArray? = null
        var errorToThrow: Throwable? = null
        synchronized(lock) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (true) {
                job?.ensureActive()
                val err = stream.error
                if (err != null) {
                    errorToThrow = asIOException(err)
                    break
                }
                val c = stream.chunks.removeFirstOrNull()
                if (c != null) {
                    chunk = c.data
                    wuFrame = consumedFrameLocked(stream, c.flowLen)
                    break
                }
                if (stream.ended) {
                    ended = true
                    break
                }
                val rem = deadline - System.nanoTime()
                if (rem <= 0) {
                    val to = H2TimeoutException("Timed out waiting for H2 stream ${stream.id}")
                    val others = streams.values.any { it !== stream && !it.ended }
                    if (!others) fail(to)
                    errorToThrow = to
                    break
                }
                waitLocked(minOf(rem, WAIT_SLICE_NANOS))
            }
        }
        wuFrame?.let {
            try {
                writeFrames(it)
            } catch (_: Exception) {

            }
        }
        errorToThrow?.let { throw it }
        if (ended) return null
        return chunk
    }

    internal fun releaseStream(stream: H2Stream) {
        var rstFrame: ByteArray? = null
        synchronized(lock) {
            if (stream.closed) return
            stream.closed = true
            streams.remove(stream.id)
            if (error == null && !(stream.localEnded && stream.ended) && !stream.remoteReset && !stream.localReset) {
                stream.localReset = true
                val p = ByteArray(4)
                putInt32(p, 0, ERROR_CANCEL)
                rstFrame = buildFrame(FRAME_RST_STREAM, 0, stream.id, p)
            }
            notifyAllLocked()
        }
        rstFrame?.let {
            try {
                writeFrames(it)
            } catch (_: Exception) {

            }
        }
    }

    private fun writeFrames(bytes: ByteArray) {
        error?.let { throw asIOException(it) }
        synchronized(writeLock) {
            try {
                output.write(bytes)
                output.flush()
            } catch (e: IOException) {
                val err = H2ProtocolException("H2 write failed: ${e.message}", e)
                fail(err)
                throw err
            }
        }
    }

    fun fail(err: Throwable) {
        synchronized(lock) {
            if (error != null) return
            error = err
            for (s in streams.values) {
                if (!s.ended && !s.closed) s.error = err
            }
            notifyAllLocked()
        }
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }

    fun close() {
        fail(IOException("H2 connection closed"))
        try {
            socket.close()
        } catch (_: Exception) {
        }
        val t = readerThread
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun notifyAllLocked() {
        (lock as java.lang.Object).notifyAll()
    }

    private fun waitLocked(timeoutNanos: Long) {
        val ms = timeoutNanos / 1_000_000L
        val ns = (timeoutNanos % 1_000_000L).toInt()
        try {
            if (ms > 0) {
                (lock as java.lang.Object).wait(ms, ns)
            } else {
                (lock as java.lang.Object).wait(0, maxOf(1, ns))
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("H2 wait interrupted")
        }
    }

    private fun asIOException(err: Throwable): IOException =
        if (err is IOException) err else IOException(err.message ?: err.toString(), err)

    private fun readFully(inp: InputStream, buf: ByteArray, n: Int) {
        var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r < 0) throw EOFException("H2 peer closed the connection")
            off += r
        }
    }

    private fun buildFrame(type: Int, flags: Int, streamId: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        val frame = ByteArray(9 + len)
        frame[0] = ((len ushr 16) and 0xFF).toByte()
        frame[1] = ((len ushr 8) and 0xFF).toByte()
        frame[2] = (len and 0xFF).toByte()
        frame[3] = type.toByte()
        frame[4] = flags.toByte()
        putInt32(frame, 5, streamId and 0x7FFFFFFF)
        System.arraycopy(payload, 0, frame, 9, len)
        return frame
    }

    private fun putSetting(buf: ByteArray, off: Int, id: Int, value: Int) {
        buf[off] = ((id ushr 8) and 0xFF).toByte()
        buf[off + 1] = (id and 0xFF).toByte()
        putInt32(buf, off + 2, value)
    }

    private fun putInt32(buf: ByteArray, off: Int, value: Int) {
        buf[off] = ((value ushr 24) and 0xFF).toByte()
        buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[off + 3] = (value and 0xFF).toByte()
    }

    private fun readInt32(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)
}
