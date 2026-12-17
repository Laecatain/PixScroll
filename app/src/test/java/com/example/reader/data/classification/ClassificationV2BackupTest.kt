package com.example.reader.data.classification

import com.example.reader.data.classification.ClassificationLabel.*
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

/** Strict inner snapshots and add-only planning, independent of the encrypted envelope. */
class ClassificationV2BackupTest {
    private val id = VideoIdentity("k1", VideoStamp("a.mp4", "/a.mp4", 100, 1))
    private val other = id.copy(stamp = id.stamp.copy(dateModified = 2))
    private val exclusion = FixedLabelCorrection(setOf(ANIMATION))
    private val manual = FixedLabelCorrection(emptySet(), setOf(GAMEPLAY))
    private val mixed = FixedLabelCorrection(linkedSetOf(HD, TRAVEL), linkedSetOf(GAMEPLAY, LIVE_ACTION))

    private fun encoded(state: ClassificationState): ClassificationJson {
        val output = ByteArrayOutputStream()
        writeClassificationState(output, state)
        return ClassificationJson(output.toByteArray().inputStream())
    }

    @Test fun `strict decoding checks version even after the last correction and with empty tables`() {
        val identity = """"mediaKey":"k1","name":"a.mp4","path":"/a.mp4","size":100,"dateModified":1"""
        val legacy = """{$identity,"labels":["ANIMATION"]}"""
        val valid = """{$identity,"addedLabels":["GAMEPLAY"],"labels":[]}"""
        fun json(rows: String, version: Int = 2) =
            ClassificationJson("""{"corrections":[$rows],"classifications":[],"schemaVersion":$version}""".byteInputStream())

        assertTrue(exclusion.matches(json(legacy, 1).readSnapshot().corrections.getValue(id)))
        assertTrue(manual.matches(json(valid).readSnapshot().corrections.getValue(id)))
        val empty = json("").readSnapshot()
        assertEquals(2, empty.schemaVersion)
        assertFalse(empty.matches(ClassificationState()))
        assertSame(empty, encoded(empty).readSnapshot(expected = empty))
        assertThrows(ClassificationFormatException::class.java) { json("", 1).readSnapshot(expected = empty) }
        assertThrows(ClassificationFormatException::class.java) { json("", 3).readSnapshot() }
        for ((version, rows) in listOf(
            1 to """{$identity,"labels":["ANIMATION"],"addedLabels":[]}""",
            2 to legacy,
            2 to "$valid,$valid",
            2 to """{$identity,"addedLabels":["GAMEPLAY"]}""",
            2 to """{$identity,"labels":[],"addedLabels":[]}""",
            2 to """{$identity,"labels":["GAMEPLAY"],"addedLabels":["GAMEPLAY"]}""",
            2 to """{$identity,"labels":[],"addedLabels":["GAMEPLAY","GAMEPLAY"]}""",
            2 to """{$identity,"labels":[],"addedLabels":["UNKNOWN"]}""",
            2 to """{$identity,"labels":[],"addedLabels":["GAME_HUD"]}""",
            2 to """{$identity,"labels":[],"addedLabels":["UNRECOGNIZED"]}""",
            2 to """{$identity,"labels":[],"addedLabels":["GAMEPLAY"],"extra":true}""",
        )) {
            assertThrows(ClassificationFormatException::class.java) { json(rows, version).readSnapshot() }
            assertThrows(ClassificationFormatException::class.java) {
                planClassificationRestore(ClassificationState(), json(rows, version))
            }
        }
    }

    @Test fun `each collection order affects export verification and restore conflicts`() {
        val current = ClassificationState(corrections = mapOf(id to mixed))
        for (reversed in listOf(
            FixedLabelCorrection(mixed.excluded.reversed().toSet(), mixed.added),
            FixedLabelCorrection(mixed.excluded, mixed.added.reversed().toSet()),
        )) {
            val backup = ClassificationState(corrections = mapOf(id to reversed))
            assertFalse(current.matches(backup))
            assertThrows(ClassificationFormatException::class.java) { encoded(backup).readSnapshot(expected = current) }
            val plan = planClassificationRestore(current, encoded(backup))
            assertSame(current, plan.state)
            assertEquals(1, plan.conflictCount)
            assertEquals(0, plan.unchangedCount)
        }
    }

    @Test fun `only newly restored additions upgrade a local v1 and v1 cannot downgrade v2`() {
        val local = ClassificationState(corrections = mapOf(id to exclusion))
        val archived = ClassificationState(corrections = linkedMapOf(id to manual, other to exclusion))
        val kept = planClassificationRestore(local, encoded(archived))
        assertEquals(1, kept.addedCount)
        assertEquals(1, kept.conflictCount)
        assertEquals(1, kept.state.schemaVersion)
        assertEquals(2, kept.archiveSchemaVersion)
        assertEquals(0, kept.addedLabelCount)
        assertTrue(exclusion.matches(kept.state.corrections.getValue(id)))
        assertTrue(exclusion.matches(kept.state.corrections.getValue(other)))

        val v2 = ClassificationState(corrections = mapOf(id to manual))
        val reverse = planClassificationRestore(v2, encoded(kept.state))
        assertEquals(1, reverse.addedCount)
        assertEquals(1, reverse.conflictCount)
        assertTrue(archived.matches(reverse.state))
        val afterUndo = ClassificationState(schemaVersion = 2)
        val restored = planClassificationRestore(afterUndo, encoded(local))
        assertEquals(2, restored.state.schemaVersion)
        assertEquals(1, restored.archiveSchemaVersion)
        assertEquals(0, restored.addedLabelCount)
        assertTrue(exclusion.matches(restored.state.corrections.getValue(id)))
    }
}
