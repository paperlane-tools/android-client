package com.yzj.client

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

data class LicenseState(
    val machineCode: String,
    val remainingCredits: Int,
    val lastActivatedAt: Long,
    val lastTrustedTime: Long,
    val lastTrustedElapsed: Long,
    val lastAttemptElapsed: Long,
    val lastOnlineAt: Long,
    val onlineMsSinceActivation: Long,
    val completedTasksSinceActivation: Int,
    val lastCheckOk: Boolean,
    val firstFailElapsed: Long
) {
    val active: Boolean get() = lastActivatedAt > 0L
}

data class TaskReservation(
    val ok: Boolean,
    val state: String,
    val alreadyCompleted: Boolean,
    val alreadyReserved: Boolean,
    val remainingCredits: Int,
    val reason: String = "",
    val message: String = ""
)

class LicenseRepository internal constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA busy_timeout=$BUSY_TIMEOUT_MS", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA journal_mode=WAL", null).use { it.moveToFirst() }
        db.rawQuery("PRAGMA synchronous=NORMAL", null).use { it.moveToFirst() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE license_state (
              id INTEGER PRIMARY KEY CHECK(id=1),
              machine_code TEXT NOT NULL DEFAULT '',
              remaining_credits INTEGER NOT NULL DEFAULT 0,
              last_activated_at INTEGER NOT NULL DEFAULT 0,
              last_trusted_time INTEGER NOT NULL DEFAULT 0,
              last_trusted_elapsed INTEGER NOT NULL DEFAULT 0,
              last_attempt_elapsed INTEGER NOT NULL DEFAULT 0,
              last_online_at INTEGER NOT NULL DEFAULT 0,
              online_ms_since_activation INTEGER NOT NULL DEFAULT 0,
              completed_tasks_since_activation INTEGER NOT NULL DEFAULT 0,
              last_check_ok INTEGER NOT NULL DEFAULT 1,
              first_fail_elapsed INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE redeemed_codes (
              jti TEXT PRIMARY KEY,
              code_hash TEXT NOT NULL DEFAULT '',
              kid TEXT NOT NULL,
              machine_code TEXT NOT NULL,
              credits INTEGER NOT NULL,
              issued_at INTEGER NOT NULL,
              expires_at INTEGER NOT NULL,
              redeemed_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE task_usage (
              task_key TEXT PRIMARY KEY,
              task_type TEXT NOT NULL,
              slot INTEGER NOT NULL,
              state TEXT NOT NULL,
              reserved_at INTEGER NOT NULL,
              completed_at INTEGER NOT NULL DEFAULT 0,
              updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE license_events (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              at INTEGER NOT NULL,
              type TEXT NOT NULL,
              code TEXT NOT NULL DEFAULT '',
              detail_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_task_usage_state ON task_usage(state)")
        db.execSQL("CREATE INDEX idx_task_usage_slot_state ON task_usage(slot, state)")
        db.execSQL("CREATE INDEX idx_license_events_at ON license_events(at)")
        db.execSQL("CREATE INDEX idx_license_events_type ON license_events(type)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Additive migrations only. Version 1 is the initial license schema.
    }

    fun state(context: Context, machineCode: String): LicenseState =
        withState(readableDatabase, machineCode)

    fun redeem(
        machineCode: String,
        payload: LicensePayload,
        codeHash: String,
        trustedNow: Long
    ): JSONObject = transactionJson(writableDatabase) { db ->
        withState(db, machineCode, logDeviceChange = false)
        val existing = db.rawQuery(
            "SELECT machine_code, redeemed_at FROM redeemed_codes WHERE jti=?",
            arrayOf(payload.jti)
        ).use { c ->
            if (c.moveToFirst()) Pair(c.getString(0), c.getLong(1)) else null
        }
        if (existing != null) {
            logEvent(db, "REDEEM_REJECTED", LicenseManager.CDK, JSONObject()
                .put("jti", payload.jti)
                .put("reason", "already-redeemed"))
            throw LicenseException("already-redeemed", "这张卡密已经在本机兑换过")
        }
        db.insertOrThrow("redeemed_codes", null, ContentValues().apply {
            put("jti", payload.jti)
            put("code_hash", codeHash)
            put("kid", payload.kid)
            put("machine_code", machineCode)
            put("credits", payload.credits)
            put("issued_at", payload.issuedAt)
            put("expires_at", payload.expiresAt)
            put("redeemed_at", trustedNow)
        })
        db.execSQL(
            """
            UPDATE license_state
            SET remaining_credits = remaining_credits + ?,
                last_activated_at = ?,
                online_ms_since_activation = 0,
                completed_tasks_since_activation = 0,
                last_check_ok = 1,
                first_fail_elapsed = 0
            WHERE id=1
            """.trimIndent(),
            arrayOf(payload.credits, trustedNow)
        )
        logEvent(db, "REDEEM", "OK", JSONObject()
            .put("jti", payload.jti)
            .put("credits", payload.credits)
            .put("expiresAt", payload.expiresAt))
        statusJson(withState(db, machineCode))
    }

    fun reserve(
        context: Context,
        machineCode: String,
        taskKey: String,
        taskType: String,
        slot: Int,
        now: Long
    ): TaskReservation = transactionReservation(writableDatabase) { db ->
        val state = withState(db, machineCode)
        val existing = taskRow(db, taskKey)
        if (existing != null) {
            when (existing.first) {
                "completed" -> return@transactionReservation TaskReservation(
                    true, "completed", true, false, state.remainingCredits
                )
                "reserved" -> return@transactionReservation TaskReservation(
                    true, "reserved", false, true, state.remainingCredits
                )
            }
        }
        if (state.remainingCredits <= 0) {
            logEvent(db, "CDK502", LicenseManager.CDK, JSONObject()
                .put("reason", "no-credits")
                .put("taskKey", taskKey)
                .put("slot", slot))
            return@transactionReservation TaskReservation(
                false, "released", false, false, 0,
                "no-credits", "当前没有可用次数"
            )
        }
        val left = state.remainingCredits - 1
        db.execSQL(
            "UPDATE license_state SET remaining_credits=? WHERE id=1",
            arrayOf(left)
        )
        val values = ContentValues().apply {
            put("task_key", taskKey)
            put("task_type", taskType)
            put("slot", slot)
            put("state", "reserved")
            put("reserved_at", now)
            put("completed_at", 0)
            put("updated_at", now)
        }
        db.insertWithOnConflict("task_usage", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        logEvent(db, "RESERVE", "OK", JSONObject()
            .put("taskKey", taskKey)
            .put("taskType", taskType)
            .put("slot", slot)
            .put("remaining", left))
        TaskReservation(true, "reserved", false, false, left)
    }

    fun complete(
        context: Context,
        machineCode: String,
        taskKey: String,
        now: Long
    ): TaskReservation = transactionReservation(writableDatabase) { db ->
        val state = withState(db, machineCode)
        val existing = taskRow(db, taskKey)
        if (existing == null) {
            logEvent(db, "COMPLETE_LEGACY", "OK", JSONObject()
                .put("taskKey", taskKey)
                .put("charged", false))
            return@transactionReservation TaskReservation(
                true, "completed", true, false, state.remainingCredits,
                message = "该任务升级前已提交，不补扣"
            )
        }
        if (existing.first == "completed") {
            return@transactionReservation TaskReservation(
                true, "completed", true, false, state.remainingCredits
            )
        }
        if (existing.first == "released") {
            logEvent(db, "COMPLETE_RELEASED", LicenseManager.CDK, JSONObject()
                .put("taskKey", taskKey))
            return@transactionReservation TaskReservation(
                false, "released", false, false, state.remainingCredits,
                "released", "任务预留已释放"
            )
        }
        val values = ContentValues().apply {
            put("state", "completed")
            put("completed_at", now)
            put("updated_at", now)
        }
        db.update("task_usage", values, "task_key=?", arrayOf(taskKey))
        db.execSQL(
            "UPDATE license_state SET completed_tasks_since_activation=" +
                "completed_tasks_since_activation+1 WHERE id=1"
        )
        logEvent(db, "COMPLETE", "OK", JSONObject()
            .put("taskKey", taskKey)
            .put("remaining", state.remainingCredits))
        TaskReservation(true, "completed", false, false, state.remainingCredits)
    }

    fun release(
        context: Context,
        machineCode: String,
        taskKey: String,
        now: Long
    ): TaskReservation = transactionReservation(writableDatabase) { db ->
        val state = withState(db, machineCode)
        val existing = taskRow(db, taskKey) ?: return@transactionReservation TaskReservation(
            true, "released", false, false, state.remainingCredits
        )
        if (existing.first != "reserved") {
            return@transactionReservation TaskReservation(
                true, existing.first, existing.first == "completed",
                false, state.remainingCredits
            )
        }
        val left = state.remainingCredits + 1
        db.execSQL(
            "UPDATE license_state SET remaining_credits=? WHERE id=1",
            arrayOf(left)
        )
        db.execSQL(
            "UPDATE task_usage SET state='released', updated_at=? WHERE task_key=?",
            arrayOf(now, taskKey)
        )
        logEvent(db, "REFUND", "OK", JSONObject()
            .put("taskKey", taskKey)
            .put("remaining", left))
        TaskReservation(true, "released", false, false, left)
    }

    fun releaseReservationsForSlot(slot: Int, now: Long): Int =
        transactionInt(writableDatabase) { db ->
            val keys = mutableListOf<String>()
            db.rawQuery(
                "SELECT task_key FROM task_usage WHERE slot=? AND state='reserved'",
                arrayOf(slot.toString())
            ).use { c ->
                while (c.moveToNext()) keys.add(c.getString(0))
            }
            if (keys.isEmpty()) return@transactionInt 0
            keys.forEach { key ->
                db.execSQL(
                    "UPDATE task_usage SET state='released', updated_at=? WHERE task_key=?",
                    arrayOf(now, key)
                )
            }
            db.execSQL(
                "UPDATE license_state SET remaining_credits=" +
                    "remaining_credits+? WHERE id=1",
                arrayOf(keys.size)
            )
            logEvent(db, "REFUND_SLOT", "OK", JSONObject()
                .put("slot", slot)
                .put("count", keys.size))
            keys.size
        }

    fun timeSuccess(
        machineCode: String,
        trustedEpochMs: Long,
        elapsedRealtime: Long,
        addOnlineMs: Long
    ): LicenseState = transactionState(writableDatabase) { db ->
        withState(db, machineCode)
        db.execSQL(
            """
            UPDATE license_state
            SET last_trusted_time=?,
                last_trusted_elapsed=?,
                last_attempt_elapsed=?,
                last_online_at=?,
                online_ms_since_activation=online_ms_since_activation+?,
                last_check_ok=1,
                first_fail_elapsed=0
            WHERE id=1
            """.trimIndent(),
            arrayOf(trustedEpochMs, elapsedRealtime, elapsedRealtime,
                System.currentTimeMillis(),
                addOnlineMs.coerceAtLeast(0))
        )
        withState(db, machineCode)
    }

    fun timeFailure(machineCode: String, elapsedRealtime: Long): LicenseState =
        transactionState(writableDatabase) { db ->
            val state = withState(db, machineCode)
            val firstFail = if (state.lastCheckOk || state.firstFailElapsed <= 0L) {
                elapsedRealtime
            } else {
                state.firstFailElapsed
            }
            db.execSQL(
                "UPDATE license_state SET last_check_ok=0, first_fail_elapsed=?, " +
                    "last_attempt_elapsed=? WHERE id=1",
                arrayOf(firstFail, elapsedRealtime)
            )
            withState(db, machineCode)
        }

    fun statusJson(state: LicenseState): JSONObject =
        JSONObject().apply {
            put("ok", true)
            put("active", state.active)
            put("machineCode", state.machineCode)
            put("remainingCredits", state.remainingCredits)
            put("lastActivatedAt", state.lastActivatedAt)
            // 经过时间只用最近可信网络时间计算，不信任可能被回拨的设备墙钟。
            put("elapsedSinceActivationMs", if (
                state.lastActivatedAt > 0 && state.lastTrustedTime > state.lastActivatedAt
            ) state.lastTrustedTime - state.lastActivatedAt else 0)
            put("onlineMsSinceActivation", state.onlineMsSinceActivation)
            put("completedTasksSinceActivation", state.completedTasksSinceActivation)
            put("lastTrustedTime", state.lastTrustedTime)
            put("lastOnlineAt", state.lastOnlineAt)
            put("lastCheckOk", state.lastCheckOk)
            put("firstFailElapsed", state.firstFailElapsed)
        }

    fun usageJson(context: Context, machineCode: String): JSONObject {
        val state = state(context, machineCode)
        val perSlot = JSONObject()
        val tasks = JSONArray()
        readableDatabase.rawQuery(
            "SELECT slot, COUNT(*) FROM task_usage " +
                "WHERE state='completed' GROUP BY slot ORDER BY slot",
            null
        ).use { c ->
            while (c.moveToNext()) perSlot.put((c.getInt(0) + 1).toString(), c.getInt(1))
        }
        readableDatabase.rawQuery(
            "SELECT task_key, task_type, slot, state, reserved_at, completed_at, updated_at " +
                "FROM task_usage ORDER BY updated_at DESC LIMIT 500",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val slot = c.getInt(2)
                val st = c.getString(3)
                tasks.put(JSONObject().apply {
                    put("taskKey", c.getString(0))
                    put("taskType", c.getString(1))
                    put("slot", slot + 1)
                    put("state", st)
                    put("reservedAt", c.getLong(4))
                    put("completedAt", c.getLong(5))
                    put("updatedAt", c.getLong(6))
                })
            }
        }
        return JSONObject().apply {
            put("machineCode", machineCode)
            put("remainingCredits", state.remainingCredits)
            put("lastActivatedAt", state.lastActivatedAt)
            put("elapsedSinceActivationMs", if (
                state.lastActivatedAt > 0 && state.lastTrustedTime > state.lastActivatedAt
            ) state.lastTrustedTime - state.lastActivatedAt else 0)
            put("onlineMsSinceActivation", state.onlineMsSinceActivation)
            put("completedTasksSinceActivation", state.completedTasksSinceActivation)
            put("completedBySlot", perSlot)
            put("tasks", tasks)
        }
    }

    fun eventsText(limit: Int = 0): String {
        val sb = StringBuilder()
        val sql = "SELECT at, type, code, detail_json FROM license_events ORDER BY id DESC" +
            if (limit > 0) " LIMIT ?" else ""
        val args = if (limit > 0) arrayOf(limit.toString()) else null
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                sb.append(c.getLong(0)).append('\t')
                    .append(c.getString(1)).append('\t')
                    .append(c.getString(2)).append('\t')
                    .append(c.getString(3)).append('\n')
            }
        }
        return sb.toString().ifBlank { "(暂无授权事件)\n" }
    }

    fun logEvent(context: Context, machineCode: String, type: String, code: String,
                 detail: JSONObject = JSONObject()) {
        val db = writableDatabase
        withState(db, machineCode, logDeviceChange = false)
        logEvent(db, type, code, detail)
    }

    private fun transactionJson(
        db: SQLiteDatabase,
        block: (SQLiteDatabase) -> JSONObject
    ): JSONObject {
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun transactionReservation(
        db: SQLiteDatabase,
        block: (SQLiteDatabase) -> TaskReservation
    ): TaskReservation {
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun transactionInt(db: SQLiteDatabase, block: (SQLiteDatabase) -> Int): Int {
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun transactionState(
        db: SQLiteDatabase,
        block: (SQLiteDatabase) -> LicenseState
    ): LicenseState {
        db.beginTransaction()
        try {
            val result = block(db)
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun withState(db: SQLiteDatabase, machineCode: String,
                          logDeviceChange: Boolean = true): LicenseState {
        val current = readState(db)
        if (current == null) {
            db.insertOrThrow("license_state", null, ContentValues().apply {
                put("id", 1)
                put("machine_code", machineCode)
            })
        } else if (current.machineCode != machineCode) {
            db.update("license_state", ContentValues().apply {
                put("machine_code", machineCode)
                put("remaining_credits", 0)
                put("last_activated_at", 0)
                put("last_trusted_time", 0)
                put("last_trusted_elapsed", 0)
                put("last_attempt_elapsed", 0)
                put("last_online_at", 0)
                put("online_ms_since_activation", 0)
                put("completed_tasks_since_activation", 0)
                put("last_check_ok", 1)
                put("first_fail_elapsed", 0)
            }, "id=1", null)
            if (logDeviceChange) {
                logEvent(db, "DEVICE_CHANGED", LicenseManager.CDK, JSONObject()
                    .put("from", current.machineCode)
                    .put("to", machineCode))
            }
        }
        return readState(db) ?: error("授权状态初始化失败")
    }

    private fun readState(db: SQLiteDatabase): LicenseState? =
        db.rawQuery("SELECT * FROM license_state WHERE id=1", null).use { c ->
            if (!c.moveToFirst()) return null
            LicenseState(
                machineCode = c.getString(c.getColumnIndexOrThrow("machine_code")),
                remainingCredits = c.getInt(c.getColumnIndexOrThrow("remaining_credits")),
                lastActivatedAt = c.getLong(c.getColumnIndexOrThrow("last_activated_at")),
                lastTrustedTime = c.getLong(c.getColumnIndexOrThrow("last_trusted_time")),
                lastTrustedElapsed = c.getLong(c.getColumnIndexOrThrow("last_trusted_elapsed")),
                lastAttemptElapsed = c.getLong(c.getColumnIndexOrThrow("last_attempt_elapsed")),
                lastOnlineAt = c.getLong(c.getColumnIndexOrThrow("last_online_at")),
                onlineMsSinceActivation = c.getLong(
                    c.getColumnIndexOrThrow("online_ms_since_activation")
                ),
                completedTasksSinceActivation = c.getInt(
                    c.getColumnIndexOrThrow("completed_tasks_since_activation")
                ),
                lastCheckOk = c.getInt(c.getColumnIndexOrThrow("last_check_ok")) == 1,
                firstFailElapsed = c.getLong(c.getColumnIndexOrThrow("first_fail_elapsed"))
            )
        }

    private fun taskRow(db: SQLiteDatabase, taskKey: String): Pair<String, Long>? =
        db.rawQuery(
            "SELECT state, completed_at FROM task_usage WHERE task_key=?",
            arrayOf(taskKey)
        ).use { c ->
            if (c.moveToFirst()) Pair(c.getString(0), c.getLong(1)) else null
        }

    private fun logEvent(db: SQLiteDatabase, type: String, code: String, detail: JSONObject) {
        db.insert("license_events", null, ContentValues().apply {
            put("at", System.currentTimeMillis())
            put("type", type)
            put("code", code)
            put("detail_json", detail.toString())
        })
    }

    companion object {
        private const val DB_NAME = "license.db"
        private const val DB_VERSION = 1
        private const val BUSY_TIMEOUT_MS = 5000
        @Volatile private var singleton: LicenseRepository? = null

        fun get(context: Context): LicenseRepository =
            singleton ?: synchronized(this) {
                singleton ?: LicenseRepository(context.applicationContext).also { singleton = it }
            }
    }
}
