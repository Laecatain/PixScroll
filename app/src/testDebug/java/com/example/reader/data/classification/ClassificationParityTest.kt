package com.example.reader.data.classification

import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** JSON side of tools/test_classification_parity.py. No MediaStore or Android database calls. */
class ClassificationParityTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "live.json") }
    private val original = InventoryRow("test:1", VideoStamp("a.mp4", "/synthetic/a.mp4", 5000000000L, 100), true)
    private val replacement = original.copy(stamp = original.stamp.copy(dateModified = 101))

    // Exclude checkout-specific line endings from the report digest on both platforms.
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/classification/parity/$name.json"))
        .readText().replace("\r\n", "\n").trimEnd()

    private suspend fun ClassificationRepository.importReport(name: String, row: InventoryRow = original) {
        val inventory = listOf(row)
        val preview = previewRows(fixture(name).byteInputStream(), inventory)
        assertTrue(applyRows(preview, inventory))
    }

    private suspend fun reopen(name: String): ClassificationRepository {
        val repo = ClassificationRepository(ClassificationStorage(file)).also { it.load() }
        val source = temp.newFile().canonicalFile.apply { writeText(fixture(name)) }
        // Use migration's strict v1 parser and ordered comparison only. The injected IO is
        // explicitly JSON: compare the fixture with the independently reopened live state.
        PrototypeMigration(
            initialize = { staged, _, _ -> ClassificationStorage(staged).save(repo.state.value) },
            reopen = { staged, _ -> ClassificationStorage(staged).load() },
        ).migrate(source, File(temp.newFolder(), "comparison.candidate.db").canonicalFile)
        return repo
    }

    @Test fun correctionsSurviveRefreshReuseAndClear() = runBlocking {
        val id = original.identity()!!
        val hd = ClassificationLabel.HD
        var repo = ClassificationRepository(ClassificationStorage(file))
        repo.importReport("first")
        repo = reopen("imported")
        repo.setExcluded(id, hd, true)
        repo = reopen("excluded")
        assertEquals(setOf(ClassificationLabel.TRAVEL), repo.state.value.classificationFor(id)!!.labels)
        repo.setExcluded(id, hd, false)
        repo = reopen("imported")
        repo.setExcluded(id, hd, true)
        assertTrue(repo.reviewOpenLabel(id, "peak", "Hill"))
        assertEquals(setOf("Hill"), repo.state.value.openLabelsFor(id))
        assertTrue(repo.reviewOpenLabel(id, "Mist", null))
        assertTrue(repo.reviewOpenLabel(id, "Hill", "Lake", acceptedOnly = true))
        val remove = PersonGroupEdit.Remove(repo.state.value.classificationFor(id)!!.personGroups.single(), id)
        val plan = checkNotNull(PersonGroupPreview.prepare(repo.state.value, remove, listOf(original), setOf(id)))
        assertTrue(repo.applyPersonGroupEdit(plan, listOf(original)))
        repo = reopen("edited")
        assertTrue(repo.state.value.pendingOpenLabelsFor(id).isEmpty())

        val before = repo.state.value
        val bytes = file.readBytes()
        assertTrue(File(file.path + ".new").mkdir()) // Block the atomic writer's staging file.
        try {
            repo.importReport("refresh")
            fail("Expected staging failure")
        } catch (_: IOException) {
            assertSame(before, repo.state.value)
            assertArrayEquals(bytes, file.readBytes())
        }
        repo = reopen("edited")
        repo.importReport("refresh")
        repo = reopen("refreshed")
        assertTrue(repo.state.value.classificationFor(id)!!.personGroups.isEmpty())
        assertEquals(setOf("Lake"), repo.state.value.pendingOpenLabelsFor(id))
        repo.importReport("reuse", replacement)
        repo = reopen("reused")
        val other = replacement.identity()!!
        assertNull(repo.state.value.classificationFor(id))
        assertTrue(hd in repo.state.value.classificationFor(other)!!.labels)
        assertEquals(1, repo.state.value.classificationFor(other)!!.personGroups.size)
        assertEquals(setOf("Peak", "Mist"), repo.state.value.pendingOpenLabelsFor(other))
        assertTrue(repo.state.value.openLabelsFor(other).isEmpty())
        repo.clearClassifications()
        repo = reopen("orphans")
        assertEquals(setOf("Lake"), repo.state.value.openLabelsFor(id))
        repo.importReport("first")
        repo = reopen("edited")
        assertTrue(repo.state.value.classificationFor(id)!!.personGroups.isEmpty())
    }
}
