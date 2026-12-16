package com.example.reader.data.classification

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VideoFingerprintTest {
    private fun data(length: Int) = ByteArray(length) { (it % 251).toByte() }
    private fun row(id: Int): InventoryRow {
        val name = "%03d.mp4".format(java.util.Locale.ROOT, id)
        return InventoryRow("key$id", VideoStamp(name, "/Movies/$name", 262147, 123), true, 320, 240)
    }

    @Test fun sharedVectorAndWireFormat() = runBlocking {
        val item = row(1)
        val hashes = fingerprint(data(262147).inputStream(), item.stamp.size)
        assertEquals("565346d25af8756a9580806aa24147ae08410e75128c3a56564fa8a333300b0b", hashes.sha256)
        assertEquals("648496ffea7464522f1ba0aae7a90f73a830ee65d7446a50c206eb5cf48b4d9f", hashes.quickSha256)
        val output = ByteArrayOutputStream()
        writeInventory(output, listOf(item))
        assertFalse(output.toString("UTF-8").contains("sha256", ignoreCase = true))
        output.reset()
        writeInventory(output, listOf(item), mapOf(item.identity()!! to hashes))
        val json = output.toString("UTF-8")
        assertTrue(json.contains("\"sha256\":\"${hashes.sha256}\""))
        assertTrue(json.contains("\"quickSha256\":\"${hashes.quickSha256}\""))
        assertTrue(json.contains("\"width\":320"))
    }

    @Test fun sizeBoundaryAndInvalidReads() = runBlocking {
        val bytes = data(196608)
        val hashes = fingerprint(bytes.inputStream(), bytes.size.toLong())
        assertEquals(hashes.sha256, hashes.quickSha256)
        for (expected in listOf(196607L, 196609L)) {
            try { fingerprint(bytes.inputStream(), expected); fail("Size mismatch") } catch (_: IOException) {}
        }
        try {
            coroutineScope { cancel(); fingerprint(bytes.inputStream(), bytes.size.toLong()) }
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
    }

    @Test fun stableBatchesOnlyIncludeVerifiedRows() {
        val rows = (1..101).map(::row)
        val batches = fingerprintBatches(rows.reversed() + row(0).copy(mediaKey = null))
        assertEquals(listOf(50, 50, 1), batches.map { it.size })
        assertEquals(rows, batches.flatten())
    }
}
