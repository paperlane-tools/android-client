package com.yzj.client

import org.json.JSONObject

/**
 * Stable bank boundary shared by the native bridge, imports and UI.
 *
 * Entries are keyed independently so existing q/i/d/p keys keep their current
 * matching semantics. Aliases are indexed separately to support image lookup
 * without scanning the whole bank.
 */
interface BankRepository {
    fun lookup(keys: List<String>, imageHash: String?, questionNo: Int?): BankLookup?
    fun put(entry: BankEntry): Boolean
    fun delete(key: String): Boolean
    fun count(): Int
    fun exportAll(): List<BankEntry>
    fun merge(entries: List<BankEntry>): BankMergeResult
    fun stats(): BankStats

    fun exportNotes(): List<BankNote>
    fun putNotes(notes: List<BankNote>): Int
    fun recent(limit: Int): List<BankEntry>
    fun replaceAll(entries: List<BankEntry>, notes: List<BankNote>)
    fun clear()
    fun isLegacyMigrationComplete(): Boolean
    fun replaceAllAndMarkLegacyMigration(entries: List<BankEntry>, notes: List<BankNote>)

    fun putJson(entryJson: String): Boolean = put(BankEntry.fromJson(JSONObject(entryJson)))
    fun exportsJson(): String = BankJson.entriesToJson(exportAll()).toString()
}

data class BankEntry(
    val key: String,
    val answer: String,
    val question: String = "",
    val type: Int? = null,
    val subject: String = "",
    val className: String = "",
    val studentNo: String = "",
    val studentName: String = "",
    val source: String = "",
    val createdAt: Long,
    val updatedAt: Long,
    val extra: JSONObject = JSONObject(),
    val aliases: List<String> = listOf(key)
) {
    companion object {
        fun fromJson(json: JSONObject): BankEntry {
            val updated = json.optLong("updated_at", json.optLong("updatedAt", json.optLong("at", 0L)))
                .takeIf { it > 0L } ?: System.currentTimeMillis()
            val created = json.optLong("created_at", json.optLong("createdAt", updated))
                .takeIf { it > 0L } ?: updated
            val type = when (val raw = json.opt("type") ?: json.opt("t")) {
                null, JSONObject.NULL -> null
                is Number -> raw.toInt()
                else -> raw.toString().toIntOrNull()
            }
            return BankEntry(
                key = json.optString("key"),
                answer = json.optString("answer", json.optString("a")),
                question = json.optString("question", json.optString("q")),
                type = type,
                subject = json.optString("subject", json.optString("subj")),
                className = json.optString("class_name", json.optString("cls")),
                studentNo = json.optString("student_no", json.optString("stu")),
                studentName = json.optString("student_name", json.optString("who")),
                source = json.optString("source", json.optString("src")),
                createdAt = created,
                updatedAt = updated,
                extra = json.optJSONObject("extra") ?: JSONObject(),
                aliases = BankJson.stringList(json.optJSONArray("aliases")).ifEmpty {
                    listOf(json.optString("key"))
                }.filter { it.isNotBlank() }.distinct()
            )
        }
    }
}

data class BankNote(
    val key: String,
    val question: String = "",
    val type: Int? = null,
    val subject: String = "",
    val className: String = "",
    val studentNo: String = "",
    val studentName: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

data class BankLookup(
    val entry: BankEntry,
    val matchedKey: String,
    val distance: Int? = null
)

data class BankMergeResult(
    val incoming: Int,
    val added: Int,
    val updated: Int,
    val unchanged: Int,
    val finalCount: Int
)

data class BankStats(
    val total: Int,
    val byQuestion: Int,
    val byPaper: Int,
    val withText: Int,
    val latestAt: Long,
    val latestText: String
)

object BankJson {
    fun entryToJson(entry: BankEntry): JSONObject {
        val legacy = entryToLegacyJson(entry)
        return JSONObject().apply {
            put("key", entry.key)
            put("answer", entry.answer)
            put("question", entry.question)
            entry.type?.let { put("type", it) }
            put("subject", entry.subject)
            put("class_name", entry.className)
            put("student_no", entry.studentNo)
            put("student_name", entry.studentName)
            put("source", entry.source)
            put("created_at", entry.createdAt)
            put("updated_at", entry.updatedAt)
            put("extra", entry.extra)
            put("aliases", org.json.JSONArray(entry.aliases))
            put("legacy", legacy)
        }
    }

    fun lookupToJson(lookup: BankLookup): JSONObject =
        JSONObject().apply {
            put("entry", entryToJson(lookup.entry))
            put("matchedKey", lookup.matchedKey)
            lookup.distance?.let { put("distance", it) }
        }

    fun entriesArray(entries: List<BankEntry>): org.json.JSONArray =
        org.json.JSONArray().apply { entries.forEach { put(entryToJson(it)) } }

    fun notesArray(notes: List<BankNote>): org.json.JSONArray =
        org.json.JSONArray().apply {
            notes.forEach { note ->
                put(JSONObject().apply {
                    put("key", note.key)
                    put("question", note.question)
                    note.type?.let { put("type", it) }
                    put("subject", note.subject)
                    put("class_name", note.className)
                    put("student_no", note.studentNo)
                    put("student_name", note.studentName)
                    put("updated_at", note.updatedAt)
                })
            }
        }

    fun statsToJson(stats: BankStats): JSONObject =
        JSONObject().apply {
            put("total", stats.total)
            put("byQuestion", stats.byQuestion)
            put("byPaper", stats.byPaper)
            put("withText", stats.withText)
            put("latestAt", stats.latestAt)
            put("latestText", stats.latestText)
        }

    fun mergeToJson(result: BankMergeResult): JSONObject =
        JSONObject().apply {
            put("incoming", result.incoming)
            put("added", result.added)
            put("updated", result.updated)
            put("unchanged", result.unchanged)
            put("finalCount", result.finalCount)
        }

    fun entriesToJson(entries: List<BankEntry>): JSONObject {
        val out = JSONObject()
        for (entry in entries) {
            out.put(entry.key, entryToLegacyJson(entry))
        }
        return out
    }

    fun notesToJson(notes: List<BankNote>): JSONObject {
        val out = JSONObject()
        for (note in notes) {
            val item = JSONObject()
            if (note.question.isNotEmpty()) item.put("q", note.question)
            note.type?.let { item.put("t", it) }
            if (note.subject.isNotEmpty()) item.put("subj", note.subject)
            if (note.className.isNotEmpty()) item.put("cls", note.className)
            if (note.studentNo.isNotEmpty()) item.put("stu", note.studentNo)
            if (note.studentName.isNotEmpty()) item.put("who", note.studentName)
            item.put("at", note.updatedAt)
            out.put(note.key, item)
        }
        return out
    }

    private fun entryToLegacyJson(entry: BankEntry): JSONObject {
        val item = JSONObject(entry.extra.toString())
        item.put("a", entry.answer)
        if (entry.question.isNotEmpty()) item.put("q", entry.question)
        entry.type?.let { item.put("t", it) }
        if (entry.subject.isNotEmpty()) item.put("subj", entry.subject)
        if (entry.className.isNotEmpty()) item.put("cls", entry.className)
        if (entry.studentNo.isNotEmpty()) item.put("stu", entry.studentNo)
        if (entry.studentName.isNotEmpty()) item.put("who", entry.studentName)
        if (entry.source.isNotEmpty()) item.put("src", entry.source)
        item.put("at", entry.updatedAt)
        return item
    }

    fun stringList(array: org.json.JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList {
            for (i in 0 until array.length()) {
                array.optString(i).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
    }
}
