package com.example.reader.data.classification

import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest

/** Debug only. A frozen, closed candidate and a new file in the same exclusive noBackup directory. */
internal fun exportPrototypeRollback(
    source: File,
    target: File,
    load: (File) -> ClassificationState = ::loadVerifiedCandidate,
) {
    require(target.isAbsolute && target == target.canonicalFile && target.name.endsWith(".rollback.json"))
    exportCandidate(source, target, load) { staged, state ->
        val storage = ClassificationStorage(staged)
        storage.save(state)
        Files.newInputStream(staged.toPath(), NOFOLLOW_LINKS).use {
            ClassificationJson(it).readSnapshot(expected = state)
        }
        check(state.matches(storage.load())) { "Rollback differs from candidate" }
    }
}

internal fun loadVerifiedCandidate(copy: File): ClassificationState =
    PrototypeStore.open(copy).use { it.verify(); it.load() }

internal fun requireStandaloneCandidate(file: File, sibling: File) {
    require(file.isAbsolute && file == file.canonicalFile && file.name.endsWith(".candidate.db"))
    require(file.parentFile == sibling.parentFile)
    for (suffix in listOf("-journal", "-wal", "-shm")) {
        require(Files.notExists(File(file.path + suffix).toPath(), NOFOLLOW_LINKS))
    }
}

internal fun exportCandidate(
    source: File,
    target: File,
    load: (File) -> ClassificationState,
    write: (File, ClassificationState) -> Unit,
) {
    fun requireVacant() {
        require(Files.notExists(target.toPath(), NOFOLLOW_LINKS))
        if (target.name.endsWith(".rollback.json")) {
            require(Files.notExists(File(target.path + ".new").toPath(), NOFOLLOW_LINKS))
        }
    }
    requireVacant()
    requireStandaloneCandidate(source, target)
    require(Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS))
    val size = Files.size(source.toPath())
    require(size in 1L..128L * 1024 * 1024)
    // SQLite can change the header on open. Only give it a private copy.
    val (digest, state) = withPrototypeScratch(target) { snapshot ->
        val copy = File(snapshot.parentFile, "source.candidate.db")
        val digest = Files.newOutputStream(copy.toPath(), CREATE_NEW).use { boundedDigest(source, size, it) }
        digest to load(copy)
    }
    state.requirePrototypeV1()
    withPrototypeScratch(target) { staged ->
        write(staged, state)
        // meta.sourceDigest identifies the original v1, not edits committed since migration.
        check(digest.contentEquals(boundedDigest(source, size)))
        requireStandaloneCandidate(source, target)
        requireVacant()
        Files.createLink(target.toPath(), staged.toPath())
    }
}

internal fun boundedDigest(file: File, size: Long, copy: OutputStream? = null): ByteArray {
    val hash = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(8192)
        var remaining = size
        while (remaining > 0) {
            val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            check(count > 0)
            hash.update(buffer, 0, count)
            copy?.write(buffer, 0, count)
            remaining -= count
        }
        check(input.read() == -1)
    }
    return hash.digest()
}

internal fun <T> withPrototypeScratch(target: File, block: (File) -> T): T {
    val dir = Files.createTempDirectory(target.parentFile!!.toPath(), "backup-")
    try {
        return block(dir.resolve("snapshot").toFile())
    } finally {
        // Only files in this invocation's own directory, including SQLite sidecars.
        Files.newDirectoryStream(dir).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
        Files.delete(dir)
    }
}
