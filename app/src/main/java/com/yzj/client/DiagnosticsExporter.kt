package com.yzj.client

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object DiagnosticsExporter {
    fun export(context: Context, output: OutputStream) {
        AppLog.event(context, "INFO", "Diagnostics", "开始导出诊断压缩包")
        ZipOutputStream(BufferedOutputStream(output, 64 * 1024)).use { zip ->
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                .format(Date())
            val device = DeviceInfo.snapshot(context)
            val scripts = scriptVersions(context)
            val count = InstanceStore.count(context)
            val manifest = JSONObject().apply {
                put("schema", "yzj-diagnostics/v1")
                put("exportedAt", System.currentTimeMillis())
                put("exportedAtText", stamp)
                put("instanceCount", count)
                put("scriptVersions", scripts)
                put("device", device)
            }
            putText(zip, "manifest.json", manifest.toString(2))
            putText(zip, "device-info.json", device.toString(2))
            putText(zip, "README.txt", readme(stamp, scripts, count))
            putFile(zip, "app/app.log", AppLog.appFile(context))
            putFile(zip, "app/app.log.1", File(AppLog.appFile(context).absolutePath + ".1"))
            putText(zip, "android/logcat-yzj.txt", collectLogcat())
            putText(zip, "license/status.json",
                LicenseManager.diagnosticStatus(context).toString(2))
            putText(zip, "license/usage.json",
                LicenseManager.diagnosticUsage(context).toString(2))
            putText(zip, "license/events.log",
                LicenseManager.diagnosticEvents(context))

            val gm = readSharedPrefs(context)
            for (slot in 0 until count) {
                val dir = "instances/instance-${slot + 1}"
                putFile(zip, "$dir/app.log", AppLog.instanceAppFile(context, slot))
                putFile(zip, "$dir/app.log.1",
                    File(AppLog.instanceAppFile(context, slot).absolutePath + ".1"))
                putFile(zip, "$dir/webview-console.log", AppLog.webUiFile(context, slot))
                val quizRaw = gm["slot$slot:logBuf"].orEmpty()
                val matRaw = gm["slot$slot:matLog"].orEmpty()
                putText(zip, "$dir/quiz-script.log", renderScriptLog(quizRaw, "刷题脚本"))
                putText(zip, "$dir/materials-script.log",
                    renderScriptLog(matRaw, "资料脚本"))
                putText(zip, "$dir/status.json",
                    StatusStore.read(context, slot).toString(2))
                putText(zip, "$dir/runtime-config.json", runtimeConfig(context, slot))
            }
        }
        AppLog.event(context, "INFO", "Diagnostics", "诊断压缩包导出完成")
    }

    fun appPreview(context: Context, maxLines: Int = 600): String {
        val text = AppLog.tail(AppLog.appFile(context), maxLines)
        return text.ifBlank { "暂无 App 日志。打开实例或执行操作后会开始记录。" }
    }

    fun instancePreview(context: Context, slot: Int, maxLines: Int = 260): String {
        val gm = readSharedPrefs(context)
        return buildString {
            appendLine("===== 实例 ${slot + 1} · App / 网络日志 =====")
            appendLine(AppLog.tail(AppLog.instanceAppFile(context, slot), maxLines)
                .ifBlank { "(暂无)" })
            appendLine()
            appendLine("===== 实例 ${slot + 1} · WebView 控制台 =====")
            appendLine(AppLog.tail(AppLog.webUiFile(context, slot), maxLines)
                .ifBlank { "(暂无)" })
            appendLine()
            appendLine("===== 刷题脚本 =====")
            appendLine(renderScriptLog(gm["slot$slot:logBuf"].orEmpty(), "刷题脚本")
                .takeLast(30000))
            appendLine()
            appendLine("===== 资料脚本 =====")
            appendLine(renderScriptLog(gm["slot$slot:matLog"].orEmpty(), "资料脚本")
                .takeLast(30000))
        }
    }

    fun exportFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        return "yzj-diagnostics-$stamp.zip"
    }

    private fun runtimeConfig(context: Context, slot: Int): String {
        val root = ConfigStore.load(context)
        val cfg = ConfigStore.resolved(root, slot)
        cfg.remove("apiKey")
        return JSONObject().apply {
            put("slot", slot + 1)
            put("profile", ConfigStore.assignment(root, slot))
            put("config", cfg)
        }.toString(2)
    }

    private fun scriptVersions(context: Context): JSONObject = JSONObject().apply {
        put("quiz", assetVersion(context, "yzj-quiz.user.js"))
        put("materials", assetVersion(context, "yzj-mat.user.js"))
        put("shim", if (assetExists(context, "shim.js")) "bundled" else "missing")
    }

    private fun assetVersion(context: Context, name: String): String {
        val text = runCatching {
            context.assets.open(name).bufferedReader().use { it.readText() }
        }.getOrDefault("")
        return Regex("@version\\s+([^\\s]+)").find(text)?.groupValues?.get(1).orEmpty()
    }

    private fun assetExists(context: Context, name: String): Boolean =
        runCatching { context.assets.open(name).use { true } }.getOrDefault(false)

    private fun readme(stamp: String, scripts: JSONObject, count: Int): String =
        """
        易智教多开助手 · 诊断压缩包
        导出时间：$stamp
        实例数量：$count
        刷题脚本：${scripts.optString("quiz")}
        资料脚本：${scripts.optString("materials")}

        目录说明：
        - app/app.log：App 主体进程日志
        - device-info.json：手机、系统、运行环境、屏幕、存储和网络信息
        - instances/instance-N/app.log：实例 App、会话、网络请求摘要
        - instances/instance-N/webview-console.log：实例 WebView 页面控制台
        - instances/instance-N/quiz-script.log：刷题脚本自己的日志缓冲
        - instances/instance-N/materials-script.log：资料脚本自己的日志缓冲
        - instances/instance-N/status.json：该实例最后运行状态
        - instances/instance-N/runtime-config.json：不含 API Key 的运行配置
        - license/status.json：机器码、余额、最近激活时间与可信时间
        - license/usage.json：最近激活以来的任务与实例用量
        - license/events.log：兑换、预留、完成、退款与 cdk-502 事件
        - android/logcat-yzj.txt：与本 App 标签相关的 Android 系统日志

        日志中的 token、Cookie、API Key 等敏感值会自动隐藏。
        """.trimIndent()

    private fun renderScriptLog(raw: String, title: String): String {
        if (raw.isBlank()) return "===== $title =====\n(脚本尚未写入日志)"
        val jsonText = if (raw.trim().startsWith("\"")) {
            runCatching { JSONArray("[${raw.trim()}]").getString(0) }.getOrDefault(raw)
        } else raw
        val arr = runCatching { JSONArray(jsonText) }.getOrNull()
            ?: return "===== $title =====\n$raw"
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        return buildString {
            appendLine("===== $title =====")
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val at = item.optLong("t", 0L).takeIf { it > 0 }
                    ?.let { fmt.format(Date(it)) }.orEmpty()
                val level = item.optString("lv").padEnd(5)
                appendLine("[$at] $level ${AppLog.sanitize(item.optString("m"))}")
            }
        }
    }

    private fun readSharedPrefs(context: Context): Map<String, String> {
        val file = File(context.filesDir.parentFile, "shared_prefs/yzj_gm.xml")
        if (!file.isFile) return emptyMap()
        return runCatching {
            val out = mutableMapOf<String, String>()
            val parser = Xml.newPullParser()
            FileInputStream(file).use { input ->
                parser.setInput(input, "UTF-8")
                var event = parser.eventType
                while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG &&
                        parser.name == "string"
                    ) {
                        val key = parser.getAttributeValue(null, "name")
                        if (!key.isNullOrBlank()) out[key] = parser.nextText()
                    }
                    event = parser.next()
                }
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun collectLogcat(): String = runCatching {
        val process = ProcessBuilder(
            "logcat", "-d", "-v", "threadtime", "-t", "5000"
        ).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor(6, TimeUnit.SECONDS)
        text.lineSequence()
            .filter {
                it.contains("YZJ_") || it.contains("com.yzj.client") ||
                    it.contains(":acct")
            }
            .joinToString("\n")
            .ifBlank { "(没有可读取的 App logcat；持久日志见 app/ 和 instances/)" }
    }.getOrElse { "logcat 读取失败：${it.message}" }

    private fun putText(zip: ZipOutputStream, name: String, text: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun putFile(zip: ZipOutputStream, name: String, file: File) {
        if (!file.isFile) {
            putText(zip, name, "(文件尚不存在)")
            return
        }
        zip.putNextEntry(ZipEntry(name))
        FileInputStream(file).use { it.copyTo(zip) }
        zip.closeEntry()
    }
}
