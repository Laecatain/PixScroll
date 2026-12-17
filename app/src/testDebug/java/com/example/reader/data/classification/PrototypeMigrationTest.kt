package com.example.reader.data.classification

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real snapshot files and filesystem publication, injected candidate IO. No Android SQLite stubs. */
class PrototypeMigrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source get() = File(temporary.root, "copy.json").canonicalFile
    private val target get() = File(temporary.root, "test.candidate.db").canonicalFile
    private val rollback get() = File(temporary.root, "test.rollback.json").canonicalFile
    private val identity = VideoIdentity("test:1", VideoStamp("片.mp4", "/test/片.mp4", 5000000000L, 101))
    private val orphan = identity.copy(stamp = identity.stamp.copy(dateModified = 102))
    private val group = PersonGroup(UUID(1, 2), "face-group-0001")
    private val local = PersonGroup(UUID(3, 4), PersonGroup.LOCAL_GROUP)
    private val labels = linkedSetOf(ClassificationLabel.TRAVEL, ClassificationLabel.HD)
    private val row = VideoClassification(identity, labels, setOf(group), linkedSetOf(OpenTag("Zed", 256), OpenTag("山", 1)))
    private val decisions = linkedSetOf(OpenLabelDecision("Zed", null), OpenLabelDecision("山", "峰"), OpenLabelDecision("A", "峰"))
    private val state = ClassificationState(
        mapOf(identity.mediaKey to row), mapOf(orphan to FixedLabelCorrection(labels)),
        linkedMapOf(identity to emptySet(), orphan to linkedSetOf(local, group)), mapOf(orphan to decisions),
    )
    private lateinit var saved: ClassificationState

    private fun fake(read: (ClassificationState) -> ClassificationState = { it }) = PrototypeMigration(
        initialize = { file, snapshot, digest ->
            assertFalse(file.exists())
            assertFalse(target.exists())
            val expected = MessageDigest.getInstance("SHA-256").digest(source.readBytes())
            assertEquals(expected.joinToString("") { "%02x".format(it) }, digest)
            file.writeText(digest)
            saved = snapshot
        },
        reopen = { file, digest ->
            assertEquals(digest, file.readText())
            read(saved)
        },
    )

    @Test fun preservesOrphanDecisionsEmptyOverridesAndOrderedCollections() {
        ClassificationStorage(source).save(state)
        val bytes = source.readBytes()
        fake().migrate(source, target)
        assertArrayEquals(bytes, source.readBytes())
        assertEquals(state.classifications, saved.classifications)
        assertEquals(state.corrections, saved.corrections)
        assertEquals(state.personCorrections, saved.personCorrections)
        assertEquals(listOf(identity, orphan), saved.personCorrections.keys.toList())
        assertEquals(listOf(local, group), saved.personCorrections.getValue(orphan).toList())
        assertEquals(decisions.toList(), saved.openLabelDecisions.getValue(orphan).toList())
        assertTrue(saved.classificationFor(identity)!!.personGroups.isEmpty())
        assertEquals(64L, target.length())
        assertEquals(setOf(source, target), temporary.root.canonicalFile.listFiles()!!.toSet())
    }

    @Test fun originalV1WithMissingOptionalArraysAndEmptyImport() {
        source.writeText("""{"schemaVersion":1,"classifications":[{"uri":"test:1","name":"片.mp4",
            "folderPath":"/test/片.mp4","size":5000000000,"dateModified":101,"labels":[]}],"corrections":[]}""")
        fake().migrate(source, target)
        assertEquals(VideoClassification(identity, emptySet(), emptySet()), saved.classificationFor(identity))
        assertTrue(saved.openLabelDecisions.isEmpty())
    }

    @Test fun missingTruncatedDuplicateExtendedOrLossySourcesNeverReachCandidate() {
        val migration = fake()
        assertThrows(IllegalArgumentException::class.java) { migration.migrate(source, target) }
        ClassificationStorage(source).save(state)
        val valid = source.readText()
        for (text in listOf(
            "", """{"schemaVersion":1}""", valid.dropLast(2), valid.replace("Version\":1", "Version\":2"),
            valid.replaceFirst("{", "{\"schemaVersion\":1,"), valid.replaceFirst("{", "{\"extension\":false,"),
            valid.replace("\"supportFrames\":256", "\"unknown\":0,\"supportFrames\":256"),
            valid.replace("\"supportFrames\":256", "\"supportFrames\":257"),
            valid.replace("\"name\":\"山\"", "\"name\":\"zed\""), valid.replace("Zed", " Zed"),
            valid.replace("\"candidate\":\"A\"", "\"candidate\":\"zed\""),
        )) {
            source.writeText(text)
            assertThrows(ClassificationFormatException::class.java) { migration.migrate(source, target) }
            assertFalse(::saved.isInitialized)
            assertEquals(text, source.readText())
            assertFalse(target.exists())
        }
    }

    @Test fun validV2NeverReachesCandidateEvenAfterLastAdditionRemoved() {
        val mixed = FixedLabelCorrection(labels, setOf(ClassificationLabel.GAMEPLAY))
        val v2 = state.updated(corrections = mapOf(orphan to mixed))
        for (unsupported in listOf(v2, v2.updated(corrections = state.corrections))) {
            ClassificationStorage(source).save(unsupported)
            val before = source.readBytes()
            val decoded = ClassificationJson(before.inputStream()).readSnapshot()
            assertEquals(2, decoded.schemaVersion)
            assertTrue(unsupported.matches(decoded))
            assertThrows(ClassificationFormatException::class.java) { fake().migrate(source, target) }
            assertFalse(::saved.isInitialized)
            assertArrayEquals(before, source.readBytes())
            assertEquals(listOf(source), temporary.root.canonicalFile.listFiles()!!.toList())
        }
    }

    @Test fun refusesV2ReadBackBeforePublishingCandidate() {
        ClassificationStorage(source).save(state)
        val before = source.readBytes()
        val mixed = FixedLabelCorrection(labels, setOf(ClassificationLabel.GAMEPLAY))
        for (unsupported in listOf(
            state.updated(schemaVersion = 2),
            state.updated(corrections = mapOf(orphan to mixed), schemaVersion = 1),
        )) {
            assertThrows(ClassificationFormatException::class.java) {
                fake { unsupported }.migrate(source, target)
            }
            assertArrayEquals(before, source.readBytes())
            assertEquals(listOf(source), temporary.root.canonicalFile.listFiles()!!.toList())
        }
    }

    @Test fun refusesExistingNamesAliasesAndSidecars() {
        ClassificationStorage(source).save(state)
        val bytes = source.readBytes()
        for (suffix in listOf("-journal", "-wal", "-shm", "")) {
            val occupied = File(target.path + suffix)
            Files.createLink(occupied.toPath(), source.toPath())
            assertThrows(IllegalArgumentException::class.java) { fake().migrate(source, target) }
            assertArrayEquals(bytes, occupied.readBytes())
        }
        assertArrayEquals(bytes, source.readBytes())
        assertFalse(::saved.isInitialized)
    }

    @Test fun candidateFailureOrSidecarLeavesOnlyOriginal() {
        ClassificationStorage(source).save(state)
        val bytes = source.readBytes()
        for (failWrite in listOf(true, false)) {
            val migration = PrototypeMigration(
                initialize = { file, _, _ ->
                    file.writeText("partial")
                    File(file.path + "-wal").writeText("pending")
                    if (failWrite) throw IOException("simulated full disk")
                },
                reopen = { _, _ -> state },
            )
            assertThrows(Exception::class.java) { migration.migrate(source, target) }
            assertEquals(listOf(source), temporary.root.canonicalFile.listFiles()!!.toList())
            assertArrayEquals(bytes, source.readBytes())
        }
    }

    @Test fun readBackMustMatchIncludingMapAndSetOrder() {
        ClassificationStorage(source).save(state)
        val changes = listOf<(ClassificationState) -> ClassificationState>(
            { it.updated(classifications = mapOf(identity.mediaKey to row.copy(openTags = row.openTags.reversed().toSet()))) },
            { it.updated(corrections = mapOf(orphan to FixedLabelCorrection(labels.reversed().toSet()))) },
            { it.updated(personCorrections = it.personCorrections - identity) },
            { it.updated(personCorrections = it.personCorrections.toList().reversed().toMap()) },
            { it.updated(openLabelDecisions = emptyMap()) },
            { it.updated(openLabelDecisions = mapOf(orphan to decisions.reversed().toSet())) },
            { throw IllegalStateException("simulated verify failure") },
        )
        for (change in changes) {
            assertThrows(IllegalStateException::class.java) { fake(change).migrate(source, target) }
            assertEquals(listOf(source), temporary.root.canonicalFile.listFiles()!!.toList())
        }
    }

    @Test fun rechecksSourceBytesAndDestinationBeforePublication() {
        ClassificationStorage(source).save(state)
        val migration = fake { source.writeText(source.readText().replace('\n', ' ')); it }
        assertThrows(IllegalStateException::class.java) { migration.migrate(source, target) }
        assertFalse(target.exists())
        val race = fake { target.writeText("other writer"); it }
        assertThrows(IllegalArgumentException::class.java) { race.migrate(source, target) }
        assertEquals("other writer", target.readText())
    }

    @Test fun rollbackIncludesCommittedEditsAndPreservesBothInputs() {
        ClassificationStorage(source).save(state)
        val original = source.readBytes()
        fake().migrate(source, target)
        val candidate = target.readBytes()
        val reversed = FixedLabelCorrection(labels.reversed().toSet())
        val edited = saved.updated(corrections = saved.corrections + (identity to reversed))
        exportPrototypeRollback(target, rollback) { copy ->
            assertArrayEquals(candidate, copy.readBytes())
            copy.writeText("simulated driver header change")
            File(copy.path + "-journal").writeText("temporary")
            edited
        }
        assertTrue(edited.matches(ClassificationStorage(rollback).load()))
        assertArrayEquals(original, source.readBytes())
        assertArrayEquals(candidate, target.readBytes())
        assertEquals(setOf(source, target, rollback), temporary.root.canonicalFile.listFiles()!!.toSet())
    }

    @Test fun failedVerificationLossyRowsAndOverLimitRollbackCanBeRetried() {
        target.writeText("candidate")
        assertThrows(IOException::class.java) {
            exportPrototypeRollback(target, rollback) { throw IOException("simulated read error") }
        }
        assertThrows(ClassificationFormatException::class.java) {
            exportPrototypeRollback(target, rollback) { state.updated(classifications = mapOf("wrong" to row)) }
        }
        assertThrows(ClassificationFormatException::class.java) {
            exportPrototypeRollback(target, rollback) { state.updated(schemaVersion = 2) }
        }
        val error = assertThrows(ClassificationCapacityException::class.java) {
            exportPrototypeRollback(target, rollback) {
                state.updated(classifications = (0..MAX_ROWS).associate { it.toString() to row })
            }
        }
        assertEquals(ClassificationLimit.ROWS, error.limit)
        assertEquals(listOf(target), temporary.root.canonicalFile.listFiles()!!.toList())
        assertEquals("candidate", target.readText())
        exportPrototypeRollback(target, rollback) { state }
        assertTrue(state.matches(ClassificationStorage(rollback).load()))
    }

    @Test fun changedDatabaseOrLateSidecarsBlockPublication() {
        target.writeText("candidate")
        assertThrows(IllegalStateException::class.java) {
            exportPrototypeRollback(target, rollback) { target.writeText("Candidate"); state }
        }
        assertEquals("Candidate", target.readText())
        assertFalse(rollback.exists())
        for (suffix in listOf("-journal", "-wal", "-shm")) {
            val sidecar = File(target.path + suffix)
            assertThrows(IllegalArgumentException::class.java) {
                exportPrototypeRollback(target, rollback) { sidecar.writeText("pending"); state }
            }
            assertThrows(IllegalArgumentException::class.java) {
                exportPrototypeRollback(target, rollback) { error("must not read") }
            }
            assertEquals("pending", sidecar.readText())
            assertFalse(rollback.exists())
            Files.delete(sidecar.toPath())
        }
        assertEquals(listOf(target), temporary.root.canonicalFile.listFiles()!!.toList())
    }

    @Test fun rollbackCannotReplaceOriginalOrCompetingWriter() {
        target.writeText("candidate")
        source.writeText("original")
        val elsewhere = File(temporary.newFolder("other"), rollback.name).canonicalFile
        for (file in listOf(source, elsewhere, File(temporary.root, "plain.json").canonicalFile)) {
            assertThrows(IllegalArgumentException::class.java) {
                exportPrototypeRollback(target, file) { error("must not read") }
            }
        }
        for (suffix in listOf(".new", "")) {
            val occupied = File(rollback.path + suffix)
            assertThrows(IllegalArgumentException::class.java) {
                exportPrototypeRollback(target, rollback) {
                    Files.createLink(occupied.toPath(), source.toPath())
                    state
                }
            }
            assertThrows(IllegalArgumentException::class.java) {
                exportPrototypeRollback(target, rollback) { error("must not read") }
            }
            assertEquals("original", occupied.readText())
            Files.delete(occupied.toPath())
        }
        assertEquals("original", source.readText())
        assertEquals("candidate", target.readText())
    }
}
