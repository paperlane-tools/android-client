package com.yzj.client

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale

data class LicensePayload(
    val version: Int,
    val kid: String,
    val jti: String,
    val machineCode: String,
    val credits: Int,
    val issuedAt: Long,
    val expiresAt: Long
)

object LicenseCrypto {
    const val KID = "yzj-2026-01"
    private const val PUBLIC_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAENL6QB7YEnMzxBb/a2vlUiiqMH1UATkpZx7kBv5ul" +
            "RDh5ApYpV91ht7hPiCF+f0W86C1Di4J7oqmnZaf1AnAPbw=="
    private val JTI_RE = Regex("^[A-Za-z0-9_-]{12,96}$")
    private const val BASE32 = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    fun machineCode(context: Context): String {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty().ifBlank { "missing-android-id" }
        val cert = signingCertificate(context)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("yzj-license-v1".toByteArray(StandardCharsets.UTF_8))
        digest.update(0)
        digest.update(androidId.toByteArray(StandardCharsets.UTF_8))
        digest.update(0)
        digest.update(cert)
        val encoded = base32(digest.digest()).take(20)
        return "YZJ-" + encoded.chunked(4).joinToString("-")
    }

    fun normalizeMachineCode(value: String): String =
        value.trim().uppercase(Locale.ROOT)
            .replace(Regex("[^A-Z0-9]"), "")
            .removePrefix("YZJ")

    fun matchesMachine(payloadCode: String, actualMachineCode: String): Boolean =
        normalizeMachineCode(payloadCode) == normalizeMachineCode(actualMachineCode)

    /** exp 只限制最晚激活时间；兑换成功后剩余次数不随日期过期。 */
    fun isActivationExpired(payload: LicensePayload, trustedNow: Long): Boolean =
        trustedNow > payload.expiresAt

    fun parseAndVerify(code: String, actualMachineCode: String): LicensePayload {
        val raw = code.trim()
        val parts = raw.split('.')
        if (parts.size != 3 || parts[0] != "YZJ1") {
            throw LicenseException("bad-format", "卡密格式不正确")
        }
        val payloadBytes = try {
            Base64.getUrlDecoder().decode(parts[1])
        } catch (_: Exception) {
            throw LicenseException("bad-format", "卡密载荷编码无效")
        }
        val signatureBytes = try {
            Base64.getUrlDecoder().decode(parts[2])
        } catch (_: Exception) {
            throw LicenseException("bad-signature", "卡密签名编码无效")
        }
        val payloadJson = runCatching {
            JSONObject(String(payloadBytes, StandardCharsets.UTF_8))
        }.getOrNull() ?: throw LicenseException("bad-format", "卡密载荷不是有效 JSON")
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_SPKI_B64))
        )
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(key)
        verifier.update(payloadBytes)
        val valid = runCatching { verifier.verify(signatureBytes) }.getOrDefault(false)
        if (!valid) throw LicenseException("bad-signature", "卡密签名校验失败")

        val version = payloadJson.optInt("v", 0)
        val kid = payloadJson.optString("kid")
        val jti = payloadJson.optString("jti")
        val machine = payloadJson.optString("m")
        val credits = payloadJson.optInt("credits", 0)
        val issuedAt = payloadJson.optLong("iat", 0L)
        val expiresAt = payloadJson.optLong("exp", 0L)
        if (version != 1) throw LicenseException("bad-version", "卡密版本不支持")
        if (kid != KID) throw LicenseException("bad-kid", "卡密密钥编号不匹配")
        if (!JTI_RE.matches(jti)) throw LicenseException("bad-id", "卡密编号无效")
        if (!matchesMachine(machine, actualMachineCode)) {
            throw LicenseException("machine-mismatch", "卡密与本机机器码不匹配")
        }
        if (credits !in 1..1_000_000) {
            throw LicenseException("bad-credits", "卡密次数无效")
        }
        if (issuedAt <= 0L || expiresAt <= issuedAt) {
            throw LicenseException("bad-time", "卡密时间字段无效")
        }
        return LicensePayload(version, kid, jti, machine, credits, issuedAt, expiresAt)
    }

    private fun signingCertificate(context: Context): ByteArray {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo
            when {
                signing == null -> emptyArray()
                signing.hasMultipleSigners() -> signing.apkContentsSigners
                else -> signing.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures ?: emptyArray()
        }
        return signatures.firstOrNull()?.toByteArray()
            ?: throw IllegalStateException("无法读取 App 签名证书")
    }

    private fun base32(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(BASE32[(buffer shr bits) and 31])
            }
        }
        if (bits > 0) out.append(BASE32[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }
}

class LicenseException(val reason: String, override val message: String) : Exception(message)
