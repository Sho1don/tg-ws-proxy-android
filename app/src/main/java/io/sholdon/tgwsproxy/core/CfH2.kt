package io.sholdon.tgwsproxy.core

import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val MAX_PACKET = 4 * 1024 * 1024
private const val MAX_PLAIN_PADDING = 256
private const val MAX_CHANNEL_REQUESTS = 8
private const val MAX_CHANNEL_BYTES = 8 * 1024 * 1024
private const val MAX_LANE_REQUESTS = 64
private const val MAX_LANE_BYTES = 32 * 1024 * 1024
private const val MAX_LANE_REPLY_BYTES = 32 * 1024 * 1024
private const val DOMAIN_COOLDOWN = 30.0
private const val REPLAY_IDLE_SECONDS = 1.0
private const val REPLAY_REQUEST_SECONDS = 3.0
private const val REPLAY_CHECK_SECONDS = 0.25
private const val REPLAY_MAX_AGE = 30.0
private const val REPLAY_HISTORY_BYTES = 64 * 1024
private const val REPLAY_HISTORY_PACKETS = 16
private const val MAX_CHANNEL_REPLAYS = 2
private const val REPLAY_SLOT_SECONDS = 30.0
private const val REPLAY_RETRY_SECONDS = 2.0
private const val REPLAY_MAX_ATTEMPTS = 3
private const val SLOW_RESPONSE_SECONDS = 3.0
private const val DIAGNOSTIC_INTERVAL = 5.0

private const val REQUEST_TIMEOUT_MS = 65_000L
private const val SETUP_TIMEOUT_MS = 8_000L
private const val CONNECT_TIMEOUT_MS = 8_000
private const val WAIT_SLICE_NANOS = 50_000_000L

private fun logDebug(msg: String) = ProxyLogger.debug("tg-mtproto-proxy", msg)
private fun logInfo(msg: String) = ProxyLogger.info("tg-mtproto-proxy", msg)
private fun logWarn(msg: String) = ProxyLogger.warn("tg-mtproto-proxy", msg)

private fun nowSec(): Double = System.nanoTime() / 1_000_000_000.0

private fun Any.signalAllLocked() {
    (this as java.lang.Object).notifyAll()
}

private fun Any.awaitLocked(timeoutNanos: Long) {
    if (timeoutNanos <= 0) return
    val ms = timeoutNanos / 1_000_000L
    val ns = (timeoutNanos % 1_000_000L).toInt()
    try {
        if (ms > 0) {
            (this as java.lang.Object).wait(ms, ns)
        } else {
            (this as java.lang.Object).wait(0, maxOf(1, ns))
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw IOException("H2 wait interrupted")
    }
}

internal class MTProtoTransportError(val code: Int, source: String) : Exception("$code ($source)")
private class NativeDeliveryError(message: String) : Exception(message)
private class ReplyBufferFull(message: String) : Exception(message)
private class ReplyQueueOverflowException(message: String) : Exception(message)

internal class ReplayPacket(
    val sentAt: Double,
    val body: ByteArray,
    val sequence: Int,
) {
    var attempts: Int = 0
    var lastAttemptAt: Double = 0.0
    var pending: RequestEntry? = null
    val originals = LinkedHashSet<RequestEntry>()
    var retired: Boolean = false
    var replyId: ByteArray? = null
    val replayed: Boolean get() = lastAttemptAt > 0.0 || attempts > 0
}

internal class RequestEntry(
    val id: Long,
    val length: Int,
    val replay: Boolean,
    val body: ByteArray,
    val packet: ReplayPacket?,
) {
    var job: Job? = null
}

private class CapacityCandidate(
    val entry: RequestEntry,
    val packet: ReplayPacket?,
    val wasReplay: Boolean,
)

private fun isZeroKey(body: ByteArray): Boolean {
    if (body.size < 8) return false
    for (i in 0 until 8) if (body[i].toInt() != 0) return false
    return true
}

class HttpChannel internal constructor(
    internal val lane: HttpLane,
    val channelId: Int,
    val label: String,
) {
    private val chLock = Any()
    private val channelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()
    private val closeMutex = Mutex()

    @Volatile
    internal var closed: Boolean = false
        private set

    @Volatile
    internal var transportError: Int? = null
        private set

    @Volatile
    private var deliveringSince: Double? = null

    @Volatile
    internal var lastProgress: Double = nowSec()

    @Volatile
    internal var lastNativeSend: Double = nowSec()

    val started: Double = nowSec()

    private val pending = LinkedHashMap<RequestEntry, Int>()
    private val pendingSince = LinkedHashMap<RequestEntry, Double>()
    private val sentSince = LinkedHashMap<RequestEntry, Double>()
    private val receiving = LinkedHashSet<RequestEntry>()
    private val replayPending = LinkedHashSet<RequestEntry>()
    private var pendingBytes = 0L
    private var replyBytes = 0L
    private val queue = ArrayDeque<Any>()
    private var wakeSignaled = false
    private val replayHistory = ArrayList<ReplayPacket>()
    private var replayKey: ByteArray? = null
    private var nextEntryId = 0L

    internal var requests: Int = 0
        private set
    internal var up: Long = 0
        private set
    internal var down: Long = 0
        private set
    internal var quickRequests: Int = 0
        private set
    internal var replayRequests: Int = 0
        private set
    internal var replayRotations: Int = 0
        private set
    internal var capacityRotations: Int = 0
        private set

    private var uploadWaitSince: Double? = null
    private var uploadWaitPhase: String = "-"
    private var uploadWaitBytes: Int = 0
    private var closeDone = false

    init {
        lane.addChannel(this)
    }

    private fun hasCapacityLocked(length: Int): Boolean =
        pending.size < MAX_CHANNEL_REQUESTS && pendingBytes + length <= MAX_CHANNEL_BYTES

    private fun nativeBackpressureLocked(): Boolean =
        replyBytes != 0L || deliveringSince != null

    private fun wakeReceiverLocked() {
        if (!closed && pending.isEmpty() && !nativeBackpressureLocked()) {
            wakeSignaled = true
            chLock.signalAllLocked()
        }
    }

    internal fun onRequestSent(entry: RequestEntry?) {
        if (entry == null) return
        synchronized(chLock) {
            if (pending.containsKey(entry)) sentSince[entry] = nowSec()
        }
    }

    internal fun onResponseStarted(entry: RequestEntry?) {
        if (entry == null) return
        synchronized(chLock) {
            receiving.add(entry)
            lastProgress = nowSec()
        }
    }

    internal fun onReceivingDone(entry: RequestEntry?) {
        if (entry == null) return
        synchronized(chLock) { receiving.remove(entry) }
    }

    internal fun onLaneProgress() {
        synchronized(chLock) { lastProgress = nowSec() }
    }

    internal fun onDeliveringStart() {
        synchronized(chLock) { deliveringSince = nowSec() }
    }

    internal fun onDeliveringEnd() {
        synchronized(chLock) { deliveringSince = null }
    }

    internal fun addDownDelivered(n: Int) {
        synchronized(chLock) {
            down += n
            stats.bytesDown.addAndGet(n.toLong())
            lastProgress = nowSec()
            wakeReceiverLocked()
            chLock.signalAllLocked()
        }
    }

    internal fun addTransportErrorDelivered() {
        synchronized(chLock) {
            down += 4
            stats.bytesDown.addAndGet(4)
        }
    }

    private fun overdueOriginalLocked(entry: ReplayPacket, now: Double): Boolean {
        if (entry.retired) return true
        for (task in entry.originals) {
            if (sentSince.containsKey(task) && task !in receiving) {
                val sent = sentSince[task] ?: continue
                if (now - sent >= REPLAY_REQUEST_SECONDS) return true
            }
        }
        return false
    }

    private fun replayLimitLocked(entry: ReplayPacket): Int =
        if (entry.originals.isNotEmpty() || entry.retired || entry === replayHistory.lastOrNull()) {
            REPLAY_MAX_ATTEMPTS
        } else {
            0
        }

    private fun capacityCandidateLocked(now: Double): CapacityCandidate? {
        val sorted = sentSince.entries.sortedWith(
            compareBy<Map.Entry<RequestEntry, Double>>({ it.key in replayPending }, { it.value })
        )
        for ((task, sent) in sorted) {
            if (task.job?.isCompleted == true || task in receiving || now - sent < REPLAY_REQUEST_SECONDS) {
                continue
            }
            if (task in replayPending) return CapacityCandidate(task, null, true)
            val entry = replayHistory.firstOrNull { task in it.originals }
            if (entry != null && now - entry.sentAt <= REPLAY_MAX_AGE) {
                return CapacityCandidate(task, entry, false)
            }
        }
        return null
    }

    private fun takeCapacityCandidate(now: Double): CapacityCandidate? {
        synchronized(chLock) {
            val candidate = capacityCandidateLocked(now) ?: return null
            sentSince.remove(candidate.entry)
            if (candidate.packet != null) candidate.packet.retired = true
            return candidate
        }
    }

    private fun minSentSince(now: Double): Double {
        synchronized(chLock) {
            return sentSince.values.minOrNull() ?: now
        }
    }

    private suspend fun makeUploadRoom(now: Double) {
        var phase = "-"
        var waitBytes = 0
        var waitSince = 0.0
        synchronized(chLock) {
            if (closed || uploadWaitSince == null) return
            waitSince = uploadWaitSince!!
            phase = uploadWaitPhase
            waitBytes = uploadWaitBytes
            if (phase == "channel-capacity" && hasCapacityLocked(waitBytes)) return
        }
        val channels: List<HttpChannel> = when (phase) {
            "channel-capacity" -> listOf(this)
            "lane-capacity" -> {
                if (lane.hasCapacity(waitBytes)) return
                lane.snapshotChannels().sortedBy { it.minSentSince(now) }
            }
            else -> return
        }
        for (ch in channels) {
            val candidate = ch.takeCapacityCandidate(now) ?: continue
            val task = candidate.entry
            val waitMs = (now - waitSince) * 1000.0
            if (lane.shouldLogCapacity(now)) {
                logDebug(
                    "H2 CAPACITY lane=${lane.laneId} waiting_channel=$channelId " +
                        "release_channel=${ch.channelId} reason=$phase replay=${if (candidate.wasReplay) 1 else 0} " +
                        "wait_ms=${String.format(Locale.US, "%.0f", waitMs)} inflight=${lane.inflightCount()}"
                )
            }
            val job = task.job
            job?.cancel()
            job?.join()
            synchronized(ch.chLock) { ch.capacityRotations++ }
            lane.incrementCapacityRotations()
            return
        }
    }

    private fun replayBlockerLocked(entry: ReplayPacket, now: Double): String? {
        val age = now - entry.sentAt
        if (age < 0.0 || age > REPLAY_MAX_AGE) return "expired"
        if (entry.attempts >= replayLimitLocked(entry)) return "budget-used"
        if (nativeBackpressureLocked()) return "native-backpressure"
        if (entry.originals.any { it in receiving }) return "original-body"
        if (entry.pending?.let { it in receiving } == true) return "replay-body"
        if (entry.replayed && now - entry.lastAttemptAt < REPLAY_RETRY_SECONDS) return "backoff-or-progress"
        if (overdueOriginalLocked(entry, now)) return null
        if (entry !== replayHistory.lastOrNull() || pending.keys.any { it !== entry.pending }) {
            return "receiver-active"
        }
        if (entry.replayed && now - lastProgress < REPLAY_IDLE_SECONDS) return "backoff-or-progress"
        return null
    }

    private fun replayDueLocked(entry: ReplayPacket, now: Double): Boolean =
        replayBlockerLocked(entry, now) == null

    private fun waitStateLocked(now: Double): String {
        val oldest = pendingSince.values.minOrNull() ?: now
        val recoveryLeft = replayHistory
            .filter { now - it.sentAt <= REPLAY_MAX_AGE }
            .sumOf { maxOf(0, replayLimitLocked(it) - it.attempts) }
        val waitingHeaders = pendingSince.count { (task, since) ->
            task !in replayPending && task !in receiving && now - since >= REPLAY_REQUEST_SECONDS
        }
        return "channel=$channelId pending=${pending.size} replays=${replayPending.size} " +
            "receiving=${receiving.size} ready_bytes=$replyBytes native_write=${deliveringSince != null} " +
            "idle_ms=${((now - lastProgress) * 1000).toLong()} oldest_ms=${((now - oldest) * 1000).toLong()} " +
            "native_age_ms=${((now - lastNativeSend) * 1000).toLong()} recovery_left=$recoveryLeft " +
            "waiting_headers=$waitingHeaders"
    }

    internal fun waitState(now: Double): String = synchronized(chLock) { waitStateLocked(now) }

    internal fun isWaitingSlow(now: Double): Boolean = synchronized(chLock) {
        val deliveringSlow = deliveringSince?.let { now - it >= SLOW_RESPONSE_SECONDS } == true
        val pendingSlow = pendingSince.any { (task, since) ->
            task !in replayPending && task !in receiving && now - since >= SLOW_RESPONSE_SECONDS
        }
        (deliveringSlow || pendingSlow) && now - lastNativeSend <= REPLAY_MAX_AGE
    }

    private fun findPacketLocked(body: ByteArray): ReplayPacket? =
        replayHistory.firstOrNull { it.body.contentEquals(body) }

    private fun rememberPacketLocked(body: ByteArray, now: Double): ReplayPacket? {
        val key = body.copyOfRange(0, minOf(8, body.size))
        if (isZeroKey(body)) return null
        val currentKey = replayKey
        if (currentKey == null || !currentKey.contentEquals(key)) {
            replayHistory.clear()
            replayKey = key
        }
        if (body.size > REPLAY_HISTORY_BYTES) return null
        val existing = findPacketLocked(body)
        if (existing != null) return existing
        val packet = ReplayPacket(now, body, requests)
        replayHistory.add(packet)
        return packet
    }

    private fun trimHistoryLocked(now: Double) {
        var retainedBytes = 0L
        for (entry in replayHistory) retainedBytes += entry.body.size
        while (replayHistory.size > REPLAY_HISTORY_PACKETS || retainedBytes > REPLAY_HISTORY_BYTES) {
            val victim = replayHistory.firstOrNull {
                it.originals.isEmpty() &&
                    !(it.retired && it.attempts < REPLAY_MAX_ATTEMPTS && now - it.sentAt <= REPLAY_MAX_AGE)
            } ?: replayHistory.firstOrNull() ?: break
            replayHistory.remove(victim)
            retainedBytes -= victim.body.size
        }
    }

    suspend fun send(body: ByteArray, quick: Boolean, replay: Boolean = false): Boolean {
        val job = currentCoroutineContext()[Job]
        val checkCancel: () -> Unit = { job?.ensureActive() }
        if (replay && sendMutex.isLocked) return false
        if (!replay) {
            synchronized(chLock) {
                uploadWaitSince = nowSec()
                uploadWaitPhase = "send-lock"
                uploadWaitBytes = body.size
            }
        }
        try {
            if (replay) {
                if (!sendMutex.tryLock()) return false
            } else {
                sendMutex.lock()
            }
            try {
                return sendLocked(body, quick, replay, checkCancel)
            } finally {
                sendMutex.unlock()
            }
        } finally {
            if (!replay) {
                synchronized(chLock) {
                    uploadWaitSince = null
                    uploadWaitPhase = "-"
                    uploadWaitBytes = 0
                }
            }
        }
    }

    private suspend fun sendLocked(
        body: ByteArray,
        quick: Boolean,
        replay: Boolean,
        checkCancel: () -> Unit,
    ): Boolean {
        var rejected = false
        synchronized(chLock) {
            if (replay) {
                if (!hasCapacityLocked(body.size)) rejected = true
            } else {
                uploadWaitPhase = "channel-capacity"
                val deadline = System.nanoTime() + REQUEST_TIMEOUT_MS * 1_000_000L
                while (!closed && !hasCapacityLocked(body.size)) {
                    checkCancel()
                    val rem = deadline - System.nanoTime()
                    if (rem <= 0) throw H2TimeoutException("H2 channel capacity timed out")
                    chLock.awaitLocked(minOf(rem, WAIT_SLICE_NANOS))
                }
            }
        }
        if (rejected) return false
        if (closed) throw IOException("H2 channel closed")
        if (!replay) synchronized(chLock) { uploadWaitPhase = "lane-capacity" }
        val reserved = lane.reserve(body.size, wait = !replay, checkCancel = checkCancel)
        if (!reserved) return false

        var throwClosed = false
        var replayReject = false
        var jobToStart: Job? = null
        synchronized(chLock) {
            if (closed) {
                throwClosed = true
            } else {
                val now = nowSec()
                var packet: ReplayPacket? = null
                if (replay) {
                    val rp = findPacketLocked(body)
                    if (rp == null || rp.pending != null || !replayDueLocked(rp, now)) {
                        replayReject = true
                    } else {
                        packet = rp
                    }
                }
                if (!replayReject) {
                    pendingBytes += body.size
                    requests++
                    if (replay) replayRequests++
                    up += body.size
                    stats.bytesUp.addAndGet(body.size.toLong())
                    if (!replay) lastNativeSend = now
                    val nativePacket = if (!replay) rememberPacketLocked(body, now) else null
                    if (quick) quickRequests++
                    if (packet == null) packet = nativePacket
                    val entry = RequestEntry(++nextEntryId, body.size, replay, body, packet)
                    pending[entry] = body.size
                    pendingSince[entry] = now
                    if (nativePacket != null) {
                        nativePacket.originals.add(entry)
                        trimHistoryLocked(now)
                    }
                    if (replay) {
                        val rp = packet!!
                        replayPending.add(entry)
                        rp.attempts++
                        rp.lastAttemptAt = now
                        rp.pending = entry
                    }
                    val j = channelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                        runRequest(entry)
                    }
                    entry.job = j
                    j.invokeOnCompletion { finishRequest(entry, null) }
                    jobToStart = j
                }
            }
        }
        if (throwClosed || replayReject) {
            lane.release(body.size)
            if (throwClosed) throw IOException("H2 channel closed")
            return false
        }
        jobToStart?.start()
        return true
    }

    private suspend fun runRequest(entry: RequestEntry) {
        val body = entry.body
        try {
            currentCoroutineContext().ensureActive()
            val reply = lane.post(body, channelId, entry.replay, this, entry)
            var overflow = false
            synchronized(chLock) {
                lastProgress = nowSec()
                if (reply.isNotEmpty() && !closed) {
                    val packet = entry.packet
                    if (packet != null) {
                        val n = minOf(24, reply.size)
                        val slice = reply.copyOfRange(0, n)
                        val old = packet.replyId
                        if (old == null || !old.contentEquals(slice)) {
                            packet.replyId = slice
                            packet.attempts = 0
                        }
                    }
                    if (queue.size >= 16 || replyBytes + reply.size > MAX_CHANNEL_BYTES) {
                        overflow = true
                    } else {
                        replyBytes += reply.size
                        queue.addLast(reply)
                        chLock.signalAllLocked()
                    }
                }
            }
            if (overflow) throw ReplyQueueOverflowException("H2 client response queue exceeded bound")
        } catch (e: CancellationException) {
            throw e
        } catch (e: MTProtoTransportError) {
            stats.h2Errors.incrementAndGet()
            val wasClosed = synchronized(chLock) { closed }
            if (!wasClosed) {
                logWarn(
                    "[$label] H2 lane=${lane.laneId} channel=$channelId host=${lane.host} " +
                        "MTProto transport error=${e.message} request=${entry.id} " +
                        "encrypted=${!isZeroKey(body)} bytes=${body.size} replay=${entry.replay}; reporting to client"
                )
            }
            fail(e)
        } catch (e: Exception) {
            stats.h2Errors.incrementAndGet()
            val wasClosed = synchronized(chLock) { closed }
            if (!wasClosed) {
                logWarn(
                    "[$label] H2 lane=${lane.laneId} channel=$channelId request failed: " +
                        "${e.javaClass.simpleName}: ${e.message}; closing native channel, " +
                        "reconnect may select another domain"
                )
            }
            fail(e)
        } finally {
            finishRequest(entry, entry.packet)
        }
    }

    private fun finishRequest(entry: RequestEntry, packetArg: ReplayPacket?) {
        var length = 0
        synchronized(chLock) {
            val len = pending.remove(entry) ?: return
            pendingBytes -= len
            pendingSince.remove(entry)
            sentSince.remove(entry)
            replayPending.remove(entry)
            receiving.remove(entry)
            var packet = packetArg
            if (packet == null) {
                packet = replayHistory.firstOrNull { entry in it.originals || it.pending === entry }
            }
            if (packet != null) {
                packet.originals.remove(entry)
                if (packet.pending === entry) packet.pending = null
            }
            length = len
        }
        lane.release(length)
        synchronized(chLock) {
            chLock.signalAllLocked()
            wakeReceiverLocked()
        }
    }

    suspend fun recoveryLoop() {
        while (true) {
            synchronized(chLock) {
                if (closed) return
                if (!wakeSignaled) chLock.awaitLocked((REPLAY_CHECK_SECONDS * 1_000_000_000L).toLong())
                wakeSignaled = false
            }
            val now = nowSec()
            lane.logWait(now)
            makeUploadRoom(now)
            if (closed || synchronized(chLock) { nativeBackpressureLocked() }) continue

            var chosen: ReplayPacket? = null
            var replaceEntry: RequestEntry? = null
            synchronized(chLock) {
                val candidates = replayHistory.sortedWith(Comparator { a, b ->
                    val ao = overdueOriginalLocked(a, now)
                    val bo = overdueOriginalLocked(b, now)
                    when {
                        ao != bo -> if (ao) -1 else 1
                        ao -> a.sequence.compareTo(b.sequence)
                        else -> b.sequence.compareTo(a.sequence)
                    }
                })
                for (entry in candidates) {
                    if (!replayDueLocked(entry, now)) continue
                    var replace = entry.pending
                    if (replace == null && replayPending.size >= MAX_CHANNEL_REPLAYS) {
                        replace = pending.keys.firstOrNull { it in replayPending && it !in receiving }
                        if (replace == null) continue
                    }
                    if (replace != null) {
                        val sent = sentSince[replace]
                        if (replace in receiving || sent == null || now - sent < REPLAY_SLOT_SECONDS) continue
                    }
                    chosen = entry
                    replaceEntry = replace
                    break
                }
            }
            val packet = chosen ?: continue
            val toReplace = replaceEntry
            if (toReplace != null) {
                val job = toReplace.job
                job?.cancel()
                job?.join()
                synchronized(chLock) { replayRotations++ }
            }
            try {
                send(packet.body, false, replay = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logDebug(
                    "[$label] H2 channel=$channelId replay send failed: " +
                        "${e.javaClass.simpleName}: ${e.message}"
                )
            }
        }
    }

    suspend fun receive(): ByteArray {
        val job = currentCoroutineContext()[Job]
        while (true) {
            var item: Any? = null
            synchronized(chLock) {
                while (queue.isEmpty()) {
                    job?.ensureActive()
                    chLock.awaitLocked(WAIT_SLICE_NANOS)
                }
                item = queue.removeFirst()
            }
            val value = item!!
            if (value is Throwable) throw value
            val data = value as ByteArray
            synchronized(chLock) {
                replyBytes -= data.size
                wakeReceiverLocked()
                chLock.signalAllLocked()
            }
            return data
        }
    }

    internal fun fail(error: Throwable) {
        synchronized(chLock) {
            if (closed) return
            if (error is MTProtoTransportError) transportError = error.code
            closed = true
            wakeSignaled = true
            queue.clear()
            replyBytes = 0
            queue.addLast(error)
            chLock.signalAllLocked()
        }
    }

    suspend fun close() {
        withContext(NonCancellable) {
            closeMutex.withLock {
                var waiting = "-"
                var tasks: List<Job> = emptyList()
                synchronized(chLock) {
                    if (closeDone) return@withLock
                    waiting = waitStateLocked(nowSec())
                    fail(IOException("H2 channel closed"))
                    closeDone = true
                    tasks = pending.keys.mapNotNull { it.job }
                }
                for (task in tasks) task.cancel()
                for (task in tasks) {
                    try {
                        task.join()
                    } catch (_: CancellationException) {
                    } catch (_: Exception) {
                    }
                }
                var remaining: List<RequestEntry> = emptyList()
                synchronized(chLock) { remaining = pending.keys.toList() }
                for (entry in remaining) finishRequest(entry, null)
                synchronized(chLock) {
                    replayPending.clear()
                    replayHistory.clear()
                    sentSince.clear()
                    receiving.clear()
                    uploadWaitSince = null
                    uploadWaitPhase = "-"
                    uploadWaitBytes = 0
                    wakeSignaled = true
                    chLock.signalAllLocked()
                }
                lane.removeChannel(this@HttpChannel)
                channelScope.cancel()
                val remainingChannels = lane.channelCount()
                val duration = nowSec() - started
                val quick = quickRequests
                val req = requests
                val replays = replayRequests
                val rotations = replayRotations
                val capRotations = capacityRotations
                val upBytes = up
                val downBytes = down
                logDebug(
                    "[$label] H2 channel=$channelId closed lane=${lane.laneId} requests=$req " +
                        "replays=$replays rotations=$rotations capacity_rotations=$capRotations " +
                        "up=$upBytes down=$downBytes quickack=$quick duration=${String.format(Locale.US, "%.1f", duration)}s " +
                        "remaining_channels=$remainingChannels; $waiting"
                )
            }
        }
    }
}

internal class HttpLane(
    val host: String,
    val laneId: Int,
) {
    private val lock = Any()
    private val connectMutex = Mutex()
    private val channels = LinkedHashSet<HttpChannel>()
    private var connection: H2Connection? = null
    private var failedUntil: Double = 0.0
    private var closed: Boolean = false
    private var closeDone: Boolean = false

    private var tcpConnections: Int = 0
    private var requests: Int = 0
    private var responses: Int = 0
    private var errors: Int = 0
    private var slowHeaders: Int = 0
    private var slowBodies: Int = 0
    private var replays: Int = 0
    private var maxHeadersSeconds: Double = 0.0
    private var maxBodySeconds: Double = 0.0
    private var nextWaitLog: Double = 0.0
    private var nextSlowLog: Double = 0.0
    private var nextLargeSlowLog: Double = 0.0
    private var nextCapacityLog: Double = 0.0
    private var capacityRotations: Int = 0
    private var inflight: Int = 0
    private var queuedBytes: Long = 0
    private var maxInflight: Int = 0
    private var replyBufferBytes: Long = 0

    internal fun addChannel(channel: HttpChannel) {
        synchronized(lock) { channels.add(channel) }
    }

    internal fun removeChannel(channel: HttpChannel) {
        synchronized(lock) { channels.remove(channel) }
    }

    internal fun channelCount(): Int = synchronized(lock) { channels.size }

    internal fun tcpConnectionsCount(): Int = synchronized(lock) { tcpConnections }

    internal fun failedUntilNow(): Double = synchronized(lock) { failedUntil }

    internal fun snapshotChannels(): List<HttpChannel> = synchronized(lock) { channels.toList() }

    internal fun hasCapacity(length: Int): Boolean = synchronized(lock) { hasCapacityLocked(length) }

    private fun hasCapacityLocked(length: Int): Boolean =
        inflight < MAX_LANE_REQUESTS && queuedBytes + length <= MAX_LANE_BYTES

    internal fun inflightCount(): Int = synchronized(lock) { inflight }

    internal fun shouldLogCapacity(now: Double): Boolean = synchronized(lock) {
        if (now >= nextCapacityLog) {
            nextCapacityLog = now + DIAGNOSTIC_INTERVAL
            true
        } else {
            false
        }
    }

    internal fun incrementCapacityRotations() {
        synchronized(lock) { capacityRotations++ }
    }

    internal suspend fun reserve(length: Int, wait: Boolean, checkCancel: () -> Unit): Boolean {
        synchronized(lock) {
            if (!wait && !hasCapacityLocked(length)) return false
            if (wait) {
                val deadline = System.nanoTime() + REQUEST_TIMEOUT_MS * 1_000_000L
                while (!closed && !hasCapacityLocked(length)) {
                    checkCancel()
                    val rem = deadline - System.nanoTime()
                    if (rem <= 0) throw H2TimeoutException("H2 lane capacity exhausted")
                    lock.awaitLocked(minOf(rem, WAIT_SLICE_NANOS))
                }
            }
            if (closed) throw IOException("H2 lane closed")
            inflight++
            queuedBytes += length
            if (inflight > maxInflight) maxInflight = inflight
            return true
        }
    }

    internal fun release(length: Int) {
        synchronized(lock) {
            inflight--
            queuedBytes -= length
            lock.signalAllLocked()
        }
    }

    private suspend fun ensureConnection(): H2Connection {
        val fast = synchronized(lock) {
            if (closed) throw IOException("H2 transport closed")
            val c = connection
            if (c != null && !c.isFailed()) c else null
        }
        if (fast != null) return fast
        return connectMutex.withLock {
            var existing: H2Connection? = null
            var old: H2Connection? = null
            synchronized(lock) {
                if (closed) throw IOException("H2 transport closed")
                val c = connection
                if (c != null && !c.isFailed()) {
                    existing = c
                } else {
                    old = c
                    connection = null
                }
            }
            if (existing != null) {
                existing!!
            } else {
                if (old != null) {
                    try {
                        old!!.close()
                    } catch (_: Exception) {
                    }
                }
                val attemptNo = synchronized(lock) {
                    if (closed) throw IOException("H2 transport closed")
                    tcpConnections++
                    tcpConnections
                }
                stats.h2TcpConnections.incrementAndGet()
                val channelCount = synchronized(lock) { channels.size }
                logDebug("H2 lane=$laneId TCP_OPEN connection=$attemptNo host=$host channels=$channelCount")
                val created = try {
                    H2Connection.connect(host, 443, CONNECT_TIMEOUT_MS, MAX_LANE_REQUESTS)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw (if (e is IOException) e else IOException(e.message ?: e.toString(), e))
                }
                var closedDuring = false
                synchronized(lock) {
                    if (closed) closedDuring = true else connection = created
                }
                if (closedDuring) {
                    created.close()
                    throw IOException("H2 transport closed")
                }
                created
            }
        }
    }

    suspend fun preflight() {
        val started = nowSec()
        val conn = ensureConnection()
        val response = conn.startRequest(
            method = "HEAD",
            authority = host,
            path = "/api",
            extraHeaders = emptyList(),
            body = ByteArray(0),
            timeoutMs = CONNECT_TIMEOUT_MS.toLong(),
        )
        try {
            val status = response.status
            if (!(status in 200..299 || status == 405 || status == 501)) {
                val ray = response.headers["cf-ray"] ?: "-"
                throw IOException("CF /api preflight HTTP $status cf_ray=$ray")
            }
            val ms = (nowSec() - started) * 1000.0
            logDebug(
                "H2 lane=$laneId ready host=$host status=$status ms=${String.format(Locale.US, "%.0f", ms)}"
            )
        } finally {
            response.release()
        }
    }

    private fun sanitizeCfRay(raw: String): String {
        val sb = StringBuilder()
        val limit = minOf(raw.length, 64)
        for (i in 0 until limit) {
            val c = raw[i]
            if ((c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '-') sb.append(c)
        }
        return if (sb.isEmpty()) "-" else sb.toString()
    }

    private fun parseLeInt32(buf: ByteArray): Int =
        (buf[0].toInt() and 0xFF) or
            ((buf[1].toInt() and 0xFF) shl 8) or
            ((buf[2].toInt() and 0xFF) shl 16) or
            ((buf[3].toInt() and 0xFF) shl 24)

    internal suspend fun post(
        body: ByteArray,
        channelId: Int,
        replay: Boolean,
        channel: HttpChannel?,
        entry: RequestEntry?,
    ): ByteArray {
        val started = nowSec()
        synchronized(lock) {
            requests++
            if (replay) replays++
        }
        stats.h2Requests.incrementAndGet()
        val receiving = AtomicBoolean(false)
        val ch = channel
        val ent = entry
        val responseStarted: () -> Unit = {
            if (receiving.compareAndSet(false, true)) {
                ch?.onResponseStarted(ent)
            }
        }
        val onRequestSent: () -> Unit = {
            ch?.onRequestSent(ent)
        }
        var buffered = 0
        var response: H2ResponseStream? = null
        try {
            val conn = ensureConnection()
            val resp = conn.startRequest(
                method = "POST",
                authority = host,
                path = "/api",
                extraHeaders = listOf(
                    "content-type" to "application/octet-stream",
                    "accept-encoding" to "identity",
                ),
                body = body,
                timeoutMs = REQUEST_TIMEOUT_MS,
                onRequestSent = onRequestSent,
                onResponseStarted = responseStarted,
            )
            response = resp
            val headersAt = nowSec()
            synchronized(lock) {
                if (headersAt - started >= SLOW_RESPONSE_SECONDS) slowHeaders++
                maxHeadersSeconds = maxOf(maxHeadersSeconds, headersAt - started)
            }
            val status = resp.status
            val ray = sanitizeCfRay(resp.headers["cf-ray"] ?: "-")
            if (status == 403 || status == 404 || status == 429 || status == 444) {
                throw MTProtoTransportError(-status, "HTTP $status cf_ray=$ray")
            }
            if (status != 200) {
                throw IOException("CF /api HTTP $status cf_ray=$ray")
            }
            val contentType = resp.headers["content-type"] ?: ""
            if (contentType.lowercase(Locale.US).contains("text/html")) {
                throw IllegalArgumentException("CF /api returned HTML instead of MTProto")
            }
            responseStarted()
            val lengthHeader = resp.headers["content-length"]
            val declaredLength: Int? = if (lengthHeader != null) {
                lengthHeader.trim().toIntOrNull()
                    ?: throw NumberFormatException("invalid Content-Length: $lengthHeader")
            } else {
                null
            }
            if (declaredLength != null && (declaredLength < 0 || declaredLength > MAX_PACKET)) {
                throw H2BufferExceededException("H2 response Content-Length exceeds native packet bound")
            }
            val content = ByteArrayOutputStream()
            var received = 0
            while (true) {
                val chunk = resp.readChunk() ?: break
                if (chunk.isEmpty()) continue
                if (received + chunk.size > MAX_PACKET) {
                    throw H2BufferExceededException("H2 response exceeds native packet bound")
                }
                val allowed = synchronized(lock) {
                    if (replyBufferBytes + chunk.size > MAX_LANE_REPLY_BYTES) {
                        false
                    } else {
                        replyBufferBytes += chunk.size
                        true
                    }
                }
                if (!allowed) throw ReplyBufferFull("H2 lane response buffers exceeded bound")
                buffered += chunk.size
                content.write(chunk)
                received += chunk.size
                if (ch != null) ch.onLaneProgress()
            }
            val bytes = content.toByteArray()
            val contentEncoding = resp.headers["content-encoding"] ?: "identity"
            if (declaredLength != null && contentEncoding == "identity" && received != declaredLength) {
                throw IllegalArgumentException("incomplete H2 response body")
            }
            if (bytes.isNotEmpty() && bytes.size % 4 != 0) {
                throw IllegalArgumentException("CF /api response is not an aligned MTProto packet")
            }
            if (bytes.size == 4) {
                val code = parseLeInt32(bytes)
                if (code < 0) throw MTProtoTransportError(code, "HTTP 200 payload")
            }
            val finished = nowSec()
            val bodySeconds = finished - headersAt
            var logSlow = false
            synchronized(lock) {
                responses++
                maxBodySeconds = maxOf(maxBodySeconds, bodySeconds)
                if (bodySeconds >= SLOW_RESPONSE_SECONDS) slowBodies++
                if (finished - started >= SLOW_RESPONSE_SECONDS) {
                    val nextSlow = if (received > 4096) nextLargeSlowLog else nextSlowLog
                    if (finished >= nextSlow) {
                        if (received > 4096) nextLargeSlowLog = finished + DIAGNOSTIC_INTERVAL
                        else nextSlowLog = finished + DIAGNOSTIC_INTERVAL
                        logSlow = true
                    }
                }
            }
            if (logSlow) {
                logDebug(
                    "H2 SLOW lane=$laneId channel=$channelId bytes=$received replay=$replay " +
                        "headers_ms=${String.format(Locale.US, "%.0f", (headersAt - started) * 1000.0)} " +
                        "body_ms=${String.format(Locale.US, "%.0f", bodySeconds * 1000.0)}"
                )
            }
            return bytes
        } catch (e: CancellationException) {
            throw e
        } catch (e: MTProtoTransportError) {
            synchronized(lock) { errors++ }
            throw e
        } catch (e: ReplyBufferFull) {
            throw e
        } catch (e: Exception) {
            synchronized(lock) {
                errors++
                failedUntil = nowSec() + DOMAIN_COOLDOWN
            }
            throw e
        } finally {
            response?.release()
            if (buffered > 0) {
                val toSubtract = buffered
                synchronized(lock) { replyBufferBytes -= toSubtract }
            }
            if (receiving.get()) {
                ch?.onReceivingDone(ent)
            }
        }
    }

    internal fun logWait(now: Double) {
        if (!ProxyLogger.verbose) return
        val snapshot = snapshotChannels()
        if (snapshot.isEmpty()) return
        val waiting = snapshot.filter { ch ->
            ch.isWaitingSlow(now) && now - ch.lastNativeSend <= REPLAY_MAX_AGE
        }.sortedBy { it.channelId }
        if (waiting.isEmpty()) return
        val shouldLog = synchronized(lock) {
            if (now < nextWaitLog) false else {
                nextWaitLog = now + DIAGNOSTIC_INTERVAL
                true
            }
        }
        if (!shouldLog) return
        var inflightNow = 0
        var buf = 0L
        synchronized(lock) {
            inflightNow = inflight
            buf = replyBufferBytes
        }
        logDebug(
            "H2 WAIT lane=$laneId affected=${waiting.size} inflight=$inflightNow body_buffer=$buf [" +
                waiting.take(8).joinToString("; ") { it.waitState(now) } + "]"
        )
    }

    internal fun summary(): String = synchronized(lock) {
        String.format(
            Locale.US,
            "lane=%d host=%s channels=%d tcp_connections=%d requests=%d replies=%d " +
                "errors=%d inflight=%d max_inflight=%d queued_bytes=%d reply_buffer_bytes=%d " +
                "replays=%d capacity_rotations=%d slow_headers=%d slow_bodies=%d " +
                "max_headers_ms=%.0f max_body_ms=%.0f",
            laneId, host, channels.size, tcpConnections, requests, responses,
            errors, inflight, maxInflight, queuedBytes, replyBufferBytes,
            replays, capacityRotations, slowHeaders, slowBodies,
            maxHeadersSeconds * 1000.0, maxBodySeconds * 1000.0
        )
    }

    internal fun markClosed() {
        synchronized(lock) {
            closed = true
            lock.signalAllLocked()
        }
    }

    suspend fun close() {
        var toClose: List<HttpChannel> = emptyList()
        synchronized(lock) {
            if (closeDone) return
            closeDone = true
            closed = true
            toClose = channels.toList()
            lock.signalAllLocked()
        }
        for (ch in toClose) {
            try {
                ch.close()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        val conn = synchronized(lock) {
            val c = connection
            connection = null
            c
        }
        conn?.close()
        logDebug("H2 CLOSED ${summary()}")
    }
}

class CfH2Pool {
    private val poolLock = Any()
    private val lanes = LinkedHashMap<String, HttpLane>()
    private val locks = HashMap<String, Mutex>()
    private val failedUntil = HashMap<String, Double>()
    private val setupRetryAfter = HashMap<Int, Double>()
    private var nextLane = 0
    private var nextChannel = 0

    @Volatile
    private var closed = false

    private val cleanScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun open(dc: Int, label: String): HttpChannel? {
        if (closed) throw IOException("H2 pool closed")
        if (Build.VERSION.SDK_INT < 29) return null
        if (!proxyConfig.h2Enabled) return null
        val retryAt = synchronized(poolLock) { setupRetryAfter[dc] ?: 0.0 }
        if (nowSec() < retryAt) return null
        try {
            return withTimeout(SETUP_TIMEOUT_MS) { openInternal(dc, label) }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            synchronized(poolLock) { setupRetryAfter[dc] = nowSec() + DOMAIN_COOLDOWN }
            stats.h2Errors.incrementAndGet()
            logWarn("[$label] H2 DC$dc setup timed out; using WS for ${DOMAIN_COOLDOWN.toLong()}s")
            return null
        }
    }

    private suspend fun openInternal(dc: Int, label: String): HttpChannel? {
        if (closed) throw IOException("H2 pool closed")
        if (!Constants.DC_DEFAULT_IPS.containsKey(dc)) {
            logWarn("[$label] H2 unsupported DC$dc -> existing WS route")
            return null
        }
        for (baseDomain in balancer.getDomainsForDc(dc)) {
            currentCoroutineContext().ensureActive()
            if (CfWebSocket.tlsInCooldown(baseDomain)) continue
            val host = "kws$dc.$baseDomain"
            val hostLock = synchronized(poolLock) { locks.getOrPut(host) { Mutex() } }
            var channel: HttpChannel? = null
            hostLock.lock()
            try {
                if (closed) throw IOException("H2 pool closed")
                var existingLane: HttpLane? = null
                var failedHost = 0.0
                synchronized(poolLock) {
                    existingLane = lanes[host]
                    failedHost = failedUntil[host] ?: 0.0
                }
                val laneFailed = existingLane?.failedUntilNow() ?: 0.0
                if (nowSec() < maxOf(failedHost, laneFailed)) {
                    channel = null
                } else {
                    var active = existingLane
                    var preflightFailed = false
                    if (active == null) {
                        val laneId = synchronized(poolLock) { ++nextLane }
                        val created = HttpLane(host, laneId)
                        var ok = false
                        try {
                            currentCoroutineContext().ensureActive()
                            created.preflight()
                            currentCoroutineContext().ensureActive()
                            ok = true
                        } catch (e: CancellationException) {
                            created.close()
                            throw e
                        } catch (e: Exception) {
                            stats.h2Errors.incrementAndGet()
                            synchronized(poolLock) { failedUntil[host] = nowSec() + DOMAIN_COOLDOWN }
                            logWarn(
                                "[$label] H2 lane=${created.laneId} preflight failed host=$host: " +
                                    "${e.javaClass.simpleName}: ${e.message}"
                            )
                            created.close()
                        }
                        if (!ok) {
                            preflightFailed = true
                        } else {
                            val poolClosed = synchronized(poolLock) {
                                if (closed) {
                                    true
                                } else {
                                    lanes[host] = created
                                    false
                                }
                            }
                            if (poolClosed) {
                                created.close()
                                throw IOException("H2 pool closed during preflight")
                            }
                            active = created
                        }
                    }
                    if (!preflightFailed && active != null) {
                        val channelId = synchronized(poolLock) {
                            if (closed) throw IOException("H2 pool closed")
                            ++nextChannel
                        }
                        val createdChannel = HttpChannel(active, channelId, label)
                        balancer.updateDomainForDc(dc, baseDomain)
                        logInfo(
                            "[$label] ROUTE DC$dc media -> H2 lane=${active.laneId} " +
                                "channel=${createdChannel.channelId} host=$host " +
                                "channels=${active.channelCount()} tcp_connections=${active.tcpConnectionsCount()}"
                        )
                        channel = createdChannel
                    }
                }
            } finally {
                hostLock.unlock()
            }
            if (channel != null) return channel
        }
        logDebug("[$label] H2 DC$dc unavailable; using WS")
        return null
    }

    fun logStats() {
        val snapshot = synchronized(poolLock) { lanes.values.toList() }
        for (lane in snapshot) {
            if (lane.channelCount() > 0) logDebug("H2 STATS ${lane.summary()}")
        }
    }

    fun close() {
        var toClose: List<HttpLane> = emptyList()
        synchronized(poolLock) {
            if (closed) return
            closed = true
            toClose = lanes.values.toList()
            lanes.clear()
        }
        for (lane in toClose) lane.markClosed()
        if (toClose.isEmpty()) return
        cleanScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                for (lane in toClose) {
                    try {
                        lane.close()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}

private class NativePacket(val body: ByteArray, val quick: Boolean)

private fun leInt32Bytes(value: Int): ByteArray = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value ushr 8) and 0xFF).toByte(),
    ((value ushr 16) and 0xFF).toByte(),
    ((value ushr 24) and 0xFF).toByte(),
)

private fun putLeInt32(buf: ByteArray, off: Int, value: Int) {
    buf[off] = (value and 0xFF).toByte()
    buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
    buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
    buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
}

private fun readLeUInt24(buf: ByteArray, off: Int): Int =
    (buf[off].toInt() and 0xFF) or
        ((buf[off + 1].toInt() and 0xFF) shl 8) or
        ((buf[off + 2].toInt() and 0xFF) shl 16)

private fun readLeUInt32Long(buf: ByteArray, off: Int): Long =
    (buf[off].toLong() and 0xFFL) or
        ((buf[off + 1].toLong() and 0xFFL) shl 8) or
        ((buf[off + 2].toLong() and 0xFFL) shl 16) or
        ((buf[off + 3].toLong() and 0xFFL) shl 24)

private fun readPacket(io: DuplexIo, decryptor: AesCtr, tag: ByteArray): NativePacket {
    fun plaintext(count: Int): ByteArray = decryptor.update(io.readExact(count))
    var quick = false
    var length = 0L
    if (tag.contentEquals(Constants.PROTO_TAG_ABRIDGED)) {
        val first = plaintext(1)[0].toInt() and 0xFF
        quick = (first and 0x80) != 0
        var words = (first and 0x7F).toLong()
        if (words == 0x7FL) {
            val ext = plaintext(3)
            words = readLeUInt24(ext, 0).toLong()
        }
        length = words * 4L
    } else {
        val hdr = plaintext(4)
        val value = readLeUInt32Long(hdr, 0)
        quick = (value and 0x80000000L) != 0L
        length = value and 0x7FFFFFFFL
    }
    val secure = tag.contentEquals(Constants.PROTO_TAG_SECURE)
    val maxLength = MAX_PACKET.toLong() + (if (secure) MAX_PLAIN_PADDING.toLong() else 0L)
    if (length < 24L || length > maxLength) {
        throw IllegalArgumentException("native packet length outside supported range: $length")
    }
    var body = plaintext(length.toInt())
    if (secure) {
        var packetLength = 0L
        var maxPadding = 0
        if (body.size >= 20 && (0 until 8).all { body[it].toInt() == 0 }) {
            packetLength = 20L + readLeUInt32Long(body, 16)
            maxPadding = MAX_PLAIN_PADDING
        } else {
            packetLength = 24L + ((length - 24L) / 16L) * 16L
            maxPadding = 15
        }
        val padding = length - packetLength
        if (packetLength < 24L || packetLength > length || padding > maxPadding.toLong()) {
            throw IllegalArgumentException(
                "invalid padded native packet: frame=$length packet=$packetLength " +
                    "padding=$padding limit=$maxPadding"
            )
        }
        body = body.copyOf(packetLength.toInt())
    }
    if (body.size % 4 != 0 || body.size > MAX_PACKET) {
        throw IllegalArgumentException("invalid native packet alignment or size")
    }
    return NativePacket(body, quick)
}

private val replyRandom = SecureRandom()

private fun encodeReply(body: ByteArray, tag: ByteArray): ByteArray {
    if (body.isEmpty() || body.size % 4 != 0 || body.size > MAX_PACKET) {
        throw IllegalArgumentException("invalid HTTP MTProto response length: ${body.size}")
    }
    if (tag.contentEquals(Constants.PROTO_TAG_ABRIDGED)) {
        val words = body.size / 4
        val prefix: ByteArray = if (words < 0x7F) {
            byteArrayOf(words.toByte())
        } else {
            byteArrayOf(0x7F, (words and 0xFF).toByte(), ((words ushr 8) and 0xFF).toByte(), ((words ushr 16) and 0xFF).toByte())
        }
        val out = ByteArray(prefix.size + body.size)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        System.arraycopy(body, 0, out, prefix.size, body.size)
        return out
    }
    val padding: ByteArray = if (tag.contentEquals(Constants.PROTO_TAG_SECURE)) {
        val n = replyRandom.nextInt(4)
        val p = ByteArray(n)
        if (n > 0) replyRandom.nextBytes(p)
        p
    } else {
        ByteArray(0)
    }
    val total = body.size + padding.size
    val out = ByteArray(4 + total)
    putLeInt32(out, 0, total)
    System.arraycopy(body, 0, out, 4, body.size)
    if (padding.isNotEmpty()) System.arraycopy(padding, 0, out, 4 + body.size, padding.size)
    return out
}

private fun writeNative(io: DuplexIo, ctx: CryptoCtx, data: ByteArray) {
    try {
        io.write(ctx.cltEnc.update(data))
        io.flush()
    } catch (e: IOException) {
        throw NativeDeliveryError(e.message ?: e.toString())
    }
}

private suspend fun uploadLoop(io: DuplexIo, channel: HttpChannel, ctx: CryptoCtx, tag: ByteArray) {
    while (true) {
        val packet = try {
            readPacket(io, ctx.cltDec, tag)
        } catch (e: EOFException) {
            throw e
        } catch (e: IOException) {
            throw NativeDeliveryError(e.message ?: e.toString())
        }
        channel.send(packet.body, packet.quick)
    }
}

private suspend fun downloadLoop(io: DuplexIo, channel: HttpChannel, ctx: CryptoCtx, tag: ByteArray) {
    while (true) {
        val body = channel.receive()
        if (channel.closed) throw NativeDeliveryError("H2 channel closed before native response")
        channel.onDeliveringStart()
        try {
            writeNative(io, ctx, encodeReply(body, tag))
        } finally {
            channel.onDeliveringEnd()
        }
        channel.addDownDelivered(body.size)
    }
}

private suspend fun trackTask(errRef: AtomicReference<Throwable?>, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        errRef.set(e)
    }
}

suspend fun bridgeH2(io: DuplexIo, channel: HttpChannel, ctx: CryptoCtx, tag: ByteArray) {
    val uploadErr = AtomicReference<Throwable?>(null)
    val downloadErr = AtomicReference<Throwable?>(null)
    val recoverErr = AtomicReference<Throwable?>(null)
    try {
        coroutineScope {
            val jobs = ArrayList<Job>(3)
            jobs.add(launch(Dispatchers.IO) {
                trackTask(uploadErr) { uploadLoop(io, channel, ctx, tag) }
            })
            jobs.add(launch(Dispatchers.IO) {
                trackTask(downloadErr) { downloadLoop(io, channel, ctx, tag) }
            })
            jobs.add(launch(Dispatchers.IO) {
                trackTask(recoverErr) { channel.recoveryLoop() }
            })
            var done: List<Job> = emptyList()
            try {
                select<Unit> {
                    for (job in jobs) job.onJoin {}
                }
                done = jobs.filter { it.isCompleted }
            } finally {
                for (job in jobs) job.cancel()
                withContext(NonCancellable) {
                    for (job in jobs) {
                        try {
                            job.join()
                        } catch (_: CancellationException) {
                        }
                    }
                }
            }
            val te = channel.transportError
            if (te != null) {
                writeNative(io, ctx, encodeReply(leInt32Bytes(te), tag))
                channel.addTransportErrorDelivered()
            } else {
                var failure: Throwable? = null
                if (jobs[0] in done) failure = uploadErr.get()
                if (failure == null && jobs[1] in done) failure = downloadErr.get()
                if (failure == null && jobs[2] in done) failure = recoverErr.get()
                failure?.let { throw it }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: EOFException) {
        logDebug("[${channel.label}] H2 channel=${channel.channelId} native EOF")
    } catch (e: NativeDeliveryError) {
        logDebug("[${channel.label}] H2 channel=${channel.channelId} native closed: ${e.message}")
    } catch (e: Exception) {
        if (!channel.closed) {
            logWarn(
                "[${channel.label}] H2 channel=${channel.channelId} bridge ended: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
        }
    } finally {
        channel.close()
    }
}

