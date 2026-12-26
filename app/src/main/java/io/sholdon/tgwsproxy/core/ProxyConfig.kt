package io.sholdon.tgwsproxy.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Locale

data class ProxyConfig(
    val host: String = "127.0.0.1",
    val port: Int = 1443,
    val secret: String = randomSecret(),
    val dcIps: LinkedHashMap<Int, String> = linkedMapOf(2 to "149.154.167.220", 4 to "149.154.167.220"),
    val bufferSize: Int = 256 * 1024,
    val poolSize: Int = 4,
    val fallbackCfproxy: Boolean = true,
    val cfproxyUserDomains: List<String> = emptyList(),
    val cfproxyWorkerDomains: List<String> = emptyList(),
    val cfproxyH2Media: Boolean = true,
    val disableSecure: Boolean = false,
    val fakeTlsDomain: String = "",
    val proxyProtocol: Boolean = false,
    val forceTestDc: Boolean = false,
    val verbose: Boolean = false,
    val logMaxMb: Double = 5.0,
    val checkUpdates: Boolean = true,
    val autostart: Boolean = false,
    val appearance: String = "dark",
    val language: String = "ru",
    val dynamicColor: Boolean = true,
    val autoRoute: Boolean = true,
    val manualRoute: String = "cf",
    val autoRoutes: List<String> = ROUTE_KEYS,
) {
    val h2Enabled: Boolean
        get() = cfproxyH2Media && fallbackCfproxy && !disableSecure && !forceTestDc

    fun dcLines(): List<String> = dcIps.map { (dc, ip) -> "$dc:$ip" }

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("host", host)
        o.put("port", port)
        o.put("secret", secret)
        o.put("dc_ip", JSONArray(dcLines()))
        o.put("verbose", verbose)
        o.put("buf_kb", bufferSize / 1024)
        o.put("pool_size", poolSize)
        o.put("log_max_mb", logMaxMb)
        o.put("check_updates", checkUpdates)
        o.put("cfproxy", fallbackCfproxy)
        o.put("h2", cfproxyH2Media)
        o.put("cfproxy_user_domain_enabled", cfproxyUserDomains.isNotEmpty())
        o.put("cfproxy_user_domain", JSONArray(cfproxyUserDomains))
        o.put("cfproxy_worker_enabled", cfproxyWorkerDomains.isNotEmpty())
        o.put("cfproxy_worker_domain", JSONArray(cfproxyWorkerDomains))
        o.put("force_test_dc", forceTestDc)
        o.put("no_secure", disableSecure)
        o.put("fake_tls_domain", fakeTlsDomain)
        o.put("proxy_protocol", proxyProtocol)
        o.put("appearance", appearance)
        o.put("language", language)
        o.put("autostart", autostart)
        o.put("dynamic_color", dynamicColor)
        o.put("auto_route", autoRoute)
        o.put("manual_route", manualRoute)
        o.put("auto_routes", JSONArray(autoRoutes))
        return o
    }

    companion object {
        val ROUTE_KEYS: List<String> = listOf("ws", "cf", "h2", "worker", "tcp")
        private val rng = SecureRandom()

        fun randomSecret(): String {
            val b = ByteArray(16)
            rng.nextBytes(b)
            return Constants.hex(b)
        }

        fun default(): ProxyConfig = ProxyConfig()

        fun fromJson(o: JSONObject?): ProxyConfig {
            val d = ProxyConfig()
            if (o == null) return d
            val dc = LinkedHashMap<Int, String>()
            val dcArr = o.optJSONArray("dc_ip")
            if (dcArr != null) {
                for (i in 0 until dcArr.length()) {
                    val entry = dcArr.optString(i).trim()
                    val p = entry.split(":", limit = 2)
                    if (p.size == 2) {
                        p[0].toIntOrNull()?.let { dc[it] = p[1] }
                    }
                }
            }
            if (dc.isEmpty()) dc.putAll(d.dcIps)
            return ProxyConfig(
                host = o.optString("host", d.host).ifBlank { d.host },
                port = o.optInt("port", d.port),
                secret = o.optString("secret", d.secret).takeIf { it.length == 32 } ?: d.secret,
                dcIps = dc,
                bufferSize = (o.optInt("buf_kb", d.bufferSize / 1024) * 1024).coerceIn(16 * 1024, 16 * 1024 * 1024),
                poolSize = o.optInt("pool_size", d.poolSize).coerceIn(0, 32),
                fallbackCfproxy = o.optBoolean("cfproxy", d.fallbackCfproxy),
                cfproxyUserDomains = coerceDomainList(o.optJSONArray("cfproxy_user_domain")),
                cfproxyWorkerDomains = coerceDomainList(o.optJSONArray("cfproxy_worker_domain")),
                cfproxyH2Media = o.optBoolean("h2", d.cfproxyH2Media),
                disableSecure = o.optBoolean("no_secure", d.disableSecure),
                fakeTlsDomain = o.optString("fake_tls_domain", d.fakeTlsDomain).trim(),
                proxyProtocol = o.optBoolean("proxy_protocol", d.proxyProtocol),
                forceTestDc = o.optBoolean("force_test_dc", d.forceTestDc),
                verbose = o.optBoolean("verbose", d.verbose),
                logMaxMb = o.optDouble("log_max_mb", d.logMaxMb).let { if (it.isFinite()) it.coerceIn(0.1, 100.0) else d.logMaxMb },
                checkUpdates = o.optBoolean("check_updates", d.checkUpdates),
                autostart = o.optBoolean("autostart", d.autostart),
                appearance = o.optString("appearance", d.appearance).takeIf { it in setOf("auto", "light", "dark") } ?: "dark",
                language = o.optString("language", d.language),
                dynamicColor = o.optBoolean("dynamic_color", d.dynamicColor),
                autoRoute = o.optBoolean("auto_route", d.autoRoute),
                manualRoute = o.optString("manual_route", d.manualRoute).takeIf { it in ROUTE_KEYS } ?: d.manualRoute,
                autoRoutes = parseAutoRoutes(o.optJSONArray("auto_routes"), d.autoRoutes),
            )
        }

        private fun parseAutoRoutes(arr: JSONArray?, fallback: List<String>): List<String> {
            if (arr == null) return fallback
            val picked = HashSet<String>()
            for (i in 0 until arr.length()) {
                val v = arr.optString(i)
                if (v in ROUTE_KEYS) picked.add(v)
            }
            return ROUTE_KEYS.filter { it in picked }.ifEmpty { fallback }
        }

        private fun coerceDomainList(arr: JSONArray?): List<String> {
            if (arr == null) return emptyList()
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) out.add(arr.optString(i))
            return coerceDomainList(out.joinToString(" "))
        }

        fun coerceDomainList(raw: String): List<String> {
            val seen = HashSet<String>()
            val out = ArrayList<String>()
            for (item in raw.replace(',', ' ').replace(';', ' ').split(Regex("\\s+"))) {
                val t = item.trim()
                if (t.isEmpty()) continue
                val key = t.lowercase(Locale.ROOT)
                if (seen.add(key)) out.add(t)
            }
            return out
        }

        fun parseDcIpLines(lines: List<String>): LinkedHashMap<Int, String> {
            val out = LinkedHashMap<Int, String>()
            for (entry in lines) {
                if (entry.isEmpty()) continue
                val colon = entry.indexOf(':')
                if (colon < 0) throw DcParseException("dc_format", entry)
                val dc = entry.substring(0, colon).trim().toIntOrNull()
                    ?: throw DcParseException("dc_invalid", entry)
                val ip = entry.substring(colon + 1).trim()
                if (!isIpv4(ip)) throw DcParseException("dc_invalid", entry)
                out[dc] = ip
            }
            return out
        }

        private fun isIpv4(s: String): Boolean {
            val parts = s.split(".")
            if (parts.size != 4) return false
            return parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && p.toInt() in 0..255 }
        }
    }
}

class DcParseException(val kind: String, val entry: String) : Exception("$kind: $entry")

@Volatile
var proxyConfig: ProxyConfig = ProxyConfig.default()

data class SettingsDraft(
    val host: String,
    val port: String,
    val secret: String,
    val dcIpsText: String,
    val verbose: Boolean,
    val checkUpdates: Boolean,
    val bufKb: String,
    val poolSize: String,
    val logMaxMb: String,
    val cfproxy: Boolean,
    val h2: Boolean,
    val cfproxyUserDomains: String,
    val cfproxyWorkerDomains: String,
    val forceTestDc: Boolean,
    val noSecure: Boolean,
    val fakeTlsDomain: String,
    val proxyProtocol: Boolean,
    val appearance: String,
    val language: String,
    val autostart: Boolean,
    val dynamicColor: Boolean,
    val autoRoute: Boolean,
    val manualRoute: String,
    val autoRoutes: List<String>,
) {
    companion object {
        fun from(c: ProxyConfig): SettingsDraft = SettingsDraft(
            host = c.host,
            port = c.port.toString(),
            secret = c.secret,
            dcIpsText = c.dcLines().joinToString("\n"),
            verbose = c.verbose,
            checkUpdates = c.checkUpdates,
            bufKb = (c.bufferSize / 1024).toString(),
            poolSize = c.poolSize.toString(),
            logMaxMb = c.logMaxMb.toString(),
            cfproxy = c.fallbackCfproxy,
            h2 = c.cfproxyH2Media,
            cfproxyUserDomains = c.cfproxyUserDomains.joinToString(", "),
            cfproxyWorkerDomains = c.cfproxyWorkerDomains.joinToString(", "),
            forceTestDc = c.forceTestDc,
            noSecure = c.disableSecure,
            fakeTlsDomain = c.fakeTlsDomain,
            proxyProtocol = c.proxyProtocol,
            appearance = c.appearance,
            language = c.language,
            autostart = c.autostart,
            dynamicColor = c.dynamicColor,
            autoRoute = c.autoRoute,
            manualRoute = c.manualRoute,
            autoRoutes = c.autoRoutes,
        )
    }

    fun validate(): ProxyConfig {
        val hostT = host.trim()
        if (!isIpv4Host(hostT)) throw SettingsValidationException("bad_host")
        val portT = port.trim().toIntOrNull()
        if (portT == null || portT !in 1..65535) throw SettingsValidationException("bad_port")
        val lines = dcIpsText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val dcMap = try {
            ProxyConfig.parseDcIpLines(lines)
        } catch (e: DcParseException) {
            throw SettingsValidationException(
                if (e.kind == "dc_format") "dc_format" else "dc_invalid", e.entry
            )
        }
        val sec = secret.trim().lowercase(Locale.ROOT)
        if (sec.length != 32) throw SettingsValidationException("bad_secret_len")
        if (!sec.all { it in "0123456789abcdef" }) throw SettingsValidationException("bad_secret_hex")

        val buf = bufKb.trim().toDoubleOrNull()
        val pool = poolSize.trim().toDoubleOrNull()
        val logMb = logMaxMb.trim().toDoubleOrNull()
        val ftls = fakeTlsDomain.trim().lowercase(Locale.ROOT)

        return ProxyConfig(
            host = hostT,
            port = portT,
            secret = sec,
            dcIps = dcMap,
            bufferSize = (buf?.takeIf { it.isFinite() } ?: 256.0).toInt().coerceAtLeast(1) * 1024,
            poolSize = (pool?.takeIf { it.isFinite() } ?: 4.0).toInt().coerceIn(0, 32),
            fallbackCfproxy = cfproxy,
            cfproxyUserDomains = ProxyConfig.coerceDomainList(cfproxyUserDomains),
            cfproxyWorkerDomains = ProxyConfig.coerceDomainList(cfproxyWorkerDomains),
            cfproxyH2Media = h2,
            disableSecure = noSecure,
            fakeTlsDomain = ftls,
            proxyProtocol = proxyProtocol,
            forceTestDc = forceTestDc,
            verbose = verbose,
            logMaxMb = logMb?.takeIf { it.isFinite() && it > 0 } ?: 5.0,
            checkUpdates = checkUpdates,
            autostart = autostart,
            appearance = appearance,
            language = language,
            dynamicColor = dynamicColor,
            autoRoute = autoRoute,
            manualRoute = manualRoute,
            autoRoutes = ProxyConfig.ROUTE_KEYS.filter { it in autoRoutes }.ifEmpty { ProxyConfig.ROUTE_KEYS },
        )
    }

    private fun isIpv4Host(s: String): Boolean {
        val parts = s.split(".")
        if (parts.size != 4) return false
        return parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && p.toInt() in 0..255 }
    }
}

class SettingsValidationException(val key: String, val entry: String? = null) : Exception(key)

object CfDomains {
    private const val S = ".co.uk"

    private val ENCODED = listOf(
        "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com",
        "awzwsldi.com", "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com", "dmohrsgmohcrwb.com",
        "vwbmtmoi.com", "khgrre.com", "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com",
        "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com", "efabnxaowuzs.com", "zaftuzsftqdq.com",
    )

    val DEFAULT_DOMAINS: List<String> = ENCODED.map { decode(it) }

    fun decode(s: String): String {
        if (!s.endsWith(".com")) return s
        val p = s.dropLast(4)
        val n = p.count { it.isLetter() }
        val sb = StringBuilder()
        for (c in p) {
            if (c.isLetter()) {
                val base = if (c > '`') 'a'.code else 'A'.code
                val v = ((c.code - base - n) % 26 + 26) % 26 + base
                sb.append(v.toChar())
            } else sb.append(c)
        }
        sb.append(S)
        return sb.toString()
    }

    fun normalize(list: List<String>): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (d in list) {
            val item = d.trim().lowercase(Locale.ROOT)
            if (!isValid(item) || !seen.add(item)) continue
            out.add(item)
        }
        return out
    }

    fun isValid(domain: String): Boolean {
        if (domain.isEmpty() || domain.length > 253) return false
        if (domain.startsWith(".") || domain.endsWith(".")) return false
        val labels = domain.split(".")
        if (labels.size < 2) return false
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return false
            if (label.first() == '-' || label.last() == '-') return false
            if (!label.all { it.isLetterOrDigit() || it == '-' }) return false
        }
        val tld = labels.last()
        return tld.length >= 2 && tld.any { it.isLetter() }
    }
}
