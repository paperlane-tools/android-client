package com.yzj.client

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent diagnostic logging. App, account-process and WebView logs are
 * files so they survive activity restarts and can be exported without relying
 * on logcat permissions.
 */
object AppLog {
    private const val LOG_DIR = "logs"
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024
    private val lock = Any()
    private val secretPattern = Regex(
        "(?i)(atoken|authtoken|reslibauthtoken|authorization|cookie|api[_-]?key|" +
            "access[_-]?token|refresh[_-]?token)\\s*[:=]\\s*[^\\s&,;}\"']+"
    )

    fun app(context: Context, tag: String, message: String) {
        write(context, "app.log", "APP", null, "INFO", tag, message)
    }

    fun event(context: Context, level: String, tag: String, message: String) {
        write(context, "app.log", "APP", null, level, tag, message)
    }

    fun instance(context: Context, slot: Int, level: String, tag: String, message: String) {
        write(context, instanceAppFile(context, slot).name, "I${slot + 1}", slot,
            level, tag, message)
    }

    fun webUi(context: Context, slot: Int, level: String, source: String?,
              line: Int, message: String) {
        val where = source.orEmpty().take(220).ifEmpty { "inline" }
        write(context, webUiFile(context, slot).name, "I${slot + 1}", slot,
            level, "WEB:$where:$line", message)
    }

    fun appFile(context: Context): File = File(logDir(context), "app.log")

    fun instanceAppFile(context: Context, slot: Int): File =
        File(logDir(context), "instance-${slot + 1}-app.log")

    fun webUiFile(context: Context, slot: Int): File =
        File(logDir(context), "instance-${slot + 1}-webui.log")

    fun tail(file: File, maxLines: Int = 500): String {
        if (!file.isFile) return ""
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        return lines.takeLast(maxLines.coerceAtLeast(1)).joinToString("\n")
    }

    fun sanitize(value: String): String {
        var text = value.replace('\u0000', ' ')
            .replace("\r", "")
            .replace("\n", "\\n")
        text = text.replace(secretPattern, "\$1=[已隐藏]")
        text = text.replace(Regex("(?i)(aToken=)[^&\\s]+"), "\$1[已隐藏]")
        return if (text.length > 4000) text.take(4000) + "…" else text
    }

    private fun write(context: Context, fileName: String, scope: String,
                      slot: Int?, level: String, tag: String, message: String) {
        runCatching {
            val file = File(logDir(context), fileName)
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.CHINA)
                .format(Date())
            val process = processName(context)
            val slotText = slot?.let { " slot=${it + 1}" }.orEmpty()
            val safeTag = sanitize(tag).take(240)
            val line = "$stamp [$scope$slotText] [${level.uppercase(Locale.ROOT)}] " +
                "[$safeTag] [pid=${Process.myPid()} $process] ${sanitize(message)}\n"
            synchronized(lock) {
                rotateIfNeeded(file)
                FileOutputStream(file, true).bufferedWriter(Charsets.UTF_8).use {
                    it.write(line)
                }
            }
        }
    }

    private fun rotateIfNeeded(file: File) {
        if (!file.isFile || file.length() < MAX_FILE_BYTES) return
        val previous = File(file.absolutePath + ".1")
        runCatching { previous.delete() }
        runCatching { file.renameTo(previous) }
    }

    private fun logDir(context: Context): File =
        File(context.filesDir, LOG_DIR).apply { mkdirs() }

    private fun processName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()?.let { return it.substringAfter(':', it) }
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?.processName
            ?.substringAfter(':')
            ?: "unknown"
    }
}
