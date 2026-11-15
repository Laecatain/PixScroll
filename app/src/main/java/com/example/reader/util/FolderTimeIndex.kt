package com.example.reader.util

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 单个文件夹的时间聚合记录（ADR-007 D1）。
 *
 * 时间统一为**秒级 epoch**，与 MediaStore `DATE_MODIFIED` 同单位。
 *
 * @param path 绝对路径（规范化：去尾斜杠，保持原大小写），也是索引的键
 * @param maxSec 该目录子树内媒体的最新时间
 * @param minSec 该目录子树内媒体的最早时间
 * @param count 媒体数量（覆盖写入时为真实值），仅诊断用，不得用于 UI 展示
 * @param folderId 最近一次观察到的 MediaStore PARENT，仅用于诊断漂移，可为 0
 * @param computedAtSec 该条的计算时间
 */
data class FolderTimeEntry(
    val path: String,
    val maxSec: Long,
    val minSec: Long,
    val count: Int,
    val folderId: Long,
    val computedAtSec: Long
)

/**
 * 文件夹时间索引（ADR-007 D1 / D9）。
 *
 * 键 = 绝对路径；值 = 该目录子树的 max/min 时间。
 *
 * ## 写入契约（ADR-007 D3）
 * 只在**完整遍历成功**后调用 [replace] / [replaceAll]；遍历被取消或异常中断时**不得**写入。
 * 写入语义是**覆盖**（可升可降），因此"改旧时间"和"删除文件"也能通过打开文件夹修正。
 *
 * ## 文件格式
 * 紧凑数组格式，手写编解码（不依赖 org.json，JVM 单测可直接运行）：
 * ```
 * 1|rebuiltAt
 * [["/path",max,min,count,id,ts],...]
 * ```
 * 文件缺失、损坏或版本不符时，[load] 返回空表 —— 等价于"没有索引"，调用方回退到 DB 时间。
 */
object FolderTimeIndex {

    // v2: 值改为「有效时间」（拍摄时间优先、否则文件 mtime）；旧索引整份丢弃重建
    const val VERSION = 2
    const val FILE_NAME = "folder_time_index.json"

    private val lock = Any()

    /** 不可变快照；读取无需加锁（copy-on-write）。 */
    @Volatile
    private var entries: Map<String, FolderTimeEntry> = emptyMap()

    @Volatile
    private var rebuiltAtSec: Long = 0L

    @Volatile
    private var dirty: Boolean = false

    @Volatile
    private var revision: Long = 0L

    /** 只读快照，排序时使用。 */
    fun snapshot(): Map<String, FolderTimeEntry> = entries

    /** 单条查询；未命中返回 null（调用方回退到 DB 时间）。 */
    fun peek(path: String): FolderTimeEntry? = entries[path]

    /** 最近一次全量重建的时间；0 表示从未重建。 */
    fun rebuiltAt(): Long = rebuiltAtSec

    /** 内容版本号：每次写入自增，供首页判断"需不需要重新应用排序"。 */
    fun revision(): Long = revision

    /**
     * 读取缓存并替换内存中的索引。
     * 文件缺失/损坏/版本不符 → 空表（不是异常）。
     */
    fun load(cacheDir: File?): Map<String, FolderTimeEntry> {
        if (cacheDir == null) {
            reset(emptyMap(), 0L)
            return emptyMap()
        }
        val file = File(cacheDir, FILE_NAME)
        if (!file.exists()) {
            reset(emptyMap(), 0L)
            return emptyMap()
        }
        val decoded = try {
            decode(file.readText())
        } catch (_: Exception) {
            null
        }
        val map = decoded?.second ?: emptyMap()
        reset(map, decoded?.first ?: 0L)
        return map
    }

    /**
     * 覆盖写入单条（完整遍历成功后调用；允许变小，用于处理删除/改旧）。
     * 时间没变化时不写入、不 bump 版本，避免"每打开一次文件夹就让首页重排一次"。
     */
    fun replace(entry: FolderTimeEntry) {
        synchronized(lock) {
            val existing = entries[entry.path]
            if (existing != null &&
                existing.maxSec == entry.maxSec &&
                existing.minSec == entry.minSec &&
                existing.count == entry.count
            ) {
                return
            }
            entries = entries + (entry.path to entry)
            dirty = true
            revision++
        }
    }

    /** 覆盖整张索引（全量重建成功后调用）。 */
    fun replaceAll(newEntries: Collection<FolderTimeEntry>, rebuiltAtSec: Long = nowSec()) {
        synchronized(lock) {
            entries = newEntries.associateBy { it.path }
            this.rebuiltAtSec = rebuiltAtSec
            dirty = true
            revision++
        }
    }

    /**
     * 有变更才落盘，原子替换目标文件。
     * @return 是否真的写了文件（无变更或写入失败返回 false）
     */
    fun flush(cacheDir: File?): Boolean {
        if (cacheDir == null) return false
        if (!dirty) return false
        // 三个字段都是 @Volatile；这里取一份快照，是否写回 dirty 由 revision 判定
        val snapshot = entries
        val rebuilt = rebuiltAtSec
        val rev = revision
        return try {
            val target = File(cacheDir, FILE_NAME)
            val tmp = File(cacheDir, "$FILE_NAME.tmp")
            tmp.writeText(encode(snapshot, rebuilt))
            moveAtomically(tmp, target)
            synchronized(lock) {
                // 写盘期间若有新写入，保持 dirty，等下一次 flush
                if (revision == rev) dirty = false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 标记一次"重建已完成但无变化"，避免 TTL 过期后反复全量扫描。 */
    fun markRebuilt(rebuiltAtSec: Long = nowSec()) {
        synchronized(lock) {
            this.rebuiltAtSec = rebuiltAtSec
            dirty = true
            revision++
        }
    }

    /** 清空内存状态（测试与"索引重建失败"场景使用）。 */
    fun clear() {
        synchronized(lock) {
            entries = emptyMap()
            rebuiltAtSec = 0L
            dirty = false
            revision++
        }
    }

    // ── 序列化 ──

    internal fun encode(values: Map<String, FolderTimeEntry>, rebuiltAtSec: Long): String = buildString(values.size * 96 + 32) {
        append(VERSION).append('|').append(rebuiltAtSec).append('\n')
        append('[')
        var first = true
        for (entry in values.values) {
            if (!first) append(',')
            first = false
            append('[')
            append('"').append(escape(entry.path)).append('"').append(',')
            append(entry.maxSec).append(',')
            append(entry.minSec).append(',')
            append(entry.count).append(',')
            append(entry.folderId).append(',')
            append(entry.computedAtSec)
            append(']')
        }
        append(']')
    }

    /** @return rebuiltAtSec + 条目表；格式非法返回 null。 */
    internal fun decode(text: String): Pair<Long, Map<String, FolderTimeEntry>>? {
        val nl = text.indexOf('\n')
        if (nl < 0) return null
        val header = text.substring(0, nl).trim()
        val parts = header.split('|')
        if (parts.size != 2) return null
        if (parts[0].trim().toIntOrNull() != VERSION) return null
        val rebuiltAt = parts[1].trim().toLongOrNull() ?: return null
        val rows = parseRows(text.substring(nl + 1)) ?: return null
        val map = LinkedHashMap<String, FolderTimeEntry>(rows.size * 2)
        for (row in rows) map[row.path] = row
        return rebuiltAt to map
    }

    private fun parseRows(body: String): List<FolderTimeEntry>? {
        val out = ArrayList<FolderTimeEntry>()
        var i = skipWhitespace(body, 0)
        if (i >= body.length || body[i] != '[') return null
        i = skipWhitespace(body, i + 1)
        if (i < body.length && body[i] == ']') return out

        while (i < body.length) {
            i = skipWhitespace(body, i)
            if (i >= body.length || body[i] != '[') return null
            i = skipWhitespace(body, i + 1)
            if (i >= body.length || body[i] != '"') return null

            val parsed = parseString(body, i) ?: return null
            val path = parsed.first
            i = skipWhitespace(body, parsed.second)

            val numbers = LongArray(5)
            for (index in 0 until 5) {
                if (i >= body.length || body[i] != ',') return null
                i = skipWhitespace(body, i + 1)
                val start = i
                if (i < body.length && body[i] == '-') i++
                while (i < body.length && body[i].isDigit()) i++
                if (i == start) return null
                numbers[index] = body.substring(start, i).toLongOrNull() ?: return null
                i = skipWhitespace(body, i)
            }

            if (i >= body.length || body[i] != ']') return null
            i = skipWhitespace(body, i + 1)
            out.add(
                FolderTimeEntry(
                    path = path,
                    maxSec = numbers[0],
                    minSec = numbers[1],
                    count = numbers[2].toInt(),
                    folderId = numbers[3],
                    computedAtSec = numbers[4]
                )
            )
            if (i >= body.length) return null
            when (body[i]) {
                ',' -> i++
                ']' -> return out
                else -> return null
            }
        }
        return null
    }

    /** @return 解码后的字符串 + 结束位置；非法返回 null。 */
    private fun parseString(json: String, start: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var i = start + 1
        while (i < json.length) {
            when (val c = json[i]) {
                '"' -> return sb.toString() to (i + 1)
                '\\' -> {
                    if (i + 1 >= json.length) return null
                    when (val next = json[i + 1]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> sb.append(next)
                    }
                    i += 2
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return null
    }

    private fun escape(value: String): String = buildString(value.length + 8) {
        for (c in value) {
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

    private fun skipWhitespace(text: String, start: Int): Int {
        var i = start
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }

    private fun reset(map: Map<String, FolderTimeEntry>, rebuiltAt: Long) {
        synchronized(lock) {
            entries = map
            rebuiltAtSec = rebuiltAt
            dirty = false
            revision++
        }
    }

    private fun moveAtomically(tmp: File, target: File) {
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            // 部分文件系统不支持 ATOMIC_MOVE：退化为同目录 rename（先删目标）
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) throw java.io.IOException("rename failed: ${target.name}")
            }
        }
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L
}
