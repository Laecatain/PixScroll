package com.example.reader.data.classification

import com.example.reader.data.classification.ClassificationLabel.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClassificationV2StorageTest {
    @get:Rule val temp = TemporaryFolder()
    private val file by lazy { File(temp.root, "labels.json") }
    private val storage by lazy { ClassificationStorage(file) }
    private val video = InventoryRow("test:1", VideoStamp("a.mp4", "/a.mp4", 200, 100), true)
    private val id = video.identity()!!
    private val orphan = id.copy(mediaKey = "test:2", stamp = id.stamp.copy(size = 201))
    private val raw = VideoClassification(id, linkedSetOf(UNKNOWN, GAME_HUD, ANIMATION), emptySet())
    private val mixed = FixedLabelCorrection(setOf(ANIMATION), linkedSetOf(GAMEPLAY, LIVE_ACTION))
    private val legacy = ClassificationState(
        classifications = mapOf(id.mediaKey to raw),
        corrections = mapOf(orphan to FixedLabelCorrection(setOf(HD))),
    )
    private val upgraded = legacy.updated(corrections = legacy.corrections + (id to mixed))

    @Test fun `legacy bytes stay stable and upgrade preserves both ordered sets through later removals`() {
        storage.save(legacy)
        val bytes = file.readBytes()
        assertFalse(file.readText().contains("addedLabels"))
        val previous = storage.load()
        assertEquals(1, previous.schemaVersion)
        storage.save(previous)
        assertArrayEquals(bytes, file.readBytes())

        storage.save(upgraded)
        val loaded = storage.load()
        assertTrue(upgraded.matches(loaded))
        assertEquals(2, loaded.schemaVersion)
        assertTrue(file.readText().contains(""""labels":["HD"],"addedLabels":[]"""))
        assertEquals(listOf(GAME_HUD, GAMEPLAY, LIVE_ACTION), loaded.classificationFor(id)!!.labels.toList())
        assertTrue(raw.matches(loaded.classifications.getValue(id.mediaKey)))
        assertNull(loaded.classificationFor(orphan))
        assertNull(loaded.classificationFor(id.copy(stamp = orphan.stamp)))
        storage.save(loaded.updated(corrections = previous.corrections))
        val removed = storage.load()
        assertEquals(2, removed.schemaVersion)
        assertTrue(raw.matches(removed.classificationFor(id)!!))
        assertFalse(previous.matches(removed))
    }

    @Test fun `manual choices survive exclusions reimport key rotation and clearing just imports`() = runBlocking {
        storage.save(upgraded)
        val repo = ClassificationRepository(storage)
        repo.setExcluded(id, ANIMATION, false)
        repo.setExcluded(id, GAMEPLAY, true)
        assertEquals(mixed.added, storage.load().corrections.getValue(id).added)
        assertTrue(storage.load().corrections.getValue(id).excluded.isEmpty())
        repo.setExcluded(id, ANIMATION, true)
        assertTrue(upgraded.matches(storage.load()))

        val rotated = video.copy(mediaKey = "test:3")
        val next = rotated.identity()!!
        for (answer in listOf("GAMEPLAY", "UNKNOWN")) {
            val input = """{"schemaVersion":1,"results":[{"mediaKey":"test:1","name":"a.mp4","path":"/a.mp4",
                "size":200,"dateModified":100,"labels":[{"id":"$answer"}],"addedLabels":["SCREEN_RECORDING"]}]}"""
            val preview = repo.previewRows(input.byteInputStream(), listOf(rotated))
            assertTrue(repo.applyRows(preview, listOf(rotated)))
            val saved = storage.load()
            assertFalse(id in saved.corrections)
            assertEquals(mixed, saved.corrections[next])
            assertEquals(setOf(GAMEPLAY, LIVE_ACTION, GAME_HUD), saved.classificationFor(next)!!.labels)
            assertEquals(setOf(ClassificationLabel.fromId(answer), GAME_HUD), saved.classifications.getValue(next.mediaKey).labels)
        }
        repo.clearClassifications()
        val cleared = storage.load()
        assertEquals(2, cleared.schemaVersion)
        assertNull(cleared.classificationFor(next))
        assertEquals(mixed, cleared.corrections[next])
        repo.clearClassifications(resetCorrections = true)
        assertTrue(ClassificationState().matches(storage.load()))
    }

    @Test fun `never accept a mixed layout regardless of field order`() {
        val key = """"mediaKey":"test:1","name":"a.mp4","path":"/a.mp4","size":200,"dateModified":100"""
        val old = """{$key,"labels":["HD"]}"""
        val new = """{$key,"labels":["HD"],"addedLabels":["GAMEPLAY"]}"""
        val other = new.replace("test:1", "test:2")
        for ((version, rows) in listOf(
            1 to new, 2 to old, 3 to new, 2 to "$old,$other", 1 to "$other,$old", 2 to "$new,$new",
            2 to new.replace("GAMEPLAY", "UNKNOWN"), 2 to new.replace("HD", "GAMEPLAY"),
            2 to new.replace("GAMEPLAY", """GAMEPLAY","GAMEPLAY"""),
            2 to new.replace("""["GAMEPLAY"]""", "null"),
            2 to """{$key,"labels":[],"addedLabels":[]}""",
        )) {
            val header = """"schemaVersion":$version"""
            val body = """"classifications":[],"corrections":[$rows]"""
            for (json in listOf("{$header,$body}", "{$body,$header}")) {
                file.writeText(json)
                assertThrows(ClassificationFormatException::class.java) { storage.load() }
                assertEquals(json, file.readText())
            }
        }
    }

    @Test fun `invalid or over budget upgrade cannot replace a valid v1 file`() {
        storage.save(legacy)
        val bytes = file.readBytes()
        val longPath = id.stamp.copy(path = "/" + "山".repeat(8100) + "/a.mp4")
        val over = legacy.updated(corrections = (1..1400).associate {
            id.copy(mediaKey = "test:$it", stamp = longPath) to mixed
        })
        assertEquals(ClassificationLimit.BYTES, assertThrows(ClassificationCapacityException::class.java) {
            storage.save(over)
        }.limit)
        assertArrayEquals(bytes, file.readBytes())
        for (bad in listOf(
            ClassificationState(corrections = mapOf(id to mixed), schemaVersion = 1),
            ClassificationState(corrections = mapOf(id to FixedLabelCorrection(setOf(GAMEPLAY), setOf(GAMEPLAY)))),
            ClassificationState(corrections = mapOf(id to FixedLabelCorrection(emptySet(), setOf(HD)))),
            ClassificationState(corrections = mapOf(id to FixedLabelCorrection(emptySet()))),
        )) {
            assertThrows(ClassificationFormatException::class.java) { storage.save(bad) }
            assertArrayEquals(bytes, file.readBytes())
            assertFalse(File(file.path + ".new").exists())
        }
    }
}
