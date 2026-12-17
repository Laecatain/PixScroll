package com.example.reader.util

import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import com.example.reader.data.model.MediaItem
import java.io.File
import java.nio.file.Files

/**
 * Thread-safe in-memory search index for [MediaItem].
 *
 * Built during [getAllFolders] cursor traversal (single pass, piggybacking
 * on the unavoidable full MediaStore scan). Once built, [search] runs entirely
 * in memory — zero ContentResolver queries needed.
 *
 * Thread-safety: all reads go through a single `@Volatile` read of the
 * [entries] reference. The backing list is never mutated after [build],
 * so readers see a consistent snapshot without locking.
 */
class SearchIndex {

    companion object {
        private const val CACHE_FILE = "search_index.json"

        // MIME lookup table — index 0 reserved for unknown/empty
        private val MIME_TABLE = listOf(
            /*  0 */ "",
            /*  1 */ "image/jpeg",
            /*  2 */ "image/png",
            /*  3 */ "image/webp",
            /*  4 */ "image/gif",
            /*  5 */ "image/bmp",
            /*  6 */ "image/heic",
            /*  7 */ "image/avif",
            /*  8 */ "image/heif",
            /*  9 */ "image/tiff",
            /* 10 */ "video/mp4",
            /* 11 */ "video/x-matroska",
            /* 12 */ "video/webm",
            /* 13 */ "video/x-msvideo",
            /* 14 */ "video/quicktime",
        )

        /** Public accessor for MIME-to-code conversion (used by MediaRepository for unindexed files). */
        fun mimeCodeFromMime(mime: String): Byte = mimeCode(mime)

        private fun mimeCode(mime: String): Byte = when {
            mime.startsWith("image/jpeg") -> 1
            mime.startsWith("image/png") -> 2
            mime.startsWith("image/webp") -> 3
            mime.startsWith("image/gif") -> 4
            mime.startsWith("image/bmp") -> 5
            mime.startsWith("image/heic") -> 6
            mime.startsWith("image/avif") -> 7
            mime.startsWith("image/heif") -> 8
            mime.startsWith("image/tiff") || mime.startsWith("image/tif") -> 9
            mime.startsWith("video/mp4") -> 10
            mime.startsWith("video/x-matroska") || mime.startsWith("video/mkv") -> 11
            mime.startsWith("video/webm") -> 12
            mime.startsWith("video/x-msvideo") || mime.startsWith("video/avi") -> 13
            mime.startsWith("video/quicktime") || mime.startsWith("video/mov") -> 14
            else -> 0
        }

        private fun mimeFromCode(code: Byte): String =
            MIME_TABLE.getOrElse(code.toInt()) { "" }

        /**
         * Hand-rolled JSON array-of-arrays parser for `freeze.merge([...])` format.
         * Works on JVM unit tests where Android's org.json stubs may malfunction.
         * Format: `[[id,"name",parentId,mimeCode,size,date,"path",orient,w,h],...]`
         */
        fun parseCompactJson(json: String): List<SearchableMediaEntry>? {
            val result = mutableListOf<SearchableMediaEntry>()
            var i = skipWhitespace(json, 0)
            if (i >= json.length || json[i] != '[') return null
            i = skipWhitespace(json, i + 1)
            if (i < json.length && json[i] == ']') return emptyList() // empty array

            while (i < json.length) {
                i = skipWhitespace(json, i)
                if (i >= json.length || json[i] != '[') return null
                val (row, nextI) = parseRow(json, i)
                if (row != null) result.add(row)
                i = skipWhitespace(json, nextI)
                if (i >= json.length) return null
                when (json[i]) {
                    ',' -> i++
                    ']' -> return result
                    else -> return null
                }
            }
            return result
        }

        private fun parseRow(json: String, start: Int): Pair<SearchableMediaEntry?, Int> {
            var i = start + 1 // skip '['
            val values = mutableListOf<String>()

            while (i < json.length) {
                i = skipWhitespace(json, i)
                if (i >= json.length) return null to i
                when (json[i]) {
                    ']' -> {
                        i++
                        break
                    }
                    ',' -> i++
                    '"' -> {
                        val (s, next) = parseString(json, i)
                        values.add(s)
                        i = next
                    }
                    else -> {
                        val (s, next) = parseNumberOrKeyword(json, i)
                        values.add(s)
                        i = next
                    }
                }
            }

            if (values.size < 10) return null to i
            return try {
                SearchableMediaEntry(
                    id = values[0].toLong(),
                    name = values[1],
                    nameLower = values[1].lowercase(),
                    parentId = values[2].toLong(),
                    mimeTypeCode = values[3].toByte(),
                    size = values[4].toLong(),
                    dateModified = values[5].toLong(),
                    folderPath = values[6],
                    orientation = values[7].toInt(),
                    width = values[8].toInt(),
                    height = values[9].toInt()
                ) to i
            } catch (_: NumberFormatException) {
                null to i
            }
        }

        private fun parseString(json: String, start: Int): Pair<String, Int> {
            val sb = StringBuilder()
            var i = start + 1
            while (i < json.length) {
                val c = json[i]
                if (c == '"') return sb.toString() to (i + 1)
                if (c == '\\' && i + 1 < json.length) {
                    val next = json[i + 1]
                    when (next) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> sb.append(next)
                    }
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString() to i
        }

        private fun parseNumberOrKeyword(json: String, start: Int): Pair<String, Int> {
            var i = start
            while (i < json.length && json[i] != ',' && json[i] != ']' && !json[i].isWhitespace()) {
                i++
            }
            return json.substring(start, i) to i
        }

        private fun skipWhitespace(json: String, start: Int): Int {
            var i = start
            while (i < json.length && json[i].isWhitespace()) i++
            return i
        }
    }

    // ── Public state ──

    @Volatile
    private var entries: List<SearchableMediaEntry> = emptyList()

    /** Guard for read-modify-write operations (upsert, removeByIds). */
    private val lock = Any()

    val isBuilt: Boolean get() = entries.isNotEmpty()
    val size: Int get() = entries.size

    // ── Build ──

    /**
     * Atomically swaps the entire index. Called once after a full MediaStore
     * scan completes. The list must be fully constructed (no mutability leaks).
     */
    fun build(newEntries: List<SearchableMediaEntry>) {
        synchronized(lock) { entries = newEntries }
    }

    /** Returns a read-only snapshot of current entries. */
    fun snapshot(): List<SearchableMediaEntry> = entries

    /** Wipes the index. */
    fun clear() {
        synchronized(lock) { entries = emptyList() }
    }

    /**
     * Incrementally upserts [newEntries] into the index.
     * Entries with matching IDs are replaced; new IDs are appended.
     * Thread-safe: read-modify-write under [lock].
     */
    fun upsert(newEntries: List<SearchableMediaEntry>) {
        if (newEntries.isEmpty()) return
        synchronized(lock) {
            val map = entries.associateByTo(LinkedHashMap(entries.size + newEntries.size)) { it.id }
            newEntries.forEach { map[it.id] = it }
            entries = map.values.toList()
        }
    }

    /**
     * Removes entries whose IDs are in [ids].
     * Thread-safe: read-modify-write under [lock].
     */
    fun removeByIds(ids: Set<Long>) {
        if (ids.isEmpty()) return
        synchronized(lock) {
            entries = entries.filter { it.id !in ids }
        }
    }

    // ── Search (pure in-memory) ──

    /**
     * Searches filenames containing [query] (case-insensitive substring match).
     * Returns matching entries in insertion order.
     */
    fun search(query: String): List<SearchableMediaEntry> {
        val lowerQuery = query.lowercase()
        val snapshot = entries  // single @Volatile read
        if (lowerQuery.isEmpty() || snapshot.isEmpty()) return emptyList()
        return snapshot.filter { it.nameLower.contains(lowerQuery) }
    }

    // ── Conversion to MediaItem ──

    fun toMediaItem(
        entry: SearchableMediaEntry,
        unifiedUri: Uri?
    ): MediaItem {
        val mime = mimeFromCode(entry.mimeTypeCode)
        val isVideo = mime.startsWith("video/")
        // Negative IDs are synthetic (from FileTreeWalk for unindexed files) — use file:// URI
        val uri = when {
            entry.id < 0 -> Uri.fromFile(File(entry.folderPath))
            unifiedUri != null -> ContentUris.withAppendedId(unifiedUri, entry.id)
            else -> null
        }
        return MediaItem(
            uri = uri,
            name = entry.name,
            mimeType = mime,
            size = entry.size,
            dateModified = entry.dateModified,
            folderPath = entry.folderPath,
            parentId = entry.parentId,
            orientation = entry.orientation,
            mediaType = if (isVideo) MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
            else MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE,
            width = entry.width,
            height = entry.height
        )
    }

    fun toMediaItems(
        entries: List<SearchableMediaEntry>,
        unifiedUri: Uri?
    ): List<MediaItem> =
        entries.map { toMediaItem(it, unifiedUri) }

    // ── Persistence ──

    /**
     * Saves the current index to disk as a compact JSON array-of-arrays.
     * Atomic write via temp-file-then-rename.
     */
    fun saveToDisk(cacheDir: File) {
        val snapshot = entries
        try {
            val target = File(cacheDir, CACHE_FILE)
            if (snapshot.isEmpty()) {
                Files.deleteIfExists(target.toPath())
                return
            }
            val json = encodeToCompactJson(snapshot)
            target.writeCacheAtomically { it.write(json) }
        } catch (_: Exception) { }
    }

    /** Manual JSON array-of-arrays encoding — works on both Android and JVM. */
    private fun encodeToCompactJson(list: List<SearchableMediaEntry>): String {
        val sb = StringBuilder(list.size * 120 + 2)
        sb.append('[')
        for (i in list.indices) {
            if (i > 0) sb.append(',')
            val e = list[i]
            sb.append('[')
            sb.append(e.id); sb.append(',')
            sb.append('"'); sb.append(escapeJson(e.name)); sb.append('"'); sb.append(',')
            sb.append(e.parentId); sb.append(',')
            sb.append(e.mimeTypeCode.toInt()); sb.append(',')
            sb.append(e.size); sb.append(',')
            sb.append(e.dateModified); sb.append(',')
            sb.append('"'); sb.append(escapeJson(e.folderPath)); sb.append('"'); sb.append(',')
            sb.append(e.orientation); sb.append(',')
            sb.append(e.width); sb.append(',')
            sb.append(e.height)
            sb.append(']')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun escapeJson(s: String): String = buildString {
        s.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    /**
     * Loads a previously saved index from disk.
     * Returns true if data was loaded, false otherwise.
     */
    fun loadFromDisk(cacheDir: File): Boolean {
        return try {
            val file = File(cacheDir, CACHE_FILE)
            if (!file.exists()) return false
            val json = file.readText()
            val list = parseCompactJson(json) ?: return false
            if (list.isNotEmpty()) {
                entries = list
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    // ── Builder (used during cursor traversal) ──

    class Builder {
        private val list = mutableListOf<SearchableMediaEntry>()

        // String interning — same folderPath string shared across entries
        private val folderPathPool = HashMap<String, String>()
        private val namePool = HashMap<String, String>()

        fun add(
            id: Long,
            name: String,
            parentId: Long,
            mimeType: String,
            size: Long,
            dateModified: Long,
            folderPath: String,
            orientation: Int,
            width: Int,
            height: Int
        ) {
            val internedName = namePool.getOrPut(name) { name }
            val internedPath = folderPathPool.getOrPut(folderPath) { folderPath }
            list.add(
                SearchableMediaEntry(
                    id = id,
                    name = internedName,
                    nameLower = internedName.lowercase(),
                    parentId = parentId,
                    mimeTypeCode = mimeCode(mimeType),
                    size = size,
                    dateModified = dateModified,
                    folderPath = internedPath,
                    orientation = orientation,
                    width = width,
                    height = height
                )
            )
        }

        fun build(): List<SearchableMediaEntry> = list.toList()

        fun size(): Int = list.size
    }
}

/**
 * Compact in-memory representation of a single media file.
 *
 * Strings are interned (via [SearchIndex.Builder]) so that identical
 * [folderPath] and [name] values share backing char arrays.
 *
 * [nameLower] is pre-computed at build time to avoid re-lowercasing
 * on every search.
 */
data class SearchableMediaEntry(
    val id: Long,
    val name: String,
    val nameLower: String,
    val parentId: Long,
    val mimeTypeCode: Byte,
    val size: Long,
    val dateModified: Long,
    val folderPath: String,
    val orientation: Int,
    val width: Int,
    val height: Int
)
