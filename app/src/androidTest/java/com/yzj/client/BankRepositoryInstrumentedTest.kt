package com.yzj.client

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BankRepositoryInstrumentedTest {
    @Test
    fun migrateBulkConcurrentAndJsonRoundTrip() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bankDir = File(context.filesDir, "banks")
        assertTrue(bankDir.isDirectory || bankDir.mkdirs())

        val bankFile = File(bankDir, "shared_answerBank.json")
        val notesFile = File(bankDir, "shared_bankNotes.json")
        bankFile.writeText(
            JSONObject()
                .put("qMIG1", JSONObject().put("a", "A").put("at", 100L))
                .put("qMIG2", JSONObject().put("a", "B").put("q", "迁移题").put("t", 0).put("at", 200L))
                .toString()
        )
        notesFile.writeText(
            JSONObject()
                .put("qMIG2", JSONObject().put("q", "迁移题").put("t", 0).put("at", 200L))
                .toString()
        )
        val originalBank = bankFile.readText()
        val originalNotes = notesFile.readText()

        assertEquals(2, BankStore.count(context, 0))
        assertEquals(originalBank, bankFile.readText())
        assertEquals(originalNotes, notesFile.readText())
        val backupRoot = File(bankDir, "migrations")
        assertTrue(backupRoot.listFiles().orEmpty().isNotEmpty())

        val repo = SqliteBankRepository.get(context)
        val first = (0 until 6000).map { i ->
            entry("q$i", "A", 1_700_000_000_000L + i)
        }
        repo.replaceAll(first, emptyList())
        assertEquals(6000, repo.count())

        val all = (0 until 20000).map { i ->
            entry("q$i", if (i < 6000) "A" else "B", 1_700_000_000_000L + i)
        }
        repo.replaceAll(all, emptyList())
        assertEquals(20000, repo.count())

        val pool = Executors.newFixedThreadPool(6)
        val start = CountDownLatch(1)
        val done = CountDownLatch(6)
        repeat(6) { worker ->
            pool.execute {
                start.await()
                repeat(20) { round ->
                    val answer = ('A' + ((worker + round) % 6)).toString()
                    val at = 1_700_100_000_000L + worker * 100L + round
                    repo.put(entry("qCONCURRENT", answer, at))
                }
                done.countDown()
            }
        }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        pool.shutdownNow()
        val concurrent = repo.lookup(listOf("qCONCURRENT"), null, null)
        assertEquals("qCONCURRENT", concurrent?.entry?.key)
        assertTrue(repo.count() >= 20001)

        val export = BankStore.exportText(context, 0)
        val root = JSONObject(export)
        assertEquals("yzj-bank-export/v1", root.optString("schema"))
        assertTrue((root.optJSONObject("answerBank")?.length() ?: 0) >= 20001)

        repo.clear()
        val imported = BankStore.importData(context, 0, export)
        assertTrue(imported.entries.size >= 20001)
        assertEquals(imported.entries.size, repo.count())

        val flat = JSONObject()
            .put("qFROM_PC", JSONObject().put("a", "C").put("q", "电脑题").put("t", 0).put("at", 300L))
        val flatImport = BankStore.importData(context, 0, flat.toString())
        assertEquals(1, flatImport.entries.size)
        assertEquals("C", BankStore.lookup(context, 0, listOf("qFROM_PC"), null, null)?.entry?.answer)
    }

    private fun entry(key: String, answer: String, at: Long): BankEntry =
        BankEntry(
            key = key,
            answer = answer,
            source = "instrumented",
            createdAt = at,
            updatedAt = at
        )
}
