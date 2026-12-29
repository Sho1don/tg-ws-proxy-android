package io.sholdon.tgwsproxy.core

import android.content.Context
import android.os.Build
import java.util.Locale

enum class BatteryVendor {
    COLOR_OS,
    HONOR,
    HUAWEI,
}

object DeviceOem {
    private val COLOR_OS_PROPS = listOf(
        "ro.build.version.oplusrom",
        "ro.build.version.oplusrom.display",
        "ro.build.version.opporom",
        "ro.build.version.realmeui",
        "ro.oplus.version",
        "ro.oplus.version.rom",
    )

    private val HONOR_PROPS = listOf(
        "ro.build.version.emui",
        "ro.build.version.magic",
        "ro.build.version.magicui",
        "ro.build.version.honor",
        "ro.honor.version",
        "ro.build.version.magicrom",
    )

    private val COLOR_OS_PACKAGES = listOf(
        "com.oplus.safecenter",
        "com.coloros.safecenter",
    )

    private val HONOR_PACKAGES = listOf(
        "com.hihonor.systemmanager",
        "com.huawei.systemmanager",
    )

    fun batteryVendor(context: Context): BatteryVendor? {
        val props = HashMap<String, String>()
        for (key in COLOR_OS_PROPS + HONOR_PROPS) {
            val value = systemProperty(key)
            if (!value.isNullOrBlank()) props[key] = value
        }
        val packages = HashSet<String>()
        for (pkg in COLOR_OS_PACKAGES + HONOR_PACKAGES) {
            try {
                context.packageManager.getPackageInfo(pkg, 0)
                packages.add(pkg)
            } catch (_: Exception) {
            }
        }
        return resolveBatteryVendor(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            props = props,
            display = Build.DISPLAY.orEmpty(),
            incremental = Build.VERSION.INCREMENTAL.orEmpty(),
            packages = packages,
        )
    }

    fun needsWakeLock(context: Context): Boolean {
        val vendor = batteryVendor(context)
        return vendor == BatteryVendor.HONOR || vendor == BatteryVendor.HUAWEI
    }

    internal fun resolveBatteryVendor(
        manufacturer: String,
        brand: String,
        props: Map<String, String>,
        display: String,
        incremental: String,
        packages: Set<String>,
    ): BatteryVendor? {
        val maker = "$manufacturer $brand".lowercase(Locale.ROOT)
        if ("honor" in maker) return BatteryVendor.HONOR
        if ("huawei" in maker) return BatteryVendor.HUAWEI
        if (HONOR_PROPS.any { !props[it].isNullOrBlank() } || HONOR_PACKAGES.any { it in packages }) {
            return BatteryVendor.HONOR
        }
        if (COLOR_OS_PROPS.any { !props[it].isNullOrBlank() }) return BatteryVendor.COLOR_OS
        val id = "$display $incremental".lowercase(Locale.ROOT)
        if ("coloros" in id || "oxygenos" in id || "realmeui" in id) return BatteryVendor.COLOR_OS
        if (COLOR_OS_PACKAGES.any { it in packages }) return BatteryVendor.COLOR_OS
        return null
    }

    private fun systemProperty(key: String): String? =
        try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, key) as? String
        } catch (_: Exception) {
            null
        }
}
