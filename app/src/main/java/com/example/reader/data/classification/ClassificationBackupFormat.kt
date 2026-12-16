package com.example.reader.data.classification

import java.io.InputStream
import java.io.OutputStream
import java.io.SequenceInputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * The shared v1 backup envelope. Callers use [withPasswordBlocking] or
 * [withPasswordSuspending] so validation and wiping apply to every outcome.
 * The caller owns both streams; they are never closed here.
 */
internal object ClassificationBackupFormat {
    const val MAX_PLAIN_BYTES = 32 * 1024 * 1024
    const val HEADER_BYTES = 48
    const val TAG_BYTES = 16
    const val MAX_ARCHIVE_BYTES = MAX_PLAIN_BYTES + HEADER_BYTES + TAG_BYTES

    fun <T> withPasswordBlocking(password: CharArray, action: (ClassificationBackupCipher) -> T): T {
        try {
            validatePassword(password)
            return action(ClassificationBackupCipher(password))
        } finally {
            password.fill('\u0000')
        }
    }

    suspend fun <T> withPasswordSuspending(
        password: CharArray,
        action: suspend (ClassificationBackupCipher) -> T,
    ): T {
        try {
            validatePassword(password)
            return action(ClassificationBackupCipher(password))
        } finally {
            password.fill('\u0000')
        }
    }

    private fun validatePassword(password: CharArray) {
        require(password.size in 12..256 && password.any { !it.isWhitespace() })
        // Reject malformed UTF-16 without creating a String or an encoded password copy.
        var index = 0
        while (index < password.size) {
            val c = password[index++]
            require(c != '\u0000' && !c.isLowSurrogate())
            if (c.isHighSurrogate()) require(index < password.size && password[index++].isLowSurrogate())
        }
    }
}

/**
 * A password-scoped encoder/decoder. It is only created by the format wrapper, which wipes
 * the supplied array in a finally block. Methods do not retain either the password or keys.
 */
internal class ClassificationBackupCipher internal constructor(private val password: CharArray) {
    /**
     * Encodes the canonical v1 snapshot, verifies it round-trips without loss, then writes
     * the authenticated envelope. Capacity/format validation happens before the first
     * output byte. Caller-owned output may be partial if writing itself fails or is cancelled.
     */
    fun encrypt(state: ClassificationState, output: OutputStream, checkActive: () -> Unit = {}) {
        checkActive()
        SnapshotBuffer().use { plain ->
            writeClassificationState(plain, state)
            checkActive()
            plain.inputStream().use { ClassificationJson(it).readSnapshot(expected = state) }
            checkActive()
            val header = newHeader(plain.size)
            val cipher = cipher(Cipher.ENCRYPT_MODE, header)
            checkActive()
            output.write(header)
            plain.forEachChunk { bytes, length ->
                checkActive()
                val encrypted = cipher.update(bytes, 0, length)
                if (encrypted != null && encrypted.isNotEmpty()) output.write(encrypted)
            }
            checkActive()
            output.write(cipher.doFinal())
            output.flush()
        }
    }

    /**
     * Reads exactly one bounded envelope and authenticates every ciphertext byte before
     * returning plaintext. Truncated or trailing input fails with IllegalArgumentException;
     * a wrong password or modified authenticated bytes fails with AEADBadTagException.
     */
    fun decrypt(input: InputStream, checkActive: () -> Unit = {}): ByteArray {
        val header = ByteArray(ClassificationBackupFormat.HEADER_BYTES)
        readFully(input, header, checkActive)
        val fields = ByteBuffer.wrap(header)
        require(fields.long == MAGIC && fields.int == VERSION && fields.int == ITERATIONS) {
            "Unsupported backup envelope"
        }
        val plainLength = fields.int
        require(plainLength in 1..ClassificationBackupFormat.MAX_PLAIN_BYTES) { "Invalid backup length" }
        val body = ByteArray(plainLength + ClassificationBackupFormat.TAG_BYTES)
        try {
            readFully(input, body, checkActive)
            checkActive()
            if (input.read() != -1) invalidClassification("Encrypted backup has trailing data")
            val cipher = cipher(Cipher.DECRYPT_MODE, header)
            checkActive()
            return cipher.doFinal(body)
        } finally {
            body.fill(0)
        }
    }

    /** Authenticate and strictly decode; no plaintext bytes survive an unsuccessful parse. */
    fun decryptState(input: InputStream, checkActive: () -> Unit = {}): ClassificationState {
        checkActive()
        val plain = decrypt(input, checkActive)
        try {
            checkActive()
            return ClassificationJson(plain.inputStream()).readSnapshot()
        } finally {
            plain.fill(0)
        }
    }

    private fun readFully(input: InputStream, target: ByteArray, checkActive: () -> Unit) {
        var offset = 0
        while (offset < target.size) {
            checkActive()
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw IllegalArgumentException("Truncated encrypted backup")
            if (count == 0) {
                val next = input.read()
                if (next < 0) throw IllegalArgumentException("Truncated encrypted backup")
                target[offset++] = next.toByte()
            } else {
                offset += count
            }
        }
    }

    private fun newHeader(length: Int): ByteArray {
        val random = SecureRandom()
        return ByteBuffer.allocate(ClassificationBackupFormat.HEADER_BYTES)
            .putLong(MAGIC).putInt(VERSION).putInt(ITERATIONS).putInt(length)
            .put(ByteArray(SALT_BYTES).also(random::nextBytes))
            .put(ByteArray(NONCE_BYTES).also(random::nextBytes)).array()
    }

    private fun cipher(mode: Int, header: ByteArray): Cipher {
        val nonceStart = ClassificationBackupFormat.HEADER_BYTES - NONCE_BYTES
        val salt = DOMAIN + header.copyOfRange(nonceStart - SALT_BYTES, nonceStart)
        val spec = PBEKeySpec(password, salt, ITERATIONS, 256)
        val raw = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        try {
            require(raw.size == 32)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(raw, "AES"), GCMParameterSpec(TAG_BYTES * 8, header, nonceStart, NONCE_BYTES))
                updateAAD(header)
            }
        } finally {
            raw.fill(0)
        }
    }

    private companion object {
        const val MAGIC = 0x5058434c42414b31L // PXCLBAK1
        const val VERSION = 1
        const val ITERATIONS = 600_000
        const val SALT_BYTES = 16
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        val DOMAIN = "PixScroll/classification/backup/v1\u0000".toByteArray(Charsets.US_ASCII)
    }
}

/** The bounded v1 writer feeds the same blocks to strict validation and encryption.
 * No growing array, full-size copy or plaintext file. Wipe even after a failed write. */
private class SnapshotBuffer : OutputStream() {
    private val blockSize = 64 * 1024
    private val blocks = ArrayList<ByteArray>()
    var size = 0
        private set

    private fun writableBlock(): ByteArray {
        if (size % blockSize == 0) blocks.add(ByteArray(blockSize))
        return blocks.last()
    }

    override fun write(value: Int) {
        writableBlock()[size % blockSize] = value.toByte()
        size++
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        var copied = 0
        while (copied < length) {
            val position = size % blockSize
            val count = minOf(length - copied, blockSize - position)
            bytes.copyInto(writableBlock(), position, offset + copied, offset + copied + count)
            size += count
            copied += count
        }
    }

    fun forEachChunk(action: (ByteArray, Int) -> Unit) {
        blocks.forEachIndexed { i, bytes -> action(bytes, minOf(blockSize, size - i * blockSize)) }
    }

    fun inputStream(): InputStream {
        val streams = ArrayList<InputStream>(blocks.size)
        forEachChunk { bytes, length -> streams.add(bytes.inputStream(0, length)) }
        return SequenceInputStream(Collections.enumeration(streams))
    }

    override fun close() {
        blocks.forEach { it.fill(0) }
        blocks.clear()
        size = 0
    }
}
