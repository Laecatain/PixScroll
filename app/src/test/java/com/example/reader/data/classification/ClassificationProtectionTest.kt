package com.example.reader.data.classification

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClassificationProtectionTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "classification.json") }
    private val storage by lazy { ClassificationStorage(file) }
    private val row = InventoryRow("test:1", VideoStamp("a.mp4", "/a.mp4", 100, 1), true)
    private val id = row.identity()!!
    private val group = PersonGroup(UUID(1, 2), "face-group-0001")
    private val old = VideoClassification(id, setOf(ClassificationLabel.HD, ClassificationLabel.GAME_HUD),
        setOf(group), setOf(OpenTag("Lake", 3)))
    private val original = ClassificationState(
        classifications = mapOf(id.mediaKey to old),
        corrections = mapOf(id to FixedLabelCorrection(setOf(ClassificationLabel.GAME_HUD))),
        personCorrections = mapOf(id to emptySet()),
        openLabelDecisions = mapOf(id to setOf(OpenLabelDecision("Sky", "Cloud"))),
    )

    private fun report(visual: String? = null, scoped: Boolean = false) = buildString {
        append("""{"schemaVersion":1,"results":[{"mediaKey":"test:1","name":"a.mp4","path":"/a.mp4","size":100,"dateModified":1,"labels":[{"id":"TRAVEL"}]""")
        if (visual != null) append(",\"visualAnalysis\":$visual")
        if (scoped) append(""","personGroupCandidates":["face-group-0002"]""")
        append("}]")
        if (scoped) append(""","personGrouping":{"scope":"0123456789ab4def89ab0123456789ab"}""")
        append("}")
    }.byteInputStream()

    private val evidence = """"tags":[{"id":"ILLUSTRATION","status":"REVIEW"}],"openTags":[{"name":"Beach","supportFrames":1}]"""
    private val partial = """{"status":"LIMITED_SAMPLE",$evidence}"""

    @Test fun `rule only and partial protect unknown v1 visuals and decisions across URI rotation`() = runBlocking {
        for (visual in listOf(null, "{}", partial)) {
            storage.save(original)
            val bytes = file.readBytes()
            val repo = ClassificationRepository(storage)
            val inventory = listOf(row.copy(mediaKey = "test:reindexed"))
            val target = inventory.single().identity()!!
            val preview = repo.previewRows(report(visual, scoped = visual == partial), inventory)
            assertEquals(1, preview.protectedVisualCount)
            assertEquals(0, preview.reviewVisualLabelCount)
            assertNull(preview.capacityLimit)
            assertArrayEquals(bytes, file.readBytes())
            assertTrue(repo.state.value.classifications.isEmpty())
            assertTrue(repo.applyRows(preview, inventory))
            val saved = storage.load()
            val actual = saved.classifications.values.single()
            assertEquals(target, actual.identity)
            assertEquals(setOf(ClassificationLabel.TRAVEL, ClassificationLabel.GAME_HUD), actual.labels)
            assertEquals(old.personGroups, actual.personGroups)
            assertEquals(setOf("Lake"), saved.pendingOpenLabelsFor(target))
            assertEquals(setOf("Cloud"), saved.openLabelsFor(target))
            assertEquals(setOf(ClassificationLabel.TRAVEL), saved.classificationFor(target)!!.labels)
            assertTrue(saved.classificationFor(target)!!.personGroups.isEmpty())
        }
    }

    @Test fun `partial accepted for new item and legacy evidence or analyzed replaces prior visual data`() = runBlocking {
        for (visual in listOf(partial, "{$evidence}", """{"status":"ANALYZED",$evidence}""")) {
            storage.save(if (visual == partial) ClassificationState() else original)
            val repo = ClassificationRepository(storage)
            val preview = repo.previewRows(report(visual, scoped = true), listOf(row))
            assertEquals(0, preview.protectedVisualCount)
            assertEquals(1, preview.reviewVisualLabelCount)
            assertTrue(repo.applyRows(preview, listOf(row)))
            val saved = storage.load()
            val actual = saved.classifications.values.single()
            assertEquals(setOf(ClassificationLabel.TRAVEL, ClassificationLabel.ILLUSTRATION), actual.labels)
            assertEquals("face-group-0002", actual.personGroups.single().localId)
            assertEquals(setOf("Beach"), saved.pendingOpenLabelsFor(id))
        }
    }

    @Test fun `protecting only person groups still counts newly adopted visual hints`() {
        val prior = old.copy(labels = setOf(ClassificationLabel.HD), openTags = emptySet())
        storage.save(ClassificationState(classifications = mapOf(id.mediaKey to prior)))
        val repo = ClassificationRepository(storage)
        val preview = repo.previewRows(report(partial, scoped = true), listOf(row))
        assertEquals(1, preview.protectedVisualCount)
        assertEquals(1, preview.reviewVisualLabelCount)
    }

    @Test fun `only exact fixed visual review hints on unique matched targets count and none persist`() = runBlocking {
        val inventory = (1..4).map {
            InventoryRow("test:$it", VideoStamp("$it.mp4", "/$it.mp4", 100, 1), true)
        }
        val tags = """{"status":"ANALYZED","tags":[
            {"status":"REVIEW","id":"GAME_HUD"},{"id":"STAGE","status":"REVIEW"},
            {"id":"TRAVEL","status":"REVIEW"},{"id":"WHITE_HAIR","status":"review"},
            {"id":"MASK","status":null},{"id":"ARMOR","status":{"hint":"REVIEW"}},
            {"id":"ILLUSTRATION","status":"SUGGESTED"},{"id":"SNOW","status":1},
            {"id":"MECHA","status":"UNTRUSTED_METADATA"},{"id":"BEACH"}],
            "openTags":[{"name":"Sky","supportFrames":1,"status":"REVIEW"}]}"""
        fun entry(n: Int, key: String = "test:$n", visual: String = tags, size: Int = 100) =
            """{"mediaKey":"$key","name":"$n.mp4","path":"/$n.mp4","size":$size,"dateModified":1,
                "status":"REVIEW","labels":[{"id":"DANCE","status":"REVIEW"}],"visualAnalysis":$visual}"""
        val rows = listOf(entry(1, key = "old:1"), entry(2), entry(2, key = "old:2"),
            entry(3, visual = """{"status":"NO_FRAMES"}"""), entry(4, size = 99), entry(5))
        val json = """{"schemaVersion":1,"results":[${rows.joinToString(",")}]}"""
        val repo = ClassificationRepository(storage)
        val preview = repo.previewRows(json.byteInputStream(), inventory)
        assertEquals(1, preview.matchedCount)
        assertEquals(2, preview.duplicateCount)
        assertEquals(1, preview.skippedCount)
        assertEquals(1, preview.conflictCount)
        assertEquals(1, preview.unmatchedCount)
        assertEquals(2, preview.reviewVisualLabelCount)
        assertEquals(0, repo.previewRows(json.byteInputStream(), emptyList()).reviewVisualLabelCount)
        assertFalse(file.exists())
        assertTrue(repo.applyRows(preview, inventory))
        val saved = storage.load().classifications.getValue("test:1")
        assertEquals(11, saved.labels.size)
        assertEquals(setOf(OpenTag("Sky", 1)), saved.openTags)
        val text = file.readText()
        assertFalse("REVIEW" in text || "UNTRUSTED_METADATA" in text || "status" in text)
    }

    @Test fun `contradictory frame counts fail preview before replacing earlier evidence`() {
        storage.save(original)
        val repo = ClassificationRepository(storage)
        val before = file.readBytes()
        for (visual in listOf(
            """{"status":"ANALYZED","sampledFrames":0,"requestedFrames":3,"tags":[]}""",
            """{"status":"ANALYZED","sampledFrames":1,"requestedFrames":3}""",
            """{"status":"ANALYZED","sampledFrames":4,"requestedFrames":3}""",
            """{"status":"ANALYZED","sampledFrames":-1}""",
            """{"status":"ANALYZED","requestedFrames":0}""",
            """{"status":"ANALYZED","sampledFrames":true}""",
            """{"status":"ANALYZED","requestedFrames":"3"}""",
            """{"status":"ANALYZED","tags":[{"id":"GAME_HUD","supportFrames":2}],"sampledFrames":1}""",
            """{"status":"ANALYZED","openTags":[{"name":"Lake","supportFrames":2}],"sampledFrames":1}""",
            """{"status":"ANALYZED","tags":[{"id":"GAME_HUD","supportFrames":0}]}""",
            """{"status":"ANALYZED","tags":[{"id":"GAME_HUD","supportFrames":257}]}""",
            """{"status":"ANALYZED","tags":[{"id":"GAME_HUD","supportFrames":null}]}""",
            """{"status":"ANALYZED","tags":[{"id":"GAME_HUD","supportFrames":1.0}]}""",
            """{"status":"NO_FRAMES","sampledFrames":1}""",
            """{"status":"NO_FRAMES","tags":[{"id":"GAME_HUD"}]}""",
            """{"status":"NO_FRAMES","openTags":[{"name":"Lake","supportFrames":1}]}""",
            """{"status":"LIMITED_SAMPLE","sampledFrames":0}""",
            """{"status":"LIMITED_SAMPLE","sampledFrames":3,"requestedFrames":3}""",
            """{"status":"LIMITED_SAMPLE","requestedFrames":1}""",
            """{"status":null,"tags":[{"id":"GAME_HUD"}],"sampledFrames":1,"requestedFrames":3}""",
        )) {
            assertThrows(visual, ClassificationFormatException::class.java) {
                repo.previewRows(report(visual), listOf(row))
            }
            assertEquals(old.openTags, storage.load().classifications.getValue(id.mediaKey).openTags)
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun `completed short or legacy empty analysis may still replace old evidence`() = runBlocking {
        for (visual in listOf(
            """{"status":"ANALYZED","tags":[]}""",
            """{"sampledFrames":1,"requestedFrames":1,"status":"ANALYZED","tags":[]}""",
        )) {
            storage.save(original)
            val repo = ClassificationRepository(storage)
            val preview = repo.previewRows(report(visual), listOf(row))
            assertTrue(repo.applyRows(preview, listOf(row)))
            assertTrue(storage.load().classifications.getValue(id.mediaKey).openTags.isEmpty())
        }
    }

    @Test fun `legacy group only update still replaces scoped groups without removing open candidates`() = runBlocking {
        storage.save(original)
        val repo = ClassificationRepository(storage)
        val preview = repo.previewRows(report(scoped = true), listOf(row))
        assertTrue(repo.applyRows(preview, listOf(row)))
        val actual = storage.load().classifications.values.single()
        assertEquals(old.openTags, actual.openTags)
        assertEquals("face-group-0002", actual.personGroups.single().localId)
    }

    @Test fun `merged row budget checks cold disk and rechecks before a write`() = runBlocking {
        val repo = ClassificationRepository(storage)
        val inventory = listOf(row)
        val initial = repo.previewRows(report(), inventory)
        assertNull(initial.capacityLimit)
        assertFalse(file.exists())
        // A different operation filled the store after preview. The new report itself has just one row.
        file.bufferedWriter().use { out ->
            out.write("""{"schemaVersion":1,"classifications":[""")
            repeat(MAX_ROWS) { i ->
                if (i > 0) out.write(",")
                out.write("""{"uri":"old:$i","name":"b","path":"/b","size":1,"dateModified":1,"labels":[]}""")
            }
            out.write("""],"corrections":[]}""")
        }
        val size = file.length()
        val blocked = repo.previewRows(report(), inventory)
        assertEquals(ClassificationLimit.ROWS, blocked.capacityLimit)
        assertTrue(repo.state.value.classifications.isEmpty())
        val staging = File(file.path + ".new")
        assertFalse(staging.exists())
        for (preview in listOf(blocked, initial)) {
            try {
                repo.applyRows(preview, inventory)
                fail("expected overflow")
            } catch (e: ClassificationCapacityException) {
                assertEquals(ClassificationLimit.ROWS, e.limit)
            }
            assertFalse(staging.exists())
            assertEquals(size, file.length())
            assertFalse(repo.state.value.classifications.containsKey(id.mediaKey))
        }
    }

    @Test fun `correction limit reports a distinct failure even when refusing suggestions`() = runBlocking {
        val choices = (1..MAX_OPEN_LABEL_DECISIONS).map { OpenLabelDecision("tag $it", null) }.toSet()
        storage.save(original.updated(openLabelDecisions = mapOf(id to choices)))
        val repo = ClassificationRepository(storage).also { it.load() }
        val bytes = file.readBytes()
        val before = repo.state.value
        try {
            repo.reviewOpenLabel(id, "Lake", null)
            fail("expected decision capacity error")
        } catch (e: ClassificationCapacityException) {
            assertEquals(ClassificationLimit.DECISIONS, e.limit)
        }
        assertSame(before, repo.state.value)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun `a full decision row permits edits reopening and undo but not another candidate`() = runBlocking {
        val decisions = (1 until MAX_OPEN_LABEL_DECISIONS).map { OpenLabelDecision("tag $it", null) } +
            OpenLabelDecision("Lake", "Water")
        val imported = old.copy(openTags = old.openTags + OpenTag("New", 1))
        storage.save(original.updated(classifications = mapOf(id.mediaKey to imported),
            openLabelDecisions = mapOf(id to decisions.toSet())))
        val bytes = file.readBytes()
        val repo = ClassificationRepository(storage)
        val inventory = listOf(row)
        val review = checkNotNull(repo.openLabelReview(id, inventory))
        try {
            repo.changeOpenLabel(review, OpenLabelAction.Review("New", null), inventory)
            fail("Expected decision capacity error")
        } catch (e: ClassificationCapacityException) {
            assertEquals(ClassificationLimit.DECISIONS, e.limit)
        }
        assertArrayEquals(bytes, file.readBytes())
        val renamed = checkNotNull(repo.changeOpenLabel(review, OpenLabelAction.Edit("Water", "Sea"), inventory))
        assertEquals(setOf("Sea"), renamed.accepted)
        val reopened = checkNotNull(repo.changeOpenLabel(renamed, OpenLabelAction.Reopen("Lake"), inventory))
        assertEquals(MAX_OPEN_LABEL_DECISIONS - 1, reopened.decisions.size)
        val undone = checkNotNull(repo.changeOpenLabel(reopened, OpenLabelAction.Undo, inventory))
        assertEquals(MAX_OPEN_LABEL_DECISIONS, undone.decisions.size)
        assertEquals(renamed.decisions.toList(), storage.load().openLabelDecisions.getValue(id).toList())
    }

    @Test fun `oversized rename preserves disk state and the previous undo`() = runBlocking {
        // Fill v1 with same-width synthetic keys. Measure row overhead with the real writer.
        fun size(state: ClassificationState) = ByteArrayOutputStream().also {
            writeClassificationState(it, state)
        }.size()
        fun filler(n: Int, length: Int) = id.copy(mediaKey = "old:$n",
            stamp = id.stamp.copy(path = "/" + "山".repeat(length) + "/a.mp4"))
        val base = original.updated(openLabelDecisions = mapOf(id to setOf(OpenLabelDecision("Lake", "ABC"))))
        val bytes = size(base)
        val emptyCost = size(base.updated(corrections = base.corrections +
            (filler(10000, 1) to FixedLabelCorrection(old.labels)))) - bytes - 3
        val budget = 32 * 1024 * 1024 - bytes
        val fullCost = emptyCost + 8000 * 3
        val count = (budget - emptyCost - 3) / fullCost
        val last = (budget - count * fullCost - emptyCost) / 3
        val padding = (0..count).associate { n ->
            filler(10000 + n, if (n == count) last else 8000) to FixedLabelCorrection(old.labels)
        }
        storage.save(base.updated(corrections = base.corrections + padding))
        val repo = ClassificationRepository(storage)
        val rows = listOf(row)
        val review = checkNotNull(repo.openLabelReview(id, rows))
        val changed = checkNotNull(repo.changeOpenLabel(review, OpenLabelAction.Edit("ABC", "DEF"), rows))
        val before = repo.state.value
        val saved = file.readBytes()
        try {
            repo.changeOpenLabel(changed, OpenLabelAction.Edit("DEF", "湖".repeat(32)), rows)
            fail("Expected byte capacity error")
        } catch (e: ClassificationCapacityException) {
            assertEquals(ClassificationLimit.BYTES, e.limit)
        }
        assertSame(before, repo.state.value)
        assertArrayEquals(saved, file.readBytes())
        val undone = checkNotNull(repo.changeOpenLabel(changed, OpenLabelAction.Undo, rows))
        assertEquals(setOf("ABC"), undone.accepted)
        assertTrue(repo.state.value.matches(storage.load()))
    }

    @Test fun `capacity counts nested objects and actual multibyte serialization`() {
        val many = (1..MAX_OPEN_LABEL_DECISIONS).map { OpenLabelDecision("tag $it", null) }.toSet()
        val objectLimit = ClassificationState(openLabelDecisions = (1..4000).associate {
            id.copy(mediaKey = "id:$it") to many
        })
        assertEquals(ClassificationLimit.OBJECTS, assertThrows(ClassificationCapacityException::class.java) {
            checkClassificationCapacity(objectLimit)
        }.limit)
        val longPath = id.stamp.copy(path = "/" + "山".repeat(8100) + "/a.mp4")
        val bytesLimit = ClassificationState(corrections = (1..1400).associate {
            id.copy(mediaKey = "id:$it", stamp = longPath) to FixedLabelCorrection(setOf(ClassificationLabel.HD))
        })
        assertEquals(ClassificationLimit.BYTES, assertThrows(ClassificationCapacityException::class.java) {
            checkClassificationCapacity(bytesLimit)
        }.limit)
    }
}
