package com.yzj.client

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SqliteBankRepository private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION), BankRepository {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout=$BUSY_TIMEOUT_MS", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE bank_entries (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              key TEXT NOT NULL UNIQUE,
              answer TEXT NOT NULL,
              question TEXT NOT NULL DEFAULT '',
              type INTEGER,
              subject TEXT NOT NULL DEFAULT '',
              class_name TEXT NOT NULL DEFAULT '',
              student_no TEXT NOT NULL DEFAULT '',
              student_name TEXT NOT NULL DEFAULT '',
              source TEXT NOT NULL DEFAULT '',
              created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL,
              extra_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE bank_aliases (
              alias_key TEXT PRIMARY KEY,
              entry_id INTEGER NOT NULL,
              alias_type TEXT NOT NULL,
              image_hash TEXT NOT NULL DEFAULT '',
              question_no INTEGER,
              FOREIGN KEY(entry_id) REFERENCES bank_entries(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE bank_notes (
              key TEXT PRIMARY KEY,
              question TEXT NOT NULL DEFAULT '',
              type INTEGER,
              subject TEXT NOT NULL DEFAULT '',
              class_name TEXT NOT NULL DEFAULT '',
              student_no TEXT NOT NULL DEFAULT '',
              student_name TEXT NOT NULL DEFAULT '',
              updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE TABLE bank_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_bank_entries_key ON bank_entries(key)")
        db.execSQL("CREATE INDEX idx_bank_entries_updated_at ON bank_entries(updated_at)")
        db.execSQL("CREATE INDEX idx_bank_aliases_alias_key ON bank_aliases(alias_key)")
        db.execSQL("CREATE INDEX idx_bank_aliases_question_no ON bank_aliases(question_no)")
        db.execSQL("CREATE INDEX idx_bank_aliases_image_hash ON bank_aliases(image_hash)")
        db.execSQL(
            "CREATE INDEX idx_bank_aliases_question_hash " +
                "ON bank_aliases(question_no, image_hash)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the first SQLite schema. Future migrations must preserve
        // old JSON files and be implemented as additive, transactional steps.
    }

    override fun lookup(keys: List<String>, imageHash: String?, questionNo: Int?): BankLookup? {
        if (keys.isEmpty() && (imageHash.isNullOrBlank() || questionNo == null)) return null
        val db = readableDatabase
        db.beginTransaction()
        try {
            for (key in keys.distinct()) {
                val sql =
                    "SELECT e.* FROM bank_entries e " +
                        "JOIN bank_aliases a ON a.entry_id=e.id " +
                        "WHERE a.alias_key=? AND e.answer<>'' LIMIT 1"
                db.rawQuery(sql, arrayOf(key)).use { c ->
                    if (c.moveToFirst()) {
                        db.setTransactionSuccessful()
                        return BankLookup(rowToEntry(c), key)
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        val hash = imageHash?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (hash.isEmpty() || questionNo == null) return null
        val prefix = hash.take(if (hash.length >= 4) 2 else 1)
        var best: BankLookup? = null
        val sql =
            "SELECT e.*, a.alias_key, a.image_hash FROM bank_entries e " +
                "JOIN bank_aliases a ON a.entry_id=e.id " +
                "WHERE a.question_no=? AND a.alias_type='d' " +
                "AND a.image_hash LIKE ? AND e.answer<>''"
        db.rawQuery(sql, arrayOf(questionNo.toString(), "$prefix%")).use { c ->
            while (c.moveToNext()) {
                val candidateHash = c.getString(c.getColumnIndexOrThrow("image_hash"))
                val distance = hammingHex(hash, candidateHash)
                if (distance <= NEAR_DISTANCE && (best == null || distance < (best?.distance ?: 99))) {
                    best = BankLookup(
                        rowToEntry(c),
                        c.getString(c.getColumnIndexOrThrow("alias_key")),
                        distance
                    )
                }
            }
        }
        return best
    }

    override fun put(entry: BankEntry): Boolean {
        if (entry.key.isBlank() || entry.answer.isBlank()) return false
        val db = writableDatabase
        db.beginTransaction()
        return try {
            putWithin(db, entry)
            db.setTransactionSuccessful()
            true
        } finally {
            db.endTransaction()
        }
    }

    override fun delete(key: String): Boolean {
        if (key.isBlank()) return false
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val entryId = db.rawQuery(
                "SELECT entry_id FROM bank_aliases WHERE alias_key=? LIMIT 1",
                arrayOf(key)
            ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val deleted = if (entryId > 0L) {
                db.delete("bank_entries", "id=?", arrayOf(entryId.toString()))
            } else {
                db.delete("bank_entries", "key=?", arrayOf(key))
            }
            db.delete("bank_aliases", "alias_key=?", arrayOf(key))
            db.delete("bank_notes", "key=?", arrayOf(key))
            db.setTransactionSuccessful()
            deleted > 0
        } finally {
            db.endTransaction()
        }
    }

    override fun count(): Int = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM bank_entries", null
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    override fun exportAll(): List<BankEntry> {
        val db = readableDatabase
        val aliases = mutableMapOf<Long, MutableList<String>>()
        db.rawQuery(
            "SELECT entry_id, alias_key FROM bank_aliases ORDER BY entry_id, alias_key",
            null
        ).use { c ->
            while (c.moveToNext()) {
                aliases.getOrPut(c.getLong(0)) { mutableListOf() }.add(c.getString(1))
            }
        }
        val out = mutableListOf<BankEntry>()
        db.rawQuery("SELECT * FROM bank_entries ORDER BY updated_at DESC, id DESC", null).use { c ->
            while (c.moveToNext()) {
                val entry = rowToEntry(
                    c,
                    aliases[c.getLong(c.getColumnIndexOrThrow("id"))]
                )
                out += entry.copy(
                    aliases = entry.aliases.ifEmpty { listOf(entry.key) }
                )
            }
        }
        return out
    }

    override fun merge(entries: List<BankEntry>): BankMergeResult {
        if (entries.isEmpty()) return BankMergeResult(0, 0, 0, 0, count())
        val db = writableDatabase
        var added = 0
        var updated = 0
        var unchanged = 0
        db.beginTransaction()
        try {
            for (entry in entries) {
                if (entry.key.isBlank() || entry.answer.isBlank()) continue
                val before = findByKey(db, entry.key)
                when {
                    before == null -> {
                        putWithin(db, entry)
                        added += 1
                    }
                    before.answer == entry.answer &&
                        before.question == entry.question &&
                        before.type == entry.type &&
                        before.subject == entry.subject &&
                        before.className == entry.className &&
                        before.studentNo == entry.studentNo &&
                        before.studentName == entry.studentName &&
                        before.source == entry.source -> unchanged += 1
                    else -> {
                        putWithin(db, entry, force = true)
                        updated += 1
                    }
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return BankMergeResult(entries.size, added, updated, unchanged, count())
    }

    override fun stats(): BankStats {
        val latest = readableDatabase.rawQuery(
            "SELECT COALESCE(MAX(updated_at),0) FROM bank_entries", null
        ).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val total = count()
        var byQuestion = 0
        var withText = 0
        readableDatabase.rawQuery(
            "SELECT key, question FROM bank_entries", null
        ).use { c ->
            while (c.moveToNext()) {
                if (c.getString(0).startsWith("q")) byQuestion += 1
                if (!c.isNull(1) && c.getString(1).isNotBlank()) withText += 1
            }
        }
        return BankStats(
            total = total,
            byQuestion = byQuestion,
            byPaper = total - byQuestion,
            withText = withText,
            latestAt = latest,
            latestText = if (latest > 0L) {
                SimpleDateFormat("yyyy/M/d HH:mm:ss", Locale.CHINA).format(Date(latest))
            } else "（无记录）"
        )
    }

    override fun exportNotes(): List<BankNote> {
        val out = mutableListOf<BankNote>()
        readableDatabase.rawQuery(
            "SELECT * FROM bank_notes ORDER BY updated_at DESC", null
        ).use { c ->
            while (c.moveToNext()) {
                out += BankNote(
                    key = c.getString(c.getColumnIndexOrThrow("key")),
                    question = c.getString(c.getColumnIndexOrThrow("question")),
                    type = c.getIntOrNull("type"),
                    subject = c.getString(c.getColumnIndexOrThrow("subject")),
                    className = c.getString(c.getColumnIndexOrThrow("class_name")),
                    studentNo = c.getString(c.getColumnIndexOrThrow("student_no")),
                    studentName = c.getString(c.getColumnIndexOrThrow("student_name")),
                    updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
                )
            }
        }
        return out
    }

    override fun putNotes(notes: List<BankNote>): Int {
        if (notes.isEmpty()) return 0
        val db = writableDatabase
        db.beginTransaction()
        return try {
            for (note in notes) putNoteWithin(db, note)
            db.setTransactionSuccessful()
            notes.size
        } finally {
            db.endTransaction()
        }
    }

    override fun recent(limit: Int): List<BankEntry> {
        val out = mutableListOf<BankEntry>()
        readableDatabase.rawQuery(
            "SELECT * FROM bank_entries ORDER BY updated_at DESC, id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString())
        ).use { c ->
            while (c.moveToNext()) out += rowToEntry(c)
        }
        return out
    }

    override fun replaceAll(entries: List<BankEntry>, notes: List<BankNote>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("bank_aliases", "1", null)
            db.delete("bank_entries", "1", null)
            db.delete("bank_notes", "1", null)
            for (entry in entries) putWithin(db, entry)
            for (note in notes) putNoteWithin(db, note)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clear() = replaceAll(emptyList(), emptyList())

    override fun isLegacyMigrationComplete(): Boolean {
        return readableDatabase.rawQuery(
            "SELECT value FROM bank_meta WHERE key=?", arrayOf(MIGRATION_KEY)
        ).use { it.moveToFirst() && it.getString(0) == "done" }
    }

    override fun replaceAllAndMarkLegacyMigration(entries: List<BankEntry>, notes: List<BankNote>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("bank_aliases", "1", null)
            db.delete("bank_entries", "1", null)
            db.delete("bank_notes", "1", null)
            for (entry in entries) putWithin(db, entry)
            for (note in notes) putNoteWithin(db, note)
            db.execSQL(
                "INSERT INTO bank_meta(key,value) VALUES(?,?) " +
                    "ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                arrayOf(MIGRATION_KEY, "done")
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun findByKey(db: SQLiteDatabase, key: String): BankEntry? =
        db.rawQuery("SELECT * FROM bank_entries WHERE key=? LIMIT 1", arrayOf(key)).use {
            if (it.moveToFirst()) rowToEntry(it) else null
        }

    private fun putWithin(db: SQLiteDatabase, original: BankEntry, force: Boolean = false) {
        val existing = findByKey(db, original.key)
        if (!force && existing != null && existing.updatedAt > original.updatedAt) return
        val note = findNote(db, original.key)
        val merged = original.copy(
            question = original.question.ifBlank { note?.question.orEmpty() },
            type = original.type ?: note?.type,
            subject = original.subject.ifBlank { note?.subject.orEmpty() },
            className = original.className.ifBlank { note?.className.orEmpty() },
            studentNo = original.studentNo.ifBlank { note?.studentNo.orEmpty() },
            studentName = original.studentName.ifBlank { note?.studentName.orEmpty() },
            createdAt = existing?.createdAt ?: original.createdAt
        )
        val values = android.content.ContentValues().apply {
            put("key", merged.key)
            put("answer", merged.answer)
            put("question", merged.question)
            if (merged.type == null) putNull("type") else put("type", merged.type)
            put("subject", merged.subject)
            put("class_name", merged.className)
            put("student_no", merged.studentNo)
            put("student_name", merged.studentName)
            put("source", merged.source)
            put("created_at", merged.createdAt)
            put("updated_at", merged.updatedAt)
            put("extra_json", merged.extra.toString())
        }
        val id = if (existing == null) {
            db.insertOrThrow("bank_entries", null, values)
        } else {
            db.update("bank_entries", values, "id=?", arrayOf(existingId(db, merged.key).toString()))
            existingId(db, merged.key)
        }
        val allAliases = (merged.aliases + merged.key).filter { it.isNotBlank() }.distinct()
        for (alias in allAliases) {
            val info = aliasInfo(alias)
            val aliasValues = android.content.ContentValues().apply {
                put("alias_key", alias)
                put("entry_id", id)
                put("alias_type", info.first)
                put("image_hash", info.second ?: "")
                if (info.third == null) putNull("question_no") else put("question_no", info.third)
            }
            db.insertWithOnConflict(
                "bank_aliases", null, aliasValues, SQLiteDatabase.CONFLICT_REPLACE
            )
        }
    }

    private fun existingId(db: SQLiteDatabase, key: String): Long =
        db.rawQuery("SELECT id FROM bank_entries WHERE key=? LIMIT 1", arrayOf(key)).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

    private fun putNoteWithin(db: SQLiteDatabase, note: BankNote) {
        if (note.key.isBlank()) return
        val values = android.content.ContentValues().apply {
            put("key", note.key)
            put("question", note.question)
            if (note.type == null) putNull("type") else put("type", note.type)
            put("subject", note.subject)
            put("class_name", note.className)
            put("student_no", note.studentNo)
            put("student_name", note.studentName)
            put("updated_at", note.updatedAt)
        }
        db.insertWithOnConflict("bank_notes", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun findNote(db: SQLiteDatabase, key: String): BankNote? =
        db.rawQuery("SELECT * FROM bank_notes WHERE key=? LIMIT 1", arrayOf(key)).use { c ->
            if (!c.moveToFirst()) return@use null
            BankNote(
                key = c.getString(c.getColumnIndexOrThrow("key")),
                question = c.getString(c.getColumnIndexOrThrow("question")),
                type = c.getIntOrNull("type"),
                subject = c.getString(c.getColumnIndexOrThrow("subject")),
                className = c.getString(c.getColumnIndexOrThrow("class_name")),
                studentNo = c.getString(c.getColumnIndexOrThrow("student_no")),
                studentName = c.getString(c.getColumnIndexOrThrow("student_name")),
                updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
            )
        }

    private fun rowToEntry(
        c: android.database.Cursor,
        knownAliases: List<String>? = null
    ): BankEntry {
        val extra = runCatching {
            JSONObject(c.getString(c.getColumnIndexOrThrow("extra_json")))
        }.getOrElse { JSONObject() }
        val key = c.getString(c.getColumnIndexOrThrow("key"))
        val id = c.getLong(c.getColumnIndexOrThrow("id"))
        val aliases = knownAliases?.toMutableList() ?: mutableListOf(key).also { values ->
            readableDatabase.rawQuery(
                "SELECT alias_key FROM bank_aliases WHERE entry_id=? ORDER BY alias_key",
                arrayOf(id.toString())
            ).use { a -> while (a.moveToNext()) values += a.getString(0) }
        }
        return BankEntry(
            key = key,
            answer = c.getString(c.getColumnIndexOrThrow("answer")),
            question = c.getString(c.getColumnIndexOrThrow("question")),
            type = c.getIntOrNull("type"),
            subject = c.getString(c.getColumnIndexOrThrow("subject")),
            className = c.getString(c.getColumnIndexOrThrow("class_name")),
            studentNo = c.getString(c.getColumnIndexOrThrow("student_no")),
            studentName = c.getString(c.getColumnIndexOrThrow("student_name")),
            source = c.getString(c.getColumnIndexOrThrow("source")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            extra = extra,
            aliases = aliases.distinct()
        )
    }

    private fun android.database.Cursor.getIntOrNull(name: String): Int? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getInt(index)
    }

    companion object {
        private const val DB_NAME = "yzj-bank.sqlite"
        private const val DB_VERSION = 1
        private const val BUSY_TIMEOUT_MS = 5000
        private const val NEAR_DISTANCE = 12
        private const val MIGRATION_KEY = "legacy-json-v1"

        @Volatile
        private var singleton: SqliteBankRepository? = null

        fun get(context: Context): SqliteBankRepository =
            singleton ?: synchronized(this) {
                singleton ?: SqliteBankRepository(context.applicationContext).also { singleton = it }
            }

        fun entriesFromJson(text: String): List<BankEntry> {
            val root = JSONObject(text)
            val array = root.optJSONArray("entries") ?: return emptyList()
            return buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { add(BankEntry.fromJson(it)) }
                }
            }
        }

        fun notesFromJson(text: String): List<BankNote> {
            val root = JSONObject(text)
            val array = root.optJSONArray("notes") ?: return emptyList()
            return buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    add(BankNote(
                        key = item.optString("key"),
                        question = item.optString("question", item.optString("q")),
                        type = item.opt("type")?.toString()?.toIntOrNull(),
                        subject = item.optString("subject", item.optString("subj")),
                        className = item.optString("class_name", item.optString("cls")),
                        studentNo = item.optString("student_no", item.optString("stu")),
                        studentName = item.optString("student_name", item.optString("who")),
                        updatedAt = item.optLong("updated_at", item.optLong("at", System.currentTimeMillis()))
                    ))
                }
            }
        }

        fun aliasesJson(entries: List<BankEntry>): String {
            return JSONObject().put("entries", JSONArray().apply {
                entries.forEach { put(it.aliases) }
            }).toString()
        }

        fun aliasInfo(alias: String): Triple<String, String?, Int?> {
            val match = Regex("^([a-z]+)([0-9a-f]+)@(\\d+)$", RegexOption.IGNORE_CASE)
                .matchEntire(alias)
            if (match == null) return Triple(alias.take(1).ifBlank { "key" }, null, null)
            val type = match.groupValues[1].lowercase(Locale.ROOT)
            val hash = if (type == "i" || type == "d") {
                match.groupValues[2].lowercase(Locale.ROOT)
            } else null
            return Triple(type, hash, match.groupValues[3].toIntOrNull())
        }

        fun hammingHex(a: String, b: String): Int {
            val max = maxOf(a.length, b.length)
            var distance = 0
            for (i in 0 until max) {
                val ca = if (i < a.length) hexValue(a[i]) else 0
                val cb = if (i < b.length) hexValue(b[i]) else 0
                distance += Integer.bitCount(ca xor cb)
            }
            return distance
        }

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> 0
        }
    }
}
