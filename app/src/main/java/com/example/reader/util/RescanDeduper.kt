package com.example.reader.util

/**
 * 重扫去重：避免「提交重扫 → 媒体库通知 → 重新加载 → 再次提交」的循环。
 *
 * 同一个路径在 [ttlMs] 内只提交一次；条目数超过 [maxEntries] 时按最早提交的顺序淘汰。
 * 线程安全：网格与阅读器可能并发触发。
 */
class RescanDeduper(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private val submitted = LinkedHashMap<String, Long>()
    private val lock = Any()

    /**
     * 取出本批中「最近没提交过」的路径并登记，最多 [limit] 条。
     * 只有真正返回的路径会被登记，避免"被 limit 截断的路径永远排不上号"。
     */
    fun claimNew(paths: Collection<String>, limit: Int = Int.MAX_VALUE): List<String> = synchronized(lock) {
        if (limit <= 0 || paths.isEmpty()) return emptyList()
        val now = clock()
        evictExpired(now)

        val out = ArrayList<String>(minOf(paths.size, limit))
        for (path in paths) {
            if (out.size >= limit) break
            if (submitted.containsKey(path)) continue
            submitted[path] = now
            out.add(path)
        }
        trim()
        out
    }

    fun size(): Int = synchronized(lock) { submitted.size }

    fun clear() {
        synchronized(lock) { submitted.clear() }
    }

    private fun evictExpired(now: Long) {
        val iterator = submitted.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value > ttlMs) iterator.remove()
        }
    }

    private fun trim() {
        while (submitted.size > maxEntries) {
            val iterator = submitted.entries.iterator()
            if (!iterator.hasNext()) return
            iterator.next()
            iterator.remove()
        }
    }

    companion object {
        /** 5 分钟内不重复提交同一文件。 */
        const val DEFAULT_TTL_MS = 5 * 60_000L
        const val DEFAULT_MAX_ENTRIES = 2_000
    }
}
