package com.yzj.client

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class LicenseSystemInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun fixedSignatureVectorsValidateAndRejectTampering() {
        val machine = "YZJ-TEST-MACHINE-0001"
        val payload = LicenseCrypto.parseAndVerify(VALID_CARD, machine)
        assertEquals("yzj-2026-01", payload.kid)
        assertEquals(10, payload.credits)
        assertEquals("YZJ-TEST-MACHINE-0001", payload.machineCode)
        assertFalse(LicenseCrypto.isActivationExpired(payload, payload.expiresAt))
        assertTrue(LicenseCrypto.isActivationExpired(payload, payload.expiresAt + 1L))

        val parts = VALID_CARD.split(".")
        val badSignature = parts[0] + "." + parts[1] + "." +
            (if (parts[2][0] == 'A') 'B' else 'A') + parts[2].substring(1)
        assertLicenseFailure("bad-signature") {
            LicenseCrypto.parseAndVerify(badSignature, machine)
        }
        assertLicenseFailure("machine-mismatch") {
            LicenseCrypto.parseAndVerify(VALID_CARD, "YZJ-OTHER-MACHINE-0002")
        }
        assertLicenseFailure("bad-kid") {
            LicenseCrypto.parseAndVerify(BAD_KID_CARD, machine)
        }
        assertLicenseFailure("bad-format") {
            LicenseCrypto.parseAndVerify("NOT-A-CARD", machine)
        }
        val expired = LicenseCrypto.parseAndVerify(EXPIRED_CARD, machine)
        assertTrue(LicenseCrypto.isActivationExpired(expired, 1_800_000_000_000L))
    }

    @Test
    fun repositoryAccumulatesRejectsDuplicateAndRefundsIdempotently() {
        val repo = LicenseRepository.get(context)
        val suffix = unique()
        val machine = "YZJ-R-$suffix"
        val now = 1_800_000_000_000L
        val first = payload("a$suffix", machine, credits = 3)
        val second = payload("b$suffix", machine, credits = 2)
        val slotA = 1000 + ((suffix.hashCode() and 0x3FFF))
        val slotB = slotA + 1

        var json = repo.redeem(machine, first, "hash-a", now)
        assertEquals(3, json.getInt("remainingCredits"))
        assertLicenseFailure("already-redeemed") {
            repo.redeem(machine, first, "hash-a", now)
        }
        json = repo.redeem(machine, second, "hash-b", now)
        assertEquals(5, json.getInt("remainingCredits"))

        val taskA = "quiz:$suffix-a"
        val taskB = "quiz:$suffix-b"
        val r1 = repo.reserve(context, machine, taskA, "quiz", slotA, now)
        assertTrue(r1.ok)
        assertEquals(4, r1.remainingCredits)
        val duplicateReserve = repo.reserve(context, machine, taskA, "quiz", slotA, now)
        assertTrue(duplicateReserve.alreadyReserved)
        assertEquals(4, duplicateReserve.remainingCredits)

        assertEquals(5, repo.release(context, machine, taskA, now).remainingCredits)
        assertEquals(5, repo.release(context, machine, taskA, now).remainingCredits)
        assertEquals(4, repo.reserve(context, machine, taskA, "quiz", slotA, now).remainingCredits)
        assertEquals(4, repo.complete(context, machine, taskA, now).remainingCredits)
        val completeAgain = repo.complete(context, machine, taskA, now)
        assertTrue(completeAgain.alreadyCompleted)
        assertEquals(4, completeAgain.remainingCredits)

        repo.reserve(context, machine, taskB, "quiz", slotA, now)
        repo.reserve(context, machine, "quiz:$suffix-slot1", "quiz", slotB, now)
        assertEquals(2, repo.state(context, machine).remainingCredits)
        assertEquals(1, repo.releaseReservationsForSlot(slotA, now))
        assertEquals(3, repo.state(context, machine).remainingCredits)
        assertEquals(1, repo.releaseReservationsForSlot(slotB, now))
        assertEquals(4, repo.state(context, machine).remainingCredits)

        val usage = repo.usageJson(context, machine)
        assertEquals(4, usage.getInt("remainingCredits"))
        assertEquals(1, usage.getInt("completedTasksSinceActivation"))
        assertTrue(usage.getJSONObject("completedBySlot").getInt((slotA + 1).toString()) >= 1)
    }

    @Test
    fun concurrentReservationsCannotSpendLastCreditTwice() {
        val repoA = LicenseRepository(context)
        val repoB = LicenseRepository(context)
        val suffix = unique()
        val machine = "YZJ-C-$suffix"
        val now = 1_800_000_000_000L
        repoA.redeem(machine, payload("c$suffix", machine, credits = 1), "hash-c", now)
        repoB.state(context, machine)

        val ready = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val futures = (0..1).map { index ->
            pool.submit<TaskReservation> {
                ready.await(2, TimeUnit.SECONDS)
                val repo = if (index == 0) repoA else repoB
                repo.reserve(
                    context, machine, "quiz:$suffix-concurrent-$index", "quiz",
                    index, now
                )
            }
        }
        ready.countDown()
        val results = futures.map { it.get(5, TimeUnit.SECONDS) }
        pool.shutdownNow()

        assertEquals(1, results.count { it.ok })
        assertEquals(1, results.count { it.reason == "no-credits" })
        assertEquals(0, repoA.state(context, machine).remainingCredits)
        assertEquals(0, repoB.state(context, machine).remainingCredits)
        repoA.close()
        repoB.close()
    }

    @Test
    fun ntpQuorumRequiresTwoConsistentSourcesAndUsesMedian() {
        val aligned = TrustedTimeClient.chooseQuorum(listOf(
            NtpSample(1_000_000L, 20, "a"),
            NtpSample(1_002_000L, 20, "b"),
            NtpSample(1_004_000L, 20, "c"),
        ))
        assertNotNull(aligned)
        assertTrue(aligned!!.ok)
        assertEquals(1_002_000L, aligned.epochMs)
        assertEquals(3, aligned.sourceCount)
        assertEquals(4_000L, aligned.spreadMs)

        val even = TrustedTimeClient.chooseQuorum(listOf(
            NtpSample(1_000_000L, 20, "a"),
            NtpSample(1_001_000L, 20, "b"),
            NtpSample(1_002_000L, 20, "c"),
            NtpSample(1_003_000L, 20, "d"),
        ))
        assertEquals(1_001_500L, even!!.epochMs)

        assertTrue(TrustedTimeClient.chooseQuorum(listOf(
            NtpSample(1_000_000L, 20, "only")
        )) == null)
        assertTrue(TrustedTimeClient.chooseQuorum(listOf(
            NtpSample(1_000_000L, 20, "a"),
            NtpSample(1_005_001L, 20, "b"),
        )) == null)

        val timedOut = TrustedTimeClient.fetchTrustedNow(
            primaryServers = listOf("ntp.invalid", "ntp2.invalid", "ntp3.invalid"),
            backupServers = emptyList(),
            httpsUrls = emptyList()
        )
        assertFalse(timedOut.ok)
        assertTrue(timedOut.message.contains("UDP NTP 有效 0 个"))
        assertTrue(timedOut.message.contains("HTTPS 有效 0 个"))
    }

    @Test
    fun trustedTimeFallsBackToHttpsWhenUdpNtpIsUnavailable() {
        val result = TrustedTimeClient.fetchTrustedNow(
            primaryServers = listOf("ntp.invalid", "ntp2.invalid", "ntp3.invalid"),
            backupServers = emptyList()
        )
        assertTrue(result.ok)
        assertEquals("https", result.transport)
        assertTrue(result.ntpResponses == 0)
        assertTrue(result.httpsResponses >= 2)
        assertTrue(result.sourceCount >= 2)
    }

    @Test
    fun timeSampleRejectsSkewAndRollbackAndGraceExpiresAfterSixtySeconds() {
        val active = LicenseState(
            machineCode = "YZJ-TIME",
            remainingCredits = 1,
            lastActivatedAt = 100_000L,
            lastTrustedTime = 1_000_000L,
            lastTrustedElapsed = 1_000L,
            lastAttemptElapsed = 1_000L,
            lastOnlineAt = 1_000L,
            onlineMsSinceActivation = 0L,
            completedTasksSinceActivation = 0,
            lastCheckOk = true,
            firstFailElapsed = 0L
        )
        val ok = LicenseManager.evaluateNetworkTimeSample(
            active, elapsedNow = 61_000L, wallNow = 1_060_000L, trustedNow = 1_060_000L
        )
        assertTrue(ok.ok)

        val rollback = LicenseManager.evaluateNetworkTimeSample(
            active, elapsedNow = 61_000L, wallNow = 1_000_000L, trustedNow = 1_000_000L
        )
        assertFalse(rollback.ok)
        assertEquals("clock-rollback", rollback.reason)
        assertTrue(rollback.rollbackDeltaMs > 5_000L)

        val ahead = LicenseManager.evaluateNetworkTimeSample(
            active, elapsedNow = 61_000L, wallNow = 1_060_000L + 300_001L,
            trustedNow = 1_060_000L
        )
        assertEquals("clock-skew", ahead.reason)
        val behind = LicenseManager.evaluateNetworkTimeSample(
            active, elapsedNow = 61_000L, wallNow = 1_060_000L - 300_001L,
            trustedNow = 1_060_000L
        )
        assertEquals("clock-skew", behind.reason)

        val failing = active.copy(lastCheckOk = false, firstFailElapsed = 5_000L)
        assertTrue(LicenseManager.hasTimeGrace(failing, 64_999L, allowGrace = true))
        assertFalse(LicenseManager.hasTimeGrace(failing, 65_001L, allowGrace = true))
        assertFalse(LicenseManager.hasTimeGrace(failing, 64_999L, allowGrace = false))
        assertFalse(LicenseManager.hasTimeGrace(
            failing.copy(lastActivatedAt = 0L), 64_999L, allowGrace = true
        ))
    }

    @Test
    fun diagnosticsBundleIncludesLicenseFiles() {
        val out = ByteArrayOutputStream()
        DiagnosticsExporter.export(context, out)
        val entries = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries.add(entry.name)
                entry = zip.nextEntry
            }
        }
        assertTrue(entries.contains("manifest.json"))
        assertTrue(entries.contains("device-info.json"))
        assertTrue(entries.contains("license/status.json"))
        assertTrue(entries.contains("license/usage.json"))
        assertTrue(entries.contains("license/events.log"))
        assertTrue(entries.any { it.startsWith("instances/instance-1/") })
    }

    private fun assertLicenseFailure(reason: String, block: () -> Unit) {
        try {
            block()
            fail("Expected LicenseException($reason)")
        } catch (e: LicenseException) {
            assertEquals(reason, e.reason)
        }
    }

    private fun payload(jti: String, machine: String, credits: Int) = LicensePayload(
        version = 1,
        kid = LicenseCrypto.KID,
        jti = jti,
        machineCode = machine,
        credits = credits,
        issuedAt = 1_700_000_000_000L,
        expiresAt = 2_000_000_000_000L
    )

    private fun unique(): String = UUID.randomUUID().toString().replace("-", "").take(16)

    companion object {
        private const val VALID_CARD =
            "YZJ1.eyJ2IjoxLCJraWQiOiJ5emotMjAyNi0wMSIsImp0aSI6ImZpeGVkdmFsaWQwMDAxIiwibSI6IllaSi1URVNULU1BQ0hJTkUtMDAwMSIsImNyZWRpdHMiOjEwLCJpYXQiOjE3NjcyMjU2MDAwMDAsImV4cCI6MTgzMDI5NzU5OTAwMH0.MEQCIBcW3Mbq1U_u23aNOt0kt1fuTmAo09FYkI_rKUDGNg1NAiBiaV8KO7vfsetBftyMAyBvibmmBOm1xo18ujmx4PljSA"
        private const val BAD_KID_CARD =
            "YZJ1.eyJ2IjoxLCJraWQiOiJvdGhlci1raWQiLCJqdGkiOiJmaXhlZGJhZGtpZDAwMDEiLCJtIjoiWVpKLVRFU1QtTUFDSElORS0wMDAxIiwiY3JlZGl0cyI6MTAsImlhdCI6MTc2NzIyNTYwMDAwMCwiZXhwIjoxODMwMjk3NTk5MDAwfQ.MEYCIQDTqa66m_GsQFngyzj1EUMV-tecTOECHb9M9Fb-jPAURwIhAIbz9dyEYcfmWPm8vcKZZ1VHnfrH-PgC9qAhr-hZ3sq-"
        private const val EXPIRED_CARD =
            "YZJ1.eyJ2IjoxLCJraWQiOiJ5emotMjAyNi0wMSIsImp0aSI6ImZpeGVkZXhwaXJlZDAwMSIsIm0iOiJZWkotVEVTVC1NQUNISU5FLTAwMDEiLCJjcmVkaXRzIjoxMCwiaWF0IjoxNzM1Njg5NjAwMDAwLCJleHAiOjE3NDg3MzU5OTkwMDB9.MEQCICXAgXEk5ElD_EzlHXtY9EMvBV69C3p46qpWdbnHQVYKAiAv1QPuKHHfDNN57lJv899CqhC0ytYZq_vDOBql9GVNtg"
    }
}
