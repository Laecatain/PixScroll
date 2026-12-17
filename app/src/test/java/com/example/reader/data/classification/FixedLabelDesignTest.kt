package com.example.reader.data.classification

import com.example.reader.data.classification.ClassificationLabel.*
import com.example.reader.data.model.MediaItem
import com.example.reader.ui.classification.filterClassificationRows
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Compatibility probes for the original fixed label design. */
class FixedLabelDesignTest {
    @get:Rule val temp = TemporaryFolder()
    private val item = MediaItem(null, "a.mp4", "video/mp4", 200, 100, "/a.mp4")
    private val video = item.inventoryRow().copy(mediaKey = "test:1")
    private val id = video.identity()!!
    private val raw = VideoClassification(id, linkedSetOf(ANIMATION, GAME_HUD), emptySet())

    @Test fun `a same named open decision cannot fill the missing fixed filter`() {
        val state = ClassificationState(
            classifications = mapOf(id.mediaKey to raw),
            corrections = mapOf(id to FixedLabelCorrection(setOf(ANIMATION))),
            openLabelDecisions = mapOf(id to setOf(OpenLabelDecision("候选", GAMEPLAY.displayName))),
        )
        val row = state.classificationFor(id)!!
        fun matches(result: VideoClassification, fixed: Set<ClassificationLabel>) =
            filterClassificationRows(listOf(item to result), state, fixed, setOf(GAMEPLAY.displayName), null, "").size
        assertEquals(1, matches(row, setOf(GAME_HUD)))
        assertEquals(0, matches(row, setOf(GAME_HUD, GAMEPLAY)))
        val supplemented = state.updated(corrections = mapOf(id to FixedLabelCorrection(setOf(ANIMATION), setOf(GAMEPLAY))))
            .classificationFor(id)!!
        assertEquals(1, matches(supplemented, setOf(GAME_HUD, GAMEPLAY)))
        assertEquals(0, matches(supplemented, setOf(ANIMATION)))
        assertEquals(listOf(ANIMATION, GAME_HUD), state.classifications.getValue(id.mediaKey).labels.toList())
        assertEquals(setOf(GAME_HUD), state.classificationFor(id)!!.labels)
    }

    @Test fun `two independent maps can silently combine different owners during URI rotation`() {
        val first = id.copy(mediaKey = "test:old1")
        val second = id.copy(mediaKey = "test:old2")
        val current = InventoryIndex(listOf(video))
        val matched = mapOf(id.mediaKey to raw)
        val excluded = mapOf(first to setOf(GAMEPLAY))
        val added = mapOf(second to setOf(GAMEPLAY))
        assertEquals(setOf(id), rekeyCorrections(excluded, current, matched).keys)
        assertEquals(setOf(id), rekeyCorrections(added, current, matched).keys)

        // One identity row per owner lets the existing matcher see competing claims.
        val rows = mapOf(first to (setOf(GAMEPLAY) to emptySet<ClassificationLabel>()),
                         second to (emptySet<ClassificationLabel>() to setOf(GAMEPLAY)))
        assertEquals(rows, rekeyCorrections(rows, current, matched))
        val unique = mapOf(first to (setOf(ANIMATION) to setOf(GAMEPLAY)))
        assertEquals(mapOf(id to unique.getValue(first)), rekeyCorrections(unique, current, matched))
        val reused = video.copy(mediaKey = first.mediaKey, stamp = video.stamp.copy(size = 201))
        assertEquals(unique, rekeyCorrections(unique, InventoryIndex(listOf(video, reused)), matched))
        assertEquals(unique, rekeyCorrections(unique, current, emptyMap()))
    }

    @Test fun `v1 cannot silently lose a disguised addition on local load or backup`() {
        val file = temp.newFile()
        val storage = ClassificationStorage(file)
        val original = ClassificationState(corrections = mapOf(id to FixedLabelCorrection(setOf(ANIMATION))))
        storage.save(original)
        val plain = file.readText()
        val extended = plain.replace(""""labels":["ANIMATION"]""", """"labels":["ANIMATION"],"addedLabels":["GAMEPLAY"]""")
        assertNotEquals(plain, extended)
        file.writeText(extended)
        assertThrows(ClassificationFormatException::class.java) {
            ClassificationJson(extended.byteInputStream()).readSnapshot()
        }
        assertThrows(ClassificationFormatException::class.java) { storage.load() }
        assertEquals(extended, file.readText())
    }

    @Test fun `two different local correction rows conflict even when both are orphaned`() {
        val local = ClassificationState(corrections = mapOf(id to FixedLabelCorrection(linkedSetOf(ANIMATION, TRAVEL))))
        val backup = local.updated(corrections = mapOf(id to FixedLabelCorrection(linkedSetOf(TRAVEL, ANIMATION))))
        val file = temp.newFile()
        ClassificationStorage(file).save(backup)
        fun plan(base: ClassificationState) = file.inputStream().use {
            planClassificationRestore(base, ClassificationJson(it))
        }
        val conflict = plan(local)
        assertEquals(1, conflict.conflictCount)
        assertEquals(0, conflict.addedCount)
        assertTrue(local.matches(conflict.state))
        val missing = plan(ClassificationState())
        assertEquals(1, missing.addedCount)
        assertTrue(backup.matches(missing.state))
        assertNull(missing.state.classificationFor(id))
    }
}
