package com.yzj.client

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

data class NtpSample(
    val epochMs: Long,
    val rttMs: Long,
    val server: String
)

data class TrustedTimeResult(
    val ok: Boolean,
    val epochMs: Long,
    val sourceCount: Int,
    val spreadMs: Long,
    val servers: List<String>,
    val message: String,
    val transport: String = "",
    val ntpResponses: Int = 0,
    val httpsResponses: Int = 0
)

/**
 * Trusted clock client.
 *
 * UDP NTP is preferred, but mobile WiFi, routers, hotspots and carriers often
 * block or silently drop UDP/123 even while HTTPS works normally. We therefore
 * run an HTTPS time-source quorum in parallel and accept the first transport
 * that returns at least two matching sources. HTTPS responses are protected by
 * Android's normal TLS certificate and hostname verification.
 */
object TrustedTimeClient {
    val PRIMARY = listOf(
        "ntp.aliyun.com",
        "ntp1.aliyun.com",
        "ntp.tencent.com"
    )
    val BACKUP = listOf(
        "ntp.ntsc.ac.cn",
        "cn.pool.ntp.org",
        "time.cloudflare.com"
    )
    val HTTPS_TIME_SOURCES = listOf(
        "https://www.csgmooc.com/",
        "https://www.aliyun.com/",
        "https://www.tencent.com/",
        "https://www.baidu.com/",
        "https://www.qq.com/",
        "https://www.cloudflare.com/"
    )

    private const val NTP_PORT = 123
    private const val PACKET_SIZE = 48
    private const val NTP_UNIX_OFFSET_SECONDS = 2_208_988_800L
    private const val QUERY_TIMEOUT_MS = 2500
    private const val BATCH_TIMEOUT_MS = 4200L
    private const val OVERALL_TIMEOUT_MS = 6000L
    private const val MAX_SPREAD_MS = 5000L

    fun fetchTrustedNow(
        primaryServers: List<String> = PRIMARY,
        backupServers: List<String> = BACKUP,
        httpsUrls: List<String> = HTTPS_TIME_SOURCES
    ): TrustedTimeResult {
        val pool = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "yzj-time").apply { isDaemon = true }
        }
        val completion = ExecutorCompletionService<TrustedTimeResult>(pool)
        completion.submit(Callable { fetchNtpResult(primaryServers, backupServers) })
        completion.submit(Callable { fetchHttpsResult(httpsUrls) })

        var ntpFailure: TrustedTimeResult? = null
        var httpsFailure: TrustedTimeResult? = null
        return try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OVERALL_TIMEOUT_MS)
            while (ntpFailure == null || httpsFailure == null) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val future = completion.poll(remaining, TimeUnit.NANOSECONDS) ?: break
                val result = runCatching { future.get() }.getOrNull() ?: continue
                if (result.ok) return result
                if (result.transport == "ntp") ntpFailure = result else httpsFailure = result
            }
            val ntpCount = ntpFailure?.ntpResponses ?: 0
            val httpsCount = httpsFailure?.httpsResponses ?: 0
            TrustedTimeResult(
                ok = false,
                epochMs = 0L,
                sourceCount = ntpCount + httpsCount,
                spreadMs = Long.MAX_VALUE,
                servers = emptyList(),
                message = "校时失败（UDP NTP 有效 $ntpCount 个，HTTPS 有效 $httpsCount 个）",
                transport = "",
                ntpResponses = ntpCount,
                httpsResponses = httpsCount
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun fetchNtpResult(
        primaryServers: List<String>,
        backupServers: List<String>
    ): TrustedTimeResult {
        val primary = queryBatch(primaryServers, "yzj-ntp") { queryNtp(it) }
        chooseQuorum(primary, transport = "ntp", ntpResponses = primary.size)?.let { return it }
        val backup = queryBatch(backupServers, "yzj-ntp-backup") { queryNtp(it) }
        chooseQuorum(backup, transport = "ntp", ntpResponses = backup.size)?.let { return it }
        val combined = primary + backup
        chooseQuorum(combined, transport = "ntp", ntpResponses = combined.size)?.let { return it }
        return TrustedTimeResult(
            ok = false,
            epochMs = 0L,
            sourceCount = combined.size,
            spreadMs = Long.MAX_VALUE,
            servers = emptyList(),
            message = "UDP NTP 有效响应 ${combined.size} 个",
            transport = "ntp",
            ntpResponses = combined.size
        )
    }

    private fun fetchHttpsResult(urls: List<String>): TrustedTimeResult {
        val samples = queryBatch(urls, "yzj-https-time") { queryHttpsDate(it) }
        chooseQuorum(
            samples,
            transport = "https",
            httpsResponses = samples.size
        )?.let { return it }
        return TrustedTimeResult(
            ok = false,
            epochMs = 0L,
            sourceCount = samples.size,
            spreadMs = Long.MAX_VALUE,
            servers = emptyList(),
            message = "HTTPS 有效响应 ${samples.size} 个",
            transport = "https",
            httpsResponses = samples.size
        )
    }

    internal fun chooseQuorum(
        samples: List<NtpSample>,
        transport: String = "",
        ntpResponses: Int = 0,
        httpsResponses: Int = 0
    ): TrustedTimeResult? {
        if (samples.size < 2) return null
        val sorted = samples.sortedBy { it.epochMs }
        val spread = sorted.last().epochMs - sorted.first().epochMs
        if (spread > MAX_SPREAD_MS) return null
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2].epochMs
        } else {
            (sorted[sorted.size / 2 - 1].epochMs + sorted[sorted.size / 2].epochMs) / 2L
        }
        return TrustedTimeResult(
            ok = true,
            epochMs = median,
            sourceCount = sorted.size,
            spreadMs = spread,
            servers = sorted.map { it.server },
            message = "ok",
            transport = transport,
            ntpResponses = ntpResponses,
            httpsResponses = httpsResponses
        )
    }

    private fun queryBatch(
        servers: List<String>,
        threadPrefix: String,
        query: (String) -> NtpSample?
    ): List<NtpSample> {
        if (servers.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(servers.size) { runnable ->
            Thread(runnable, threadPrefix).apply { isDaemon = true }
        }
        return try {
            val futures = pool.invokeAll(
                servers.map { server -> Callable { query(server) } },
                BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS
            )
            futures.mapNotNull { future ->
                runCatching { if (future.isDone && !future.isCancelled) future.get() else null }
                    .getOrNull()
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun queryNtp(server: String): NtpSample? = runCatching {
        val request = ByteArray(PACKET_SIZE)
        request[0] = 0x1B // LI=0, VN=3, Mode=3 (client)
        val sentEpoch = System.currentTimeMillis()
        val sentMono = System.nanoTime()
        writeTimestamp(request, 40, sentEpoch)
        DatagramSocket().use { socket ->
            socket.soTimeout = QUERY_TIMEOUT_MS
            val address = InetAddress.getByName(server)
            socket.send(DatagramPacket(request, request.size, address, NTP_PORT))
            val response = ByteArray(PACKET_SIZE)
            val packet = DatagramPacket(response, response.size)
            socket.receive(packet)
            val receivedMono = System.nanoTime()
            if (packet.length < PACKET_SIZE) return@use null
            val mode = response[0].toInt() and 0x07
            val leap = (response[0].toInt() shr 6) and 0x03
            val stratum = response[1].toInt() and 0xFF
            if (mode != 4 || leap == 3 || stratum !in 1..15) return@use null
            val transmit = readTimestamp(response, 40)
            if (transmit <= 0L) return@use null
            val rttMs = ((receivedMono - sentMono) / 1_000_000L).coerceAtLeast(0L)
            val trustedNow = transmit + rttMs / 2
            if (!plausibleTime(trustedNow)) return@use null
            NtpSample(trustedNow, rttMs, server)
        }
    }.getOrNull()

    private fun queryHttpsDate(rawUrl: String): NtpSample? = runCatching {
        val started = System.nanoTime()
        val connection = (URL(rawUrl).openConnection() as HttpsURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = QUERY_TIMEOUT_MS
            readTimeout = QUERY_TIMEOUT_MS
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", "YZJ-TimeCheck/2.0")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            connection.responseCode
            val epochMs = connection.getHeaderFieldDate("Date", 0L)
            if (epochMs <= 0L || !plausibleTime(epochMs)) return@runCatching null
            val rttMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            NtpSample(epochMs, rttMs, rawUrl)
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    private fun plausibleTime(epochMs: Long): Boolean {
        val nowCheck = System.currentTimeMillis()
        return epochMs >= 1_577_836_800_000L &&
            epochMs <= nowCheck + 10L * 365 * 86400_000L
    }

    private fun readTimestamp(buf: ByteArray, offset: Int): Long {
        val seconds = readUInt32(buf, offset)
        val fraction = readUInt32(buf, offset + 4)
        if (seconds == 0L && fraction == 0L) return 0L
        val unixSeconds = seconds - NTP_UNIX_OFFSET_SECONDS
        val millis = (fraction * 1000L) ushr 32
        return unixSeconds * 1000L + millis
    }

    private fun writeTimestamp(buf: ByteArray, offset: Int, epochMs: Long) {
        val seconds = epochMs / 1000L + NTP_UNIX_OFFSET_SECONDS
        val millis = epochMs % 1000L
        val fraction = (millis shl 32) / 1000L
        writeUInt32(buf, offset, seconds)
        writeUInt32(buf, offset + 4, fraction)
    }

    private fun readUInt32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)

    private fun writeUInt32(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value shr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value shr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value shr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }
}
