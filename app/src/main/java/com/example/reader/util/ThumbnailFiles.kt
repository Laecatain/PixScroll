package com.example.reader.util

import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/** Shared by all ThumbnailManager instances. Only the producer performs synchronous IO. */
internal object ThumbnailFiles {
    private val pending = ConcurrentHashMap<File, CompletableDeferred<File?>>()

    suspend fun generate(file: File, produce: () -> File?): File? {
        val target = file.absoluteFile
        val result = CompletableDeferred<File?>()
        pending.putIfAbsent(target, result)?.let { return it.await() }
        return produceOnce(target, result, produce)
    }

    // A Coil success callback must never block waiting for another frame extraction.
    fun save(file: File, produce: () -> File?): File? {
        val target = file.absoluteFile
        val result = CompletableDeferred<File?>()
        if (pending.putIfAbsent(target, result) != null) return null
        return produceOnce(target, result, produce)
    }

    private fun produceOnce(target: File, result: CompletableDeferred<File?>, produce: () -> File?): File? {
        try {
            val ready = if (target.isFile && target.length() > 0) target else produce()
            result.complete(ready)
            return ready
        } catch (failure: Throwable) {
            result.completeExceptionally(failure)
            throw failure
        } finally {
            pending.remove(target, result)
        }
    }

    /** Never expose a partially encoded JPEG or replace a good file on encoder failure. */
    fun publish(file: File, encode: (OutputStream) -> Boolean): Boolean {
        val temp = File.createTempFile("thumb-", ".tmp", file.absoluteFile.parentFile)
        try {
            if (!temp.outputStream().use(encode) || temp.length() == 0L) return false
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            temp.delete()
        }
    }
}
