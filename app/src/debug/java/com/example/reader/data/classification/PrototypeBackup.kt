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
    private val load: (File) -> ClassificationState = ::loadVerifiedCandidate,
) {
    fun export(source: File, archive: File, password: CharArray) =
        ClassificationBackupFormat.withPasswordBlocking(password) { cipher ->
            checkArchive(archive, creating = true)
            exportCandidate(source, archive, load) { staged, state -> writeArchive(staged, state, cipher) }
        }

    fun export(state: ClassificationState, archive: File, password: CharArray) =
        ClassificationBackupFormat.withPasswordBlocking(password) { cipher ->
            checkArchive(archive, creating = true)
            state.requirePrototypeV1()
            withPrototypeScratch(archive) { staged ->
                writeArchive(staged, state, cipher)
                Files.createLink(archive.toPath(), staged.toPath())
            }
        }

    private fun writeArchive(staged: File, state: ClassificationState, cipher: ClassificationBackupCipher) {
        staged.outputStream().use { output ->
            cipher.encrypt(state, output)
            output.fd.sync()
        }
    }

    fun restore(archive: File, target: File, password: CharArray) =
        ClassificationBackupFormat.withPasswordBlocking(password) { cipher ->
            checkArchive(archive, creating = false)
            requireStandaloneCandidate(target, archive)
            require(Files.notExists(target.toPath(), NOFOLLOW_LINKS))
            require(Files.isRegularFile(archive.toPath(), NOFOLLOW_LINKS))
            val overhead = ClassificationBackupFormat.HEADER_BYTES + ClassificationBackupFormat.TAG_BYTES
            val size = Files.size(archive.toPath())
            require(size in (overhead + 1).toLong()..ClassificationBackupFormat.MAX_ARCHIVE_BYTES.toLong())
            withPrototypeScratch(archive) { snapshot ->
                Files.newInputStream(archive.toPath(), NOFOLLOW_LINKS).use { input ->
                    cipher.withDecrypted(input) { plain ->
                        // Validate the complete snapshot before staging any bytes.
                        ClassificationJson(plain).readSnapshot().requirePrototypeV1()
                        plain.reset()
                        Files.newOutputStream(snapshot.toPath(), CREATE_NEW).use { plain.copyTo(it) }
                    }
                }
                migration.migrate(snapshot, target)
            }
        }

    private fun checkArchive(file: File, creating: Boolean) {
        require(file.isAbsolute && file == file.canonicalFile && file.name.endsWith(".pxbackup"))
        if (creating) require(Files.notExists(file.toPath(), NOFOLLOW_LINKS))
    }
}
