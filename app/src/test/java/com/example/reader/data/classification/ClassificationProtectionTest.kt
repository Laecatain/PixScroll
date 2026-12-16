package com.example.reader.data.classification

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
        corrections = mapOf(id to setOf(ClassificationLabel.GAME_HUD)),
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

    private val evidence = """"tags":[{"id":"ILLUSTRATION"}],"openTags":[{"name":"Beach","supportFrames":1}]"""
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
            assertTrue(repo.applyRows(preview, listOf(row)))
            val saved = storage.load()
            val actual = saved.classifications.values.single()
            assertEquals(setOf(ClassificationLabel.TRAVEL, ClassificationLabel.ILLUSTRATION), actual.labels)
            assertEquals("face-group-0002", actual.personGroups.single().localId)
            assertEquals(setOf("Beach"), saved.pendingOpenLabelsFor(id))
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
            id.copy(mediaKey = "id:$it", stamp = longPath) to setOf(ClassificationLabel.HD)
        })
        assertEquals(ClassificationLimit.BYTES, assertThrows(ClassificationCapacityException::class.java) {
            checkClassificationCapacity(bytesLimit)
        }.limit)
    }
}
