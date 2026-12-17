package com.example.reader.data.classification

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Actual JVM JCA, snapshot codec, migration and filesystem. Only candidate DB IO is simulated. */
class PrototypeBackupTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun file(name: String) = File(temporary.root, name).canonicalFile
    private val archive get() = file("test.pxbackup")
    private val target get() = file("restored.candidate.db")
    private fun password() = "Offline-仅合成-2026".toCharArray()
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
    private var reopened = false
    private fun fake(transform: (ClassificationState) -> ClassificationState = { it }) = PrototypeBackup(
        migration = PrototypeMigration(
            initialize = { staged, snapshot, digest ->
                assertFalse(target.exists())
                saved = snapshot
                staged.writeText(digest)
            },
            reopen = { staged, digest ->
                assertEquals(digest, staged.readText())
                reopened = true
                transform(saved)
            },
        ),
        load = { copy ->
            assertEquals("candidate", copy.readText())
            copy.writeText("simulated SQLite write")
            File(copy.path + "-journal").writeText("temporary")
            state
        },
    )

    private fun only(vararg expected: File) {
        assertEquals(expected.toSet(), temporary.root.canonicalFile.listFiles()!!.toSet())
    }

    @Test fun randomSaltAndNonceWithVerifiedOrderedRestore() {
        val backup = fake()
        val source = file("source.candidate.db").apply { writeText("candidate") }
        val other = file("other.pxbackup")
        val first = password()
        backup.export(source, archive, first)
        assertTrue(first.all { it == '\u0000' })
        backup.export(state, other, password())
        val a = archive.readBytes()
        val b = other.readBytes()
        assertFalse(a.copyOfRange(20, 36).contentEquals(b.copyOfRange(20, 36)))
        assertFalse(a.copyOfRange(36, 48).contentEquals(b.copyOfRange(36, 48)))
        assertFalse(a.toString(Charsets.UTF_8).contains("test:1"))
        val key = password()
        backup.restore(archive, target, key)
        assertTrue(key.all { it == '\u0000' })
        assertTrue(reopened && target.isFile && state.matches(saved))
        assertTrue(saved.classificationFor(identity)!!.personGroups.isEmpty())
        assertEquals(decisions.toList(), saved.openLabelDecisions.getValue(orphan).toList())
        assertEquals(listOf(local, group), saved.personCorrections.getValue(orphan).toList())
        assertEquals("candidate", source.readText())
        assertArrayEquals(a, archive.readBytes())
        only(source, archive, other, target)
    }

    @Test fun productionAndPrototypeRestoreEachOthersArchives() = runBlocking {
        val source = file("source.json")
        val storage = ClassificationStorage(source)
        storage.save(state)
        archive.outputStream().use { ClassificationRepository(storage).exportBackup(it, password()) }
        val prototype = fake()
        prototype.restore(archive, target, password())
        assertTrue(reopened && state.matches(saved))

        val other = file("prototype.pxbackup")
        prototype.export(saved, other, password())
        val restored = file("restored.json")
        val repository = ClassificationRepository(ClassificationStorage(restored))
        val preview = other.inputStream().use { repository.previewRestore(it, password()) }
        assertFalse(restored.exists())
        assertEquals(5, preview.addedCount)
        assertTrue(repository.applyRestore(preview))
        assertArrayEquals(source.readBytes(), restored.readBytes())
    }

    @Test fun wrongPasswordOrAuthenticatedFieldTamperCannotStartMigration() {
        val backup = fake()
        backup.export(state, archive, password())
        val original = archive.readBytes()
        for (index in listOf(-1, 20, 36, 48, original.lastIndex)) {
            val key = password()
            val bytes = original.clone()
            if (index < 0) key[0] = 'X' else bytes[index] = (bytes[index].toInt() xor 1).toByte()
            archive.writeBytes(bytes)
            assertThrows(AEADBadTagException::class.java) { backup.restore(archive, target, key) }
            assertTrue(key.all { it == '\u0000' })
            assertFalse(::saved.isInitialized)
            only(archive)
        }
    }

    @Test fun fixedHeaderLengthAndCapacityFailClosed() {
        val backup = fake()
        backup.export(state, archive, password())
        val original = archive.readBytes()
        fun rejected() {
            assertThrows(IllegalArgumentException::class.java) { backup.restore(archive, target, password()) }
            assertFalse(::saved.isInitialized)
            only(archive)
        }
        for (index in listOf(0, 11, 15, 19)) {
            archive.writeBytes(original.clone().also { it[index] = (it[index].toInt() xor 1).toByte() })
            rejected()
        }
        for (size in listOf(0, 47, 64, original.size - 1, original.size + 1)) {
            archive.writeBytes(original.copyOf(size))
            rejected()
        }
        RandomAccessFile(archive, "rw").use { it.setLength(32L * 1024 * 1024 + 65) }
        rejected()
    }

    @Test fun invalidOrLossyStateNeverPublished() {
        for (invalid in listOf(
            state.updated(classifications = mapOf("wrong-key" to row)),
            state.updated(corrections = mapOf(orphan to FixedLabelCorrection(emptySet()))),
            state.updated(schemaVersion = 2),
            state.updated(openLabelDecisions = mapOf(orphan to decisions + OpenLabelDecision("zed", null))),
            state.updated(classifications = (0..MAX_ROWS).associate { it.toString() to row }),
        )) {
            val key = password()
            assertThrows(IllegalArgumentException::class.java) { fake().export(invalid, archive, key) }
            assertTrue(key.all { it == '\u0000' })
            only()
        }
    }

    @Test fun v2CannotBeExportedOrRestoredByPrototype() = runBlocking {
        val added = FixedLabelCorrection(emptySet(), setOf(ClassificationLabel.GAMEPLAY))
        val v2 = state.updated(corrections = mapOf(orphan to added))
        val source = file("source.candidate.db").apply { writeText("candidate") }
        val exportKey = password()
        assertThrows(ClassificationFormatException::class.java) {
            PrototypeBackup(load = { v2 }).export(source, archive, exportKey)
        }
        assertTrue(exportKey.all { it == '\u0000' })
        assertEquals("candidate", source.readText())
        only(source)

        val snapshot = file("source.json")
        val storage = ClassificationStorage(snapshot)
        storage.save(v2)
        archive.outputStream().use { ClassificationRepository(storage).exportBackup(it, password()) }
        val before = archive.readBytes()
        val restoreKey = password()
        assertThrows(ClassificationFormatException::class.java) { fake().restore(archive, target, restoreKey) }
        assertTrue(restoreKey.all { it == '\u0000' })
        assertFalse(::saved.isInitialized)
        assertArrayEquals(before, archive.readBytes())
        assertTrue(v2.matches(storage.load()))
        only(source, snapshot, archive)
    }

    @Test fun authenticatedUnsupportedV1StillRejected() {
        // Independent envelope fixture, including the entire header as AAD.
        val plain = """{"schemaVersion":1,"classifications":[],"corrections":[],"extra":[]}""".toByteArray()
        val salt = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (it + 16).toByte() }
        val header = ByteBuffer.allocate(48).put("PXCLBAK1".toByteArray()).putInt(1).putInt(600_000)
            .putInt(plain.size).put(salt).put(nonce).array()
        val domain = "PixScroll/classification/backup/v1\u0000".toByteArray()
        val spec = PBEKeySpec(password(), domain + salt, 600_000, 256)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(raw, "AES"), GCMParameterSpec(128, nonce))
        raw.fill(0)
        cipher.updateAAD(header)
        archive.writeBytes(header + cipher.doFinal(plain))
        assertThrows(ClassificationFormatException::class.java) { fake().restore(archive, target, password()) }
        assertFalse(::saved.isInitialized)
        only(archive)
    }

    @Test fun reorderedReopenFailsAndCleansBothScratchDirectories() {
        val backup = fake { it.updated(openLabelDecisions = mapOf(orphan to decisions.reversed().toSet())) }
        backup.export(state, archive, password())
        assertThrows(IllegalStateException::class.java) { backup.restore(archive, target, password()) }
        assertTrue(reopened)
        only(archive)
    }

    @Test fun noOverwriteOrCrossDirectoryRestore() {
        val backup = fake()
        archive.writeText("keep")
        assertThrows(IllegalArgumentException::class.java) { backup.export(state, archive, password()) }
        assertEquals("keep", archive.readText())
        val elsewhere = File(temporary.newFolder("elsewhere"), target.name).canonicalFile
        assertThrows(IllegalArgumentException::class.java) { backup.restore(archive, elsewhere, password()) }
        backup.export(state, file("valid.pxbackup"), password())
        for (suffix in listOf("-wal", "")) {
            val occupied = File(target.path + suffix).apply { writeText("keep") }
            assertThrows(IllegalArgumentException::class.java) { backup.restore(file("valid.pxbackup"), target, password()) }
            assertEquals("keep", occupied.readText())
        }
        assertFalse(::saved.isInitialized)
    }

    @Test fun rejectsAndWipesUnsafePasswords() {
        for (value in listOf("", "short", " ".repeat(12), "x".repeat(257), "x".repeat(12) + '\uD800', "x".repeat(12) + '\u0000')) {
            val key = value.toCharArray()
            assertThrows(IllegalArgumentException::class.java) { fake().export(state, archive, key) }
            assertTrue(key.all { it == '\u0000' })
            only()
        }
    }
}
