package com.example.reader.data.classification

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.DigestInputStream
import java.security.MessageDigest

/** Offline only. Caller owns an immutable v1 copy and an exclusive private scratch directory.
 * Produces a closed candidate, never an active store. No fallback if hard links are unavailable.
 */
internal class PrototypeMigration(
    private val initialize: (File, ClassificationState, String) -> Unit = { file, state, digest ->
        PrototypeStore.create(file).use { it.initialize(state, digest) }
    },
    private val reopen: (File, String) -> ClassificationState = { file, digest ->
        PrototypeStore.open(file).use {
            it.verify()
            check(it.sourceDigest() == digest)
            it.load()
        }
    },
) {
    fun migrate(source: File, target: File) {
        require(source.isAbsolute && Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS))
        require(target.isAbsolute && target.name.endsWith(".candidate.db") && target == target.canonicalFile)
        requireVacant(target)
        val size = Files.size(source.toPath())
        val hash = MessageDigest.getInstance("SHA-256")
        val state = Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use {
            ClassificationJson(DigestInputStream(it, hash)).readSnapshot()
        }
        val bytes = hash.digest()
        val digest = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val directory = Files.createTempDirectory(target.parentFile!!.toPath(), "migration-").toFile()
        val staged = File(directory, "verified.candidate.db")
        try {
            initialize(staged, state, digest)
            check(state.matches(reopen(staged, digest))) { "Candidate differs from v1" }
            check(Files.isRegularFile(staged.toPath(), NOFOLLOW_LINKS))
            check(directory.listFiles()?.singleOrNull() == staged) { "Candidate is not standalone" }
            // Check the original bytes again, not just parsed values or timestamps.
            Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(8192)
                var remaining = size
                while (remaining > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    check(n > 0)
                    hash.update(buffer, 0, n)
                    remaining -= n
                }
                check(input.read() == -1 && bytes.contentEquals(hash.digest()))
            }
            requireVacant(target)
            // ATOMIC_MOVE may replace an existing file. link(2) fails if the name was taken.
            Files.createLink(target.toPath(), staged.toPath())
        } finally {
            // Only our fresh directory. Never delete target, source or any of their sidecars.
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    private fun requireVacant(file: File) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            require(Files.notExists(File(file.path + suffix).toPath(), NOFOLLOW_LINKS))
        }
    }
}
