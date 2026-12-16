package com.example.reader.util

import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Publish only a complete UTF-8 snapshot. Concurrent writers never share a staging file. */
internal fun File.writeCacheAtomically(write: (Writer) -> Unit) {
    val target = absoluteFile.toPath()
    val temp = Files.createTempFile(target.parent, "$name.", ".tmp")
    try {
        temp.toFile().bufferedWriter(Charsets.UTF_8).use(write)
        // Never truncate the old cache if the filesystem cannot replace it atomically.
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temp)
    }
}
