package com.yzj.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class NativeBridge(
    private val activity: AccountActivity,
    private val webView: WebView,
    private val slot: Int
) {
    private val prefs = activity.getSharedPreferences("yzj_gm", Context.MODE_PRIVATE)
    private val pool = Executors.newCachedThreadPool()
    private val connections = ConcurrentHashMap<String, HttpURLConnection>()
    private val bankStateLock = Any()
    private var lastBankSeen: String? = null
    private var lastBankNotesSeen: String? = null

    private fun key(name: String) = "slot$slot:$name"

    @JavascriptInterface
    fun getValue(name: String?): String? {
        if (name == null) return null
        // Secret values are never stored in plaintext SharedPreferences.
        if (name == "apiKey") {
            val value = SecureStore.get(activity, SecureStore.slotApiKeyName(slot))
                ?: return null
            return JSONObject.quote(value)
        }
        if (name == "answerBank" || name == "bankNotes") {
            // GM_getValue parses this return value with JSON.parse. The bank
            // file already contains JSON, so returning it raw yields an object;
            // quoting it would turn the whole bank into one long string.
            val value = BankStore.readValue(activity, slot, name)
            synchronized(bankStateLock) {
                if (name == "answerBank") lastBankSeen = value
                else lastBankNotesSeen = value
            }
            return value
        }
        return prefs.getString(key(name), null)
    }

    @JavascriptInterface
    fun setValue(name: String?, value: String?) {
        if (name == null) return
        if (name == "apiKey") {
            val raw = value?.let {
                runCatching { JSONObject("{\"v\":$it}").optString("v") }.getOrNull()
            } ?: ""
            SecureStore.put(activity, SecureStore.slotApiKeyName(slot), raw)
            return
        }
        if (name == "answerBank" || name == "bankNotes") {
            if (value.isNullOrBlank() || value == "null") {
                BankStore.removeValue(activity, slot, name)
            } else {
                runCatching { JSONObject(value) }
                    .onSuccess {
                        val previous = synchronized(bankStateLock) {
                            if (name == "answerBank") lastBankSeen
                            else lastBankNotesSeen
                        }
                        val merged = BankStore.mergeValue(
                            activity, slot, name, value, previous
                        )
                        synchronized(bankStateLock) {
                            if (name == "answerBank") lastBankSeen = merged
                            else lastBankNotesSeen = merged
                        }
                    }
                    .onFailure {
                        activity.appendLog("error", "题库写入失败：${it.message}")
                    }
            }
            return
        }
        prefs.edit().putString(key(name), value).apply()
    }

    @JavascriptInterface
    fun bankLookup(keysJson: String?, imageHash: String?, questionNo: Int): String? {
        return bankCall<String?>("lookup", null) {
            val keys = mutableListOf<String>()
            val root = if (keysJson.isNullOrBlank()) JSONArray() else JSONObject(
                "{\"keys\":$keysJson}"
            ).optJSONArray("keys") ?: JSONArray()
            for (i in 0 until root.length()) {
                root.optString(i).takeIf { it.isNotBlank() }?.let(keys::add)
            }
            BankStore.lookup(
                activity,
                slot,
                keys,
                imageHash?.takeIf { it.isNotBlank() },
                questionNo.takeIf { it > 0 }
            )?.let { BankJson.lookupToJson(it).toString() }
        }
    }

    @JavascriptInterface
    fun bankPut(entryJson: String?): Boolean {
        return bankCall("put", false) {
            val entry = JSONObject(entryJson ?: "{}")
                .optJSONObject("entry") ?: JSONObject(entryJson ?: "{}")
            BankStore.put(activity, slot, BankEntry.fromJson(entry))
        }
    }

    @JavascriptInterface
    fun bankDelete(key: String?): Boolean {
        return bankCall("delete", false) {
            if (key.isNullOrBlank()) false else BankStore.delete(activity, slot, key)
        }
    }

    @JavascriptInterface
    fun bankCount(): Int = bankCall("count", 0) {
        BankStore.count(activity, slot)
    }

    @JavascriptInterface
    fun bankExport(): String = bankCall("export", "{}") {
        val entries = BankStore.exportEntries(activity, slot)
        val notes = BankStore.exportNotes(activity, slot)
        JSONObject()
            .put("storage", "sqlite")
            .put("entries", BankJson.entriesArray(entries))
            .put("notes", BankJson.notesArray(notes))
            .put("count", entries.size)
            .put("latestAt", entries.maxOfOrNull { it.updatedAt } ?: 0L)
            .toString()
    }

    @JavascriptInterface
    fun bankMerge(entriesJson: String?): String = bankCall("merge", "{}") {
        val root = JSONObject("{\"entries\":${entriesJson ?: "[]"}}")
        val array = root.optJSONArray("entries") ?: JSONArray()
        BankJson.mergeToJson(BankStore.mergeData(
            activity,
            slot,
            JSONObject().put("entries", array).toString()
        )).toString()
    }

    @JavascriptInterface
    fun bankStats(): String = bankCall("stats", "{}") {
        BankJson.statsToJson(BankStore.stats(activity, slot)).toString()
    }

    @JavascriptInterface
    fun bankRecent(limit: Int): String = bankCall("recent", "[]") {
        BankJson.entriesArray(
            BankStore.recent(activity, slot, limit)
        ).toString()
    }

    @JavascriptInterface
    fun bankPutNotes(notesJson: String?): Int = bankCall("putNotes", 0) {
        val array = JSONObject("{\"notes\":${notesJson ?: "[]"}}")
            .optJSONArray("notes") ?: JSONArray()
        val notes = buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val type = item.opt("type")?.toString()?.toIntOrNull()
                add(BankNote(
                    key = item.optString("key"),
                    question = item.optString("question", item.optString("q")),
                    type = type,
                    subject = item.optString("subject", item.optString("subj")),
                    className = item.optString("class_name", item.optString("cls")),
                    studentNo = item.optString("student_no", item.optString("stu")),
                    studentName = item.optString("student_name", item.optString("who")),
                    updatedAt = item.optLong(
                        "updated_at",
                        item.optLong("at", System.currentTimeMillis())
                    )
                ))
            }
        }
        BankStore.putNotes(activity, slot, notes)
    }

    @JavascriptInterface
    fun bankClear(): Boolean = bankCall("clear", false) {
        BankStore.clear(activity, slot)
        true
    }

    @JavascriptInterface
    fun licenseStatus(): String = licenseCall {
        LicenseManager.status(activity, slot).toString()
    }

    @JavascriptInterface
    fun licenseActivate(code: String?): String = licenseCall {
        LicenseManager.activate(activity, code).toString()
    }

    @JavascriptInterface
    fun licenseReserveTask(taskKey: String?, taskType: String?): String = licenseCall {
        LicenseManager.reserveTask(activity, slot, taskKey, taskType).toString()
    }

    @JavascriptInterface
    fun licenseCompleteTask(taskKey: String?): String = licenseCall {
        LicenseManager.completeTask(activity, slot, taskKey).toString()
    }

    @JavascriptInterface
    fun licenseReleaseTask(taskKey: String?): String = licenseCall {
        LicenseManager.releaseTask(activity, slot, taskKey).toString()
    }

    @JavascriptInterface
    fun licenseHeartbeat(): String = licenseCall {
        LicenseManager.heartbeat(activity, slot).toString()
    }

    private fun licenseCall(block: () -> String): String {
        val raw = runCatching(block).getOrElse { error ->
            LicenseManager.recordExternalError(
                activity, "bridge-exception", error.message ?: error.javaClass.simpleName
            )
            JSONObject()
                .put("ok", false)
                .put("code", LicenseManager.CDK)
                .put("reason", "bridge-exception")
                .put("message", "授权系统异常：${error.message}")
                .toString()
        }
        runCatching {
            val result = JSONObject(raw)
            if (!result.optBoolean("ok", true)) {
                val reason = result.optString("reason", "license-error")
                val message = result.optString("message", "")
                activity.appendLog(
                    "error",
                    "${LicenseManager.CDK} 实例${slot + 1} $reason " +
                        message.ifBlank { "自动任务授权校验失败" }
                )
            }
        }
        return raw
    }

    @JavascriptInterface
    fun setClipboard(text: String?) {
        activity.runOnUiThread {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("yzj", text ?: ""))
        }
    }

    @JavascriptInterface
    fun log(level: String?, message: String?) {
        Log.i(TAG, "slot$slot ${level.orEmpty()} ${message.orEmpty()}")
        activity.appendLog(level ?: "info", message ?: "")
    }

    @JavascriptInterface
    fun toast(message: String?) {
        activity.showToastFromJs(message ?: "")
    }

    @JavascriptInterface
    fun status(message: String?) {
        activity.setStatusFromJs(message ?: "")
    }

    @JavascriptInterface
    fun abortXhr(id: String?) {
        id?.let { connections.remove(it)?.disconnect() }
    }

    @JavascriptInterface
    fun xhr(id: String?, method: String?, url: String?, headersJson: String?,
            body: String?, timeoutMs: Int) {
        val requestId = id ?: return
        val target = url ?: return
        webView.post {
            val pageUrl = webView.url
            pool.execute {
                var conn: HttpURLConnection? = null
                val started = System.currentTimeMillis()
                try {
                    conn = URL(target).openConnection() as HttpURLConnection
                    connections[requestId] = conn
                    conn.requestMethod = (method ?: "GET").uppercase()
                    val timeout = timeoutMs.takeIf { it > 0 }?.coerceIn(3000, 120000) ?: 30000
                    conn.connectTimeout = timeout
                    conn.readTimeout = timeout
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    conn.setRequestProperty("User-Agent", UA)

                    var hasCookie = false
                    if (!headersJson.isNullOrBlank()) {
                        val headers = JSONObject(headersJson)
                        headers.keys().forEach { header ->
                            if (header.equals("Cookie", ignoreCase = true)) hasCookie = true
                            conn.setRequestProperty(header, headers.optString(header))
                        }
                    }
                    if (!hasCookie) {
                        CookieManager.getInstance().getCookie(target)?.let {
                            conn.setRequestProperty("Cookie", it)
                        }
                    }
                    pageUrl?.let { conn.setRequestProperty("Referer", it) }
                    if (!body.isNullOrEmpty()) {
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        conn.doOutput = true
                        conn.setFixedLengthStreamingMode(bytes.size)
                        conn.outputStream.use { it.write(bytes) }
                    }

                    val status = conn.responseCode
                    activity.appendLog("net",
                        "${(method ?: "GET").uppercase()} ${safeUrl(target)} → $status " +
                            "(${System.currentTimeMillis() - started}ms)")
                    val stream = if (status >= 400) conn.errorStream else conn.inputStream
                    val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
                    val responseHeaders = JSONObject()
                    conn.headerFields.forEach { (name, values) ->
                        if (name != null && values != null) {
                            responseHeaders.put(name, values.joinToString(", "))
                        }
                    }
                    connections.remove(requestId)
                    callback("__yzjXhrDone", requestId, status.toString(), text,
                        responseHeaders.toString())
                } catch (e: Exception) {
                    connections.remove(requestId)
                    activity.appendLog("error",
                        "${(method ?: "GET").uppercase()} ${safeUrl(target)} → " +
                            (e.message ?: e.javaClass.simpleName))
                    callback("__yzjXhrFail", requestId, e.message ?: e.javaClass.simpleName)
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }

    @JavascriptInterface
    fun xhrBinary(id: String?, method: String?, url: String?, headersJson: String?,
                  body: String?, timeoutMs: Int) {
        val requestId = id ?: return
        val target = url ?: return
        webView.post {
            val pageUrl = webView.url
            pool.execute {
                var conn: HttpURLConnection? = null
                val started = System.currentTimeMillis()
                try {
                    conn = URL(target).openConnection() as HttpURLConnection
                    connections[requestId] = conn
                    conn.requestMethod = (method ?: "GET").uppercase()
                    val timeout = timeoutMs.takeIf { it > 0 }?.coerceIn(3000, 120000) ?: 30000
                    conn.connectTimeout = timeout
                    conn.readTimeout = timeout
                    conn.instanceFollowRedirects = true
                    conn.setRequestProperty("Accept-Encoding", "identity")
                    conn.setRequestProperty("User-Agent", UA)

                    var hasCookie = false
                    if (!headersJson.isNullOrBlank()) {
                        val headers = JSONObject(headersJson)
                        headers.keys().forEach { header ->
                            if (header.equals("Cookie", ignoreCase = true)) hasCookie = true
                            conn.setRequestProperty(header, headers.optString(header))
                        }
                    }
                    if (!hasCookie) {
                        CookieManager.getInstance().getCookie(target)?.let {
                            conn.setRequestProperty("Cookie", it)
                        }
                    }
                    pageUrl?.let { conn.setRequestProperty("Referer", it) }
                    if (!body.isNullOrEmpty()) {
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        conn.doOutput = true
                        conn.setFixedLengthStreamingMode(bytes.size)
                        conn.outputStream.use { it.write(bytes) }
                    }

                    val status = conn.responseCode
                    activity.appendLog(
                        "net",
                        "${(method ?: "GET").uppercase()} ${safeUrl(target)} → $status " +
                            "(${System.currentTimeMillis() - started}ms, binary)"
                    )
                    val stream = if (status >= 400) conn.errorStream else conn.inputStream
                    val bytes = stream?.use { readBinary(it, MAX_BINARY_BYTES) } ?: ByteArray(0)
                    val responseHeaders = JSONObject()
                    conn.headerFields.forEach { (name, values) ->
                        if (name != null && values != null) {
                            responseHeaders.put(name, values.joinToString(", "))
                        }
                    }
                    val contentType = conn.contentType
                        ?.substringBefore(';')
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?: "application/octet-stream"
                    connections.remove(requestId)
                    callback(
                        "__yzjXhrBinaryDone",
                        requestId,
                        status.toString(),
                        Base64.encodeToString(bytes, Base64.NO_WRAP),
                        contentType,
                        responseHeaders.toString()
                    )
                } catch (e: Exception) {
                    connections.remove(requestId)
                    activity.appendLog(
                        "error",
                        "${(method ?: "GET").uppercase()} ${safeUrl(target)} → " +
                            (e.message ?: e.javaClass.simpleName)
                    )
                    callback("__yzjXhrFail", requestId, e.message ?: e.javaClass.simpleName)
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }

    @JavascriptInterface
    fun saveText(filename: String?, text: String?) {
        runCatching {
            val dir = File(
                activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                "yzj-export"
            )
            if (!dir.isDirectory && !dir.mkdirs()) error("mkdir failed")
            val safe = (filename ?: "yzj-export.txt")
                .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .ifBlank { "yzj-export.txt" }
            val out = File(dir, safe)
            FileOutputStream(out).use { it.write((text ?: "").toByteArray(StandardCharsets.UTF_8)) }
            activity.showToastFromJs("已保存：${out.absolutePath}")
        }.onFailure {
            activity.showToastFromJs("保存失败：${it.message}")
        }
    }

    private fun callback(function: String, vararg args: String) {
        val script = buildString {
            append("window.").append(function).append("(")
            args.forEachIndexed { index, arg ->
                if (index > 0) append(',')
                append(JSONObject.quote(arg))
            }
            append(");")
        }
        webView.post {
            runCatching { webView.evaluateJavascript(script, null) }
        }
    }

    private fun safeUrl(raw: String): String = runCatching {
        val url = URL(raw)
        val path = url.path.orEmpty().take(90)
        url.host + path
    }.getOrDefault(raw.take(120))

    private inline fun <T> bankCall(operation: String, fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            activity.appendLog(
                "error",
                "题库 $operation 失败：${e.javaClass.simpleName}: ${e.message.orEmpty()}"
            )
            fallback
        }
    }

    private fun readBinary(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) error("binary response too large")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        private const val TAG = "YZJ_BRIDGE"
        private const val MAX_BINARY_BYTES = 20 * 1024 * 1024
        private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/110.0.0.0 Safari/537.36"
    }
}
