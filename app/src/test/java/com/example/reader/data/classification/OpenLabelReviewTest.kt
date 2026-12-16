package com.example.reader.data.classification

import com.example.reader.data.classification.OpenLabelAction.Edit
import com.example.reader.data.classification.OpenLabelAction.Reopen
import com.example.reader.data.classification.OpenLabelAction.Review
import com.example.reader.data.classification.OpenLabelAction.Undo
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenLabelReviewTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "review.json") }
    private val disk by lazy { ClassificationStorage(file) }
    private val inventory = (1..3).map {
        InventoryRow("test:$it", VideoStamp("clip.mp4", "/dir$it/clip.mp4", 100, 10), true)
    }
    private val ids = inventory.map { checkNotNull(it.identity()) }
    private val id = ids.first()
    private val tags = linkedSetOf(OpenTag("Lights", 2), OpenTag("Set", 1), OpenTag("Stage", 3), OpenTag("Mist", 1))

    private fun seed(decisions: Map<VideoIdentity, Set<OpenLabelDecision>> = emptyMap()): ClassificationRepository {
        disk.save(ClassificationState(
            classifications = ids.associate { it.mediaKey to VideoClassification(it, setOf(ClassificationLabel.HD), emptySet(), tags) },
            personCorrections = mapOf(id to emptySet()),
            openLabelDecisions = decisions,
        ))
        return ClassificationRepository(disk)
    }

    private suspend fun ClassificationRepository.open(target: VideoIdentity = id) =
        checkNotNull(openLabelReview(target, inventory))

    private suspend fun ClassificationRepository.change(review: OpenLabelReview, action: OpenLabelAction): OpenLabelReview {
        val next = checkNotNull(changeOpenLabel(review, action, inventory))
        assertNotSame(review, next)
        assertEquals(action != Undo, next.canUndo)
        assertTrue(state.value.matches(disk.load()))
        return next
    }

    @Test fun `repeat naming across cold sessions depends on visible evidence not the number of restarts`() = runBlocking {
        val rows = (1..12).map { i ->
            InventoryRow("test:$i", VideoStamp("clip.mp4", "/batch$i/clip.mp4", 100, 10), true)
        }
        val initial = ClassificationState(classifications = rows.associate { row ->
            val identity = checkNotNull(row.identity())
            identity.mediaKey to VideoClassification(identity, emptySet(), emptySet(), setOf(OpenTag("灯光", 2)))
        })
        suspend fun countReferences(batchSize: Int, retainVisibility: Boolean): Int {
            disk.save(initial)
            var hits = 0
            for (batch in rows.chunked(batchSize)) {
                val repo = ClassificationRepository(disk)
                val visible = if (retainVisibility) rows else batch
                for (row in batch) {
                    val current = checkNotNull(repo.openLabelReview(checkNotNull(row.identity()), visible))
                    val result = checkNotNull(repo.lookupOpenLabel(current, "灯光", visible))
                    result.reference?.let {
                        assertEquals("舞美", it.name)
                        hits++
                    }
                    // The same explicit choice is made even if the user has to type it.
                    val choice = Review("灯光", "舞美", result.takeIf { it.reference != null })
                    checkNotNull(repo.changeOpenLabel(current, choice, visible)).close()
                }
            }
            val saved = disk.load()
            assertEquals(12, saved.openLabelDecisions.size)
            assertTrue(saved.openLabelDecisions.values.all { it == setOf(OpenLabelDecision("灯光", "舞美")) })
            return hits
        }
        assertEquals(10, countReferences(12, retainVisibility = true))
        assertEquals(10, countReferences(2, retainVisibility = true))
        assertEquals(4, countReferences(3, retainVisibility = false))
        assertEquals(0, countReferences(2, retainVisibility = false))
    }

    @Test fun `reference is read only and explicit acceptance changes one video with normal undo`() = runBlocking {
        val repo = seed(ids.drop(1).associateWith { setOf(OpenLabelDecision("Lights", "Scenery")) })
        val original = file.readBytes()
        val review = repo.open()
        val before = repo.state.value
        val lookup = checkNotNull(repo.lookupOpenLabel(review, "Lights", inventory))
        assertEquals("Scenery", lookup.reference?.name)
        assertEquals(2, lookup.reference?.count)
        assertFalse(review.canUndo)
        assertSame(before, repo.state.value)
        assertArrayEquals(original, file.readBytes())

        val confirmed = checkNotNull(repo.changeOpenLabel(review, Review("Lights", "Scenery", lookup), inventory.reversed()))
        assertEquals(setOf("Scenery"), confirmed.accepted)
        assertTrue(confirmed.canUndo)
        assertTrue(before.updated(openLabelDecisions = before.openLabelDecisions +
            (id to setOf(OpenLabelDecision("Lights", "Scenery")))).matches(disk.load()))
        assertNull(repo.lookupOpenLabel(review, "Lights", inventory))
        val undone = repo.change(confirmed, Undo)
        assertArrayEquals(original, file.readBytes())
        assertNull(repo.changeOpenLabel(undone, Review("Lights", "Scenery", lookup), inventory))
    }

    @Test fun `changed visibility media notification and stale confirmation cannot reuse a reference`() = runBlocking {
        val repo = seed(ids.drop(1).associateWith { setOf(OpenLabelDecision("Lights", "Scenery")) })
        val review = repo.open()
        val original = file.readBytes()
        val found = checkNotNull(repo.lookupOpenLabel(review, "Lights", inventory))
        val use = Review("Lights", "Scenery", found)
        val reduced = inventory.dropLast(1)
        assertNull(checkNotNull(repo.lookupOpenLabel(review, "Lights", reduced)).reference)
        assertNull(repo.changeOpenLabel(review, use, reduced))
        assertNull(repo.changeOpenLabel(review, use, reduced + inventory[1]))
        assertNull(repo.changeOpenLabel(review, use, reduced + inventory.last().copy(stamp = ids.last().stamp.copy(size = 8))))
        assertNull(repo.changeOpenLabel(review, Review("Set", "Scenery", found), inventory))
        assertNull(repo.changeOpenLabel(review, Review("Lights", "Other", found), inventory))
        assertNull(repo.changeOpenLabel(repo.open(), use, inventory))
        val x = inventory[1].copy(mediaKey = "x", stamp = ids[1].stamp.copy(size = 111))
        val y = inventory[2].copy(mediaKey = "y", stamp = ids[2].stamp.copy(size = 222))
        val repeated = checkNotNull(repo.lookupOpenLabel(review, "Lights", inventory + listOf(x, x, y)))
        assertEquals(2, repeated.reference?.count)
        assertNull(repo.changeOpenLabel(review, Review("Lights", "Scenery", repeated), inventory + listOf(x, y, y)))
        found.invalidate()
        assertNull(repo.changeOpenLabel(review, use, inventory))
        assertArrayEquals(original, file.readBytes())
        val recent = checkNotNull(repo.lookupOpenLabel(review, "Lights", inventory))
        repo.change(repo.open(ids.last()), Edit("Scenery", null))
        val newer = file.readBytes()
        assertNull(repo.changeOpenLabel(review, Review("Lights", "Scenery", recent), inventory))
        assertNull(repo.lookupOpenLabel(review, "Lights", inventory))
        assertNull(checkNotNull(repo.lookupOpenLabel(repo.open(), "Lights", inventory)).reference)
        assertArrayEquals(newer, file.readBytes())
    }

    @Test fun `merge rename and removal each undo the entire affected set in order`() = runBlocking {
        val repo = seed(mapOf(id to linkedSetOf(
            OpenLabelDecision("Lights", "Lighting"), OpenLabelDecision("Mist", null), OpenLabelDecision("Set", "Stage"),
        )))
        val original = file.readBytes()
        val first = repo.open()
        val merge = Edit("Lighting", "Stage")
        val merged = repo.change(first, merge)
        assertEquals(setOf("Stage"), repo.state.value.openLabelsFor(id))
        assertSame(merged, repo.changeOpenLabel(merged, Edit("Stage", "Stage"), inventory))
        val undone = repo.change(merged, Undo)
        assertArrayEquals(original, file.readBytes())
        assertNull(repo.changeOpenLabel(first, merge, inventory))
        assertNull(repo.changeOpenLabel(merged, Undo, inventory))
        assertNull(repo.changeOpenLabel(undone, Undo, inventory))

        var current = repo.change(undone, merge)
        val combined = file.readBytes()
        for (target in listOf("Scenery", null)) {
            val edited = repo.change(current, Edit("STAGE", target))
            assertEquals(listOf(target, null, target), disk.load().openLabelDecisions.getValue(id).map { it.acceptedName })
            assertEquals(setOf("Stage"), repo.state.value.pendingOpenLabelsFor(id))
            current = repo.change(edited, Undo)
            assertArrayEquals(combined, file.readBytes())
        }
    }

    @Test fun `reopening one source preserves its alias sibling and an independent same name suggestion`() = runBlocking {
        val repo = seed(mapOf(id to linkedSetOf(
            OpenLabelDecision("Lights", "Stage"), OpenLabelDecision("Set", "stage"), OpenLabelDecision("Mist", null),
        )))
        val original = file.readBytes()
        val reopened = repo.change(repo.open(), Reopen("LIGHTS"))
        val state = repo.state.value
        assertEquals(setOf("stage"), state.openLabelsFor(id))
        assertEquals(listOf("Lights", "Stage"), state.pendingOpenLabelsFor(id).toList())
        assertEquals(listOf("Set", "Mist"), state.openLabelDecisions.getValue(id).map { it.candidate })
        assertEquals(tags.map { it.name }, state.pendingOpenLabelsFor(ids[1]).toList())
        val restored = repo.change(reopened, Undo)
        assertArrayEquals(original, file.readBytes())

        val reconsider = repo.change(restored, Reopen("Mist"))
        assertEquals(setOf("Stage", "Mist"), repo.state.value.pendingOpenLabelsFor(id))
        val rejected = repo.change(reconsider, Review("Stage", null))
        val before = file.readBytes()
        assertNull(repo.changeOpenLabel(rejected, Review("Stage", "Other"), inventory))
        assertArrayEquals(before, file.readBytes())
        assertEquals(setOf("Stage"), repo.state.value.openLabelsFor(id))
        assertEquals(setOf("Mist"), repo.state.value.pendingOpenLabelsFor(id))
    }

    @Test fun `missing candidates and orphan decisions never create pending suggestions`() = runBlocking {
        val orphan = inventory.first().copy(mediaKey = "old")
        val missing = linkedSetOf(OpenLabelDecision("Former", "History"), OpenLabelDecision("Mist", "History"))
        val repo = seed(mapOf(id to missing, checkNotNull(orphan.identity()) to missing))
        val before = file.readBytes()
        assertNull(repo.openLabelReview(checkNotNull(orphan.identity()), listOf(orphan)))
        val review = repo.open()
        assertFalse(review.canReopen(review.decisions.first()))
        assertNull(repo.changeOpenLabel(review, Reopen("Former"), inventory))
        assertEquals(setOf("History"), repo.state.value.openLabelsFor(id))
        assertFalse("Former" in repo.state.value.pendingOpenLabelsFor(id))
        assertArrayEquals(before, file.readBytes())
        val renamed = repo.change(review, Edit("History", "Shared"))
        assertEquals(listOf("Shared", "Shared"), renamed.decisions.map { it.acceptedName })
        repo.change(renamed, Undo)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun `undo reinserts a deleted first middle or last row at its original position`() = runBlocking {
        val ordered = listOf(ids[2], id, ids[1])
        val repo = seed(ordered.associateWith { setOf(OpenLabelDecision("Mist", null)) })
        val before = file.readBytes()
        for (target in ordered) {
            val removed = repo.change(repo.open(target), Reopen("Mist"))
            assertEquals(ordered - target, disk.load().openLabelDecisions.keys.toList())
            repo.change(removed, Undo)
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun `first acceptance or rejection can undo to an absent row and no op edits create no undo`() = runBlocking {
        val repo = seed()
        val before = file.readBytes()
        for (target in listOf("  Ｓｔａｇｅ ", null)) {
            val reviewed = repo.change(repo.open(), Review("lights", target))
            val fresh = ClassificationRepository(disk)
            val opened = fresh.open()
            assertFalse(opened.canUndo)
            if (target != null) {
                assertEquals(setOf("Stage"), fresh.state.value.openLabelsFor(id))
                assertSame(opened, fresh.changeOpenLabel(opened, Edit("Stage", "Stage"), inventory))
                assertFalse(opened.canUndo)
            }
            repo.change(reviewed, Undo)
            assertTrue(disk.load().openLabelDecisions.isEmpty())
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun `foreign repository closed session and intervening write invalidate edits and undo`() = runBlocking {
        val repo = seed()
        val original = repo.open()
        val foreign = ClassificationRepository(disk).also { it.load() }
        assertNull(foreign.changeOpenLabel(original, Review("Lights", null), inventory))
        val edited = repo.change(original, Review("Lights", "Stage"))
        val bytes = file.readBytes()
        assertNull(foreign.changeOpenLabel(edited, Undo, inventory))
        original.close()
        assertFalse(edited.canUndo)
        assertNull(repo.changeOpenLabel(edited, Undo, inventory))
        assertNull(repo.changeOpenLabel(edited, Edit("Stage", null), inventory))
        assertArrayEquals(bytes, file.readBytes())

        val latest = repo.change(repo.open(), Review("Mist", null))
        repo.setExcluded(ids[1], ClassificationLabel.HD, true)
        val changed = file.readBytes()
        assertNull(repo.changeOpenLabel(latest, Undo, inventory))
        assertNull(repo.changeOpenLabel(latest, Reopen("Mist"), inventory))
        assertArrayEquals(changed, file.readBytes())
    }

    @Test fun `opening editing and undo require the exact currently visible unique URI`() = runBlocking {
        val row = inventory.first()
        val reused = row.copy(stamp = row.stamp.copy(size = 999))
        val rotated = row.copy(mediaKey = "new")
        for (invalid in listOf(emptyList(), listOf(rotated), listOf(reused, rotated), listOf(row, reused), listOf(row, row))) {
            val repo = seed()
            val before = file.readBytes()
            assertNull(repo.openLabelReview(id, invalid))
            assertNull(repo.changeOpenLabel(repo.open(), Review("Lights", "Stage"), invalid))
            assertArrayEquals(before, file.readBytes())
            val review = repo.change(repo.open(), Review("Set", null))
            val edited = file.readBytes()
            assertNull(repo.changeOpenLabel(review, Undo, invalid))
            assertNull(repo.changeOpenLabel(review, Undo, inventory))
            assertArrayEquals(edited, file.readBytes())
        }
    }
}
