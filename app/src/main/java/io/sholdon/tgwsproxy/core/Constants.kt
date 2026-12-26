package io.sholdon.tgwsproxy.core

import java.util.Locale
import kotlin.math.abs

object Constants {
    const val HANDSHAKE_LEN = 64
    const val SKIP_LEN = 8
    const val PREKEY_LEN = 32
    const val IV_LEN = 16
    const val PROTO_TAG_POS = 56
    const val DC_IDX_POS = 60

    val PROTO_TAG_ABRIDGED = byteArrayOf(0xEF.toByte(), 0xEF.toByte(), 0xEF.toByte(), 0xEF.toByte())
    val PROTO_TAG_INTERMEDIATE = byteArrayOf(0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte())
    val PROTO_TAG_SECURE = byteArrayOf(0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte())

    val PROTO_ABRIDGED_INT = 0xEFEFEFEF.toInt()
    val PROTO_INTERMEDIATE_INT = 0xEEEEEEEE.toInt()
    val PROTO_PADDED_INTERMEDIATE_INT = 0xDDDDDDDD.toInt()

    val RESERVED_FIRST_BYTES = setOf(0xEF)
    val RESERVED_STARTS: List<ByteArray> = listOf(
        "HEAD".toByteArray(), "POST".toByteArray(), "GET ".toByteArray(),
        byteArrayOf(0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte(), 0xEE.toByte()),
        byteArrayOf(0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte()),
        byteArrayOf(0x16, 0x03, 0x01, 0x02),
        "OPTI".toByteArray(),
    )

    val DC_DEFAULT_IPS: Map<Int, String> = mapOf(
        1 to "149.154.175.50",
        2 to "149.154.167.51",
        3 to "149.154.175.100",
        4 to "149.154.167.91",
        5 to "149.154.171.5",
        203 to "91.105.192.100",
    )

    val DC_TEST_IPS: Map<Int, String> = mapOf(
        1 to "149.154.175.10",
        2 to "149.154.167.40",
        3 to "149.154.175.117",
    )

    const val WS_PATH = "/apiws"
    const val WS_PATH_TEST = "/apiws_test"

    fun wsDomains(dc: Int, isMedia: Boolean): List<String> {
        val realDc = if (dc == 203) 2 else dc
        return if (!isMedia) listOf("kws$realDc.web.telegram.org")
        else listOf("kws$realDc-1.web.telegram.org", "kws$realDc.web.telegram.org")
    }

    fun humanBytes(n: Long): String {
        var value = n.toDouble()
        for (unit in listOf("B", "KB", "MB", "GB")) {
            if (abs(value) < 1024) return String.format(Locale.US, "%.1f%s", value, unit)
            value /= 1024
        }
        return String.format(Locale.US, "%.1fTB", value)
    }

    fun startsWith(data: ByteArray, prefix: ByteArray): Boolean {
        if (data.size < prefix.size) return false
        for (i in prefix.indices) if (data[i] != prefix[i]) return false
        return true
    }

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    fun parseHex(s: String): ByteArray {
        require(s.length % 2 == 0)
        return ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }
}
