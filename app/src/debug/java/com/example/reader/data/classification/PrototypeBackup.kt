package com.example.reader.data.classification

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW

/** Debug only. Caller supplies frozen inputs and an exclusive private noBackup directory.
 * Each operation consumes and clears its password. Run off the main thread.
 * The v1 encryption envelope and password policy are shared with production in main.
 */
internal class PrototypeBackup(
    private val migration: PrototypeMigration = PrototypeMigration(),
    private val load: (File) -> ClassificationState = { source ->
        PrototypeStore.open(source).use { it.verify(); it.load() }
    },
) {
    fun export(source: File, archive: File, password: CharArray) =
        ClassificationBackupFormat.withPasswordBlocking(password) { cipher ->
            checkArchive(archive, creating = true)
            checkCandidate(source, archive)
            require(Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS))
            val length = Files.size(source.toPath())
            require(length in 1L..128L * 1024 * 1024)
            // PrototypeStore opens read-write. Give it only a bounded private copy of the closed DB.
            val state = scratch(archive) { snapshot ->
                val copy = File(snapshot.parentFile, "source.candidate.db")
                Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use { input ->
                    Files.newOutputStream(copy.toPath(), CREATE_NEW).use { output ->
                        var remaining = length
                        val buffer = ByteArray(8192)
                        while (remaining > 0) {
                            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                            check(count > 0)
                            output.write(buffer, 0, count)
                            remaining -= count
                        }
                        check(input.read() == -1)
                    }
                }
                load(copy)
            }
            save(state, archive, cipher)
        }

    fun export(state: ClassificationState, archive: File, password: CharArray) =
        ClassificationBackupFormat.withPasswordBlocking(password) { cipher ->
            checkArchive(archive, creating = true)
            save(state, archive, cipher)
        }

    private fun save(state: ClassificationState, archive: File, cipher: ClassificationBackupCipher) {
        scratch(archive) { staged ->
            staged.outputStream().use { output ->
                cipher.encrypt(state, output)
                output.fd.sync()
            }
            // No rename fallback: even a racing creator must retain its file.
            Files.createLink(archive.toPath(), staged.toPath())
        }
    }

    fun restore(archive: File, target: File, password: CharArray) =
        ClassificationBackupFormat.withPasswordBlocking(password) { cipher ->
            checkArchive(archive, creating = false)
            checkCandidate(target, archive)
            require(Files.notExists(target.toPath(), NOFOLLOW_LINKS))
            require(Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS))
            val overhead = ClassificationBackupFormat.HEADER_BYTES + ClassificationBackupFormat.TAG_BYTES
            val size = Files.size(archive.toPath())
            require(size in (overhead + 1).toLong()..ClassificationBackupFormat.MAX_ARCHIVE_BYTES.toLong())
            val plain = Files.newInputStream(archive.toPath(), NOFOLLOW_LINKS).use { cipher.decrypt(it) }
            try {
                // The envelope is authenticated. Reject lossy/unsupported v1 before staging it.
                ClassificationJson(plain.inputStream()).readSnapshot()
                scratch(archive) { snapshot ->
                    Files.write(snapshot.toPath(), plain, CREATE_NEW)
                    plain.fill(0)
                    migration.migrate(snapshot, target)
                }
            } finally {
                plain.fill(0)
            }
        }

    private fun checkArchive(file: File, creating: Boolean) {
        require(file.isAbsolute && file == file.canonicalFile && file.name.endsWith(".pxbackup"))
        if (creating) require(Files.notExists(file.toPath(), NOFOLLOW_LINKS))
    }

    private fun checkCandidate(file: File, archive: File) {
        require(file.isAbsolute && file == file.canonicalFile && file.name.endsWith(".candidate.db"))
        require(file.parentFile == archive.parentFile)
        for (suffix in listOf("-journal", "-wal", "-shm")) {
            require(Files.notExists(File(file.path + suffix).toPath(), NOFOLLOW_LINKS))
        }
    }

    private fun <T> scratch(archive: File, block: (File) -> T): T {
        val dir = Files.createTempDirectory(archive.parentFile!!.toPath(), "backup-")
        try {
            return block(dir.resolve("snapshot").toFile())
        } finally {
            // Only files in this invocation's own directory, including SQLite sidecars.
            Files.newDirectoryStream(dir).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
            Files.delete(dir)
        }
    }
}
