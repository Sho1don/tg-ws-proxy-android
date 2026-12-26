package io.sholdon.tgwsproxy.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LogEntry(
    val seq: Long,
    val time: String,
    val level: String, 
    val message: String,
    val verbose: Boolean = false,
)

object ProxyLogger {
    private const val MAX_ENTRIES = 1200
    private const val TAG = "TgWsProxy"

    private val lock = Any()
    private var seq = 0L
    private val entries = ArrayDeque<LogEntry>()
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    @Volatile var verbose: Boolean = false
        private set
    @Volatile private var maxBytes: Long = 5L * 1024 * 1024
    private var logFile: File? = null
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        val dir = File(context.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        synchronized(lock) {
            if (logFile == null) {
                logFile = File(dir, "proxy.log")
                entries.clear()
                seq = 0

                try {
                    val f = logFile
                    if (f != null && f.exists()) {
                        val lines = f.readLines().takeLast(300)
                        for (line in lines) {
                            if (line.isBlank()) continue
                            val parts = line.split(" ", limit = 4)
                            val t = if (parts.size > 1) parts[1] else ""
                            val lvl = if (parts.size > 2) parts[2].trim('[', ']') else "I"
                            val msg = if (parts.size > 3) parts[3] else line
                            entries.addLast(LogEntry(++seq, t, lvl, msg, false))
                        }
                        publishLocked()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    fun setMaxBytes(bytes: Long) {
        maxBytes = bytes.coerceAtLeast(64 * 1024)
    }

    fun setVerbose(enabled: Boolean) {
        verbose = enabled
    }

    fun debug(tag: String, msg: String) {
        if (!verbose) return
        write("D", tag, msg, verbose = true)
    }

    fun info(tag: String, msg: String) = write("I", tag, msg)
    fun warn(tag: String, msg: String) = write("W", tag, msg)
    fun error(tag: String, msg: String) = write("E", tag, msg)

    private fun write(level: String, tag: String, msg: String, verbose: Boolean = false) {
        val lineFull = if (tag.isEmpty() || tag == "tg-mtproto-proxy") msg else "[$tag] $msg"
        when (level) {
            "D" -> Log.d(TAG, lineFull)
            "W" -> Log.w(TAG, lineFull)
            "E" -> Log.e(TAG, lineFull)
            else -> Log.i(TAG, lineFull)
        }
        val now = Date()
        val time = synchronized(timeFmt) { timeFmt.format(now) }
        synchronized(lock) {
            val entry = LogEntry(++seq, time, level, lineFull, verbose)
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirstOrNull()
            publishLocked()
            appendFileLocked("${time} [$level] $lineFull\n")
        }
    }

    private fun publishLocked() {

        _logs.value = entries.filter { !it.verbose || verbose }
    }

    private fun appendFileLocked(line: String) {
        val f = logFile ?: return
        try {
            if (f.exists() && f.length() + line.length > maxBytes) {
                val old = File(f.parentFile, f.name + ".1")
                if (old.exists()) old.delete()
                f.renameTo(old)
            }
            FileOutputStream(f, true).use { it.write(line.toByteArray()) }
        } catch (_: Exception) {
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            _logs.value = emptyList()
            val f = logFile
            try {
                if (f != null && f.exists()) f.writeText("")
            } catch (_: Exception) {
            }
        }
    }


}
