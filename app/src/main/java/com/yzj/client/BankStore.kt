package com.yzj.client

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Compatibility facade for the web/CSV formats and the existing Android UI.
 * The runtime source of truth is SQLite; JSON is only an import/export format
 * and a migration source.
 */
object BankStore {
    private const val PREFS = "yzj_gm"
    private const val BANK = "answerBank"
    private const val NOTES = "bankNotes"
    private const val BANK_DIR = "banks"
    private const val LOCK_FILE = ".bank-migration.lock"
    private val PROCESS_LOCK = Any()

    data class Parsed(
        val entries: List<BankEntry>,
        val notes: List<BankNote>,
        val source: String
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun repository(context: Context, slot: Int): BankRepository {
        ensureLegacyMigration(context, slot)
        return SqliteBankRepository.get(context)
    }

    fun count(context: Context, slot: Int): Int =
        repository(context, slot).count()

    fun exportJson(context: Context, slot: Int): JSONObject {
        val repo = repository(context, slot)
        val out = JSONObject()
        out.put("schema", "yzj-bank-export/v1")
        out.put("slot", slot)
        out.put("exportedAt", System.currentTimeMillis())
        out.put("answerBank", BankJson.entriesToJson(repo.exportAll()))
        out.put("bankNotes", BankJson.notesToJson(repo.exportNotes()))
        return out
    }

    /** Accepts web flat export, app wrapper, raw object, array or CSV. */
    fun importData(context: Context, slot: Int, text: String): Parsed {
        val parsed = parseImport(text)
        ensureLegacyMigration(context, slot)
        SqliteBankRepository.get(context).replaceAll(parsed.entries, parsed.notes)
        return parsed
    }

    fun previewMerge(context: Context, slot: Int, text: String): BankMergeResult {
        val parsed = parseImport(text)
        val repo = repository(context, slot)
        val current = repo.exportAll().associateBy { it.key }
        var added = 0
        var updated = 0
        var unchanged = 0
        for (entry in parsed.entries) {
            val previous = current[entry.key]
            when {
                previous == null -> added += 1
                previous.answer == entry.answer &&
                    previous.question == entry.question &&
                    previous.type == entry.type &&
                    previous.subject == entry.subject &&
                    previous.className == entry.className &&
                    previous.studentNo == entry.studentNo &&
                    previous.studentName == entry.studentName &&
                    previous.source == entry.source -> unchanged += 1
                entry.updatedAt >= previous.updatedAt -> updated += 1
                else -> unchanged += 1
            }
        }
        return BankMergeResult(
            parsed.entries.size,
            added,
            updated,
            unchanged,
            current.size + added
        )
    }

    fun mergeData(context: Context, slot: Int, text: String): BankMergeResult {
        val parsed = parseImport(text)
        val repo = repository(context, slot)
        repo.putNotes(parsed.notes)
        return repo.merge(parsed.entries)
    }

    fun clear(context: Context, slot: Int) {
        repository(context, slot).clear()
    }

    fun summary(context: Context, slot: Int): String {
        val n = count(context, slot)
        return if (n == 0) "共享题库为空" else "共享题库 $n 条"
    }

    fun lookup(
        context: Context,
        slot: Int,
        keys: List<String>,
        imageHash: String?,
        questionNo: Int?
    ): BankLookup? = repository(context, slot).lookup(keys, imageHash, questionNo)

    fun put(context: Context, slot: Int, entry: BankEntry): Boolean =
        repository(context, slot).put(entry)

    fun delete(context: Context, slot: Int, key: String): Boolean =
        repository(context, slot).delete(key)

    fun exportEntries(context: Context, slot: Int): List<BankEntry> =
        repository(context, slot).exportAll()

    fun exportNotes(context: Context, slot: Int): List<BankNote> =
        repository(context, slot).exportNotes()

    fun putNotes(context: Context, slot: Int, notes: List<BankNote>): Int =
        repository(context, slot).putNotes(notes)

    fun stats(context: Context, slot: Int): BankStats =
        repository(context, slot).stats()

    fun recent(context: Context, slot: Int, limit: Int): List<BankEntry> =
        repository(context, slot).recent(limit)

    /**
     * Legacy GM bridge compatibility. New scripts use YzjBank directly and do
     * not read or write the whole bank for each lookup.
     */
    internal fun readValue(context: Context, slot: Int, name: String): String? {
        val repo = repository(context, slot)
        return when (name) {
            BANK -> BankJson.entriesToJson(repo.exportAll()).toString()
            NOTES -> BankJson.notesToJson(repo.exportNotes()).toString()
            else -> null
        }
    }

    internal fun writeValue(context: Context, slot: Int, name: String, value: String) {
        val repo = repository(context, slot)
        when (name) {
            BANK -> {
                val parsed = parse(value)
                repo.replaceAll(parsed.entries, parsed.notes)
            }
            NOTES -> repo.replaceAll(repo.exportAll(), parseNotes(value))
            else -> error("unsupported bank field")
        }
    }

    internal fun mergeValue(
        context: Context,
        slot: Int,
        name: String,
        incomingText: String,
        lastSeenText: String?
    ): String {
        val repo = repository(context, slot)
        if (name == NOTES) {
            val existing = repo.exportNotes().associateBy { it.key }
            val incoming = parseNotes(incomingText)
            val lastSeen = lastSeenText?.let { parseNotes(it).map { n -> n.key }.toSet() }
            if (lastSeen != null) {
                val keys = incoming.map { it.key }.toSet()
                for (key in existing.keys) {
                    if (key !in keys && key in lastSeen) repo.delete(key)
                }
            }
            repo.putNotes(incoming)
            return BankJson.notesToJson(repo.exportNotes()).toString()
        }
        val incoming = parse(incomingText).entries
        val lastSeen = lastSeenText?.let { parse(it).entries.map { e -> e.key }.toSet() }
        if (lastSeen != null) {
            val keys = incoming.map { it.key }.toSet()
            for (key in lastSeen) if (key !in keys) repo.delete(key)
        }
        repo.merge(incoming)
        return BankJson.entriesToJson(repo.exportAll()).toString()
    }

    internal fun removeValue(context: Context, slot: Int, name: String) {
        val repo = repository(context, slot)
        if (name == BANK) {
            repo.replaceAll(emptyList(), repo.exportNotes())
        } else {
            repo.replaceAll(repo.exportAll(), emptyList())
        }
    }

    fun exportText(context: Context, slot: Int): String =
        exportJson(context, slot).toString(2)

    fun exportFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
        return "yzj-bank-shared-$stamp.json"
    }

    private fun ensureLegacyMigration(context: Context, slot: Int) {
        val repo = SqliteBankRepository.get(context)
        if (repo.isLegacyMigrationComplete()) return
        synchronized(PROCESS_LOCK) {
            if (repo.isLegacyMigrationComplete()) return
            val lockDir = bankDir(context)
            if (!lockDir.isDirectory && !lockDir.mkdirs()) error("无法创建题库目录")
            FileChannel.open(
                File(lockDir, LOCK_FILE).toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE
            ).use { channel ->
                channel.lock().use {
                    if (repo.isLegacyMigrationComplete()) return
                    try {
                        val backup = backupLegacy(context)
                        val bank = readLegacyObject(context, BANK)
                        val notes = readLegacyObject(context, NOTES)
                        val parsed = Parsed(
                            entriesFromBank(bank, notes),
                            notesFromObject(notes),
                            "migration"
                        )
                        repo.replaceAllAndMarkLegacyMigration(parsed.entries, parsed.notes)
                        AppLog.instance(
                            context,
                            slot,
                            "INFO",
                            "BankMigration",
                            "旧 JSON 已迁入 SQLite：${parsed.entries.size} 条；" +
                                "备份=${backup?.absolutePath ?: "无旧文件"}"
                        )
                    } catch (e: Exception) {
                        AppLog.instance(
                            context,
                            slot,
                            "ERROR",
                            "BankMigration",
                            "旧 JSON 迁移失败，保留原文件等待下次重试：${e.message}"
                        )
                        throw IllegalStateException("题库迁移失败：${e.message}", e)
                    }
                }
            }
        }
    }

    private fun backupLegacy(context: Context): File? {
        val dir = bankDir(context)
        val files = dir.listFiles()
            ?.filter {
                it.isFile && (
                    it.name == "shared_$BANK.json" ||
                        it.name == "shared_$NOTES.json" ||
                        it.name.matches(Regex("^slot\\d+_(answerBank|bankNotes)\\.json$"))
                    )
            }
            ?.sortedBy { it.name }
            .orEmpty()
        if (files.isEmpty()) return null
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.CHINA).format(Date())
        val target = File(dir, "migrations/$stamp")
        if (!target.mkdirs()) error("无法创建迁移备份目录")
        for (source in files) {
            source.copyTo(File(target, source.name), overwrite = false)
        }
        File(target, "manifest.json").writeText(
            JSONObject()
                .put("createdAt", System.currentTimeMillis())
                .put("reason", "legacy-json-to-sqlite-v1")
                .put("files", JSONArray(files.map { it.name }))
                .toString(2)
        )
        return target
    }

    private fun readLegacyObject(context: Context, name: String): JSONObject {
        val shared = File(bankDir(context), "shared_$name.json")
        if (shared.isFile) {
            return runCatching { JSONObject(shared.readText()) }.getOrElse {
                error("旧文件 ${shared.name} 格式损坏：${it.message}")
            }
        }
        return migrateLegacy(context, name)
    }

    private fun migrateLegacy(context: Context, name: String): JSONObject {
        val merged = JSONObject()
        val pattern = Regex("^slot(\\d+)_${Regex.escape(name)}\\.json$")
        var foundSlotFile = false
        bankDir(context).listFiles()?.sortedBy { it.name }?.forEach { file ->
            if (!pattern.matches(file.name)) return@forEach
            foundSlotFile = true
            val value = runCatching { JSONObject(file.readText()) }.getOrElse {
                error("旧文件 ${file.name} 格式损坏：${it.message}")
            }
            mergeNewer(merged, value)
        }
        if (foundSlotFile) return merged
        val prefPattern = Regex("^slot(\\d+):${Regex.escape(name)}$")
        prefs(context).all.forEach { (key, raw) ->
            if (!prefPattern.matches(key) || raw !is String || raw.isBlank()) return@forEach
            val value = runCatching { JSONObject(raw) }.getOrNull() ?: return@forEach
            mergeNewer(merged, value)
        }
        return merged
    }

    private fun mergeNewer(target: JSONObject, source: JSONObject) {
        source.keys().forEach { key ->
            val next = source.optJSONObject(key) ?: return@forEach
            val previous = target.optJSONObject(key)
            if (previous == null ||
                next.optLong("at", 0L) >= previous.optLong("at", 0L)
            ) {
                target.put(key, next)
            }
        }
    }

    private fun parseImport(text: String): Parsed {
        val parsed = parse(text.trim().removePrefix("\uFEFF"))
        if (parsed.entries.isEmpty()) error("没有解析到题库条目")
        return parsed
    }

    private fun parse(text: String): Parsed {
        if (text.isEmpty() || text == "null") {
            return Parsed(emptyList(), emptyList(), "empty")
        }
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return parseCsv(text)
        }
        return if (trimmed.startsWith("[")) {
            Parsed(
                entriesFromBank(arrayToBank(JSONArray(text)), JSONObject()),
                emptyList(),
                "array"
            )
        } else {
            parseObjectRoot(JSONObject(text))
        }
    }

    private fun parseObjectRoot(root: JSONObject): Parsed {
        val rootNotes = root.optJSONObject("bankNotes")
            ?: root.optJSONObject("notes")
            ?: root.optJSONObject("bank_notes")
            ?: JSONObject()
        val wrappers = listOf("answerBank", "bank", "data", "entries", "items", "questions")
        for (name in wrappers) {
            when (val value = root.opt(name)) {
                is JSONObject -> {
                    val child = parseObjectRoot(value)
                    return child.copy(
                        source = "json:$name",
                        notes = child.notes.ifEmpty { notesFromObject(rootNotes) }
                    )
                }
                is JSONArray -> return Parsed(
                    entriesFromBank(arrayToBank(value), rootNotes),
                    notesFromObject(rootNotes),
                    "json:$name"
                )
            }
        }
        val entries = entriesFromBank(root, rootNotes)
        return Parsed(entries, notesFromObject(rootNotes), "json")
    }

    private fun entriesFromBank(root: JSONObject, notes: JSONObject): List<BankEntry> {
        val out = mutableListOf<BankEntry>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (isMetaKey(key)) continue
            val normalized = when (val value = root.opt(key)) {
                is JSONObject -> value
                is String, is Number, is Boolean -> JSONObject().put("a", value.toString())
                else -> null
            } ?: continue
            val answer = firstNonEmpty(
                normalized.optString("a"), normalized.optString("answer"),
                normalized.optString("ans"), normalized.optString("value")
            )
            if (answer.isEmpty()) continue
            val note = notes.optJSONObject(key) ?: JSONObject()
            out += entryFromJson(key, normalized, note)
        }
        return out
    }

    private fun entryFromJson(key: String, source: JSONObject, note: JSONObject): BankEntry {
        val updated = firstLong(
            source.optLong("updated_at", 0L),
            source.optLong("updatedAt", 0L),
            source.optLong("at", 0L),
            note.optLong("at", 0L),
            System.currentTimeMillis()
        )
        val created = firstLong(source.optLong("created_at", 0L), updated)
        val type = when (val raw = source.opt("t") ?: source.opt("type") ?: note.opt("t")) {
            null, JSONObject.NULL -> null
            is Number -> raw.toInt()
            else -> raw.toString().toIntOrNull()
        }
        val extra = JSONObject(source.toString())
        setOf(
            "a", "answer", "ans", "value", "q", "question", "t", "type",
            "subj", "subject", "cls", "class_name", "stu", "student_no",
            "who", "student_name", "src", "source", "at", "updated_at",
            "updatedAt", "created_at"
        ).forEach(extra::remove)
        return BankEntry(
            key = key,
            answer = firstNonEmpty(
                source.optString("a"), source.optString("answer"),
                source.optString("ans"), source.optString("value")
            ),
            question = firstNonEmpty(
                source.optString("q"), source.optString("question"),
                note.optString("q"), note.optString("question")
            ),
            type = type,
            subject = firstNonEmpty(
                source.optString("subj"), source.optString("subject"), note.optString("subj")
            ),
            className = firstNonEmpty(
                source.optString("cls"), source.optString("class_name"), note.optString("cls")
            ),
            studentNo = firstNonEmpty(
                source.optString("stu"), source.optString("student_no"), note.optString("stu")
            ),
            studentName = firstNonEmpty(
                source.optString("who"), source.optString("student_name"), note.optString("who")
            ),
            source = firstNonEmpty(
                source.optString("src"), source.optString("source"), "import"
            ),
            createdAt = created,
            updatedAt = updated,
            extra = extra,
            aliases = listOf(key)
        )
    }

    private fun notesFromObject(root: JSONObject?): List<BankNote> {
        if (root == null) return emptyList()
        val out = mutableListOf<BankNote>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = root.optJSONObject(key) ?: continue
            val type = when (val raw = item.opt("t") ?: item.opt("type")) {
                null, JSONObject.NULL -> null
                is Number -> raw.toInt()
                else -> raw.toString().toIntOrNull()
            }
            out += BankNote(
                key = key,
                question = item.optString("q", item.optString("question")),
                type = type,
                subject = item.optString("subj", item.optString("subject")),
                className = item.optString("cls", item.optString("class_name")),
                studentNo = item.optString("stu", item.optString("student_no")),
                studentName = item.optString("who", item.optString("student_name")),
                updatedAt = item.optLong(
                    "at",
                    item.optLong("updated_at", System.currentTimeMillis())
                )
            )
        }
        return out
    }

    private fun parseNotes(text: String): List<BankNote> =
        notesFromObject(runCatching { JSONObject(text) }.getOrNull())

    private fun arrayToBank(array: JSONArray): JSONObject {
        val out = JSONObject()
        for (i in 0 until array.length()) {
            when (val item = array.opt(i)) {
                is JSONObject -> {
                    val key = firstNonEmpty(
                        item.optString("key"), item.optString("k"),
                        item.optString("id"), item.optString("qid")
                    ).ifEmpty { "import:$i" }
                    val entry = JSONObject(item.toString())
                    val answer = firstNonEmpty(
                        item.optString("a"), item.optString("answer"),
                        item.optString("ans"), item.optString("value")
                    )
                    if (answer.isNotEmpty()) entry.put("a", answer)
                    if (entry.has("a")) out.put(key, entry)
                }
                is JSONArray -> {
                    val key = item.optString(0, "import:$i")
                    val answer = item.optString(1, "")
                    if (key.isNotEmpty() && answer.isNotEmpty()) {
                        out.put(key, JSONObject().put("a", answer))
                    }
                }
                is String -> out.put("import:$i", JSONObject().put("a", item))
            }
        }
        return out
    }

    private fun parseCsv(text: String): Parsed {
        val rows = csvRows(text)
        if (rows.isEmpty()) error("CSV 为空")
        val header = rows[0].map { it.trim().lowercase(Locale.ROOT) }
        fun idx(vararg names: String): Int {
            for (name in names) {
                val i = header.indexOf(name.lowercase(Locale.ROOT))
                if (i >= 0) return i
            }
            return -1
        }
        val keyIdx = idx("key", "k", "id", "qid")
        val answerIdx = idx("答案", "answer", "a", "ans")
        if (answerIdx < 0) error("CSV 没有答案列")
        val questionIdx = idx("题干", "question", "q")
        val typeIdx = idx("题型", "type", "t")
        val atIdx = idx("写入时间", "time", "at", "timestamp")
        val sourceIdx = idx("来源", "source", "src")
        val bank = JSONObject()
        var imported = 0
        for (r in 1 until rows.size) {
            val row = rows[r]
            val answer = row.getOrNull(answerIdx)?.trim().orEmpty()
            if (answer.isEmpty()) continue
            val rawKey = if (keyIdx >= 0) row.getOrNull(keyIdx)?.trim().orEmpty() else ""
            val key = rawKey.ifEmpty { "csv:$r" }
            val entry = JSONObject().put("a", answer)
            if (questionIdx >= 0) row.getOrNull(questionIdx)?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { entry.put("q", it) }
            if (typeIdx >= 0) row.getOrNull(typeIdx)?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { entry.put("t", it) }
            if (sourceIdx >= 0) row.getOrNull(sourceIdx)?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { entry.put("src", it) }
            entry.put(
                "at",
                if (atIdx >= 0) parseTime(row.getOrNull(atIdx)?.trim().orEmpty())
                else System.currentTimeMillis()
            )
            bank.put(key, entry)
            imported += 1
        }
        if (imported == 0) error("CSV 没有可导入的答案行")
        return Parsed(entriesFromBank(bank, JSONObject()), emptyList(), "csv")
    }

    private fun csvRows(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '"' && quoted && i + 1 < text.length && text[i + 1] == '"' -> {
                    field.append('"'); i++
                }
                c == '"' -> quoted = !quoted
                c == ',' && !quoted -> {
                    row.add(field.toString()); field.setLength(0)
                }
                (c == '\n' || c == '\r') && !quoted -> {
                    if (field.isNotEmpty() || row.isNotEmpty()) {
                        row.add(field.toString()); rows.add(row.toList())
                        row.clear(); field.setLength(0)
                    }
                    if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                }
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString()); rows.add(row.toList())
        }
        return rows
    }

    private fun parseTime(raw: String): Long {
        if (raw.isEmpty()) return System.currentTimeMillis()
        val formats = listOf(
            "yyyy/M/d H:mm:ss", "yyyy-MM-dd HH:mm:ss",
            "yyyy/M/d HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss"
        )
        for (format in formats) {
            runCatching {
                return SimpleDateFormat(format, Locale.CHINA).parse(raw)?.time
                    ?: System.currentTimeMillis()
            }
        }
        return System.currentTimeMillis()
    }

    private fun isMetaKey(key: String): Boolean =
        key.startsWith("__") || key in setOf(
            "schema", "slot", "exportedAt", "count", "latestAt",
            "account", "stuId", "version", "app"
        )

    private fun firstLong(vararg values: Long): Long =
        values.firstOrNull { it > 0L } ?: 0L

    private fun firstNonEmpty(vararg values: String): String =
        values.firstOrNull { it.isNotEmpty() } ?: ""

    private fun bankDir(context: Context): File = File(context.filesDir, BANK_DIR)
}
