package com.example.reader.data.classification

import com.example.reader.data.classification.ClassificationLabel.*
import com.example.reader.data.classification.FixedLabelAction.Add
import com.example.reader.data.classification.FixedLabelAction.Exclude
import com.example.reader.data.classification.FixedLabelAction.Undo
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Paired with tools/test_classification_quality.py. Ground truth is synthetic, never model output. */
class ClassificationQualityTest {
    @get:Rule val temp = TemporaryFolder()
    private val inventory = listOf("clip01", "真人", "Gameplay", "动画与真人", "Live-Action", "动画", "旅行", "clip08", "录屏")
        .mapIndexed { i, name -> InventoryRow("test:${i + 1}", VideoStamp("$name.mp4", "/fixture/$name.mp4", 200, 100), true) }
    private fun id(n: Int) = checkNotNull(inventory[n - 1].identity())
    private fun report() = checkNotNull(javaClass.getResourceAsStream("/classification/quality-v1.json"))

    // The ninth item has no frames and is scored only for correct skipping.
    private val truth = listOf(
        setOf(ANIMATED_FRAME), setOf(LIVE_ACTION), setOf(GAMEPLAY, GAME_HUD),
        setOf(ANIMATION, LIVE_ACTION, ANIMATED_FRAME), setOf(LIVE_ACTION),
        setOf(GAMEPLAY, GAME_HUD), setOf(TRAVEL), setOf(ILLUSTRATION),
    )
    private data class Score(val correct: Int, val extra: Int, val missed: Int, val exact: Int)

    private fun score(
        state: ClassificationState,
        omit: Map<Int, ClassificationLabel> = emptyMap(),
    ): Score {
        var correct = 0
        var extra = 0
        var missed = 0
        var exact = 0
        truth.forEachIndexed { index, expected ->
            val n = index + 1
            val labels = checkNotNull(state.classificationFor(id(n))).labels
            val predicted = labels.filterTo(mutableSetOf()) { it != UNKNOWN && it != omit[n] }
            correct += predicted.intersect(expected).size
            extra += (predicted - expected).size
            missed += (expected - predicted).size
            if (predicted == expected) exact++
        }
        return Score(correct, extra, missed, exact)
    }

    @Test fun `single video corrections can fix missed labels or introduce false positives until undone`() = runBlocking {
        val storage = ClassificationStorage(File(temp.root, "synthetic.json"))
        val repo = ClassificationRepository(storage)
        suspend fun review(n: Int) = checkNotNull(repo.fixedLabelReview(id(n), inventory))
        suspend fun change(review: FixedLabelReview, action: FixedLabelAction) = checkNotNull(
            repo.changeFixedLabel(review, action, inventory, confirmUpgrade = action is Add && review.requiresUpgrade),
        )
        suspend fun ingest(expectedReviewTags: Int) {
            val preview = report().use { repo.previewRows(it, inventory) }
            assertEquals(8, preview.matchedCount)
            assertEquals(1, preview.skippedCount)
            assertEquals(0, preview.conflictCount)
            assertEquals(expectedReviewTags, preview.reviewVisualLabelCount)
            assertTrue(repo.applyRows(preview, inventory))
        }
        ingest(expectedReviewTags = 4)
        val initial = storage.load()
        assertNull(initial.classificationFor(id(9)))
        assertEquals(setOf(1, 8), (1..8).filter { UNKNOWN in initial.classificationFor(id(it))!!.labels }.toSet())
        assertEquals(setOf(LIVE_ACTION), initial.classificationFor(id(5))!!.labels)
        assertEquals(Score(11, 4, 1, 4), score(initial))
        // Exactly the fixed tags marked REVIEW in the shared report. Never change the production policy.
        val weak = mapOf(2 to ANIMATED_FRAME, 3 to GAME_HUD, 7 to ILLUSTRATION, 8 to ILLUSTRATION)
        assertEquals(Score(9, 2, 3, 5), score(initial, weak))
        assertEquals(setOf("纸伞"), initial.pendingOpenLabelsFor(id(1)))
        assertTrue(initial.openLabelsFor(id(1)).isEmpty())

        // Scripted, deliberately correct human actions. A real user can also make mistakes.
        for ((n, label) in mapOf(2 to ANIMATED_FRAME, 3 to ILLUSTRATION, 6 to ANIMATION, 7 to ILLUSTRATION)) {
            assertTrue(label in initial.classificationFor(id(n))!!.labels)
            change(review(n), Exclude(label)).close()
        }
        assertTrue(repo.reviewOpenLabel(id(1), "纸伞", "油纸伞"))
        assertTrue(repo.reviewOpenLabel(id(2), "夜景", null))
        assertTrue(repo.reviewOpenLabel(id(6), "小地图", "小地图"))
        val corrected = storage.load()
        assertEquals(Score(11, 0, 1, 7), score(corrected))
        assertEquals(setOf("油纸伞"), corrected.openLabelsFor(id(1)))
        assertTrue(corrected.pendingOpenLabelsFor(id(2)).isEmpty())
        assertTrue(corrected.openLabelsFor(id(2)).isEmpty())
        assertEquals(setOf("小地图"), corrected.openLabelsFor(id(6)))
        assertEquals(initial.classifications, corrected.classifications)
        val mistaken = change(review(3), Exclude(GAME_HUD))
        assertEquals(Score(10, 0, 2, 6), score(storage.load()))
        change(mistaken, Undo).close()
        assertTrue(corrected.matches(storage.load()))
        // The partial analysis on video 7 now keeps the existing visual evidence.
        ingest(expectedReviewTags = 3)
        assertTrue(corrected.matches(storage.load()))

        // Apply the same manual choice to the missing case, then to a different video by mistake.
        for ((n, expected) in listOf(6 to Score(12, 0, 0, 8), 7 to Score(11, 1, 1, 6))) {
            val added = change(review(n), Add(GAMEPLAY))
            val saved = storage.load()
            assertEquals(expected, score(saved))
            assertEquals(listOf(id(n)), saved.corrections.filterValues { it.added.isNotEmpty() }.keys.toList())
            assertEquals(initial.classifications, saved.classifications)
            change(added, Undo).close()
            val undone = storage.load()
            assertTrue(corrected.updated(schemaVersion = 2).matches(undone))
            assertEquals(Score(11, 0, 1, 7), score(undone))
        }
    }
}
