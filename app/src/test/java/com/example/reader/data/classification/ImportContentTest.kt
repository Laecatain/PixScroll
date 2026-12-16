package com.example.reader.data.classification

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class ImportContentTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `metadata only apply cannot bypass phone digest verification`() = runBlocking {
        val file = temp.root.resolve("state.json")
        val repository = ClassificationRepository(ClassificationStorage(file))
        val inventory = listOf(InventoryRow("test:new", VideoStamp("clip1.mp4", "/Movies/clip1.mp4", 200, 100), true))
        val preview = checkNotNull(ImportContentTest::class.java.getResourceAsStream("/classification/interop-digest-v1.json"))
            .use { repository.previewRows(it, inventory) }
        assertEquals(1, preview.matchedCount)
        assertFalse(repository.applyRows(preview, inventory))
        assertThrows(ImportContentException::class.java) {
            runBlocking { repository.applyImport(preview, emptyList()) }
        }
        assertFalse(file.exists())
    }

    private val sha = "ab".repeat(32)
    private val stamp = VideoStamp("test.mp4", "/synthetic/test.mp4", 4, 123)
    private val row = InventoryRow("test:current", stamp, true)
    private val fields = "\"phoneSha256\":\"${sha.uppercase()}\",\"desktopSha256\":\"$sha\""

    private fun plan(extra: String = "", repeat: Int = 1): ImportPlan {
        val result = """{"mediaKey":"test:old","name":"test.mp4","path":"/synthetic/test.mp4","size":4,"dateModified":123,"labels":[]$extra}"""
        val report = """{"schemaVersion":1,"results":[${List(repeat) { result }.joinToString(",") }]}"""
        return planImport(readReport(report.byteInputStream()), InventoryIndex(listOf(row)))
    }

    @Test fun `shared desktop fixture schedules verification against current phone identity`() {
        val report = checkNotNull(ImportContentTest::class.java.getResourceAsStream("/classification/interop-digest-v1.json"))
            .use(::readReport)
        val fresh = InventoryRow("test:new", VideoStamp("clip1.mp4", "/Movies/clip1.mp4", 200, 100), true)
        val plan = planImport(report, InventoryIndex(listOf(fresh)))
        assertEquals(mapOf(fresh.identity()!! to sha), plan.contentChecks)
    }

    @Test fun `only matched phone digests require content checks`() {
        assertTrue(plan().contentChecks.isEmpty())
        assertTrue(plan(",\"desktopSha256\":\"$sha\"").contentChecks.isEmpty())
        assertEquals(mapOf(row.identity()!! to sha), plan(",$fields").contentChecks)
        assertTrue(plan(",$fields", repeat = 2).contentChecks.isEmpty())
        assertTrue(plan(",$fields,\"visualAnalysis\":{\"status\":\"NO_FRAMES\"}").contentChecks.isEmpty())
    }

    @Test fun `contradictory or malformed evidence fails before matching`() {
        for (extra in listOf("\"phoneSha256\":\"$sha\"", "\"desktopSha256\":\"${"z".repeat(64)}\"",
                "\"desktopSha256\":\"ab\"", fields.replace(sha, "0".repeat(64)))) {
            assertThrows(ClassificationFormatException::class.java) { plan(",$extra") }
        }
    }

    @Test fun `same metadata but different bytes refuse import`() {
        val id = row.identity()!!
        val checks = runBlocking { mapOf(id to fingerprint("abcd".byteInputStream(), 4).sha256) }
        fun verify(text: String) = runBlocking {
            verifyInventoryDigests(checks, listOf(row, row.copy(mediaKey = "test:other"))) { items ->
                assertSame(row, items.single())
                mapOf(id to fingerprint(text.byteInputStream(), 4))
            }
        }
        verify("abcd")
        assertThrows(ImportContentException::class.java) { verify("abce") }
        assertThrows(ImportContentException::class.java) {
            runBlocking { verifyInventoryDigests(checks, listOf(row)) { throw IOException("private") } }
        }
    }

    @Test fun `missing ambiguous stale and cancelled inventory are never read`() {
        val checks = mapOf(row.identity()!! to sha)
        for (invalid in listOf(emptyList(), listOf(row, row), listOf(row.copy(stamp = stamp.copy(size = 3))))) {
            assertThrows(ImportContentException::class.java) {
                runBlocking { verifyInventoryDigests(checks, invalid) { throw AssertionError("unexpected read") } }
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { coroutineScope { cancel(); verifyInventoryDigests(checks, listOf(row)) { error("cancelled") } } }
        }
    }
}
