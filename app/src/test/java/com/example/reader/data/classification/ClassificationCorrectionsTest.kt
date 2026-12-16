package com.example.reader.data.classification

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ClassificationCorrectionsTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "classification.json") }
    private fun repository() = ClassificationRepository(ClassificationStorage(file))

    @Test fun `open tags normalize and remain pending even when report claims approval`() = runBlocking {
        val video = video(1)
        val id = video.identity()!!
        val tags = """{"name":"  Ｓｔａｇｅ　 Lights  ","supportFrames":2,"acceptedName":"Show","approved":true},
            {"name":"Stage Lights","supportFrames":1},{"name":"舞台剪影","supportFrames":3},
            {"name":"<script>","supportFrames":1},{"name":"bad\u202ename","supportFrames":1}"""
        val repo = repository()
        repo.import(report(row(video, tags = tags)), listOf(video))
        assertEquals(setOf(ClassificationLabel.STAGE), repo.state.value.classificationFor(id)!!.labels)
        assertEquals(setOf(OpenTag("Stage Lights", 2), OpenTag("舞台剪影", 3)), repo.state.value.classifications[id.mediaKey]!!.openTags)
        assertTrue(repo.state.value.openLabelsFor(id).isEmpty())
        assertEquals(setOf("Stage Lights", "舞台剪影"), repo.state.value.pendingOpenLabelsFor(id))
        assertFalse(repo.reviewOpenLabel(id, "Stage Lights", "<script>"))
        assertFalse(repo.reviewOpenLabel(id, "Show", "Show"))
        val reopened = repository().also { it.load() }
        assertEquals(setOf("Stage Lights", "舞台剪影"), reopened.state.value.pendingOpenLabelsFor(id))
        assertTrue(reopened.state.value.openLabelsFor(id).isEmpty())
    }

    @Test fun `open label acceptance dismissal and merge persist independently of fresh suggestions`() = runBlocking {
        val original = video(1)
        val other = video(2)
        val id = original.identity()!!
        val repo = repository()
        val inventory = listOf(original, other)
        val tags = tags("Lighting", "Set", "Reject Me")
        repo.import(report(row(original, tags = tags), row(other, tags = tags)), inventory)
        assertTrue(repo.reviewOpenLabel(id, "Lighting", "Stage Setup"))
        assertTrue(repo.reviewOpenLabel(id, "Set", "stage setup"))
        assertTrue(repo.reviewOpenLabel(id, "Reject Me", null))
        assertEquals(setOf("Stage Setup"), repo.state.value.openLabelsFor(id))
        assertTrue(repo.state.value.pendingOpenLabelsFor(id).isEmpty())
        assertTrue(repo.state.value.openLabelsFor(other.identity()!!).isEmpty())
        assertTrue(repo.reviewOpenLabel(id, "Stage Setup", "Scenery", acceptedOnly = true))
        val rotated = original.copy(mediaKey = "file:///Movies/clip1.mp4")
        val rotatedId = rotated.identity()!!
        repo.import(report(row(original, tags = tags("Scenery", "REJECT ME"))), listOf(rotated, other))
        val reopened = repository().also { it.load() }
        assertEquals(setOf("Scenery"), reopened.state.value.openLabelsFor(rotatedId))
        assertEquals(setOf("Scenery"), reopened.state.value.pendingOpenLabelsFor(rotatedId))
        // Remove accepted without silently rejecting a separate pending suggestion with the same name.
        assertTrue(reopened.reviewOpenLabel(rotatedId, "Scenery", null, acceptedOnly = true))
        assertEquals(setOf("Scenery"), reopened.state.value.pendingOpenLabelsFor(rotatedId))
        reopened.import(report(row(original, tags = tags)), listOf(rotated, other))
        assertTrue(reopened.state.value.openLabelsFor(rotatedId).isEmpty())
        assertTrue(reopened.state.value.pendingOpenLabelsFor(rotatedId).isEmpty())
        assertTrue(reopened.state.value.openLabelsFor(id).isEmpty())
    }

    @Test fun `stale review cannot rename or remove an accepted label with the same name`() = runBlocking {
        val video = video(1)
        val id = video.identity()!!
        val repo = repository()
        repo.import(report(row(video, tags = tags("Sky", "Lake"))), listOf(video))
        assertTrue(repo.reviewOpenLabel(id, "Sky", "LAKE"))
        assertTrue(repo.reviewOpenLabel(id, "Lake", null))
        val before = file.readText()

        assertFalse(repo.reviewOpenLabel(id, "Lake", "Mountain"))
        assertFalse(repo.reviewOpenLabel(id, "Lake", null))
        assertEquals(before, file.readText())
        val reopened = repository().also { it.load() }
        assertEquals(setOf("LAKE"), reopened.state.value.openLabelsFor(id))
        assertTrue(reopened.state.value.pendingOpenLabelsFor(id).isEmpty())
        assertTrue(reopened.reviewOpenLabel(id, "LAKE", "Mountain", acceptedOnly = true))
        assertEquals(setOf("Mountain"), reopened.state.value.openLabelsFor(id))
    }

    @Test fun `invalid open tag array or evidence is rejected without using forged local group IDs`() {
        val video = video(1)
        val malformed = listOf(
            row(video, tags = tags(*(1..9).map { "Tag $it" }.toTypedArray())),
            row(video, tags = """{"name":"${"A".repeat(257)}","supportFrames":1}"""),
            row(video, tags = """{"name":"Scene","supportFrames":0}"""),
            row(video, tags = """{"name":"Scene","supportFrames":257}"""),
            row(video, tags = """{"name":"Scene","supportFrames":1.0}"""),
            row(video, tags = """{"name":"Scene"}"""),
            row(video, group = PersonGroup.LOCAL_GROUP),
        )
        malformed.forEach { row ->
            assertThrows(ClassificationFormatException::class.java) { readReport(report(row, scoped = true).byteInputStream()) }
        }
    }

    @Test fun `person removal persists by fingerprint but not reused key`() = runBlocking {
        val original = video(1)
        val id = original.identity()!!
        val repo = repository()
        repo.import(report(row(original, FIRST), scoped = true), listOf(original))
        val group = repo.groups(id).single()
        assertTrue(repo.removePersonGroup(id, group))
        assertFalse(repo.removePersonGroup(id, group))
        val rekeyed = original.copy(mediaKey = "file:///Movies/clip1.mp4")
        val next = report(row(original, SECOND), scoped = true)
        repo.import(next, listOf(rekeyed))
        val reopened = repository().also { it.load() }
        assertTrue(reopened.groups(rekeyed.identity()!!).isEmpty())
        val replaced = rekeyed.copy(stamp = rekeyed.stamp.copy(size = 300))
        reopened.import(report(row(replaced, FIRST), scoped = true), listOf(replaced))
        assertEquals(1, reopened.groups(replaced.identity()!!).size)
        assertTrue(reopened.state.value.personCorrections.containsKey(rekeyed.identity()!!))
    }

    @Test fun `manual merge and split produce local memberships that never admit new batch videos`() = runBlocking {
        val a = video(1)
        val b = video(2)
        val c = video(3)
        val d = video(4)
        val repo = repository()
        val inventory = listOf(a, b, c, d)
        repo.import(report(row(a, FIRST), row(b, FIRST), scoped = true), inventory)
        repo.import(report(row(c, FIRST), scoped = true), inventory)
        val ids = inventory.map { it.identity()!! }
        val (aId, bId, cId, dId) = ids
        val first = repo.groups(aId).single()
        val second = repo.groups(cId).single()
        assertNotEquals(first, second)
        assertFalse(repo.mergePersonGroups(setOf(first)))
        assertFalse(repo.mergePersonGroups(setOf(first, second), eligible = setOf(aId, bId)))
        assertFalse(repo.splitPersonGroup(first, setOf(aId), eligible = setOf(aId)))
        assertTrue(repo.mergePersonGroups(setOf(first, second)))
        val merged = repo.groups(aId).single()
        assertEquals(PersonGroup.LOCAL_GROUP, merged.localId)
        assertEquals(setOf(merged), repo.groups(cId))
        assertFalse(repo.splitPersonGroup(merged, setOf(aId, bId, cId)))
        assertFalse(repo.splitPersonGroup(merged, setOf(cId, dId)))
        assertTrue(repo.splitPersonGroup(merged, setOf(cId)))
        val remaining = repo.groups(aId).single()
        val moved = repo.groups(cId).single()
        assertEquals(PersonGroup.LOCAL_GROUP, moved.localId)
        assertNotEquals(remaining, moved)
        val later = report(*inventory.map { row(it, FIRST) }.toTypedArray(), scoped = true)
        repo.import(later, inventory)
        val reopened = repository().also { it.load() }
        assertEquals(setOf(remaining), reopened.groups(aId))
        assertEquals(setOf(remaining), reopened.groups(bId))
        assertEquals(setOf(moved), reopened.groups(cId))
        assertEquals(FIRST, reopened.groups(dId).single().localId)
        reopened.clearClassifications(resetCorrections = true)
        assertTrue(repository().also { it.load() }.state.value.personCorrections.isEmpty())
    }

    @Test fun `rule-only reimport retains the group at a rotated key without leaving a phantom split member`() = runBlocking {
        val a = video(1)
        val b = video(2)
        val repo = repository()
        repo.import(report(row(a, FIRST), row(b, FIRST), scoped = true), listOf(a, b))
        val group = repo.groups(a.identity()!!).single()
        val rotated = a.copy(mediaKey = "file:///Movies/clip1.mp4")
        repo.import(report(row(a)), listOf(rotated, b))
        assertFalse(repo.state.value.classifications.containsKey(a.mediaKey))
        assertEquals(setOf(group), repo.groups(rotated.identity()!!))
        assertFalse(repo.splitPersonGroup(group, setOf(rotated.identity()!!, b.identity()!!)))
    }

    @Test fun `shared desktop fixture updates only valid rows and preserves multi-person corrections`() = runBlocking {
        val inventory = (1..4).map(::video)
        val repo = repository()
        val second = inventory[1].identity()!!
        val twoGroups = row(inventory[1], FIRST).replace("\"$FIRST\"", "\"$FIRST\",\"$SECOND\"")
        repo.import(report(twoGroups, scoped = true), inventory)
        assertTrue(repo.removePersonGroup(second, repo.groups(second).single { it.localId == FIRST }))
        val remaining = repo.groups(second).single()
        assertEquals(SECOND, remaining.localId)
        val preview = checkNotNull(ClassificationCorrectionsTest::class.java.getResourceAsStream("/classification/interop-v1.json")).use {
            repo.previewRows(it, inventory)
        }
        assertEquals(1, preview.matchedCount)
        assertEquals(1, preview.skippedCount)
        assertEquals(2, preview.duplicateCount)
        assertTrue(repo.applyRows(preview, inventory))
        val reopened = repository().also { it.load() }
        assertEquals(setOf(remaining), reopened.groups(second))
        assertEquals(2, reopened.state.value.classifications.size)
        assertEquals(setOf(ClassificationLabel.VERTICAL, ClassificationLabel.GAME_HUD),
            reopened.state.value.classificationFor(inventory.first().identity()!!)!!.labels)
    }

    @Test fun `original schema version one snapshot remains readable`() = runBlocking {
        file.writeText("""{"schemaVersion":1,"classifications":[{"mediaKey":"content://media/1","name":"clip1.mp4",
            "path":"/Movies/clip1.mp4","size":200,"dateModified":100,"labels":["STAGE"],"personGroups":[]}],
            "corrections":[]}""")
        val repo = repository().also { it.load() }
        val id = video(1).identity()!!
        assertEquals(setOf(ClassificationLabel.STAGE), repo.state.value.classificationFor(id)!!.labels)
        assertTrue(repo.state.value.openLabelsFor(id).isEmpty())
        assertTrue(repo.state.value.pendingOpenLabelsFor(id).isEmpty())
    }

    private suspend fun ClassificationRepository.import(text: String, inventory: List<InventoryRow>) {
        assertTrue(applyRows(previewRows(text.byteInputStream(), inventory), inventory))
    }
    private fun ClassificationRepository.groups(identity: VideoIdentity) =
        state.value.classificationFor(identity)!!.personGroups

    companion object {
        private const val FIRST = "face-group-0001"
        private const val SECOND = "face-group-0002"

        private fun video(i: Int) = InventoryRow(
            "content://media/$i", VideoStamp("clip$i.mp4", "/Movies/clip$i.mp4", 200, 100), true,
        )
        private fun row(video: InventoryRow, group: String? = null, tags: String? = null): String {
            val stamp = video.stamp
            val groupField = group?.let { """, "personGroupCandidates":["$it"]""" }.orEmpty()
            val tagsField = tags?.let { """, "openTags":[$it]""" }.orEmpty()
            return """{"mediaKey":"${video.mediaKey}","name":"${stamp.name}","path":"${stamp.path}",
                "size":${stamp.size},"dateModified":${stamp.dateModified},"labels":[],
                "visualAnalysis":{"tags":[{"id":"STAGE"}]$tagsField}$groupField}"""
        }
        private fun report(vararg rows: String, scoped: Boolean = false): String {
            val scope = if (scoped) """, "personGrouping":{"scope":"0123456789ab4def89ab0123456789ab"}""" else ""
            return """{"schemaVersion":1,"results":[${rows.joinToString(",")}]$scope}"""
        }
        private fun tags(vararg names: String) = names.joinToString(",") { """{"name":"$it","supportFrames":1}""" }
    }
}
