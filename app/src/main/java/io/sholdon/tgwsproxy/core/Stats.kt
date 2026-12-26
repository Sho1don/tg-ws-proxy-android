package io.sholdon.tgwsproxy.core

import java.util.concurrent.atomic.AtomicLong

class Stats {
    val connectionsTotal = AtomicLong()
    val connectionsActive = AtomicLong()
    val connectionsWs = AtomicLong()
    val connectionsH2 = AtomicLong()
    val h2TcpConnections = AtomicLong()
    val h2Requests = AtomicLong()
    val h2Errors = AtomicLong()
    val connectionsTcpFallback = AtomicLong()
    val connectionsCfProxy = AtomicLong()
    val connectionsFronting = AtomicLong()
    val connectionsBad = AtomicLong()
    val connectionsMasked = AtomicLong()
    val wsErrors = AtomicLong()
    val bytesUp = AtomicLong()
    val bytesDown = AtomicLong()
    val poolHits = AtomicLong()
    val poolMisses = AtomicLong()
    val cfPoolHits = AtomicLong()
    val cfPoolMisses = AtomicLong()


    fun summary(): String {
        val poolTotal = poolHits.get() + poolMisses.get()
        val poolS = if (poolTotal > 0) "${poolHits.get()}/$poolTotal" else "n/a"
        val cfTotal = cfPoolHits.get() + cfPoolMisses.get()
        val cfS = if (cfTotal > 0) "${cfPoolHits.get()}/$cfTotal" else "n/a"
        return "total=${connectionsTotal.get()} active=${connectionsActive.get()} " +
            "ws=${connectionsWs.get()} h2=${connectionsH2.get()} h2_tcp=${h2TcpConnections.get()} " +
            "h2_req=${h2Requests.get()} h2_err=${h2Errors.get()} tcp_fb=${connectionsTcpFallback.get()} " +
            "cf=${connectionsCfProxy.get()} front=${connectionsFronting.get()} bad=${connectionsBad.get()} " +
            "masked=${connectionsMasked.get()} err=${wsErrors.get()} pool=$poolS cf_pool=$cfS " +
            "up=${Constants.humanBytes(bytesUp.get())} down=${Constants.humanBytes(bytesDown.get())}"
    }

    fun snapshot(): StatsSnapshot = StatsSnapshot(
        total = connectionsTotal.get(),
        active = connectionsActive.get(),
        ws = connectionsWs.get(),
        h2 = connectionsH2.get(),
        h2Requests = h2Requests.get(),
        h2Errors = h2Errors.get(),
        h2Tcp = h2TcpConnections.get(),
        tcpFallback = connectionsTcpFallback.get(),
        cfProxy = connectionsCfProxy.get(),
        fronting = connectionsFronting.get(),
        bad = connectionsBad.get(),
        masked = connectionsMasked.get(),
        wsErrors = wsErrors.get(),
        bytesUp = bytesUp.get(),
        bytesDown = bytesDown.get(),
        poolHits = poolHits.get(),
        poolMisses = poolMisses.get(),
        cfPoolHits = cfPoolHits.get(),
        cfPoolMisses = cfPoolMisses.get(),
    )
}

data class StatsSnapshot(
    val total: Long,
    val active: Long,
    val ws: Long,
    val h2: Long,
    val h2Requests: Long,
    val h2Errors: Long,
    val h2Tcp: Long,
    val tcpFallback: Long,
    val cfProxy: Long,
    val fronting: Long,
    val bad: Long,
    val masked: Long,
    val wsErrors: Long,
    val bytesUp: Long,
    val bytesDown: Long,
    val poolHits: Long,
    val poolMisses: Long,
    val cfPoolHits: Long,
    val cfPoolMisses: Long,
)

val stats = Stats()
