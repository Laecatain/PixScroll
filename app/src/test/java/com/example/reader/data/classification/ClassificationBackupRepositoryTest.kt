package com.example.reader.data.classification

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Production JSON restore and the shared v1 envelope, using only JVM storage and synthetic rows. */
class ClassificationBackupRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    private val stamp = VideoStamp("a.mp4", "/s/a.mp4", 100, 1)
    private val id = VideoIdentity("k1", stamp)
    private val orphan = VideoIdentity("k-old", stamp.copy(dateModified = 2))
    private val group = PersonGroup(UUID(1, 2), "face-group-0001")
    private val local = PersonGroup(UUID(3, 4), PersonGroup.LOCAL_GROUP)
    private val labels = linkedSetOf(ClassificationLabel.HD, ClassificationLabel.TRAVEL)
    private val excluded = FixedLabelCorrection(labels)
    private val row = VideoClassification(id, labels, setOf(group), linkedSetOf(OpenTag("Zed", 256), OpenTag("山", 1)))
    private val decisions = linkedSetOf(OpenLabelDecision("Zed", null), OpenLabelDecision("山", "峰"), OpenLabelDecision("A", "峰"))

    private fun fullState() = ClassificationState(
        mapOf(id.mediaKey to row),
        mapOf(orphan to excluded),
        linkedMapOf(id to emptySet(), orphan to linkedSetOf(local, group)),
        mapOf(orphan to decisions),
    )

    private fun password() = "Backup-合成-2026".toCharArray()

    private fun assertWiped(value: CharArray) = assertTrue(value.all { it == '\u0000' })

    private fun live(name: String = "live.json"): Pair<File, ClassificationRepository> {
        val file = File(temp.root, name).canonicalFile
        return file to ClassificationRepository(ClassificationStorage(file))
    }

    private fun runPreview(target: ClassificationRepository, input: InputStream, password: CharArray) {
        runBlocking {
            target.previewRestore(input, password)
            Unit
        }
    }

    private suspend fun archiveOf(state: ClassificationState, name: String): ByteArray {
        val file = File(temp.root, "$name.json").canonicalFile
        ClassificationStorage(file).save(state)
        val output = ByteArrayOutputStream()
        val key = password()
        ClassificationRepository(ClassificationStorage(file)).exportBackup(output, key)
        assertWiped(key)
        return output.toByteArray()
    }

    @Test fun `incomplete live v1 cannot be loaded exported or changed by restore or edits`() {
        val archive = runBlocking { archiveOf(fullState(), "valid") }
        val (file, repo) = live()
        val initial = repo.state.value
        for (json in listOf(
            """{"schemaVersion":1}""",
            """{"schemaVersion":1,"results":[]}""",
            """{"schemaVersion":1,"classifications":[]}""",
            """{"schemaVersion":1,"corrections":[],"personCorrections":[]}""",
        )) {
            file.writeText(json)
            assertThrows(ClassificationFormatException::class.java) { runBlocking { repo.load() } }
            val output = ByteArrayOutputStream()
            val exportKey = password()
            assertThrows(ClassificationFormatException::class.java) {
                runBlocking { repo.exportBackup(output, exportKey) }
            }
            assertWiped(exportKey)
            assertEquals(0, output.size())
            val restoreKey = password()
            assertThrows(ClassificationFormatException::class.java) {
                runPreview(repo, archive.inputStream(), restoreKey)
            }
            assertWiped(restoreKey)
            assertThrows(ClassificationFormatException::class.java) {
                runBlocking { repo.setExcluded(id, ClassificationLabel.HD, true) }
            }
            assertSame(initial, repo.state.value)
            assertArrayEquals(json.toByteArray(), file.readBytes())
        }
        // Both empty tables are valid, regardless of field order.
        file.writeText("""{"corrections":[],"schemaVersion":1,"classifications":[]}""")
        assertTrue(ClassificationState().matches(ClassificationStorage(file).load()))
        // A failed read must leave the same repository able to load a repaired file.
        ClassificationStorage(file).save(fullState())
        runBlocking { repo.load() }
        assertTrue(fullState().matches(repo.state.value))
    }

    @Test fun `round trip keeps every table orphan and explicit empty and leaves streams to caller`() = runBlocking {
        val backup = fullState()
        val sourceFile = File(temp.root, "source.json").canonicalFile
        ClassificationStorage(sourceFile).save(backup)
        val sourceBytes = sourceFile.readBytes()
        val source = ClassificationRepository(ClassificationStorage(sourceFile)).also { it.load() }
        val output = TrackingOutput()
        val exportPassword = password()
        source.exportBackup(output, exportPassword)
        assertWiped(exportPassword)
        assertFalse(output.closed)
        assertArrayEquals(sourceBytes, sourceFile.readBytes())
        val archive = output.bytes()

        val (targetFile, target) = live()
        val input = TrackingInput(archive)
        val previewPassword = password()
        val preview = target.previewRestore(input, previewPassword)
        assertWiped(previewPassword)
        assertFalse(input.closed)
        assertEquals(listOf(1, 1, 2, 1), listOf(
            preview.videoCount, preview.correctionCount, preview.personCorrectionCount, preview.decisionCount,
        ))
        assertEquals(5, preview.addedCount)
        assertEquals(0, preview.conflictCount)
        assertEquals(0, preview.unchangedCount)
        assertFalse(targetFile.exists())
        assertTrue(target.state.value.classifications.isEmpty())

        assertTrue(target.applyRestore(preview))
        assertTrue(targetFile.isFile)
        val reopened = ClassificationRepository(ClassificationStorage(targetFile)).also { it.load() }
        assertTrue(backup.matches(reopened.state.value))
        assertTrue(reopened.state.value.personCorrections.getValue(id).isEmpty())
        assertEquals(listOf(local, group), reopened.state.value.personCorrections.getValue(orphan).toList())
        assertEquals(setOf("峰"), reopened.state.value.openLabelsFor(orphan))
        assertEquals(listOf("Zed", "山", "A"), reopened.state.value.openLabelDecisions.getValue(orphan).map { it.candidate }.toList())

        val againPassword = password()
        val again = target.previewRestore(archive.inputStream(), againPassword)
        assertWiped(againPassword)
        assertEquals(0, again.addedCount)
        assertEquals(0, again.conflictCount)
        assertEquals(5, again.unchangedCount)
        assertFalse(target.applyRestore(again))
    }

    @Test fun `v2 corrections round trip in a v1 envelope and upgrade only on confirmation`() = runBlocking {
        val mixed = FixedLabelCorrection(labels, linkedSetOf(ClassificationLabel.GAMEPLAY, ClassificationLabel.ANIMATION))
        val manual = FixedLabelCorrection(emptySet(), setOf(ClassificationLabel.LIVE_ACTION))
        val incoming = fullState().updated(corrections = linkedMapOf(id to mixed, orphan to manual))
        val archive = archiveOf(incoming, "v2")
        assertEquals(1, ByteBuffer.wrap(archive).getInt(8))
        val (file, repo) = live()
        val key = password()
        val preview = repo.previewRestore(archive.inputStream(), key)
        assertWiped(key)
        assertEquals(2, preview.correctionCount)
        assertEquals(6, preview.addedCount)
        assertEquals(2, preview.archiveSchemaVersion)
        assertEquals(3, preview.addedLabelCount)
        assertTrue(preview.upgradesStorage)
        assertEquals(1, preview.base.schemaVersion)
        assertEquals(2, preview.merged.schemaVersion)
        assertEquals(1, repo.state.value.schemaVersion)
        assertFalse(file.exists())
        assertTrue(repo.applyRestore(preview))
        assertFalse(repo.applyRestore(preview))
        val saved = ClassificationStorage(file).load()
        assertTrue(incoming.matches(saved))
        assertEquals(listOf(id, orphan), saved.corrections.keys.toList())
        assertEquals(mixed.added.toList(), saved.corrections.getValue(id).added.toList())
        assertTrue(manual.matches(saved.corrections.getValue(orphan)))
        assertNull(saved.classificationFor(orphan))
        val again = repo.previewRestore(archive.inputStream(), password())
        assertEquals(6, again.unchangedCount)
        assertEquals(0, again.addedLabelCount)
        assertFalse(again.upgradesStorage)
        assertEquals(0, again.conflictCount)
        assertFalse(repo.applyRestore(again))
    }

    @Test fun `strict export check rejects missing extra reordered and changed rows`() {
        val expected = fullState()
        fun verify(state: ClassificationState) {
            val output = ByteArrayOutputStream()
            writeClassificationState(output, state)
            ClassificationJson(output.toByteArray().inputStream()).readSnapshot(expected)
        }
        verify(expected)
        for (changed in listOf(
            expected.updated(classifications = emptyMap()),
            expected.updated(corrections = expected.corrections + (id to excluded)),
            expected.updated(corrections = mapOf(orphan to FixedLabelCorrection(labels.reversed().toSet()))),
            expected.updated(personCorrections = emptyMap()),
            expected.updated(personCorrections = expected.personCorrections.entries.reversed().associate { it.toPair() }),
            expected.updated(openLabelDecisions = mapOf(orphan to setOf(OpenLabelDecision("Zed", "Changed")))),
        )) {
            assertThrows(ClassificationFormatException::class.java) { verify(changed) }
        }
    }

    @Test fun `backup preserves a split UTF8 character and an exact final block`() = runBlocking {
        val block = 64 * 1024
        fun snapshot(prefix: Int, suffix: Int): ClassificationState {
            val corrections = (0..17).associate { index ->
                val directory = when (index) {
                    8 -> "x".repeat(prefix) + "山"
                    17 -> "x".repeat(suffix)
                    else -> "x".repeat(7800)
                }
                id.copy(mediaKey = "test:$index", stamp = stamp.copy(path = "/${directory}dir/a.mp4")) to excluded
            }
            return ClassificationState(corrections = corrections)
        }
        fun bytes(state: ClassificationState) = ByteArrayOutputStream().also {
            writeClassificationState(it, state)
        }.toByteArray()
        val initial = bytes(snapshot(0, 0))
        val prefix = block - 1 - initial.indexOfFirst { it < 0 }
        val state = snapshot(prefix, 2 * block - initial.size - prefix)
        val expected = bytes(state)
        assertEquals(2 * block, expected.size)
        assertEquals("山", String(expected, block - 1, 3, Charsets.UTF_8))
        val archive = archiveOf(state, "boundary")
        assertEquals(expected.size + ClassificationBackupFormat.HEADER_BYTES + ClassificationBackupFormat.TAG_BYTES,
            archive.size)
        val (targetFile, target) = live()
        assertTrue(target.applyRestore(target.previewRestore(archive.inputStream(), password())))
        assertArrayEquals(expected, targetFile.readBytes())
    }

    private fun snapshotJson(state: ClassificationState): ClassificationJson {
        val bytes = ByteArrayOutputStream()
        writeClassificationState(bytes, state)
        return ClassificationJson(bytes.toByteArray().inputStream())
    }

    @Test fun `add only plan keeps local conflicts and never rekeys or drops orphan edits`() {
        val unchanged = VideoClassification(VideoIdentity("k2", stamp), emptySet(), emptySet())
        val localConflict = VideoClassification(id, setOf(ClassificationLabel.HD), emptySet())
        val oldIdentity = VideoIdentity("k-old", stamp)
        val oldRow = VideoClassification(oldIdentity, setOf(ClassificationLabel.TRAVEL), emptySet())
        val localDecision = setOf(OpenLabelDecision("Zed", "Local"))
        val current = ClassificationState(
            classifications = linkedMapOf("k1" to localConflict, "k2" to unchanged),
            corrections = mapOf(id to FixedLabelCorrection(setOf(ClassificationLabel.HD))),
            personCorrections = mapOf(id to emptySet()),
            openLabelDecisions = mapOf(id to localDecision),
        )
        val backup = ClassificationState(
            classifications = linkedMapOf("k1" to row.copy(labels = labels), "k2" to unchanged, "k-old" to oldRow),
            corrections = linkedMapOf(id to excluded, oldIdentity to excluded),
            personCorrections = linkedMapOf(id to setOf(group), oldIdentity to emptySet()),
            openLabelDecisions = linkedMapOf(id to decisions, oldIdentity to decisions),
        )

        val plan = planClassificationRestore(current, snapshotJson(backup))
        assertEquals(4, plan.addedCount)
        assertEquals(4, plan.conflictCount)
        assertEquals(1, plan.unchangedCount)
        assertEquals(3, plan.state.classifications.size)
        assertEquals(2, plan.state.corrections.size)
        assertEquals(2, plan.state.personCorrections.size)
        assertEquals(2, plan.state.openLabelDecisions.size)
        assertEquals(listOf("k1", "k2", "k-old"), plan.state.classifications.keys.toList())
        assertEquals(setOf(ClassificationLabel.HD), plan.state.classifications.getValue("k1").labels)
        assertTrue(plan.state.classifications.getValue("k2").labels.isEmpty())
        assertEquals(oldIdentity, plan.state.classifications.getValue("k-old").identity)
        assertEquals(oldRow, plan.state.classifications.getValue("k-old"))

        assertTrue(current.corrections.getValue(id).matches(plan.state.corrections.getValue(id)))
        assertTrue(excluded.matches(plan.state.corrections.getValue(oldIdentity)))
        assertTrue(plan.state.personCorrections.containsKey(id))
        assertTrue(plan.state.personCorrections.getValue(id).isEmpty())
        assertTrue(plan.state.personCorrections.containsKey(oldIdentity))
        assertTrue(plan.state.personCorrections.getValue(oldIdentity).isEmpty())
        assertEquals(localDecision, plan.state.openLabelDecisions.getValue(id))
        assertEquals(decisions, plan.state.openLabelDecisions.getValue(oldIdentity))
        assertEquals(setOf(id, oldIdentity), plan.state.corrections.keys)
    }

    @Test fun `collection order differences are conflicts rather than unchanged`() {
        val groupA = PersonGroup(UUID(5, 6), "face-group-0002")
        val groupB = PersonGroup(UUID(7, 8), "face-group-0003")
        val localRow = VideoClassification(
            id, linkedSetOf(ClassificationLabel.HD, ClassificationLabel.TRAVEL),
            linkedSetOf(groupA, groupB), linkedSetOf(OpenTag("Zed", 1), OpenTag("山", 2)),
        )
        val archivedRow = VideoClassification(
            id, linkedSetOf(ClassificationLabel.TRAVEL, ClassificationLabel.HD),
            linkedSetOf(groupB, groupA), linkedSetOf(OpenTag("山", 2), OpenTag("Zed", 1)),
        )
        val exact = VideoIdentity("exact", stamp)
        val exactRow = VideoClassification(
            exact, linkedSetOf(ClassificationLabel.HD, ClassificationLabel.TRAVEL), emptySet(),
        )
        val localDecision = linkedSetOf(OpenLabelDecision("Zed", null), OpenLabelDecision("山", "峰"))
        val archivedDecision = linkedSetOf(OpenLabelDecision("山", "峰"), OpenLabelDecision("Zed", null))
        val current = ClassificationState(
            classifications = linkedMapOf(id.mediaKey to localRow, exact.mediaKey to exactRow),
            corrections = mapOf(id to excluded),
            personCorrections = mapOf(id to linkedSetOf(groupA, groupB)),
            openLabelDecisions = mapOf(id to localDecision),
        )
        val backup = ClassificationState(
            classifications = linkedMapOf(id.mediaKey to archivedRow, exact.mediaKey to exactRow),
            corrections = mapOf(id to FixedLabelCorrection(labels.reversed().toSet())),
            personCorrections = mapOf(id to linkedSetOf(groupB, groupA)),
            openLabelDecisions = mapOf(id to archivedDecision),
        )

        val plan = planClassificationRestore(current, snapshotJson(backup))
        assertEquals(0, plan.addedCount)
        assertSame(current, plan.state)
        assertEquals(4, plan.conflictCount)
        assertEquals(1, plan.unchangedCount)
        assertEquals(listOf(ClassificationLabel.HD, ClassificationLabel.TRAVEL), plan.state.classifications.getValue(id.mediaKey).labels.toList())
        assertEquals(listOf(groupA, groupB), plan.state.classifications.getValue(id.mediaKey).personGroups.toList())
        assertEquals(listOf("Zed", "山"), plan.state.classifications.getValue(id.mediaKey).openTags.map { it.name })
        assertTrue(excluded.matches(plan.state.corrections.getValue(id)))
        assertEquals(listOf(groupA, groupB), plan.state.personCorrections.getValue(id).toList())
        assertEquals(listOf("Zed", "山"), plan.state.openLabelDecisions.getValue(id).map { it.candidate })
    }

    @Test fun `foreign stale and non add confirmations never write`() = runBlocking {
        val localId = VideoIdentity("local", stamp)
        val localRow = VideoClassification(localId, setOf(ClassificationLabel.HD), emptySet())
        val localState = ClassificationState(classifications = mapOf("local" to localRow))
        val (targetFile, target) = live()
        ClassificationStorage(targetFile).save(localState)
        target.load()
        val arriving = VideoIdentity("incoming", stamp)
        val arrivingRow = VideoClassification(arriving, setOf(ClassificationLabel.TRAVEL), emptySet())
        val archive = archiveOf(ClassificationState(classifications = mapOf("incoming" to arrivingRow)), "incoming")

        val preview = target.previewRestore(archive.inputStream(), password())
        assertEquals(1, preview.addedCount)
        assertEquals(0, preview.conflictCount)

        val foreign = ClassificationRepository(ClassificationStorage(targetFile))
        assertFalse(foreign.applyRestore(preview))
        assertEquals(1, ClassificationStorage(targetFile).load().classifications.size)

        target.setExcluded(localId, ClassificationLabel.HD, true)
        val beforeState = target.state.value
        val beforeBytes = targetFile.readBytes()
        assertFalse(target.applyRestore(preview))
        assertSame(beforeState, target.state.value)
        assertArrayEquals(beforeBytes, targetFile.readBytes())

        val refreshed = target.previewRestore(archive.inputStream(), password())
        assertEquals(1, refreshed.addedCount)
        assertTrue(target.applyRestore(refreshed))
        assertEquals(setOf(ClassificationLabel.HD), target.state.value.corrections.getValue(localId).excluded)
        assertEquals(2, target.state.value.classifications.size)
        assertTrue(target.state.value.classifications.containsKey("incoming"))
        assertEquals(ClassificationLabel.TRAVEL, target.state.value.classifications.getValue("incoming").labels.single())

        val none = target.previewRestore(archive.inputStream(), password())
        assertEquals(0, none.addedCount)
        assertEquals(0, none.conflictCount)
        assertEquals(1, none.unchangedCount)
        val finalBytes = targetFile.readBytes()
        assertFalse(target.applyRestore(none))
        assertArrayEquals(finalBytes, targetFile.readBytes())
    }

    @Test fun `cold confirmation rejects a disk order change without publishing either snapshot`() = runBlocking {
        val (file, target) = live()
        val storage = ClassificationStorage(file)
        storage.save(ClassificationState(corrections = mapOf(orphan to excluded)))
        val initial = target.state.value
        val archive = archiveOf(fullState(), "incoming")
        val preview = target.previewRestore(archive.inputStream(), password())
        assertTrue(preview.addedCount > 0)
        val changed = ClassificationState(corrections = mapOf(orphan to FixedLabelCorrection(labels.reversed().toSet())))
        storage.save(changed)
        val bytes = file.readBytes()
        assertFalse(target.applyRestore(preview))
        assertSame(initial, target.state.value)
        assertArrayEquals(bytes, file.readBytes())
        target.load()
        assertTrue(changed.matches(target.state.value))
    }

    @Test fun `failed atomic upgrade leaves v1 state and file unchanged and preview can be retried`() = runBlocking {
        val archive = archiveOf(
            ClassificationState(
                classifications = mapOf("incoming" to VideoClassification(VideoIdentity("incoming", stamp), setOf(ClassificationLabel.TRAVEL), emptySet())),
                corrections = mapOf(id to FixedLabelCorrection(emptySet(), setOf(ClassificationLabel.GAMEPLAY))),
            ),
            "incoming",
        )
        for (loaded in listOf(false, true)) checkFailedSaveAndRetry(archive, loaded)
    }

    private suspend fun checkFailedSaveAndRetry(archive: ByteArray, loaded: Boolean) {
        val (targetFile, target) = live("target-$loaded.json")
        ClassificationStorage(targetFile).save(fullState())
        if (loaded) target.load()
        val beforeState = target.state.value
        val preview = target.previewRestore(archive.inputStream(), password())
        assertEquals(1, preview.base.schemaVersion)
        assertEquals(2, preview.merged.schemaVersion)
        assertSame(beforeState, target.state.value)
        val beforeBytes = targetFile.readBytes()
        val blocker = File(targetFile.path + ".new")
        assertTrue(blocker.mkdir())
        try {
            File(blocker, "keep").writeText("keep")
            try {
                target.applyRestore(preview)
                fail("Expected the atomic writer to fail")
            } catch (_: IOException) {
            }
            assertSame(beforeState, target.state.value)
            assertArrayEquals(beforeBytes, targetFile.readBytes())
        } finally {
            File(blocker, "keep").delete()
            assertTrue(blocker.delete())
        }
        assertTrue(target.applyRestore(preview))
        assertEquals(2, target.state.value.schemaVersion)
        assertEquals(setOf(ClassificationLabel.GAMEPLAY), target.state.value.corrections.getValue(id).added)
        assertTrue(target.state.value.classifications.containsKey("incoming"))
        assertEquals(row, target.state.value.classifications[id.mediaKey])
        assertEquals(2, target.state.value.classifications.size)
        assertTrue(target.state.value.matches(ClassificationStorage(targetFile).load()))
    }

    @Test fun `restored decisions can inform a fresh visible review but never auto accept`() = runBlocking {
        val (file, repo) = live()
        ClassificationStorage(file).save(fullState())
        val others = (2..3).map { VideoIdentity("k$it", stamp.copy(path = "/s$it/a.mp4")) }
        val inventory = (listOf(id) + others).map { InventoryRow(it.mediaKey, it.stamp, true) }
        val opened = checkNotNull(repo.openLabelReview(id, inventory))
        val incoming = ClassificationState(
            classifications = others.associate { it.mediaKey to row.copy(identity = it) },
            openLabelDecisions = others.associateWith { setOf(OpenLabelDecision("Zed", "City")) },
        )
        val archive = archiveOf(incoming, "evidence")
        val preview = repo.previewRestore(archive.inputStream(), password())
        assertNull(checkNotNull(repo.lookupOpenLabel(opened, "Zed", inventory)).reference)
        assertTrue(repo.applyRestore(preview))
        val after = file.readBytes()
        assertNull(repo.lookupOpenLabel(opened, "Zed", inventory))
        val fresh = checkNotNull(repo.openLabelReview(id, inventory))
        assertEquals("City", repo.lookupOpenLabel(fresh, "Zed", inventory)?.reference?.name)
        assertNull(checkNotNull(repo.lookupOpenLabel(fresh, "Zed", inventory.dropLast(1))).reference)
        assertTrue("Zed" in fresh.pending && fresh.accepted.isEmpty())
        assertArrayEquals(after, file.readBytes())
    }

    @Test fun `failed undo can retry and a successful undo invalidates restore preview`() = runBlocking {
        val (file, repo) = live()
        val initial = fullState()
        ClassificationStorage(file).save(initial)
        val original = file.readBytes()
        val inventory = listOf(InventoryRow(id.mediaKey, stamp, true))
        val opened = checkNotNull(repo.openLabelReview(id, inventory))
        val edited = checkNotNull(repo.changeOpenLabel(opened, OpenLabelAction.Review("Zed", "Mountain"), inventory))
        val archive = archiveOf(initial.updated(corrections = initial.corrections + (id to excluded)), "incoming")
        val preview = repo.previewRestore(archive.inputStream(), password())
        assertEquals(1, preview.addedCount)
        val saved = file.readBytes()
        val before = repo.state.value
        val blocker = File(file.path + ".new")
        assertTrue(blocker.mkdir())
        val keep = File(blocker, "keep")
        try {
            keep.writeText("occupied")
            try {
                repo.changeOpenLabel(edited, OpenLabelAction.Undo, inventory)
                fail("Expected undo write failure")
            } catch (_: IOException) {
                assertSame(before, repo.state.value)
                assertArrayEquals(saved, file.readBytes())
            }
        } finally {
            keep.delete()
            assertTrue(blocker.delete())
        }
        val restored = checkNotNull(repo.changeOpenLabel(edited, OpenLabelAction.Undo, inventory))
        assertArrayEquals(original, file.readBytes())
        assertFalse(repo.applyRestore(preview))
        assertTrue(repo.applyRestore(repo.previewRestore(archive.inputStream(), password())))
        assertNull(repo.changeOpenLabel(restored, OpenLabelAction.Review("Zed", null), inventory))
        assertTrue(repo.state.value.matches(ClassificationStorage(file).load()))
    }

    @Test fun `restore capacity failure uses the existing type and changes nothing`() = runBlocking {
        val currentRows = LinkedHashMap<String, VideoClassification>()
        for (index in 0 until MAX_ROWS) {
            val key = "current:$index"
            currentRows[key] = VideoClassification(VideoIdentity(key, stamp), emptySet(), emptySet())
        }
        val (targetFile, target) = live("large.json")
        ClassificationStorage(targetFile).save(ClassificationState(classifications = currentRows))
        target.load()
        val incomingKey = "incoming"
        val archive = archiveOf(
            ClassificationState(
                classifications = mapOf(incomingKey to VideoClassification(VideoIdentity(incomingKey, stamp), emptySet(), emptySet())),
            ),
            "incoming",
        )
        val beforeBytes = targetFile.readBytes()
        val key = password()
        var failure: ClassificationCapacityException? = null
        try {
            target.previewRestore(archive.inputStream(), key)
        } catch (error: ClassificationCapacityException) {
            failure = error
        }
        assertTrue(failure != null)
        assertEquals(ClassificationLimit.ROWS, failure!!.limit)
        assertWiped(key)
        assertArrayEquals(beforeBytes, targetFile.readBytes())
        assertEquals(MAX_ROWS, target.state.value.classifications.size)
    }

    @Test fun `wrong password tampering truncation trailing data and bad headers fail closed`() {
        val archive = runBlocking { archiveOf(fullState(), "backup") }
        val (targetFile, target) = live()
        val wrong = "Wrong-合成-2026".toCharArray()
        assertThrows(AEADBadTagException::class.java) {
            runPreview(target, archive.inputStream(), wrong)
        }
        assertWiped(wrong)
        assertFalse(targetFile.exists())

        for (index in listOf(20, archive.lastIndex)) {
            val tampered = archive.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            val key = password()
            assertThrows(AEADBadTagException::class.java) {
                runPreview(target, tampered.inputStream(), key)
            }
            assertWiped(key)
            assertFalse(targetFile.exists())
        }

        for (size in listOf(0, 47, 64, archive.size - 1)) {
            val key = password()
            assertThrows(IllegalArgumentException::class.java) {
                runPreview(target, archive.copyOf(size).inputStream(), key)
            }
            assertWiped(key)
            assertFalse(targetFile.exists())
        }

        val trailingKey = password()
        assertThrows(IllegalArgumentException::class.java) {
            runPreview(target, (archive + 0.toByte()).inputStream(), trailingKey)
        }
        assertWiped(trailingKey)

        for (index in listOf(0, 8, 12, 16, 19)) {
            val broken = archive.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            val key = password()
            assertThrows(IllegalArgumentException::class.java) {
                runPreview(target, broken.inputStream(), key)
            }
            assertWiped(key)
        }

        val oversized = archive.copyOf()
        val length = ClassificationBackupFormat.MAX_PLAIN_BYTES + 1
        oversized[16] = (length ushr 24).toByte()
        oversized[17] = (length ushr 16).toByte()
        oversized[18] = (length ushr 8).toByte()
        oversized[19] = length.toByte()
        val oversizedKey = password()
        assertThrows(IllegalArgumentException::class.java) {
            runPreview(target, oversized.inputStream(), oversizedKey)
        }
        assertWiped(oversizedKey)
        assertFalse(targetFile.exists())
        assertTrue(target.state.value.classifications.isEmpty())
    }

    @Test fun `in place decryption isolates caller buffers and wipes plaintext after a reader failure`() {
        val plain = """{"schemaVersion":1,"classifications":[],"corrections":[]}""".toByteArray()
        val archive = seal(plain)
        val buffers = mutableListOf<ByteArray>()
        val input = object : ByteArrayInputStream(archive) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                buffers.add(bytes)
                return super.read(bytes, offset, length)
            }
        }
        val key = password()
        lateinit var released: InputStream
        assertThrows(IOException::class.java) {
            ClassificationBackupFormat.withPasswordBlocking(key) { cipher ->
                cipher.withDecrypted(input) { snapshot ->
                    released = snapshot
                    assertArrayEquals(plain, snapshot.readBytes())
                    assertFalse(buffers.any { it.take(plain.size) == plain.toList() })
                    throw IOException("Synthetic reader failure")
                }
            }
        }
        assertWiped(key)
        released.reset()
        assertArrayEquals(ByteArray(plain.size), released.readBytes())
    }

    @Test fun `authenticated duplicate keys are rejected even when local rows conflict`() {
        val (file, target) = live()
        ClassificationStorage(file).save(fullState().updated(
            corrections = mapOf(id to excluded), openLabelDecisions = mapOf(id to decisions),
        ))
        runBlocking { target.load() }
        val before = target.state.value
        val bytes = file.readBytes()
        fun fields(modified: Int) =
            """"mediaKey":"k1","name":"a.mp4","path":"/s/a.mp4","size":100,"dateModified":$modified"""
        val first = """{${fields(1)},"labels":["HD"]}"""
        val other = """{${fields(2)},"labels":["HD"]}"""
        val manual = """{${fields(1)},"labels":[],"addedLabels":["GAMEPLAY"]}"""
        val mixed = """{${fields(1)},"labels":["HD"],"addedLabels":["GAMEPLAY"]}"""
        val groupEdit = """{${fields(1)},"personGroups":[]}"""
        val decision = """{${fields(1)},"decisions":[{"candidate":"Zed"}]}"""
        fun archive(imports: String = "", exclusions: String = "", groups: String = "", choices: String = "") =
            seal("""{"schemaVersion":1,"classifications":[$imports],"corrections":[$exclusions],
                "personCorrections":[$groups],"openLabelDecisions":[$choices]}""".toByteArray())

        for (invalid in listOf(
            archive(imports = "$first,$other"),
            archive(exclusions = "$first,$first"),
            archive(exclusions = "$other,$other"),
            archive(exclusions = mixed),
            seal("""{"classifications":[],"corrections":[$manual,$mixed],"schemaVersion":2}""".toByteArray()),
            seal("""{"classifications":[],"corrections":[$manual,$other],"schemaVersion":2}""".toByteArray()),
            archive(groups = "$groupEdit,$groupEdit"),
            archive(choices = "$decision,$decision"),
        )) {
            val key = password()
            assertThrows(ClassificationFormatException::class.java) { runPreview(target, invalid.inputStream(), key) }
            assertWiped(key)
            assertSame(before, target.state.value)
            assertArrayEquals(bytes, file.readBytes())
        }
        // The same media key with a different stamp is a separate correction, never a rebind.
        val valid = archive(first, "$first,$other", groupEdit, decision)
        val preview = runBlocking { target.previewRestore(valid.inputStream(), password()) }
        assertEquals(3, preview.conflictCount)
        assertEquals(1, preview.unchangedCount)
        assertEquals(1, preview.addedCount)
        assertTrue(excluded.matches(preview.merged.corrections.getValue(id)))
        val otherId = id.copy(stamp = stamp.copy(dateModified = 2))
        assertEquals(setOf(ClassificationLabel.HD), preview.merged.corrections.getValue(otherId).excluded)
    }

    @Test fun `an extra local v1 dictionary cannot survive export or a normal edit`() = runBlocking {
        val (file, repo) = live()
        val storage = ClassificationStorage(file)
        storage.save(fullState())
        val canonical = file.readBytes()
        val extension = """"personalAliases":[{"candidate":"Zed","name":"City"}],"""
        file.writeText(file.readText().replaceFirst("{", "{$extension"))
        val extended = file.readBytes()

        // Characterize the existing v1 reader. This is a synthetic compatibility probe, not a schema.
        assertThrows(ClassificationFormatException::class.java) {
            ClassificationJson(extended.inputStream()).readSnapshot()
        }
        repo.load()
        assertTrue(fullState().matches(repo.state.value))
        val output = ByteArrayOutputStream()
        repo.exportBackup(output, password())
        ClassificationBackupFormat.withPasswordBlocking(password()) { cipher ->
            cipher.withDecrypted(output.toByteArray().inputStream()) { plain ->
                assertArrayEquals(canonical, plain.readBytes())
            }
        }
        assertArrayEquals(extended, file.readBytes())
        repo.setExcluded(id, ClassificationLabel.HD, true)
        assertFalse(file.readText().contains("personalAliases"))
        assertEquals(setOf(ClassificationLabel.HD), storage.load().corrections.getValue(id).excluded)
    }

    @Test fun `unsupported authenticated snapshot is rejected without touching state or file`() {
        val (targetFile, target) = live()
        val plain = """{"schemaVersion":1,"classifications":[],"corrections":[],"extra":[]}""".toByteArray()
        val archive = seal(plain)
        val key = password()
        assertThrows(ClassificationFormatException::class.java) {
            runPreview(target, archive.inputStream(), key)
        }
        assertWiped(key)
        assertFalse(targetFile.exists())
        assertTrue(target.state.value.classifications.isEmpty())
        assertTrue(target.state.value.corrections.isEmpty())
    }

    @Test fun `invalid passwords are wiped before any output or decryption`() {
        val (_, source) = live("source.json")
        val (targetFile, target) = live()
        val invalid = listOf(
            "", "short", " ".repeat(12), "x".repeat(257), "x".repeat(12) + '\u0000',
            "x".repeat(12) + '\uD800', "x".repeat(12) + '\uDC00',
        )
        for (value in invalid) {
            val exportKey = value.toCharArray()
            val output = TrackingOutput()
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { source.exportBackup(output, exportKey) }
            }
            assertWiped(exportKey)
            assertEquals(0, output.size)
            assertFalse(output.closed)

            val previewKey = value.toCharArray()
            assertThrows(IllegalArgumentException::class.java) {
                runPreview(target, ByteArray(0).inputStream(), previewKey)
            }
            assertWiped(previewKey)
            assertFalse(targetFile.exists())
        }
    }

    @Test fun `cancelled calls and bounded reader cancellation wipe passwords and write nothing`() {
        val backup = fullState()
        val sourceFile = File(temp.root, "source.json").canonicalFile
        ClassificationStorage(sourceFile).save(backup)
        val sourceBytes = sourceFile.readBytes()
        val source = ClassificationRepository(ClassificationStorage(sourceFile))
        val exportOutput = TrackingOutput()
        val exportPassword = password()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                coroutineScope {
                    cancel()
                    source.exportBackup(exportOutput, exportPassword)
                }
            }
        }
        assertWiped(exportPassword)
        assertEquals(0, exportOutput.size)
        assertFalse(exportOutput.closed)
        assertArrayEquals(sourceBytes, sourceFile.readBytes())

        val archive = runBlocking { archiveOf(backup, "archive") }
        val (targetFile, target) = live()
        val previewPassword = password()
        assertThrows(CancellationException::class.java) {
            runPreview(target, CancelAfterInput(archive, 48), previewPassword)
        }
        assertWiped(previewPassword)
        assertFalse(targetFile.exists())
        assertTrue(target.state.value.classifications.isEmpty())

        val applyPreview = runBlocking { target.previewRestore(archive.inputStream(), password()) }
        assertEquals(5, applyPreview.addedCount)
        assertThrows(CancellationException::class.java) {
            runBlocking {
                coroutineScope {
                    cancel()
                    target.applyRestore(applyPreview)
                    Unit
                }
            }
        }
        assertFalse(targetFile.exists())
        assertTrue(target.state.value.classifications.isEmpty())
    }

    private fun seal(plain: ByteArray): ByteArray {
        val salt = ByteArray(16) { (it + 1).toByte() }
        val nonce = ByteArray(12).also(java.security.SecureRandom()::nextBytes)
        val header = ByteBuffer.allocate(48).putLong(0x5058434c42414b31L).putInt(1).putInt(600_000)
            .putInt(plain.size).put(salt).put(nonce).array()
        val domain = "PixScroll/classification/backup/v1\u0000".toByteArray(Charsets.US_ASCII)
        val sealingPassword = password()
        val spec = try {
            PBEKeySpec(sealingPassword, domain + salt, 600_000, 256)
        } finally {
            sealingPassword.fill('\u0000')
        }
        val raw = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(raw, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            return header + cipher.doFinal(plain)
        } finally {
            raw.fill(0)
        }
    }

    private class TrackingInput(bytes: ByteArray) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        var closed = false
        override fun read(): Int = delegate.read()
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int = delegate.read(bytes, offset, length)
        override fun close() {
            closed = true
            delegate.close()
        }
    }

    private class TrackingOutput : OutputStream() {
        private val delegate = ByteArrayOutputStream()
        var closed = false
        fun bytes(): ByteArray = delegate.toByteArray()
        val size: Int get() = delegate.size()
        override fun write(value: Int) = delegate.write(value)
        override fun write(bytes: ByteArray, offset: Int, length: Int) = delegate.write(bytes, offset, length)
        override fun close() { closed = true }
    }

    private class CancelAfterInput(private val data: ByteArray, private val stop: Int) : InputStream() {
        private var next = 0
        override fun read(): Int {
            if (next >= stop) throw CancellationException("cancelled")
            return data[next++].toInt() and 255
        }
        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (next >= stop) throw CancellationException("cancelled")
            val count = minOf(length, stop - next)
            System.arraycopy(data, next, bytes, offset, count)
            next += count
            return count
        }
    }
}
