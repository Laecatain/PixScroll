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

/** Real v1 files and filesystem publication, injected candidate IO. No Android SQLite stubs. */
class PrototypeMigrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val source get() = File(temporary.root, "copy.json").canonicalFile
    private val target get() = File(temporary.root, "test.candidate.db").canonicalFile
    private val identity = VideoIdentity("test:1", VideoStamp("片.mp4", "/test/片.mp4", 5000000000L, 101))
    private val orphan = identity.copy(stamp = identity.stamp.copy(dateModified = 102))
    private val group = PersonGroup(UUID(1, 2), "face-group-0001")
    private val local = PersonGroup(UUID(3, 4), PersonGroup.LOCAL_GROUP)
    private val labels = linkedSetOf(ClassificationLabel.TRAVEL, ClassificationLabel.HD)
    private val row = VideoClassification(identity, labels, setOf(group), linkedSetOf(OpenTag("Zed", 256), OpenTag("山", 1)))
    private val decisions = linkedSetOf(OpenLabelDecision("Zed", null), OpenLabelDecision("山", "峰"), OpenLabelDecision("A", "峰"))
    private val state = ClassificationState(
        mapOf(identity.mediaKey to row), mapOf(orphan to labels),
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
            { it.updated(corrections = mapOf(orphan to labels.reversed().toSet())) },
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
}
