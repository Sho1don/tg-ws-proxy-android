package io.sholdon.tgwsproxy.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import io.sholdon.tgwsproxy.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

enum class UpdateError {
    CHECK_FAILED,
    NO_ASSET,
    DOWNLOAD_FAILED,
    HASH_MISMATCH,
}

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(
        val version: String,
        val url: String,
        val size: Long,
        val digest: String?,
    ) : UpdateState
    data class Downloading(val version: String, val progress: Int) : UpdateState
    data class Ready(val version: String, val file: File) : UpdateState
    data class Error(val error: UpdateError) : UpdateState
}

object UpdateManager {
    const val REPO = "Sho1don/tg-ws-proxy-android"
    private const val PREFS = "tgws_update_prefs"
    private const val KEY_LAST_CHECK = "last_check_ms"
    private const val AUTO_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()
    @Volatile
    private var pendingInstall: File? = null
    @Volatile
    private var autoInstallPending = false

    fun maybeAutoCheck(context: Context) {
        val current = _state.value
        if (current !is UpdateState.Idle && current !is UpdateState.UpToDate && current !is UpdateState.Error) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (now - last in 0 until AUTO_CHECK_INTERVAL_MS) return
        check(context = context, auto = true)
    }

    fun check(context: Context? = null, auto: Boolean = false) {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading) return
        if (current is UpdateState.Ready && !auto) return
        pendingInstall = null
        autoInstallPending = false
        _state.value = UpdateState.Checking
        scope.launch {
            try {
                val release = fetchLatest()
                context?.applicationContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    ?.edit()?.putLong(KEY_LAST_CHECK, System.currentTimeMillis())?.apply()
                if (compareVersions(release.version, BuildConfig.VERSION_NAME) > 0) {
                    _state.value = UpdateState.Available(
                        version = release.version,
                        url = release.url,
                        size = release.size,
                        digest = release.digest,
                    )
                } else {
                    _state.value = UpdateState.UpToDate
                }
            } catch (e: NoAssetException) {
                _state.value = if (auto) UpdateState.Idle else UpdateState.Error(UpdateError.NO_ASSET)
            } catch (e: Exception) {
                _state.value = if (auto) UpdateState.Idle else UpdateState.Error(UpdateError.CHECK_FAILED)
            }
        }
    }

    fun download(context: Context, info: UpdateState.Available) {
        if (_state.value is UpdateState.Downloading) return
        pendingInstall = null
        autoInstallPending = false
        _state.value = UpdateState.Downloading(info.version, 0)
        val appContext = context.applicationContext
        scope.launch {
            val dir = File(appContext.cacheDir, "update")
            val part = File(dir, "update.apk.part")
            val target = File(dir, "update.apk")
            try {
                if (!dir.exists() && !dir.mkdirs()) throw IOException("cache dir")
                downloadFile(info, part)
                if (info.digest != null && !info.digest.equals(sha256(part), ignoreCase = true)) {
                    part.delete()
                    _state.value = UpdateState.Error(UpdateError.HASH_MISMATCH)
                    return@launch
                }
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                pendingInstall = target
                autoInstallPending = true
                _state.value = UpdateState.Ready(info.version, target)
            } catch (e: Exception) {
                part.delete()
                _state.value = UpdateState.Error(UpdateError.DOWNLOAD_FAILED)
            }
        }
    }

    fun consumeAutoInstall(): Boolean {
        val value = autoInstallPending
        autoInstallPending = false
        return value
    }

    fun install(context: Context) {
        val ready = _state.value as? UpdateState.Ready ?: return
        val file = ready.file
        if (!file.exists()) {
            _state.value = UpdateState.Error(UpdateError.DOWNLOAD_FAILED)
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            pendingInstall = file
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                context.startActivity(intent)
            } catch (_: Exception) {
                _state.value = UpdateState.Error(UpdateError.DOWNLOAD_FAILED)
            }
            return
        }
        pendingInstall = null
        launchInstaller(context, file)
    }

    fun continuePendingInstall(context: Context) {
        val file = pendingInstall ?: return
        if (context.packageManager.canRequestPackageInstalls()) {
            pendingInstall = null
            launchInstaller(context, file)
        }
    }

    private fun launchInstaller(context: Context, file: File) {
        try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {
            _state.value = UpdateState.Error(UpdateError.DOWNLOAD_FAILED)
        }
    }

    private suspend fun downloadFile(info: UpdateState.Available, target: File) = withContext(Dispatchers.IO) {
        val conn = (URL(info.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "TgWsProxy")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IOException("http $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: info.size
            var received = 0L
            var lastProgress = -1
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        out.write(buffer, 0, read)
                        received += read
                        if (total > 0) {
                            val progress = ((received * 100) / total).toInt().coerceIn(0, 100)
                            if (progress != lastProgress) {
                                lastProgress = progress
                                _state.value = UpdateState.Downloading(info.version, progress)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchLatest(): ReleaseInfo {
        val conn = (URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection).apply {
            connectTimeout = 7_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "TgWsProxy")
        }
        val body = try {
            if (conn.responseCode != 200) throw IOException("http ${conn.responseCode}")
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
        val json = JSONObject(body)
        val version = json.optString("tag_name").trim().trimStart('v', 'V')
        if (version.isEmpty()) throw IOException("tag")
        val assets = json.optJSONArray("assets") ?: throw NoAssetException()
        var chosen: JSONObject? = null
        var bestScore = -1
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            var score = 1
            if (name.contains("TgWsProxy", ignoreCase = true)) score += 2
            if (name.contains("release", ignoreCase = true)) score += 1
            if (score > bestScore) {
                bestScore = score
                chosen = asset
            }
        }
        val asset = chosen ?: throw NoAssetException()
        val url = asset.optString("browser_download_url")
        if (url.isEmpty()) throw IOException("url")
        val digest = asset.optString("digest")
            .takeIf { it.startsWith("sha256:") }
            ?.removePrefix("sha256:")
            ?.takeIf { it.length == 64 }
        return ReleaseInfo(
            version = version,
            url = url,
            size = asset.optLong("size", -1L),
            digest = digest,
        )
    }

    private fun compareVersions(a: String, b: String): Int {
        fun parts(value: String): List<Int> = value
            .trim()
            .trimStart('v', 'V')
            .substringBefore('-')
            .split('.')
            .mapNotNull { it.toIntOrNull() }
        val left = parts(a)
        val right = parts(b)
        val count = maxOf(left.size, right.size)
        for (i in 0 until count) {
            val l = left.getOrElse(i) { 0 }
            val r = right.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private data class ReleaseInfo(
        val version: String,
        val url: String,
        val size: Long,
        val digest: String?,
    )

    private class NoAssetException : IOException("no apk asset")
}
