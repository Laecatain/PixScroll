package com.example.reader.ui.classification

import com.example.reader.data.classification.ClassificationLabel.*
import com.example.reader.data.classification.ClassificationRepository
import com.example.reader.data.classification.ClassificationState
import com.example.reader.data.classification.ClassificationStorage
import com.example.reader.data.classification.FixedLabelAction.*
import com.example.reader.data.classification.FixedLabelCorrection
import com.example.reader.data.classification.InventoryRow
import com.example.reader.data.classification.VideoClassification
import com.example.reader.data.classification.VideoStamp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercise the dialog's confirmation policy without an Android runtime. */
class FixedLabelConfirmationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `manual changes and deleting the last decision always need confirmation`() = runBlocking {
        val row = InventoryRow("test:1", VideoStamp("a.mp4", "/a.mp4", 200, 1), true)
        val id = row.identity()!!
        val inventory = listOf(row)
        val disk = ClassificationStorage(temp.newFile())
        val state = ClassificationState(classifications = mapOf(
            id.mediaKey to VideoClassification(id, setOf(HD, GAMEPLAY), emptySet()),
        ))
        disk.save(state)
        val repo = ClassificationRepository(disk)
        val initial = checkNotNull(repo.fixedLabelReview(id, inventory))
        assertTrue(initial.needsConfirmation(Add(ANIMATION)))
        assertFalse(initial.needsConfirmation(Exclude(HD)))
        val excluded = checkNotNull(repo.changeFixedLabel(initial, Exclude(HD), inventory))
        assertTrue(excluded.needsConfirmation(Restore(HD)))
        assertTrue(excluded.needsConfirmation(Undo))
        val added = checkNotNull(repo.changeFixedLabel(excluded, Add(ANIMATION), inventory, confirmUpgrade = true))
        assertTrue(added.needsConfirmation(Add(LIVE_ACTION)))
        assertTrue(added.needsConfirmation(Remove(ANIMATION)))
        assertFalse(added.needsConfirmation(Restore(HD)))
        assertFalse(added.needsConfirmation(Undo))
        added.close()

        disk.save(state.updated(corrections = mapOf(id to FixedLabelCorrection(setOf(TRAVEL), setOf(GAMEPLAY)))))
        val both = checkNotNull(ClassificationRepository(disk).fixedLabelReview(id, inventory))
        assertFalse(both.removesRow(Exclude(GAMEPLAY)))
        assertTrue(both.needsConfirmation(Exclude(GAMEPLAY)))
        assertTrue(both.needsConfirmation(Remove(GAMEPLAY)))
    }
}
