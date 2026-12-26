package io.sholdon.tgwsproxy.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.SocketTimeoutException

data class DiagRow(
    val label: String,
    val ok: Boolean,
    val detail: String = "",
)

object Diagnostics {
    private const val PROBE_TIMEOUT_MS = 2500L
    private const val BUDGET_MS = 15000L
    private fun nowMs() = System.nanoTime() / 1_000_000
    private val CF_TEST_DCS = listOf(1, 2, 3, 4, 5, 203)
    private val WORKER_TEST_DST = mapOf(
        1 to "149.154.175.50",
        2 to "149.154.167.51",
        3 to "149.154.175.100",
        4 to "149.154.167.91",
        5 to "149.154.171.5",
        203 to "91.105.192.100",
    )

    private fun probe(host: String, path: String, secure: Boolean, timeoutMs: Long = PROBE_TIMEOUT_MS): String? {
        return try {
            val ws = RawWebSocket.connect(
                host = host,
                domain = host,
                timeoutMs = timeoutMs,
                path = path,
                secure = secure,
                bufferSize = 128 * 1024,
            )
            ws.close()
            null
        } catch (e: SocketTimeoutException) {
            "таймаут"
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            if (msg.length > 60) msg.take(60) else msg
        }
    }

    suspend fun testCfProxy(config: ProxyConfig): List<DiagRow> = withContext(Dispatchers.IO) {
        val secure = !config.disableSecure
        val rows = ArrayList<DiagRow>()
        val domains = if (config.cfproxyUserDomains.isNotEmpty()) {
            config.cfproxyUserDomains
        } else {
            val pool = balancer.getDomainsForDc(2)
            if (pool.isNotEmpty()) pool else CfDomains.DEFAULT_DOMAINS
        }
        val deadline = nowMs() + BUDGET_MS
        for (dc in CF_TEST_DCS) {
            var lastError = "нет ответа"
            var okDomain: String? = null
            for (base in domains) {
                val remaining = deadline - nowMs()
                if (remaining <= 0) {
                    if (okDomain == null && lastError == "нет ответа") lastError = "таймаут проверки"
                    break
                }
                val host = "kws$dc.$base"
                val err = probe(host, Constants.WS_PATH, secure, minOf(PROBE_TIMEOUT_MS, remaining))
                if (err == null) {
                    okDomain = base
                    break
                }
                lastError = err
            }
            rows.add(DiagRow("DC$dc", okDomain != null, okDomain ?: lastError))
        }
        rows
    }

    suspend fun testCfWorker(config: ProxyConfig): List<DiagRow> = withContext(Dispatchers.IO) {
        val workerDomains = config.cfproxyWorkerDomains
        if (workerDomains.isEmpty()) {
            return@withContext listOf(DiagRow("Worker", false, "домены не заданы"))
        }
        val secure = !config.disableSecure
        val rows = ArrayList<DiagRow>()
        val deadline = nowMs() + BUDGET_MS
        for (domain in workerDomains) {
            var okCount = 0
            var lastError = "нет ответа"
            for (dc in CF_TEST_DCS) {
                val dst = WORKER_TEST_DST[dc] ?: continue
                val remaining = deadline - nowMs()
                if (remaining <= 0) {
                    if (lastError == "нет ответа") lastError = "таймаут проверки"
                    break
                }
                val path = "/apiws?dst=$dst&dc=$dc"
                val err = probe(domain, path, secure, minOf(PROBE_TIMEOUT_MS, remaining))
                if (err == null) okCount++ else lastError = err
            }
            val total = WORKER_TEST_DST.size
            rows.add(
                DiagRow(
                    label = domain,
                    ok = okCount == total,
                    detail = if (okCount == total) "$okCount/$total" else "$okCount/$total, $lastError",
                )
            )
        }
        rows
    }
}
