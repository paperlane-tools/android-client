package com.yzj.client

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

object LicenseManager {
    const val CDK = "cdk-502"
    private const val FRESH_MS = 55_000L
    private const val FAILED_RETRY_MS = 10_000L
    private const val GRACE_MS = 60_000L
    private const val MAX_LOCAL_CLOCK_SKEW_MS = 5L * 60_000L
    private const val MAX_ROLLBACK_MS = 5_000L
    private val heartbeatStarted = AtomicBoolean(false)
    @Volatile private var lastTimeTransport = ""

    private data class TimeGate(
        val ok: Boolean,
        val trustedNow: Long,
        val grace: Boolean = false,
        val reason: String = "",
        val message: String = ""
    )

    internal data class TimeSampleDecision(
        val ok: Boolean,
        val reason: String,
        val wallDeltaMs: Long,
        val rollbackDeltaMs: Long
    )

    fun machineCode(context: Context): String = LicenseCrypto.machineCode(context)

    fun status(context: Context, slot: Int = -1, refresh: Boolean = false): JSONObject {
        val machine = machineCode(context)
        val repo = LicenseRepository.get(context)
        if (refresh) heartbeat(context, slot)
        val state = repo.state(context, machine)
        val json = repo.statusJson(state)
        val licensed = state.active && state.remainingCredits > 0 && state.lastCheckOk
        json.put("slot", slot + 1)
        json.put("licensed", licensed)
        json.put("code", if (licensed) "" else CDK)
        json.put("message", when {
            !state.active -> "未激活"
            !state.lastCheckOk -> "联网校时失败"
            state.remainingCredits <= 0 -> "次数不足"
            !licensed -> "授权不可用"
            else -> ""
        })
        return json
    }

    fun activate(context: Context, rawCode: String?): JSONObject {
        val code = rawCode?.trim().orEmpty()
        if (code.isEmpty()) return failure(context, "empty-code", "请输入卡密")
        val machine = machineCode(context)
        val gate = checkOnline(
            context, purpose = "activation", force = true, allowGrace = false
        )
        if (!gate.ok) return gateFailure(context, gate)
        val payload = try {
            LicenseCrypto.parseAndVerify(code, machine)
        } catch (e: LicenseException) {
            return failure(context, e.reason, e.message)
        } catch (e: Exception) {
            return failure(context, "verify-error", "卡密校验失败：${e.message}")
        }
        if (LicenseCrypto.isActivationExpired(payload, gate.trustedNow)) {
            return failure(context, "code-expired", "卡密已超过最晚激活时间")
        }
        if (payload.issuedAt > gate.trustedNow + MAX_LOCAL_CLOCK_SKEW_MS) {
            return failure(context, "issued-in-future", "卡密签发时间晚于当前时间")
        }
        val codeHash = sha256Hex(code)
        return try {
            val json = LicenseRepository.get(context).redeem(
                machine, payload, codeHash, gate.trustedNow
            )
            AppLog.event(
                context, "INFO", "License",
                "卡密兑换成功 jti=${payload.jti} credits=${payload.credits} " +
                    "remaining=${json.optInt("remainingCredits")}"
            )
            json.put("ok", true)
            json.put("licensed", true)
            json.put("code", "")
            json.put("message", "激活成功，增加 ${payload.credits} 次")
        } catch (e: LicenseException) {
            failure(context, e.reason, e.message)
        } catch (e: Exception) {
            failure(context, "redeem-error", "激活失败：${e.message}")
        }
    }

    fun reserveTask(
        context: Context,
        slot: Int,
        taskKey: String?,
        taskType: String?
    ): JSONObject {
        val key = taskKey?.trim().orEmpty()
        val type = taskType?.trim().orEmpty().ifEmpty { "unknown" }
        if (key.isEmpty() || key.length > 180) {
            return failure(context, "bad-task", "任务标识无效")
        }
        val machine = machineCode(context)
        val state = LicenseRepository.get(context).state(context, machine)
        if (!state.active) return failure(context, "not-activated", "尚未激活卡密")
        val gate = checkOnline(
            context, purpose = "task", force = false, allowGrace = true
        )
        if (!gate.ok) return gateFailure(context, gate)
        val reservation = LicenseRepository.get(context).reserve(
            context, machine, key, type, slot, gate.trustedNow
        )
        if (!reservation.ok) {
            return failure(context, reservation.reason, reservation.message)
        }
        return status(context, slot).apply {
            put("ok", true)
            put("code", "")
            put("state", reservation.state)
            put("alreadyCompleted", reservation.alreadyCompleted)
            put("alreadyReserved", reservation.alreadyReserved)
            put("remainingCredits", reservation.remainingCredits)
            put("grace", gate.grace)
        }
    }

    fun completeTask(
        context: Context,
        slot: Int,
        taskKey: String?
    ): JSONObject {
        val key = taskKey?.trim().orEmpty()
        if (key.isEmpty()) return failure(context, "bad-task", "任务标识无效")
        val machine = machineCode(context)
        val result = LicenseRepository.get(context).complete(
            context, machine, key, System.currentTimeMillis()
        )
        if (!result.ok) return failure(context, result.reason, result.message)
        return status(context, slot).apply {
            put("ok", true)
            put("code", "")
            put("state", result.state)
            put("alreadyCompleted", result.alreadyCompleted)
            put("remainingCredits", result.remainingCredits)
            if (result.message.isNotEmpty()) put("message", result.message)
        }
    }

    fun releaseTask(
        context: Context,
        slot: Int,
        taskKey: String?
    ): JSONObject {
        val key = taskKey?.trim().orEmpty()
        if (key.isEmpty()) return failure(context, "bad-task", "任务标识无效")
        val machine = machineCode(context)
        val result = LicenseRepository.get(context).release(
            context, machine, key, System.currentTimeMillis()
        )
        return status(context, slot).apply {
            put("ok", true)
            put("code", "")
            put("state", result.state)
            put("remainingCredits", result.remainingCredits)
        }
    }

    fun releaseSlotReservations(context: Context, slot: Int): Int {
        val count = LicenseRepository.get(context).releaseReservationsForSlot(
            slot, System.currentTimeMillis()
        )
        if (count > 0) {
            AppLog.event(
                context, "INFO", "License",
                "重置实例 ${slot + 1} 释放 ${count} 个未完成任务预留"
            )
        }
        return count
    }

    fun heartbeat(context: Context, slot: Int = -1): JSONObject {
        val machine = machineCode(context)
        val state = LicenseRepository.get(context).state(context, machine)
        if (!state.active) return failure(context, "not-activated", "尚未激活卡密")
        val gate = checkOnline(
            context, purpose = "heartbeat", force = false, allowGrace = true
        )
        if (!gate.ok) return gateFailure(context, gate)
        // 心跳只校验在线时间，不代表还能新开任务。最后一个预留正在执行时余额
        // 可能已经是 0，这一轮必须允许它正常完成；下一次 reserve 才会报 cdk-502。
        return status(context, slot).apply {
            put("ok", true)
            put("code", "")
            put("timeOk", true)
            put("grace", gate.grace)
        }
    }

    fun startHeartbeat(context: Context) {
        if (!heartbeatStarted.compareAndSet(false, true)) return
        val app = context.applicationContext
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "yzj-license-heartbeat").apply { isDaemon = true }
        }
        executor.scheduleWithFixedDelay({
            runCatching {
                val state = LicenseRepository.get(app).state(app, machineCode(app))
                if (state.active) heartbeat(app)
            }.onFailure {
                AppLog.event(app, "ERROR", "License", "$CDK heartbeat: ${it.message}")
            }
        }, 60L, 60L, TimeUnit.SECONDS)
    }

    fun diagnosticStatus(context: Context): JSONObject =
        status(context, slot = -1).put("generatedAt", System.currentTimeMillis())

    fun diagnosticUsage(context: Context): JSONObject =
        LicenseRepository.get(context).usageJson(context, machineCode(context))

    fun diagnosticEvents(context: Context): String =
        LicenseRepository.get(context).eventsText()

    fun recordExternalError(context: Context, reason: String, detail: String = "") {
        val machine = machineCode(context)
        LicenseRepository.get(context).logEvent(
            context, machine, "CDK502", CDK,
            JSONObject().put("reason", reason).put("detail", detail)
        )
        AppLog.event(
            context, "ERROR", "License",
            "$CDK $reason${if (detail.isBlank()) "" else " $detail"}"
        )
    }

    private fun checkOnline(
        context: Context,
        purpose: String,
        force: Boolean,
        allowGrace: Boolean
    ): TimeGate {
        val machine = machineCode(context)
        val repo = LicenseRepository.get(context)
        val state = repo.state(context, machine)
        val elapsedNow = SystemClock.elapsedRealtime()
        val wallNow = System.currentTimeMillis()
        if (!force && state.lastCheckOk && state.lastTrustedElapsed > 0L) {
            val age = elapsedNow - state.lastTrustedElapsed
            if (age in 0..FRESH_MS) {
                val projected = state.lastTrustedTime + age
                if (abs(wallNow - projected) > MAX_LOCAL_CLOCK_SKEW_MS) {
                    repo.timeFailure(machine, elapsedNow)
                    recordExternalError(context, "clock-skew", "+${wallNow - projected}ms")
                    return TimeGate(false, 0L, reason = "clock-skew", message = "设备时间与网络时间偏差过大")
                }
                val updated = repo.timeSuccess(
                    machine, projected, elapsedNow, if (state.active) age else 0L
                )
                return TimeGate(true, updated.lastTrustedTime)
            }
        }
        if (!force && !state.lastCheckOk && state.lastAttemptElapsed > 0L) {
            val attemptAge = elapsedNow - state.lastAttemptElapsed
            if (attemptAge in 0..FAILED_RETRY_MS) {
                val grace = hasTimeGrace(state, elapsedNow, allowGrace)
                if (grace) {
                    val projected = if (state.lastTrustedTime > 0L) {
                        state.lastTrustedTime +
                            (elapsedNow - state.lastTrustedElapsed).coerceAtLeast(0L)
                    } else 0L
                    return TimeGate(true, projected, grace = true)
                }
                return TimeGate(
                    false, 0L, reason = "ntp-unavailable",
                    message = "无法完成 NTP 在线时间校验"
                )
            }
        }

        val ntp = TrustedTimeClient.fetchTrustedNow()
        if (ntp.ok) {
            if (ntp.transport.isNotEmpty() && ntp.transport != lastTimeTransport) {
                val message = if (ntp.transport == "https") {
                    "UDP NTP 不可用，已切换 HTTPS 时间源（${ntp.sourceCount} 个一致）"
                } else {
                    "已使用 UDP NTP 校时（${ntp.sourceCount} 个一致）"
                }
                AppLog.event(
                    context,
                    if (ntp.transport == "https") "WARN" else "INFO",
                    "License",
                    message
                )
                lastTimeTransport = ntp.transport
            }
            val decision = evaluateNetworkTimeSample(state, elapsedNow, wallNow, ntp.epochMs)
            if (!decision.ok && decision.reason == "clock-skew") {
                repo.timeFailure(machine, elapsedNow)
                recordExternalError(context, "clock-skew", "delta=${decision.wallDeltaMs}ms")
                return TimeGate(false, 0L, reason = "clock-skew", message = "设备时间与 NTP 时间偏差超过 5 分钟")
            }
            if (!decision.ok && decision.reason == "clock-rollback") {
                repo.timeFailure(machine, elapsedNow)
                recordExternalError(
                    context, "clock-rollback",
                    "rollback=${decision.rollbackDeltaMs}ms"
                )
                return TimeGate(false, 0L, reason = "clock-rollback", message = "检测到网络时间回退")
            }
            val onlineDelta = if (state.active && state.lastTrustedElapsed > 0L && state.lastCheckOk) {
                (elapsedNow - state.lastTrustedElapsed).let {
                    if (it in 0..120_000L) it else 0L
                }
            } else 0L
            val updated = repo.timeSuccess(machine, ntp.epochMs, elapsedNow, onlineDelta)
            return TimeGate(true, updated.lastTrustedTime)
        }

        val failed = repo.timeFailure(machine, elapsedNow)
        val grace = hasTimeGrace(failed, elapsedNow, allowGrace)
        if (grace) {
            val projected = if (failed.lastTrustedTime > 0L) {
                failed.lastTrustedTime + (elapsedNow - failed.lastTrustedElapsed).coerceAtLeast(0L)
            } else 0L
            AppLog.event(
                context, "WARN", "License",
                "$CDK NTP 校时暂不可用，进入 60 秒容差 purpose=$purpose"
            )
            return TimeGate(true, projected, grace = true)
        }
        recordExternalError(context, "ntp-unavailable", "purpose=$purpose ${ntp.message}")
        return TimeGate(false, 0L, reason = "ntp-unavailable", message = "无法完成 NTP 在线时间校验")
    }

    private fun gateFailure(context: Context, gate: TimeGate): JSONObject {
        if (gate.reason !== "ntp-unavailable" && gate.reason.isNotEmpty()) {
            // checkOnline already wrote the detailed event for clock errors.
        }
        return failure(context, gate.reason.ifEmpty { "time-invalid" }, gate.message)
    }

    private fun failure(context: Context, reason: String, message: String): JSONObject {
        if (reason != "ntp-unavailable" && reason != "clock-skew" && reason != "clock-rollback") {
            recordExternalError(context, reason, message)
        }
        return status(context).apply {
            put("ok", false)
            put("code", CDK)
            put("reason", reason)
            put("message", message)
        }
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    internal fun evaluateNetworkTimeSample(
        state: LicenseState,
        elapsedNow: Long,
        wallNow: Long,
        trustedNow: Long
    ): TimeSampleDecision {
        val wallDelta = wallNow - trustedNow
        if (abs(wallDelta) > MAX_LOCAL_CLOCK_SKEW_MS) {
            return TimeSampleDecision(false, "clock-skew", wallDelta, 0L)
        }
        if (state.lastTrustedTime > 0L && state.lastTrustedElapsed > 0L) {
            val projectedPrevious =
                state.lastTrustedTime +
                    (elapsedNow - state.lastTrustedElapsed).coerceAtLeast(0L)
            val rollback = projectedPrevious - trustedNow
            if (rollback > MAX_ROLLBACK_MS) {
                return TimeSampleDecision(false, "clock-rollback", wallDelta, rollback)
            }
        }
        return TimeSampleDecision(true, "", wallDelta, 0L)
    }

    internal fun hasTimeGrace(
        state: LicenseState,
        elapsedNow: Long,
        allowGrace: Boolean
    ): Boolean = allowGrace && state.active &&
        state.firstFailElapsed > 0L &&
        elapsedNow - state.firstFailElapsed <= GRACE_MS
}
