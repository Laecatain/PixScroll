package com.example.reader.data.classification

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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

    @Test fun `reference counts survive repeated import and unique migration but require current evidence`() = runBlocking {
        val inventory = (1..3).map(::video)
        val id = inventory.first().identity()!!
        val repo = repository()
        val input = report(*inventory.map { row(it, tags = tags("灯光")) }.toTypedArray())
        repo.import(input, inventory)
        for (source in inventory.drop(1)) assertTrue(repo.reviewOpenLabel(source.identity()!!, "灯光", "舞美"))
        repeat(2) { repo.import(input, inventory) }
        assertEquals(2, repo.state.value.openLabelReference(id, "灯光", inventory)?.count)
        val rotated = inventory.dropLast(1) + inventory.last().copy(mediaKey = "new")
        assertNull(repo.state.value.openLabelReference(id, "灯光", rotated))
        repo.import(input, rotated)
        assertEquals(2, repo.state.value.openLabelReference(id, "灯光", rotated)?.count)
        repo.import(report(row(rotated.last(), tags = tags("其他"))), rotated)
        val latest = ClassificationStorage(file).load()
        assertNull(latest.openLabelReference(id, "灯光", rotated))
        assertEquals(setOf("舞美"), latest.openLabelsFor(rotated.last().identity()!!))
        assertEquals(setOf("灯光"), latest.pendingOpenLabelsFor(id))
    }

    @Test fun `full reset followed by the same report cannot revive names or stale undo`() = runBlocking {
        val inventory = (1..3).map(::video)
        val id = inventory.first().identity()!!
        val input = report(*inventory.map { row(it, tags = tags("灯光")) }.toTypedArray())
        val repo = repository()
        repo.import(input, inventory)
        for (row in inventory.drop(1)) assertTrue(repo.reviewOpenLabel(row.identity()!!, "灯光", "舞美"))
        val opened = checkNotNull(repo.openLabelReview(id, inventory))
        val lookup = checkNotNull(repo.lookupOpenLabel(opened, "灯光", inventory))
        assertEquals("舞美", lookup.reference?.name)
        val use = OpenLabelAction.Review("灯光", "舞美", lookup)
        val edited = checkNotNull(repo.changeOpenLabel(opened, use, inventory))
        repo.clearClassifications(resetCorrections = true)
        assertTrue(ClassificationStorage(file).load().matches(ClassificationState()))
        repo.import(input, inventory)
        val bytes = file.readBytes()
        assertNull(repo.changeOpenLabel(opened, use, inventory))
        assertNull(repo.changeOpenLabel(edited, OpenLabelAction.Undo, inventory))
        val fresh = checkNotNull(repo.openLabelReview(id, inventory))
        assertTrue(fresh.accepted.isEmpty())
        assertEquals(setOf("灯光"), fresh.pending)
        assertNull(checkNotNull(repo.lookupOpenLabel(fresh, "灯光", inventory)).reference)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun `v1 cannot distinguish a rejection from removing a previously accepted label`() = runBlocking {
        val a = video(1)
        val b = video(2)
        val first = a.identity()!!
        val second = b.identity()!!
        val input = report(row(a, tags = tags("舞台灯")), row(b, tags = tags("舞台灯")))
        val repo = repository()
        repo.import(input, listOf(a, b))
        assertTrue(repo.reviewOpenLabel(first, "舞台灯", null))
        val rejected = file.readBytes()

        val alternate = File(temp.root, "removed.json")
        val other = ClassificationRepository(ClassificationStorage(alternate))
        other.import(input, listOf(a, b))
        assertTrue(other.reviewOpenLabel(first, "舞台灯", "灯光"))
        assertTrue(other.reviewOpenLabel(first, "灯光", null, acceptedOnly = true))
        assertArrayEquals(rejected, alternate.readBytes())
        val saved = ClassificationStorage(alternate).load()
        assertEquals(setOf(OpenLabelDecision("舞台灯", null)), saved.openLabelDecisions[first])
        assertTrue(saved.pendingOpenLabelsFor(first).isEmpty())
        assertEquals(setOf("舞台灯"), saved.pendingOpenLabelsFor(second))
    }

    @Test fun `a merged label has no record of the previous names or original intent`() = runBlocking {
        val video = video(1)
        val id = video.identity()!!
        val input = report(row(video, tags = tags("灯光", "布景")))
        val direct = repository()
        direct.import(input, listOf(video))
        assertTrue(direct.reviewOpenLabel(id, "灯光", "舞美"))
        assertTrue(direct.reviewOpenLabel(id, "布景", "舞美"))

        val alternate = File(temp.root, "merged.json")
        val merged = ClassificationRepository(ClassificationStorage(alternate))
        merged.import(input, listOf(video))
        assertTrue(merged.reviewOpenLabel(id, "灯光", "舞美"))
        assertTrue(merged.reviewOpenLabel(id, "布景", "舞台设计"))
        assertTrue(merged.reviewOpenLabel(id, "舞台设计", "舞美", acceptedOnly = true))
        assertArrayEquals(file.readBytes(), alternate.readBytes())
        assertTrue(merged.reviewOpenLabel(id, "舞美", "演出", acceptedOnly = true))
        assertEquals(listOf(OpenLabelDecision("灯光", "演出"), OpenLabelDecision("布景", "演出")),
            ClassificationStorage(alternate).load().openLabelDecisions.getValue(id).toList())
    }

    @Test fun `returning one source to pending can preserve a merged label and independent decisions in v1`() = runBlocking {
        val video = video(1)
        val id = video.identity()!!
        val repo = repository()
        repo.import(report(row(video, tags = tags("灯光", "布景", "舞美", "红幕"))), listOf(video))
        assertTrue(repo.reviewOpenLabel(id, "灯光", "舞美"))
        assertTrue(repo.reviewOpenLabel(id, "布景", "舞美"))
        assertTrue(repo.reviewOpenLabel(id, "红幕", null))
        val original = file.readBytes()
        val base = repo.state.value
        // Exercise the proposed representation on a separate file, without adding a repository action.
        val remaining = base.openLabelDecisions.getValue(id).filterNot { it.candidate == "灯光" }
        val simulated = base.updated(openLabelDecisions = mapOf(id to immutableSet(remaining)))
        val scratch = ClassificationStorage(File(temp.root, "pending.json"))
        scratch.save(simulated)
        val saved = scratch.load()
        assertTrue(saved.matches(simulated))
        assertEquals(listOf(OpenLabelDecision("布景", "舞美"), OpenLabelDecision("红幕", null)),
            saved.openLabelDecisions.getValue(id).toList())
        assertEquals(setOf("舞美"), saved.openLabelsFor(id))
        assertEquals(setOf("灯光", "舞美"), saved.pendingOpenLabelsFor(id))
        assertArrayEquals(original, file.readBytes())
    }

    @Test fun `restore after a hypothetical undo treats the entire video decision row as one key`() = runBlocking {
        val video = video(1)
        val id = video.identity()!!
        val repo = repository()
        repo.import(report(row(video, tags = tags("灯光", "布景"))), listOf(video))
        val before = repo.state.value
        assertTrue(repo.reviewOpenLabel(id, "灯光", null))
        val one = repo.state.value
        assertTrue(repo.reviewOpenLabel(id, "布景", "舞美"))
        val backup = file.readBytes()
        fun plan(local: ClassificationState) = backup.inputStream().use {
            planClassificationRestore(local, ClassificationJson(it))
        }

        // Model a return to each earlier state without implementing an undo or publishing a restore.
        val absent = plan(before)
        assertEquals(1, absent.addedCount)
        assertTrue(absent.state.matches(repo.state.value))
        val present = plan(one)
        assertEquals(0, present.addedCount)
        assertEquals(1, present.conflictCount)
        assertTrue(present.state.matches(one))
        assertEquals(setOf("布景"), present.state.pendingOpenLabelsFor(id))
        assertArrayEquals(backup, file.readBytes())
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

    private suspend fun ClassificationRepository.confirm(
        edit: PersonGroupEdit, inventory: List<InventoryRow>,
    ): Boolean {
        val shown = inventory.mapNotNullTo(hashSetOf()) { it.identity() }
        val preview = PersonGroupPreview.prepare(state.value, edit, inventory, shown) ?: return false
        return applyPersonGroupEdit(preview, inventory)
    }

    @Test fun `split confirms hidden remaining members and rejects a same size substitution or stale state`() = runBlocking {
        val all = (1..4).map(::video)
        val repo = repository()
        repo.import(report(*all.map { row(it, FIRST) }.toTypedArray(), scoped = true), all)
        val inventory = all.take(3)
        val (a, b, c) = inventory.map { it.identity()!! }
        val source = repo.groups(a).single()
        val before = file.readBytes()
        val state = repo.state.value
        val shown = setOf(a)
        val edit = PersonGroupEdit.Split(source, shown)
        assertNull(PersonGroupPreview.prepare(state, PersonGroupEdit.Split(source, setOf(a, b)), inventory, shown))
        val plan = checkNotNull(PersonGroupPreview.prepare(state, edit, inventory, shown))
        assertEquals(3, plan.sourceCount)
        assertEquals(2, plan.hiddenCount)
        assertArrayEquals(before, file.readBytes())
        assertFalse(repo.applyPersonGroupEdit(plan, listOf(all[0], all[1], all[3])))
        assertFalse(repo.applyPersonGroupEdit(plan, all))
        assertFalse(repo.applyPersonGroupEdit(plan, inventory + all[0]))
        assertArrayEquals(before, file.readBytes())
        repo.setExcluded(a, ClassificationLabel.STAGE, true)
        assertFalse(repo.applyPersonGroupEdit(plan, inventory))
        val fresh = checkNotNull(PersonGroupPreview.prepare(repo.state.value, edit, inventory, shown))
        assertTrue(repo.applyPersonGroupEdit(fresh, inventory.reversed()))
        assertFalse(repo.applyPersonGroupEdit(fresh, inventory))
        assertEquals(repo.groups(c), repo.groups(b))
        assertNotEquals(repo.groups(c), repo.groups(a))
        assertEquals(setOf(source), repo.groups(all.last().identity()!!))
    }

    @Test fun `merge counts overlap once and removal confirms only the named video`() = runBlocking {
        val inventory = (1..3).map(::video)
        val (a, b, c) = inventory
        val (aId, bId, cId) = inventory.map { it.identity()!! }
        val repo = repository()
        val shared = row(b, FIRST).replace("\"$FIRST\"", "\"$FIRST\",\"$SECOND\"")
        repo.import(report(row(a, FIRST), shared, row(c, SECOND), scoped = true), inventory)
        val first = repo.groups(aId).single()
        val second = repo.groups(cId).single()
        val state = repo.state.value
        val remove = PersonGroupEdit.Remove(first, bId)
        assertNull(PersonGroupPreview.prepare(state, remove, inventory, setOf(aId)))
        val single = checkNotNull(PersonGroupPreview.prepare(state, remove, inventory, setOf(bId)))
        assertEquals(1, single.totalCount)
        assertFalse(repo.applyPersonGroupEdit(single, listOf(a, c)))
        val plan = checkNotNull(PersonGroupPreview.prepare(state, PersonGroupEdit.Merge(first, second),
            inventory, setOf(aId, bId)))
        assertEquals(2, plan.sourceCount)
        assertEquals(2, plan.targetCount)
        assertEquals(1, plan.overlapCount)
        assertEquals(3, plan.totalCount)
        assertEquals(1, plan.hiddenCount)
        assertFalse(repo.applyPersonGroupEdit(plan, listOf(a, b)))
        assertTrue(repo.applyPersonGroupEdit(plan, inventory))
        assertFalse(repo.applyPersonGroupEdit(single, inventory))
        assertEquals(repo.groups(aId), repo.groups(cId))
        assertEquals(repo.groups(aId), repo.groups(bId))
    }

    @Test fun `person removal persists by fingerprint but not reused key`() = runBlocking {
        val original = video(1)
        val id = original.identity()!!
        val repo = repository()
        repo.import(report(row(original, FIRST), scoped = true), listOf(original))
        val group = repo.groups(id).single()
        assertTrue(repo.confirm(PersonGroupEdit.Remove(group, id), listOf(original)))
        assertFalse(repo.confirm(PersonGroupEdit.Remove(group, id), listOf(original)))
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

    @Test fun `playback and removal require one fresh exact media identity and never follow a rotated URI`() = runBlocking {
        val original = video(1)
        val id = original.identity()!!
        val repo = repository()
        repo.import(report(row(original, FIRST), scoped = true), listOf(original))
        val group = repo.groups(id).single()
        val before = file.readBytes()
        val other = video(2)
        val replacement = original.copy(stamp = other.stamp)
        for (latest in listOf(
            emptyList(), listOf(other), listOf(original.copy(mediaKey = "content://media/3")),
            listOf(replacement), listOf(original.copy(isVideo = false)),
            listOf(original.copy(stamp = original.stamp.copy(path = "/new/clip1.mp4"))),
            listOf(original.copy(stamp = original.stamp.copy(size = 201))),
            listOf(original.copy(stamp = original.stamp.copy(dateModified = 101))),
            listOf(original, original), listOf(replacement, original),
            listOf(original, original.copy(isVideo = false)),
        )) {
            assertNull(id.verifiedItem(latest) { it })
            assertFalse(repo.confirm(PersonGroupEdit.Remove(group, id), latest))
            assertArrayEquals(before, file.readBytes())
            assertEquals(setOf(group), repo.groups(id))
        }
        val refreshed = original.copy(width = 1080)
        val latest = listOf(other, refreshed)
        assertTrue(id.verifiedItem(latest) { it } === refreshed)
        assertTrue(repo.confirm(PersonGroupEdit.Remove(group, id), latest))
        assertTrue(repository().also { it.load() }.groups(id).isEmpty())
    }

    @Test fun `a scope alone cannot clear groups and explicit candidates apply per matched video`() = runBlocking {
        val a = video(1)
        val b = video(2)
        val repo = repository()
        val inventory = listOf(a, b)
        repo.import(report(row(a, FIRST), row(b, FIRST), scoped = true), inventory)
        val old = repo.groups(a.identity()!!).single()
        val rotated = a.copy(mediaKey = "content://media/3")
        val latest = listOf(rotated, b)
        val legacy = ""","reportId":"0123456789ab4def89ab0123456789ab"}"""
        val rule = row(a).substringBefore("\"labels\"") + """"labels":[{"id":"TRAVEL"}]}"""
        repo.import(report(rule).dropLast(1) + legacy, latest)
        assertEquals(setOf(old), repo.groups(rotated.identity()!!))
        repo.import(report(row(a), row(b, SECOND), scoped = true), latest)
        assertEquals(setOf(old), repo.groups(rotated.identity()!!))
        assertEquals(SECOND, repo.groups(b.identity()!!).single().localId)
        val clear = row(a).dropLast(1) + ""","personGroupCandidates":[]}"""
        repo.import(report(clear, row(b, FIRST)).dropLast(1) + legacy, latest)
        val reopened = repository().also { it.load() }
        assertTrue(reopened.groups(rotated.identity()!!).isEmpty())
        assertEquals(FIRST, reopened.groups(b.identity()!!).single().localId)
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
        assertFalse(repo.confirm(PersonGroupEdit.Merge(first, first), inventory))
        assertFalse(repo.confirm(PersonGroupEdit.Merge(first, second), listOf(a, b)))
        assertFalse(repo.confirm(PersonGroupEdit.Split(first, setOf(aId)), listOf(a)))
        val before = file.readBytes()
        for (duplicate in listOf(a, a.copy(isVideo = false), a.copy(stamp = b.stamp))) {
            assertFalse(repo.confirm(PersonGroupEdit.Merge(first, second), inventory + duplicate))
            assertFalse(repo.confirm(PersonGroupEdit.Split(first, setOf(aId)), inventory + duplicate))
            assertFalse(repo.confirm(PersonGroupEdit.Split(first, setOf(bId)), inventory + duplicate))
            assertArrayEquals(before, file.readBytes())
        }
        assertTrue(repo.confirm(PersonGroupEdit.Merge(first, second), inventory))
        val merged = repo.groups(aId).single()
        assertEquals(PersonGroup.LOCAL_GROUP, merged.localId)
        assertEquals(setOf(merged), repo.groups(cId))
        assertFalse(repo.confirm(PersonGroupEdit.Split(merged, setOf(aId, bId, cId)), inventory))
        assertFalse(repo.confirm(PersonGroupEdit.Split(merged, setOf(cId, dId)), inventory))
        assertTrue(repo.confirm(PersonGroupEdit.Split(merged, setOf(cId)), inventory))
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
        assertFalse(repo.confirm(PersonGroupEdit.Split(group, setOf(rotated.identity()!!, b.identity()!!)), listOf(rotated, b)))
    }

    @Test fun `shared desktop fixture updates only valid rows and preserves multi-person corrections`() = runBlocking {
        val inventory = (1..4).map(::video)
        val repo = repository()
        val second = inventory[1].identity()!!
        val twoGroups = row(inventory[1], FIRST).replace("\"$FIRST\"", "\"$FIRST\",\"$SECOND\"")
        repo.import(report(twoGroups, scoped = true), inventory)
        assertTrue(repo.confirm(PersonGroupEdit.Remove(repo.groups(second).single { it.localId == FIRST }, second), inventory))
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
