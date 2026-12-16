package com.example.reader.data.classification

import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Debug only. Caller supplies frozen inputs and an exclusive private noBackup directory.
 * Each operation consumes and clears its password. Run off the main thread.
 */
internal class PrototypeBackup(
    private val migration: PrototypeMigration = PrototypeMigration(),
    private val load: (File) -> ClassificationState = { source ->
        PrototypeStore.open(source).use { it.verify(); it.load() }
    },
) {
    fun export(source: File, archive: File, password: CharArray) = consume(password) {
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
        save(state, archive, password)
    }

    fun export(state: ClassificationState, archive: File, password: CharArray) = consume(password) {
        checkArchive(archive, creating = true)
        save(state, archive, password)
    }

    private fun save(state: ClassificationState, archive: File, password: CharArray) {
        scratch(archive) { snapshot ->
            ClassificationStorage(snapshot).save(state)
            val plain = readBounded(snapshot, 1, MAX_PLAIN)
            val header = newHeader(plain.size)
            val encrypted = try {
                val decoded = ClassificationJson(plain.inputStream()).readSnapshot()
                require(state.matches(decoded)) { "Lossy classification snapshot" }
                cipher(Cipher.ENCRYPT_MODE, header, password).doFinal(plain)
            } finally {
                plain.fill(0)
            }
            Files.delete(snapshot.toPath())
            val staged = File(snapshot.parentFile, "sealed")
            staged.outputStream().use {
                it.write(header)
                it.write(encrypted)
                it.fd.sync()
            }
            // No rename fallback: even a racing creator must retain its file.
            Files.createLink(archive.toPath(), staged.toPath())
        }
    }

    fun restore(archive: File, target: File, password: CharArray) = consume(password) {
        checkArchive(archive, creating = false)
        checkCandidate(target, archive)
        require(Files.notExists(target.toPath(), NOFOLLOW_LINKS))
        val overhead = HEADER_SIZE + TAG_SIZE
        val bytes = readBounded(archive, overhead + 1, overhead + MAX_PLAIN)
        val header = bytes.copyOf(HEADER_SIZE)
        val fields = ByteBuffer.wrap(header)
        require(fields.long == MAGIC && fields.int == VERSION && fields.int == ITERATIONS)
        require(fields.int == bytes.size - overhead)
        // Do not write or parse any plaintext before the entire message authenticates.
        val plain = cipher(Cipher.DECRYPT_MODE, header, password)
            .doFinal(bytes, HEADER_SIZE, bytes.size - HEADER_SIZE)
        try {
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

    private fun readBounded(file: File, min: Int, max: Int): ByteArray {
        val path = file.toPath()
        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val size = Files.size(path)
        require(size in min.toLong()..max.toLong())
        return DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use { input ->
            ByteArray(size.toInt()).also { input.readFully(it); require(input.read() == -1) }
        }
    }

    private fun consume(password: CharArray, action: () -> Unit) {
        try {
            require(password.size in 12..256 && password.any { !it.isWhitespace() })
            // Reject malformed UTF-16 without creating a String or an encoded password copy.
            var index = 0
            while (index < password.size) {
                val c = password[index++]
                require(c != '\u0000' && !c.isLowSurrogate())
                if (c.isHighSurrogate()) require(index < password.size && password[index++].isLowSurrogate())
            }
            action()
        } finally {
            password.fill('\u0000')
        }
    }

    private fun newHeader(length: Int): ByteArray {
        val random = SecureRandom()
        return ByteBuffer.allocate(HEADER_SIZE)
            .putLong(MAGIC).putInt(VERSION).putInt(ITERATIONS).putInt(length)
            .put(ByteArray(SALT_SIZE).also(random::nextBytes))
            .put(ByteArray(NONCE_SIZE).also(random::nextBytes)).array()
    }

    private fun cipher(mode: Int, header: ByteArray, password: CharArray): Cipher {
        val nonceStart = HEADER_SIZE - NONCE_SIZE
        val salt = DOMAIN + header.copyOfRange(nonceStart - SALT_SIZE, nonceStart)
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        val raw = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        try {
            require(raw.size == 32)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(raw, "AES"), GCMParameterSpec(TAG_SIZE * 8, header, nonceStart, NONCE_SIZE))
                updateAAD(header)
            }
        } finally {
            raw.fill(0)
        }
    }

    private companion object {
        const val MAX_PLAIN = 32 * 1024 * 1024
        const val MAGIC = 0x5058434c42414b31L // PXCLBAK1
        const val VERSION = 1
        const val ITERATIONS = 600_000
        const val SALT_SIZE = 16
        const val NONCE_SIZE = 12
        const val TAG_SIZE = 16
        const val HEADER_SIZE = 20 + SALT_SIZE + NONCE_SIZE
        val DOMAIN = "PixScroll/classification/backup/v1\u0000".toByteArray(Charsets.US_ASCII)
    }
}
