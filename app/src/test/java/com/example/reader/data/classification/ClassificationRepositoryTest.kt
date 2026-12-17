package com.example.reader.data.classification

import com.example.reader.data.model.MediaItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File

class ClassificationRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `manifest exports exact video metadata and excludes images and unverifiable videos`() {
        val output = ByteArrayOutputStream()
        val stamp = VideoStamp("猫\"🎬.mp4", "/Movies/猫\"🎬.mp4", 200, 100)
        val count = writeInventory(output, listOf(
            InventoryRow("content://media/1", stamp, true),
            InventoryRow("content://media/2", stamp, false),
            InventoryRow(null, stamp, true),
            InventoryRow("content://media/4", stamp.copy(dateModified = 0), true),
        ))
        assertEquals(1, count)
        val text = output.toString(Charsets.UTF_8.name())
        assertEquals("""{"schemaVersion":1,"videos":[{"mediaKey":"content://media/1","name":"猫\"🎬.mp4","path":"/Movies/猫\"🎬.mp4","size":200,"dateModified":100}]}""", text.trimEnd())
    }

    @Test fun `manifest exports positive display dimensions only without changing identity or saved state`() = runBlocking {
        val item = MediaItem(null, "clip.mp4", "video/mp4", 200, 100, "/Movies/clip.mp4", width = 1920, height = 1080)
        fun manifest(row: InventoryRow): String {
            val output = ByteArrayOutputStream()
            assertEquals(1, writeInventory(output, listOf(row)))
            return output.toString(Charsets.UTF_8.name())
        }
        for (angle in listOf(0, 90, 180, 270)) {
            val display = item.copy(orientation = angle).inventoryRow().copy(mediaKey = key)
            assertEquals(video().identity(), display.identity())
            val dimensions = if (angle == 90 || angle == 270) "\"width\":1080,\"height\":1920" else "\"width\":1920,\"height\":1080"
            assertTrue(manifest(display).contains(dimensions))
        }
        val record = video().copy(width = 1920, height = 1080)
        assertEquals(manifest(video()), manifest(record.copy(width = 0)))
        assertEquals(manifest(video()), manifest(record.copy(height = -1)))
        val file = File(temp.root, "classifications.json")
        val repo = ClassificationRepository(ClassificationStorage(file))
        val preview = repo.previewRows(report(row()).byteInputStream(), listOf(record))
        assertTrue(repo.applyRows(preview, listOf(record.copy(width = 1280))))
        val saved = file.readText()
        assertFalse(saved.contains("\"width\""))
        assertFalse(saved.contains("\"height\""))
    }

    @Test fun `no frames cannot overwrite existing labels groups or edits and other rows still import`() = runBlocking {
        val file = File(temp.root, "classifications.json")
        val storage = ClassificationStorage(file)
        val repo = ClassificationRepository(storage)
        val second = "content://media/2"
        val inventory = listOf(video(), video(key = second, size = 300))
        val initial = report(row(visualAndGroups = true), scope = scopeA)
        assertTrue(repo.applyRows(repo.previewRows(initial.byteInputStream(), inventory), inventory))
        val id = video().identity()!!
        repo.setExcluded(id, ClassificationLabel.ANIMATION, true)
        val previous = repo.state.value
        val failed = noFramesRow()
        val onlyFailed = repo.previewRows(report(failed, scopeB).byteInputStream(), inventory)
        assertEquals(1, onlyFailed.skippedCount)
        assertEquals(0, onlyFailed.matchedCount)
        assertFalse(repo.applyRows(onlyFailed, inventory))
        assertSame(previous, repo.state.value)

        val success = row(key = second, size = 300).dropLast(1) + """, "visualAnalysis":{"status":"LIMITED_SAMPLE","tags":[]}}"""
        val mixed = repo.previewRows(report("$failed,$success", scopeB).byteInputStream(), inventory)
        assertEquals(2, mixed.totalCount)
        assertEquals(1, mixed.matchedCount)
        assertEquals(1, mixed.skippedCount)
        assertTrue(repo.applyRows(mixed, inventory))
        val saved = storage.load()
        assertEquals(previous.classifications.getValue(key), saved.classifications.getValue(key))
        assertEquals(previous.corrections, saved.corrections)
        assertEquals(setOf(ClassificationLabel.ANIMATION), saved.classifications.getValue(second).labels)
        val rotated = listOf(video(key = "new"), inventory.last())
        assertTrue(repo.applyRows(repo.previewRows(report("$failed,$success", scopeB).byteInputStream(), rotated), rotated))
        assertEquals(previous.corrections, repo.state.value.corrections)
    }

    @Test fun `no frames participates in duplicate checks and cannot bypass validation`() {
        val index = InventoryIndex(listOf(video()))
        for (other in listOf(row(size = 201), row(key = "other"))) {
            val plan = planImport(readReport(report("${noFramesRow()},$other").byteInputStream()), index)
            assertEquals(2, plan.duplicateCount)
            assertEquals(0, plan.skippedCount)
            assertTrue(plan.matched.isEmpty())
        }
        val invalid = report(noFramesRow().replace("ANIMATION", "NOT_A_LABEL"))
        assertThrows(ClassificationFormatException::class.java) { readReport(invalid.byteInputStream()) }
    }

    @Test fun `report ignores untrusted display and consumes desktop label and face fields`() {
        val a = readReport(report(row(visualAndGroups = true), scope = scopeA).byteInputStream())
        val b = readReport(report(row(visualAndGroups = true), scope = scopeB).byteInputStream())
        val index = InventoryIndex(listOf(video()))
        val resultA = planImport(a, index).matched.getValue(key)
        val resultB = planImport(b, index).matched.getValue(key)
        assertEquals(setOf(ClassificationLabel.ANIMATION, ClassificationLabel.WHITE_HAIR), resultA.labels)
        assertEquals("白发造型", ClassificationLabel.WHITE_HAIR.displayName)
        assertEquals("匿名人物组 0001", resultA.personGroups.single().displayName)
        assertEquals(resultA.personGroups.single().localId, resultB.personGroups.single().localId)
        assertNotEquals(resultA.personGroups.single(), resultB.personGroups.single())
    }

    @Test fun `rejects bad version labels fields UUIDs encoding and malformed JSON`() {
        val valid = report(row())
        val invalid = listOf(
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
            valid.replace("\"schemaVersion\":1", "\"schemaVersion\":1.0"),
            valid.replace("ANIMATION", "<script>"),
            valid.replace("\"size\":200", "\"size\":true"),
            valid.replace("\"size\":200", "\"size\":200,\"size\":300"),
            valid.replace("clip.mp4", "\\ud800.mp4"),
            report(row(visualAndGroups = true)),
            report(row(visualAndGroups = true), scope = "bogus"),
            report(row(visualAndGroups = true), scope = scopeA).replace("face-group-0001", "Alice"),
            valid + "true",
            "{\"extra\":" + "[".repeat(30) + "0" + "]".repeat(30) + "}",
        )
        invalid.forEach { text -> assertThrows(text, ClassificationFormatException::class.java) { readReport(text.byteInputStream()) } }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            readReport(byteArrayOf(0xC3.toByte(), 0x28).inputStream())
        }
    }

    @Test fun `stream input and record counts are bounded`() {
        val repeated = (row() + ",").repeat(MAX_ROWS) + row()
        assertThrows(ClassificationFormatException::class.java) { readReport(report(repeated).byteInputStream()) }
        var remaining = 32 * 1024 * 1024 + 1
        val whitespace = object : java.io.InputStream() {
            override fun read(): Int = if (remaining-- > 0) ' '.code else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0) return -1
                val n = minOf(remaining, length)
                bytes.fill(' '.code.toByte(), offset, offset + n)
                remaining -= n
                return n
            }
        }
        assertThrows(ClassificationFormatException::class.java) { readReport(whitespace) }
    }

    @Test fun `stale existing key never falls back even if another row has the same fingerprint`() {
        val index = InventoryIndex(listOf(video(size = 201), video(key = "new")))
        val result = planImport(readReport(report(row()).byteInputStream()), index)
        assertTrue(result.matched.isEmpty())
        assertEquals(1, result.conflictCount)
        val withImageUsingSameKey = InventoryIndex(listOf(video().copy(isVideo = false), video(key = "new")))
        assertEquals(1, planImport(readReport(report(row()).byteInputStream()), withImageUsingSameKey).conflictCount)
    }

    @Test fun `fallback needs a unique inventory target and rejects duplicate result claims`() {
        val source = readReport(report(row()).byteInputStream())
        val newKey = "content://media/2"
        assertEquals(setOf(newKey), planImport(source, InventoryIndex(listOf(video(key = newKey)))).matched.keys)
        assertEquals(1, planImport(source, InventoryIndex(listOf(video(key = newKey), video(key = null)))).conflictCount)
        assertEquals(1, planImport(source, InventoryIndex(listOf(video(), video()))).conflictCount)
        assertEquals(1, planImport(source, InventoryIndex(emptyList())).unmatchedCount)
        val twoReports = readReport(report(row() + "," + row(key = newKey)).byteInputStream())
        val collided = planImport(twoReports, InventoryIndex(listOf(video(key = newKey))))
        assertEquals(2, collided.duplicateCount)
        assertTrue(collided.matched.isEmpty())
        val duplicateKey = readReport(report(row() + "," + row(size = 201)).byteInputStream())
        assertEquals(2, planImport(duplicateKey, InventoryIndex(listOf(video()))).duplicateCount)
    }

    @Test fun `preview is side effect free and apply must use same repo and current verified target`() = runBlocking {
        val file = File(temp.root, "classifications.json")
        val repo = ClassificationRepository(ClassificationStorage(file))
        val inventory = listOf(video())
        val preview = repo.previewRows(report(row()).byteInputStream(), inventory)
        assertEquals(1, preview.matchedCount)
        assertTrue(repo.state.value.classifications.isEmpty())
        assertFalse(file.exists())
        assertFalse(repo.applyRows(preview, listOf(video(size = 201))))
        assertFalse(ClassificationRepository(ClassificationStorage(file)).applyRows(preview, inventory))
        assertTrue(repo.applyRows(preview, inventory))
        assertTrue(file.isFile)
        assertEquals(setOf(ClassificationLabel.ANIMATION), repo.state.value.classificationFor(video().identity()!!)!!.labels)
        assertNull(repo.state.value.classificationFor(video(size = 201).identity()!!))
        val state = repo.state.value
        assertTrue(repo.applyRows(preview, inventory))
        assertSame(state, repo.state.value)
    }

    @Test fun `corrections survive later imports key rotation app reload and clearing reports`() = runBlocking {
        val file = File(temp.root, "classifications.json")
        val repo = ClassificationRepository(ClassificationStorage(file))
        val original = video()
        val originalReport = report(row(visualAndGroups = true), scope = scopeA)
        assertTrue(repo.applyRows(repo.previewRows(originalReport.byteInputStream(), listOf(original)), listOf(original)))
        repo.setExcluded(original.identity()!!, ClassificationLabel.ANIMATION, true)
        assertEquals(setOf(ClassificationLabel.WHITE_HAIR), repo.state.value.classificationFor(original.identity()!!)!!.labels)
        val rotated = video(key = "file:///Movies/clip.mp4")
        val nextReport = report(row(visualAndGroups = true), scope = scopeB)
        val inventory = listOf(rotated)
        assertTrue(repo.applyRows(repo.previewRows(nextReport.byteInputStream(), inventory), inventory))
        val restarted = ClassificationRepository(ClassificationStorage(file))
        restarted.load()
        val current = restarted.state.value.classificationFor(rotated.identity()!!)!!
        assertEquals(setOf(ClassificationLabel.WHITE_HAIR), current.labels)
        assertNotEquals(reportUuid(scopeB), current.personGroups.single().reportId)
        val ruleOnly = restarted.previewRows(report(row()).byteInputStream(), inventory)
        assertTrue(restarted.applyRows(ruleOnly, inventory))
        assertEquals(current.personGroups, restarted.state.value.classificationFor(rotated.identity()!!)!!.personGroups)
        assertEquals(setOf(ClassificationLabel.ANIMATION), restarted.state.value.corrections[rotated.identity()!!]?.excluded)
        restarted.clearClassifications()
        assertNull(restarted.state.value.classificationFor(rotated.identity()!!))
        assertEquals(setOf(ClassificationLabel.ANIMATION), ClassificationStorage(file).load().corrections[rotated.identity()!!]?.excluded)
    }

    @Test fun `correction does not follow reused key or ambiguous remap`() {
        val old = video().identity()!!
        val corrections = mapOf(old to setOf(ClassificationLabel.ANIMATION))
        val inventory = listOf(video(size = 201), video(key = "new"))
        assertEquals(corrections, rekeyCorrections(corrections, InventoryIndex(inventory)))
        val ambiguous = listOf(video(key = "a"), video(key = "b"))
        assertEquals(corrections, rekeyCorrections(corrections, InventoryIndex(ambiguous)))
    }

    @Test fun `failed atomic save never publishes new state or damages previous snapshot`() = runBlocking {
        val file = File(temp.root, "classifications.json")
        val repo = ClassificationRepository(ClassificationStorage(file))
        val inventory = listOf(video())
        val preview = repo.previewRows(report(row()).byteInputStream(), inventory)
        assertTrue(repo.applyRows(preview, inventory))
        val previous = repo.state.value
        val previousBytes = file.readBytes().toList()
        val blockedTemp = File(temp.root, "classifications.json.new")
        assertTrue(blockedTemp.mkdir())
        File(blockedTemp, "keep").writeText("nonempty")
        var failed = false
        try { repo.setExcluded(video().identity()!!, ClassificationLabel.ANIMATION, true) }
        catch (_: java.io.IOException) { failed = true }
        assertTrue(failed)
        assertSame(previous, repo.state.value)
        assertEquals(previousBytes, file.readBytes().toList())
    }

    @Test fun `different reports cannot reuse the same group scope and reset recovers corrupt storage`() = runBlocking {
        val file = File(temp.root, "classifications.json")
        val repo = ClassificationRepository(ClassificationStorage(file))
        val inventory = listOf(video())
        val first = report(row(visualAndGroups = true), scope = scopeA)
        val changed = first.replace("0.99", "0.98")
        val preview = repo.previewRows(first.byteInputStream(), inventory)
        assertEquals(preview.reportId, repo.previewRows(first.byteInputStream(), inventory).reportId)
        assertNotEquals(preview.reportId, repo.previewRows(changed.byteInputStream(), inventory).reportId)
        file.writeText("broken")
        repo.clearClassifications(resetCorrections = true)
        assertTrue(ClassificationStorage(file).load().classifications.isEmpty())
    }

    companion object {
        private const val key = "content://media/1"
        private const val scopeA = "0123456789ab4def89ab0123456789ab"
        private const val scopeB = "fedcba98-7654-4321-8123-456789abcdef"

        private fun video(key: String? = Companion.key, size: Long = 200) = InventoryRow(
            key, VideoStamp("clip.mp4", "/Movies/clip.mp4", size, 100), true,
        )
        private fun row(key: String = Companion.key, size: Long = 200, visualAndGroups: Boolean = false): String {
            val extra = if (visualAndGroups) """, "visualAnalysis":{"tags":[{"id":"WHITE_HAIR","displayName":"<script>","status":"REVIEW"}]}, "personGroupCandidates":["face-group-0001"]""" else ""
            return """{"mediaKey":"$key","name":"clip.mp4","path":"/Movies/clip.mp4","size":$size,"dateModified":100,"labels":[{"id":"ANIMATION","confidence":0.99}]$extra}"""
        }
        private fun noFramesRow() = row().dropLast(1) +
            """, "visualAnalysis":{"tags":[],"status":"NO_FRAMES"},"personGroupCandidates":[]}"""
        private fun report(rows: String, scope: String? = null): String {
            val grouping = scope?.let { """, "personGrouping":{"scope":"$it","status":"REVIEW"}""" }.orEmpty()
            return """{"schemaVersion":1,"results":[$rows]$grouping}"""
        }
    }
}
