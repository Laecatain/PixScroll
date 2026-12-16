package com.example.reader.data.classification

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenLabelReferenceTest {
    private val inventory = (1..4).map {
        InventoryRow("test:$it", VideoStamp("clip.mp4", "/dir$it/clip.mp4", 100, 10), true)
    }
    private val ids = inventory.map { checkNotNull(it.identity()) }
    private val current = ids.first()
    private val source = "Night Lights"
    private val target = "City Lights"

    private fun baseline() = ClassificationState(
        classifications = ids.associate { id ->
            id.mediaKey to VideoClassification(id, emptySet(), emptySet(), setOf(OpenTag(source, 256)))
        },
        openLabelDecisions = mapOf(
            ids[1] to setOf(OpenLabelDecision(source, target)),
            ids[2] to setOf(OpenLabelDecision("NIGHT LIGHTS", target)),
        ),
    )

    private fun ClassificationState.decide(id: VideoIdentity, from: String, to: String?) =
        updated(openLabelDecisions = openLabelDecisions + (id to setOf(OpenLabelDecision(from, to))))

    private fun ClassificationState.withTags(id: VideoIdentity, vararg names: String): ClassificationState {
        val row = classifications.getValue(id.mediaKey).copy(openTags = names.map { OpenTag(it, 1) }.toSet())
        return updated(classifications = classifications + (id.mediaKey to row))
    }

    private fun ClassificationState.reference(rows: List<InventoryRow> = inventory, name: String = source) =
        openLabelReference(current, name, rows)

    private fun assertReference(result: OpenLabelReference?, count: Int = 2) {
        assertEquals(target, result?.name)
        assertEquals(count, result?.count)
    }

    @Test fun `normalized direct edits count distinct videos without altering the current candidate`() {
        val state = baseline()
        assertReference(state.reference(inventory.reversed(), "  Ｎｉｇｈｔ　 LIGHTS  "))
        assertReference(state.decide(ids[3], source, target).reference(), 3)
        // A second source merged into the same name in one video contributes no extra evidence.
        val merged = state.withTags(ids[1], source, "Scene").updated(
            openLabelDecisions = state.openLabelDecisions + (ids[1] to linkedSetOf(
                OpenLabelDecision(source, target), OpenLabelDecision("Scene", target),
            )),
        )
        assertReference(merged.reference())
        assertNull(merged.reference(inventory.take(2)))
        assertTrue(state.matches(baseline()))
        assertEquals(setOf(source), state.pendingOpenLabelsFor(current))
        assertTrue(state.openLabelsFor(current).isEmpty())
    }

    @Test fun `only a pending term on the exact visible current video can be queried`() {
        val state = baseline()
        assertNull(state.reference(name = "<bad>"))
        assertNull(state.withTags(current, "Unrelated").reference())
        assertNull(state.decide(current, source, null).reference())
        assertNull(state.decide(current, source, "Local").reference())
        val others = inventory.drop(1)
        assertNull(state.reference(others))
        assertNull(state.reference(inventory + inventory.first()))
        assertNull(state.reference(others + inventory.first().copy(stamp = current.stamp.copy(size = 101))))
        assertNull(state.reference(others + inventory.first().copy(mediaKey = "rotated")))
    }

    @Test fun `a single eligible disagreement defeats a majority including spelling and unchanged keys`() {
        for (alternative in listOf(null, source, "night lights", "Other", "CITY LIGHTS")) {
            val state = baseline().decide(ids[3], source, alternative)
            assertNull(state.reference())
            assertNull(state.reference(inventory.reversed()))
            assertReference(state.reference(inventory.dropLast(1)))
        }
        assertNull(baseline().decide(ids[1], source, source).decide(ids[2], source, source).reference())
    }

    @Test fun `invisible orphaned missing or replaced evidence cannot vote or veto`() {
        val state = baseline()
        val second = ids[2]
        assertNull(state.updated(classifications = state.classifications - second.mediaKey).reference())
        assertNull(state.withTags(second, "Unrelated").reference())
        val stale = state.decide(ids[3], source, null)
        assertReference(stale.updated(classifications = stale.classifications - ids[3].mediaKey).reference())
        assertReference(stale.withTags(ids[3], "Unrelated").reference())
        val row = inventory[2]
        for (changed in listOf(
            row.copy(mediaKey = "rotated"), row.copy(stamp = row.stamp.copy(dateModified = 11)),
            row.copy(stamp = row.stamp.copy(size = 0)), row.copy(isVideo = false),
        )) {
            assertNull(state.reference(inventory - row + changed))
        }
    }

    @Test fun `duplicate keys and identical stamps disqualify all affected sources`() {
        val state = baseline()
        val row = inventory[2]
        for (duplicate in listOf(
            row, row.copy(stamp = row.stamp.copy(size = 101)),
            row.copy(mediaKey = "copy"), row.copy(mediaKey = null),
        )) {
            assertNull(state.reference(inventory + duplicate))
        }
        val other = ids[3]
        // Both copies carry decisions. Counting even one of them would make two votes.
        for (stamp in listOf(current.stamp, row.stamp)) {
            val clone = other.copy(stamp = stamp)
            val copy = state.classifications.getValue(other.mediaKey).copy(identity = clone)
            val rows = inventory.dropLast(1) + inventory.last().copy(stamp = stamp)
            val copied = state.updated(classifications = state.classifications + (clone.mediaKey to copy))
                .decide(clone, source, target)
            if (stamp == current.stamp) {
                assertNull(copied.reference(rows - row))
            } else {
                assertNull(copied.reference(rows))
            }
        }
    }

    @Test fun `never suggest merging with a current candidate or a historical source or accepted name`() {
        val state = baseline()
        assertNull(state.withTags(current, source, "CITY LIGHTS").reference())
        assertNull(state.decide(current, "City lights", null).reference())
        assertNull(state.decide(current, "Other", "city lights").reference())
        assertReference(state.decide(current, "Other", "Local").reference())
    }

    @Test fun `an interrupted count source pass or chain check cannot return a partial consensus`() {
        val state = baseline()
        for (stop in 1..3) {
            var checks = 0
            assertThrows(CancellationException::class.java) {
                state.openLabelReference(current, source, inventory) {
                    if (++checks == stop) throw CancellationException()
                }
            }
            assertEquals(stop, checks)
            assertTrue(state.matches(baseline()))
        }
    }

    @Test fun `only live onward renames block a direct suggestion including cycles`() {
        val other = ids[3]
        val state = baseline().withTags(other, "CITY LIGHTS")
        for (next in listOf("Skyline", "night lights")) {
            val chain = state.decide(other, target, next)
            assertNull(chain.reference())
            assertReference(chain.reference(inventory.dropLast(1)))
            assertReference(chain.withTags(other, "Unrelated").reference())
        }
        assertReference(state.decide(other, target, target).reference())
    }
}
