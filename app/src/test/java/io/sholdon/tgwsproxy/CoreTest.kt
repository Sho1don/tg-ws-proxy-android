package io.sholdon.tgwsproxy

import io.sholdon.tgwsproxy.core.AesCtr
import io.sholdon.tgwsproxy.core.BatteryVendor
import io.sholdon.tgwsproxy.core.CfDomains
import io.sholdon.tgwsproxy.core.Constants
import io.sholdon.tgwsproxy.core.DeviceOem
import io.sholdon.tgwsproxy.core.DirectRouteHealth
import io.sholdon.tgwsproxy.core.FakeTls
import io.sholdon.tgwsproxy.core.FakeTlsReplayCache
import io.sholdon.tgwsproxy.core.MsgSplitter
import io.sholdon.tgwsproxy.core.ProxyConfig
import io.sholdon.tgwsproxy.core.SettingsDraft
import io.sholdon.tgwsproxy.core.SettingsValidationException
import io.sholdon.tgwsproxy.core.WsBridgeResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

class CoreTest {
    @Test
    fun cfDomainsDecode() {
        assertEquals("pclead.co.uk", CfDomains.decode("virkgj.com"))
        assertEquals(20, CfDomains.DEFAULT_DOMAINS.size)
        assertTrue(CfDomains.isValid("pclead.co.uk"))
        assertFalse(CfDomains.isValid("bad_domain"))
        assertFalse(CfDomains.isValid(".co.uk"))
    }

    @Test
    fun batteryVendorDetection() {
        assertEquals(
            BatteryVendor.HONOR,
            DeviceOem.resolveBatteryVendor("HONOR", "HONOR", emptyMap(), "", "", emptySet()),
        )
        assertEquals(
            BatteryVendor.HUAWEI,
            DeviceOem.resolveBatteryVendor("HUAWEI", "HUAWEI", emptyMap(), "", "", emptySet()),
        )
        assertEquals(
            BatteryVendor.HONOR,
            DeviceOem.resolveBatteryVendor("unknown", "unknown", emptyMap(), "", "", setOf("com.hihonor.systemmanager")),
        )
        assertEquals(
            BatteryVendor.COLOR_OS,
            DeviceOem.resolveBatteryVendor("realme", "realme", mapOf("ro.build.version.realmeui" to "6.0"), "", "", emptySet()),
        )
        assertEquals(
            BatteryVendor.COLOR_OS,
            DeviceOem.resolveBatteryVendor("OnePlus", "OnePlus", emptyMap(), "OxygenOS 17", "", emptySet()),
        )
        assertNull(
            DeviceOem.resolveBatteryVendor("Google", "google", emptyMap(), "UP1A", "", emptySet()),
        )
    }

    @Test
    fun directRouteHealthOpensOnShortUpstreamFailures() {
        DirectRouteHealth.reset()
        assertTrue(DirectRouteHealth.allow())
        DirectRouteHealth.report(WsBridgeResult(0, "upstream: ws_close", 0.1))
        assertTrue(DirectRouteHealth.allow())
        DirectRouteHealth.report(WsBridgeResult(12, "upstream: ws_close", 0.1))
        assertFalse(DirectRouteHealth.allow())
        DirectRouteHealth.reset()
        assertTrue(DirectRouteHealth.allow())
    }

    @Test
    fun defaultSettingsValidate() {
        val default = ProxyConfig.default()
        val draft = SettingsDraft.from(default)
        val validated = draft.validate()
        assertEquals(default.host, validated.host)
        assertEquals(default.port, validated.port)
        assertEquals(default.secret, validated.secret)
        assertEquals(default.dcIps, validated.dcIps)
        assertEquals(default.appearance, "dark")
        assertTrue(validated.dynamicColor)
        assertTrue(validated.fallbackCfproxy)
        assertTrue(validated.cfproxyH2Media)
        assertEquals(listOf("ws", "cf", "h2", "worker", "tcp"), validated.autoRoutes)
    }

    @Test
    fun autoRouteSelectionIsNormalized() {
        val base = SettingsDraft.from(ProxyConfig.default())
        val selected = base.copy(
            autoRoute = true,
            autoRoutes = listOf("tcp", "cf", "cf", "bogus"),
        ).validate()
        assertEquals(listOf("cf", "tcp"), selected.autoRoutes)
        val empty = base.copy(autoRoutes = emptyList()).validate()
        assertEquals(listOf("ws", "cf", "h2", "worker", "tcp"), empty.autoRoutes)
    }

    @Test
    fun settingsValidationRejectsBadValues() {
        val base = SettingsDraft.from(ProxyConfig.default())
        try {
            base.copy(host = "not-an-ip").validate()
            throw AssertionError("expected failure")
        } catch (e: SettingsValidationException) {
            assertEquals("bad_host", e.key)
        }
        try {
            base.copy(port = "70000").validate()
            throw AssertionError("expected failure")
        } catch (e: SettingsValidationException) {
            assertEquals("bad_port", e.key)
        }
        try {
            base.copy(secret = "xyz").validate()
            throw AssertionError("expected failure")
        } catch (e: SettingsValidationException) {
            assertEquals("bad_secret_len", e.key)
        }
        try {
            base.copy(dcIpsText = "4-149.154.167.220").validate()
            throw AssertionError("expected failure")
        } catch (e: SettingsValidationException) {
            assertEquals("dc_format", e.key)
        }
        try {
            base.copy(dcIpsText = "4:999.1.1.1").validate()
            throw AssertionError("expected failure")
        } catch (e: SettingsValidationException) {
            assertEquals("dc_invalid", e.key)
        }
    }

    @Test
    fun humanBytesFormatting() {
        assertEquals("512.0B", Constants.humanBytes(512))
        assertEquals("1.0KB", Constants.humanBytes(1024))
        assertEquals("1.5MB", Constants.humanBytes(1024L * 1024 + 512 * 1024))
    }

    @Test
    fun aesCtrStreamingMatchesAdvance() {
        val key = ByteArray(32) { it.toByte() }
        val iv = ByteArray(16) { (it * 3).toByte() }
        val a = AesCtr(key, iv)
        val b = AesCtr(key, iv)
        a.advance(64)
        val prefix = b.update(ByteArray(64))
        val data = ByteArray(100) { (it * 7 + 1).toByte() }
        val encA = a.update(data)
        val encB = b.update(data)
        assertArrayEquals(encA, encB)
        assertEquals(64, prefix.size)

        val dec = AesCtr(key, iv)
        dec.advance(64)
        val out = dec.update(encA)
        assertArrayEquals(data, out)
    }

    private fun hmac(secret: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun makeClientHello(secret: ByteArray, ts: Long): ByteArray {
        val data = ByteArray(96)
        Random.nextBytes(data)
        data[0] = 0x16
        data[5] = 0x01
        data[43] = 32
        java.util.Arrays.fill(data, 11, 43, 0)
        val expected = hmac(secret, data)
        val clientRandom = ByteArray(32)
        System.arraycopy(expected, 0, clientRandom, 0, 28)
        var t = ts
        for (i in 0 until 4) {
            clientRandom[28 + i] = (t and 0xFF).toByte()
            t = t ushr 8
        }
        for (i in 0 until 4) clientRandom[28 + i] = (clientRandom[28 + i].toInt() xor expected[28 + i].toInt()).toByte()
        System.arraycopy(clientRandom, 0, data, 11, 32)
        return data
    }

    @Test
    fun fakeTlsVerifyAndServerHello() {
        val secret = ByteArray(16) { it.toByte() }
        val now = System.currentTimeMillis() / 1000
        val hello = makeClientHello(secret, now)

        val verified = FakeTls.verifyClientHello(hello, secret)
        assertNotNull(verified)
        assertEquals(now, verified!!.timestamp)
        assertEquals(32, verified.sessionId.size)

        assertNull(FakeTls.verifyClientHello(hello, ByteArray(16) { 9 }))

        assertNull(FakeTls.verifyClientHello(makeClientHello(secret, now - 500), secret))

        val info = FakeTls.parseClientHello(hello)
        FakeTls.setProfiledAppdataLen(512)
        val response = FakeTls.buildServerHello(secret, verified.clientRandom, verified.sessionId, info)

        val check = response.copyOf()
        java.util.Arrays.fill(check, 11, 43, 0)
        val expected = hmac(secret, verified.clientRandom + check)
        assertArrayEquals(expected, response.copyOfRange(11, 43))

        assertEquals(512, FakeTls.firstAppdataRecordLen(response))

        val rnd = ByteArray(32) { it.toByte() }
        assertTrue(FakeTlsReplayCache.firstSeen(rnd))
        assertFalse(FakeTlsReplayCache.firstSeen(rnd))

        FakeTls.setProfiledAppdataLen(null)
    }

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte()
    )

    @Test
    fun msgSplitterAbridged() {
        val splitter = MsgSplitter(Constants.PROTO_ABRIDGED_INT)
        val payload1 = ByteArray(8) { (it + 1).toByte() }
        val payload2 = ByteArray(4) { (it + 20).toByte() }
        val p1 = byteArrayOf(2) + payload1
        val p2 = byteArrayOf(0x7F, 1, 0, 0) + payload2
        val plain = p1 + p2
        val cipher = plain.reversedArray()

        val parts = ArrayList<ByteArray>()
        var fed = 0
        for (b in cipher) {
            parts.addAll(splitter.split(byteArrayOf(b), byteArrayOf(plain[fed])))
            fed++
        }
        assertEquals(2, parts.size)
        assertArrayEquals(cipher.copyOfRange(0, p1.size), parts[0])
        assertArrayEquals(cipher.copyOfRange(p1.size, cipher.size), parts[1])
        assertTrue(splitter.flush().isEmpty())
    }

    @Test
    fun msgSplitterIntermediateAndPadded() {
        for (proto in listOf(Constants.PROTO_INTERMEDIATE_INT, Constants.PROTO_PADDED_INTERMEDIATE_INT)) {
            val splitter = MsgSplitter(proto)
            val body1 = ByteArray(12) { (it + 3).toByte() }
            val body2 = ByteArray(8) { (it + 40).toByte() }
            val p1 = le32(body1.size) + body1
            val p2 = le32(body2.size) + body2
            val plain = p1 + p2
            val cipher = plain.reversedArray()
            val parts = ArrayList<ByteArray>()
            var fed = 0
            for (b in cipher) {
                val out = splitter.split(byteArrayOf(b), byteArrayOf(plain[fed]))
                fed++
                parts.addAll(out)
            }
            assertEquals(2, parts.size)
            assertArrayEquals(cipher.copyOfRange(0, p1.size), parts[0])
            assertArrayEquals(cipher.copyOfRange(p1.size, cipher.size), parts[1])
        }
    }

}
