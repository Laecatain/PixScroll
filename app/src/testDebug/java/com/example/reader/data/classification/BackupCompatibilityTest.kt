package com.example.reader.data.classification

import java.io.File
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupCompatibilityTest {
    @get:Rule val temp = TemporaryFolder()

    // Frozen independent Node crypto vector: UTF-8 password, salt 00..0f, nonce 10..1b.
    // Keep this separate from the shared codec: symmetric changes must not silently break v1.
    private val vector = Base64.getDecoder().decode(
        "UFhDTEJBSzEAAAABAAknwAAAAJ4AAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobI2CACVsi0gafHVbMvFbYJK5HBm5whqEX" +
            "qfVFMlt/VFT7x8rEuSouVrjZ8tVFxf9rduF1BYP5I+IojAR7SR8acBOqzqu2bT/be7g6/7e5lS2/yMZx323w9DUlZDPOdLwi" +
            "9P/75lfDmJ6rQ9YanAKFUO0WhT6Yfp9GlFW/14WUFT2gvV4NQ/jUDNXDnbNTffDQIWmMa9DiOrDK6wq8TCDPFCIRS7vj+JPQQ7M0FPmz",
    )

    @Test fun independentV1WithOnlyAnOrphanCorrectionRestoresAndReexportsToDebug() = runBlocking {
        val root = temp.root.canonicalFile
        val live = File(root, "live.json")
        val repo = ClassificationRepository(ClassificationStorage(live))
        val preview = repo.previewRestore(vector.inputStream(), "Backup-合成-2026".toCharArray())
        assertFalse(live.exists())
        assertEquals(0, preview.videoCount)
        assertEquals(1, preview.correctionCount)
        assertEquals(1, preview.addedCount)
        assertTrue(repo.applyRestore(preview))
        val id = VideoIdentity("synthetic:1", VideoStamp("a.mp4", "/s/a.mp4", 1, 2))
        val expected = mapOf(id to FixedLabelCorrection(setOf(ClassificationLabel.HD)))
        assertEquals(expected, ClassificationStorage(live).load().corrections)

        val archive = File(root, "export.pxbackup")
        archive.outputStream().use { repo.exportBackup(it, "New-合成-password".toCharArray()) }
        lateinit var restored: ClassificationState
        val migration = PrototypeMigration(
            initialize = { staged, snapshot, digest -> restored = snapshot; staged.writeText(digest) },
            reopen = { staged, digest -> assertEquals(digest, staged.readText()); restored },
        )
        PrototypeBackup(migration).restore(archive, File(root, "test.candidate.db"), "New-合成-password".toCharArray())
        assertEquals(1, restored.schemaVersion)
        assertEquals(expected, restored.corrections)
    }
}
