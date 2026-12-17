package com.example.reader.data.classification

import com.example.reader.data.classification.ClassificationLabel.*
import com.example.reader.data.classification.FixedLabelAction.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FixedLabelReviewTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "fixed.json") }
    private val disk by lazy { ClassificationStorage(file) }
    private val inventory = (1..3).map {
        InventoryRow("test:$it", VideoStamp("clip.mp4", "/dir$it/clip.mp4", 200, 100), true)
    }
    private val ids = inventory.map { checkNotNull(it.identity()) }
    private val id = ids.first()
    private val forms = setOf(ANIMATION, LIVE_ACTION, GAMEPLAY, CGI_3D, SCREEN_RECORDING, STREAM_CLIP, MUSIC_VIDEO)

    private fun seed(rows: Map<VideoIdentity, FixedLabelCorrection> = emptyMap()): ClassificationRepository {
        val raw = linkedSetOf(UNKNOWN, HD)
        disk.save(ClassificationState(
            classifications = ids.associate { it.mediaKey to VideoClassification(it, raw, emptySet()) },
            corrections = rows,
            personCorrections = mapOf(id to emptySet()),
            openLabelDecisions = mapOf(id to setOf(OpenLabelDecision("候选", GAMEPLAY.displayName))),
        ))
        return ClassificationRepository(disk)
    }

    private suspend fun ClassificationRepository.open(target: VideoIdentity = id) =
        checkNotNull(fixedLabelReview(target, inventory))

    private suspend fun ClassificationRepository.change(
        review: FixedLabelReview, action: FixedLabelAction, confirm: Boolean = false,
    ): FixedLabelReview {
        val next = checkNotNull(changeFixedLabel(review, action, inventory, confirmUpgrade = confirm))
        assertNotSame(review, next)
        assertEquals(review.identity, next.identity)
        assertEquals(action != Undo, next.canUndo)
        val saved = disk.load()
        assertTrue(state.value.matches(saved))
        assertEquals(saved.classificationFor(next.identity)!!.labels.toList(), next.effective.toList())
        assertEquals(saved.corrections[next.identity]?.added.orEmpty().toList(), next.added.toList())
        assertEquals(saved.corrections[next.identity]?.excluded.orEmpty().toList(), next.excluded.toList())
        return next
    }

    @Test fun `only confirmed additions upgrade and undo restores unknown without downgrading`() = runBlocking {
        val repo = seed()
        val review = repo.open()
        val original = repo.state.value
        val bytes = file.readBytes()
        assertTrue(review.requiresUpgrade)
        assertEquals(forms, review.availableToAdd)
        assertFalse(review.canUndo)
        assertNull(repo.changeFixedLabel(review, Add(GAMEPLAY), inventory))
        for (label in ClassificationLabel.entries - forms) {
            assertNull(repo.changeFixedLabel(review, Add(label), inventory, confirmUpgrade = true))
        }
        for (action in listOf(Remove(GAMEPLAY), Restore(HD), Exclude(GAMEPLAY), Undo)) {
            assertNull(repo.changeFixedLabel(review, action, inventory))
        }
        assertSame(original, repo.state.value)
        assertArrayEquals(bytes, file.readBytes())

        val added = repo.change(review, Add(GAMEPLAY), confirm = true)
        assertFalse(added.requiresUpgrade)
        assertEquals(listOf(UNKNOWN, HD), added.imported.toList())
        assertEquals(listOf(HD, GAMEPLAY), added.effective.toList())
        assertEquals(forms - GAMEPLAY, added.availableToAdd)
        assertTrue(added.removesRow(Undo))
        assertTrue(added.removesRow(Remove(GAMEPLAY)))
        assertNull(repo.changeFixedLabel(added, Add(GAMEPLAY), inventory))
        assertNull(repo.changeFixedLabel(added, Exclude(GAMEPLAY), inventory))
        assertFalse(ClassificationRepository(disk).open().canUndo)
        val undone = repo.change(added, Undo)
        assertTrue(original.updated(schemaVersion = 2).matches(disk.load()))
        assertEquals(listOf(UNKNOWN, HD), undone.effective.toList())
        assertFalse(undone.requiresUpgrade)
        assertNull(repo.changeFixedLabel(undone, Undo, inventory))
        assertNull(repo.changeFixedLabel(added, Undo, inventory))
        assertNull(repo.changeFixedLabel(review, Add(GAMEPLAY), inventory, confirmUpgrade = true))
        val first = repo.change(undone, Add(ANIMATION))
        val both = repo.change(first, Add(LIVE_ACTION))
        assertEquals(listOf(HD, ANIMATION, LIVE_ACTION), both.effective.toList())
        val single = repo.change(both, Undo)
        assertEquals(setOf(ANIMATION), single.added)
        assertNull(repo.changeFixedLabel(single, Undo, inventory))
        val removed = repo.change(single, Remove(ANIMATION))
        assertEquals(listOf(UNKNOWN, HD), removed.effective.toList())
        assertTrue(disk.load().corrections.isEmpty())
        assertEquals(setOf(UNKNOWN, HD), disk.load().classificationFor(ids[1])!!.labels)
    }

    @Test fun `historical exclusions can be restored or replaced atomically and undo keeps both orders`() = runBlocking {
        val previous = FixedLabelCorrection(linkedSetOf(HD, GAMEPLAY, TRAVEL), linkedSetOf(LIVE_ACTION, ANIMATION))
        val repo = seed(mapOf(id to previous))
        val before = file.readBytes()
        val review = repo.open()
        assertTrue(GAMEPLAY in review.availableToAdd)
        assertNull(repo.changeFixedLabel(review, Exclude(HD), inventory))
        assertFalse(review.removesRow(Restore(GAMEPLAY)))
        val restored = repo.change(review, Restore(GAMEPLAY))
        assertEquals(listOf(HD, TRAVEL), restored.excluded.toList())
        assertEquals(previous.added, restored.added)
        val switched = repo.change(repo.change(restored, Undo), Add(GAMEPLAY))
        assertEquals(listOf(HD, TRAVEL), switched.excluded.toList())
        assertEquals(listOf(LIVE_ACTION, ANIMATION, GAMEPLAY), switched.added.toList())
        repo.change(switched, Undo)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun `reimported automatic label stays after removal or can be excluded in one step`() = runBlocking {
        val repo = seed()
        val added = repo.change(repo.open(), Add(GAMEPLAY), confirm = true)
        val input = """{"schemaVersion":1,"results":[{"mediaKey":"test:1","name":"clip.mp4",
            "path":"/dir1/clip.mp4","size":200,"dateModified":100,"labels":[{"id":"GAMEPLAY"}]}]}"""
        assertTrue(repo.applyRows(repo.previewRows(input.byteInputStream(), inventory), inventory))
        assertNull(repo.changeFixedLabel(added, Undo, inventory))
        val both = repo.open()
        assertEquals(setOf(GAMEPLAY), both.imported)
        assertEquals(both.imported, both.added)
        assertFalse(both.removesRow(Exclude(GAMEPLAY)))
        val before = file.readBytes()
        val automatic = repo.change(both, Remove(GAMEPLAY))
        assertEquals(setOf(GAMEPLAY), automatic.effective)
        assertFalse(id in disk.load().corrections)
        assertNull(repo.changeFixedLabel(automatic, Add(GAMEPLAY), inventory))
        val excluded = repo.change(repo.change(automatic, Undo), Exclude(GAMEPLAY))
        assertTrue(excluded.effective.isEmpty() && excluded.added.isEmpty())
        assertEquals(setOf(GAMEPLAY), excluded.excluded)
        assertFalse(GAMEPLAY in excluded.availableToAdd)
        assertNull(repo.changeFixedLabel(excluded, Add(GAMEPLAY), inventory))
        assertTrue(excluded.removesRow(Restore(GAMEPLAY)))
        repo.change(excluded, Undo)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun `deleting the first middle or last correction restores the original map position on undo`() = runBlocking {
        val order = listOf(ids[2], id, ids[1])
        val repo = seed(order.associateWith { FixedLabelCorrection(setOf(HD)) })
        val bytes = file.readBytes()
        for (target in order) {
            val review = repo.open(target)
            assertTrue(review.removesRow(Restore(HD)))
            val removed = repo.change(review, Restore(HD))
            assertEquals(order - target, disk.load().corrections.keys.toList())
            repo.change(removed, Undo)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test fun `opening editing and undo all require a visible unique URI and exact imported identity`() = runBlocking {
        val row = inventory.first()
        val reused = row.copy(stamp = row.stamp.copy(dateModified = 999))
        val moved = row.copy(mediaKey = "other")
        val repo = seed(mapOf(checkNotNull(moved.identity()) to FixedLabelCorrection(setOf(HD))))
        for (orphan in listOf(moved, reused)) {
            assertNull(repo.fixedLabelReview(checkNotNull(orphan.identity()), listOf(orphan)))
        }
        for (bad in listOf(
            emptyList(), listOf(moved), listOf(reused, moved), listOf(row.copy(isVideo = false)),
            listOf(row, row), listOf(row, reused),
        )) {
            val before = file.readBytes()
            assertNull(repo.fixedLabelReview(id, bad))
            assertNull(repo.changeFixedLabel(repo.open(), Add(ANIMATION), bad, confirmUpgrade = true))
            assertNull(repo.changeFixedLabel(repo.open(), Exclude(HD), bad))
            assertArrayEquals(before, file.readBytes())
            val edited = repo.change(repo.open(), Exclude(HD))
            val bytes = file.readBytes()
            assertNull(repo.changeFixedLabel(edited, Restore(HD), bad))
            assertArrayEquals(bytes, file.readBytes())
            val another = repo.change(repo.open(), Restore(HD))
            assertNull(repo.changeFixedLabel(another, Undo, bad))
            assertNull(repo.changeFixedLabel(another, Undo, inventory))
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun `repository ownership close and intervening revisions invalidate stale actions`() = runBlocking {
        val repo = seed()
        val original = repo.open()
        val foreign = ClassificationRepository(disk).also { it.load() }
        assertNull(foreign.changeFixedLabel(original, Exclude(HD), inventory))
        val edited = repo.change(original, Exclude(HD))
        assertNull(foreign.changeFixedLabel(edited, Undo, inventory))
        original.close()
        assertFalse(edited.canUndo)
        assertNull(repo.changeFixedLabel(edited, Undo, inventory))
        assertNull(repo.changeFixedLabel(edited, Restore(HD), inventory))
        val changed = repo.change(repo.open(), Restore(HD))
        val other = repo.change(repo.open(ids[1]), Exclude(HD))
        repo.change(other, Undo)
        val bytes = file.readBytes()
        assertNull(repo.changeFixedLabel(changed, Undo, inventory))
        assertNull(repo.changeFixedLabel(changed, Add(GAMEPLAY), inventory, confirmUpgrade = true))
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun `successful restore and reset invalidate sessions even when this video is unchanged`() = runBlocking {
        val repo = seed()
        val edited = repo.change(repo.open(), Exclude(HD))
        val incoming = ClassificationState(corrections = mapOf(ids[1] to FixedLabelCorrection(setOf(HD))))
        val output = ByteArrayOutputStream()
        fun key() = "offline-synthetic".toCharArray()
        ClassificationBackupFormat.withPasswordBlocking(key()) { it.encrypt(incoming, output) }
        val preview = repo.previewRestore(output.toByteArray().inputStream(), key())
        assertTrue(repo.applyRestore(preview))
        assertNull(repo.changeFixedLabel(edited, Undo, inventory))
        val reset = repo.change(repo.open(), Restore(HD))
        repo.clearClassifications(resetCorrections = true)
        assertNull(repo.changeFixedLabel(reset, Undo, inventory))
        assertTrue(ClassificationState().matches(disk.load()))
    }

    @Test fun `failed upgrade and failed undo both leave their credentials usable for retry`() = runBlocking {
        val repo = seed()
        val review = repo.open()
        val original = repo.state.value
        suspend fun failThenRetry(current: FixedLabelReview, action: FixedLabelAction): FixedLabelReview {
            val before = repo.state.value
            val bytes = file.readBytes()
            val blocker = File(file.path + ".new")
            assertTrue(blocker.mkdir())
            val keep = File(blocker, "keep").apply { writeText("keep") }
            try {
                repo.changeFixedLabel(current, action, inventory, confirmUpgrade = action is Add)
                fail("Expected a failed temporary write")
            } catch (_: IOException) {
                assertSame(before, repo.state.value)
                assertArrayEquals(bytes, file.readBytes())
            } finally {
                assertTrue(keep.delete())
                assertTrue(blocker.delete())
            }
            return repo.change(current, action, confirm = action is Add)
        }
        val added = failThenRetry(review, Add(ANIMATION))
        failThenRetry(added, Undo)
        assertTrue(original.updated(schemaVersion = 2).matches(disk.load()))
    }
}
