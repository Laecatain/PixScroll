package com.example.reader.data.classification

import com.example.reader.data.model.MediaItem
import com.example.reader.ui.classification.filterClassificationRows
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.system.measureNanoTime
import kotlinx.coroutines.runBlocking

/** Manual JVM benchmark. No media, Android services or timing assertions. Run each case in a fresh JVM. */
object ClassificationScaleBenchmark {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.single()
        require(mode in setOf("10000", "50000", "near", "restore10000", "restore50000", "edit10000", "edit50000",
            "reference10000", "reference50000"))
        val localCount = if (mode.startsWith("restore")) mode.removePrefix("restore").toInt() else 0
        val count = mode.removePrefix("edit").toIntOrNull() ?: MAX_ROWS
        val dir = Files.createTempDirectory("pixscroll-scale-").toFile()
        val source = File(dir, "source.json")
        val archive = File(dir, "archive.pxbackup")
        val target = File(dir, "target.json")
        try {
            val storage = ClassificationStorage(source)
            if (mode.startsWith("reference")) {
                measureReferences(storage, mode.removePrefix("reference").toInt())
                return
            }
            storage.save(synthetic(count))
            if (mode.startsWith("edit")) {
                measureEdits(storage, count, source.length())
                return
            }
            var padding = ""
            if (mode == "near" || localCount > 0) {
                // One extra byte per path in every table. Leave less than one row-set of headroom.
                val paths = count + count / 5 + count / 10 + count / 20
                padding = "x".repeat((ClassificationBackupFormat.MAX_PLAIN_BYTES - source.length()).toInt() / paths)
                storage.save(synthetic(count, padding))
                check(source.length() in 31L * 1024 * 1024..ClassificationBackupFormat.MAX_PLAIN_BYTES.toLong())
            }
            println("case=$mode bytes=${source.length()} heapMaxMiB=${Runtime.getRuntime().maxMemory() shr 20}")
            if (mode.toIntOrNull() != null) measureLibrary(storage, count)
            export(storage, archive)
            check(archive.length() == source.length() + ClassificationBackupFormat.HEADER_BYTES + ClassificationBackupFormat.TAG_BYTES)
            if (localCount > 0) {
                ClassificationStorage(target).save(synthetic(localCount, padding, local = true, omitLast = localCount == count))
            }
            restore(archive, target, count, localCount)
            // Independently build the exact expected file, retaining the local order conflict.
            if (localCount > 0) storage.save(synthetic(count, padding, local = true))
            check(source.length() == target.length())
            source.inputStream().use { a ->
                java.io.DataInputStream(target.inputStream()).use { b ->
                    val left = ByteArray(65536)
                    val right = ByteArray(left.size)
                    while (true) {
                        val size = a.read(left)
                        if (size == -1) break
                        b.readFully(right, 0, size)
                        check(left.contentEquals(right))
                    }
                }
            }
        } finally {
            val leftovers = listOf(source, target, archive, dir).filter { it.exists() && !it.delete() }
            check(leftovers.isEmpty()) { "Unable to remove synthetic benchmark data" }
        }
    }

    private fun synthetic(
        count: Int, padding: String = "", local: Boolean = false, omitLast: Boolean = false,
    ): ClassificationState {
        val videos = linkedMapOf<String, VideoClassification>()
        val exclusions = linkedMapOf<VideoIdentity, FixedLabelCorrection>()
        val overrides = linkedMapOf<VideoIdentity, Set<PersonGroup>>()
        val decisions = linkedMapOf<VideoIdentity, Set<OpenLabelDecision>>()
        for (i in 1..count) {
            val name = "clip-$i.mp4"
            val stamp = VideoStamp(name, "/synthetic/${padding}dir/$name", 100, i.toLong())
            val id = InventoryRow("test:$i", stamp, true).identity()!!
            val groups = if (i % 4 == 0) setOf(group) else emptySet()
            val labels = if (local && i == 1) setOf(ClassificationLabel.TRAVEL, ClassificationLabel.HD)
                else setOf(ClassificationLabel.HD, ClassificationLabel.TRAVEL)
            videos[id.mediaKey] = VideoClassification(id, labels, groups)
            if (i % 10 == 0) exclusions[id] = FixedLabelCorrection(setOf(ClassificationLabel.HD))
            if (i % 20 == 0) overrides[id] = emptySet()
            if (i % 5 == 0 && !(omitLast && i == count)) decisions[id] = setOf(
                OpenLabelDecision("Sky", "Blue"), OpenLabelDecision("Lake", "Water"), OpenLabelDecision("Fog", null),
            )
        }
        return ClassificationState(videos, exclusions, overrides, decisions)
    }

    private val group = PersonGroup(UUID(0, 1), "face-group-0001")

    private fun measureReferences(storage: ClassificationStorage, count: Int) = runBlocking {
        val base = synthetic(count)
        val videos = base.classifications.mapValues { (_, video) ->
            video.copy(openTags = setOf(OpenTag("Sky", 3), OpenTag("Lake", 1)))
        }
        storage.save(base.updated(classifications = videos))
        val repo = ClassificationRepository(storage)
        val rows = videos.values.map { InventoryRow(it.identity.mediaKey, it.identity.stamp, true) }
        val id = checkNotNull(rows.first().identity())
        val review = checkNotNull(repo.openLabelReview(id, rows))
        suspend fun query() {
            val result = checkNotNull(repo.lookupOpenLabel(review, "Sky", rows)?.reference)
            check(result.name == "Blue" && result.count == count / 5)
        }
        repeat(4) { query() }
        val times = List(20) { measureNanoTime { query() } }.sorted()
        println("rows=$count medianMs=${(times[9] + times[10]) / 2e6} p95Ms=${times[18] / 1e6}")
        sample("reference") { query() }
        val state = repo.state.value
        var checks = 0
        val cancelled = measureNanoTime {
            try {
                state.openLabelReference(id, "Sky", rows) {
                    if (++checks == 32) throw kotlinx.coroutines.CancellationException()
                }
                error("Expected scan cancellation")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                if (checks != 32) throw cancelled
            }
        }
        println("cancelCheck=$checks elapsedMs=${cancelled / 1e6}")
        check(repo.state.value === state && !review.canUndo)
    }

    private fun measureEdits(storage: ClassificationStorage, count: Int, bytes: Long) = runBlocking {
        val repo = ClassificationRepository(storage)
        repo.load()
        val first = repo.state.value.classifications.getValue("test:1").identity
        val samples = mutableListOf<Long>()
        repeat(24) { i ->
            val exclude = i % 2 == 0
            val elapsed = measureNanoTime { repo.setExcluded(first, ClassificationLabel.HD, exclude) }
            check((first in repo.state.value.corrections) == exclude)
            if (i >= 4) samples.add(elapsed)
        }
        check(synthetic(count).matches(storage.load()))
        samples.sort()
        println("json rows=$count bytes=$bytes medianMs=${(samples[9] + samples[10]) / 2e6} p95Ms=${samples[18] / 1e6}")
    }

    private fun measureLibrary(storage: ClassificationStorage, count: Int) {
        val state = storage.load()
        fun times(name: String, block: () -> Unit) {
            block()
            val samples = List(5) { measureNanoTime(block) }.sorted()
            println("$name medianMs=${samples[2] / 1e6}")
        }
        times("load") { check(storage.load().classifications.size == count) }
        times("save") { storage.save(state) }
        val repo = ClassificationRepository(storage)
        runBlocking { repo.load() }
        val first = state.classifications.values.first().identity
        var exclude = false
        times("edit") {
            exclude = !exclude
            runBlocking { repo.setExcluded(first, ClassificationLabel.HD, exclude) }
            check((first in repo.state.value.corrections) == exclude)
        }
        check(state.matches(storage.load()))
        measureFilters(state)
    }

    private fun measureFilters(saved: ClassificationState) {
        val rows = saved.classifications.values.map { entry ->
            val stamp = entry.identity.stamp
            val item = MediaItem(null, stamp.name, "video/mp4", stamp.size, stamp.dateModified, stamp.path)
            item to checkNotNull(saved.classificationFor(entry.identity))
        }
        fun compare(
            label: String, query: String = "", open: Set<String> = emptySet(),
            fixed: Set<ClassificationLabel> = emptySet(), person: PersonGroup? = null,
        ) {
            // The Android Uri stub is unavailable. Give both filters the verified identity.
            fun reference() = rows.filter { (item, result) ->
                result.labels.containsAll(fixed) &&
                    saved.openLabelsFor(result.identity).map(::openLabelKey).containsAll(open) &&
                    (person == null || person in result.personGroups) && item.name.contains(query.trim(), true)
            }
            fun current() = filterClassificationRows(rows, saved, fixed, open, person, query)
            val expected = reference()
            val before = mutableListOf<Long>()
            val after = mutableListOf<Long>()
            repeat(25) { i ->
                for (old in listOf(i % 2 == 0, i % 2 != 0)) {
                    val start = System.nanoTime()
                    val actual = if (old) reference() else current()
                    val elapsed = System.nanoTime() - start
                    check(actual == expected)
                    if (i >= 5) (if (old) before else after).add(elapsed)
                }
            }
            fun stats(ns: List<Long>) = ns.sorted().let { "${(it[9] + it[10]) / 2e6}/${it[18] / 1e6}" }
            println("$label hits=${expected.size} referenceMs=${stats(before)} currentMs=${stats(after)}")
        }
        compare("all")
        compare("name", " CLIP-12 ")
        compare("open", open = setOf("blue", "water"))
        compare("mixed", "1", setOf("blue"), setOf(ClassificationLabel.TRAVEL))
        compare("group", "2", fixed = setOf(ClassificationLabel.HD), person = group)
    }

    private fun export(storage: ClassificationStorage, archive: File) = runBlocking {
        val repo = ClassificationRepository(storage)
        repo.load()
        sample("export") {
            archive.outputStream().use { repo.exportBackup(it, "synthetic-only".toCharArray()) }
        }
    }

    private fun digest(file: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                hash.update(buffer, 0, read)
            }
        }
        return hash.digest()
    }

    private fun restore(archive: File, target: File, count: Int, localCount: Int) = runBlocking {
        val repo = ClassificationRepository(ClassificationStorage(target))
        val before = if (localCount > 0) {
            repo.load()
            digest(target)
        } else null
        val original = repo.state.value
        val preview = sample("preview") {
            archive.inputStream().use { repo.previewRestore(it, "synthetic-only".toCharArray()) }
        }
        check(preview.videoCount == count && repo.state.value === original)
        if (before == null) check(!target.exists()) else {
            check(before.contentEquals(digest(target)))
            val added = if (localCount == count) 1 else (count - localCount) * 27 / 20
            check(preview.addedCount == added && preview.conflictCount == 1)
            check(preview.unchangedCount == count * 27 / 20 - added - 1)
            println("added=$added unchanged=${preview.unchangedCount} conflicts=${preview.conflictCount}")
        }
        check(sample("commit") { repo.applyRestore(preview) })
    }

    private suspend fun <T> sample(label: String, action: suspend () -> T): T {
        val runtime = Runtime.getRuntime()
        fun used() = runtime.totalMemory() - runtime.freeMemory()
        System.gc()
        val start = used()
        var peak = start
        val done = AtomicBoolean()
        val sampler = thread(isDaemon = true) {
            while (!done.get()) {
                peak = maxOf(peak, used())
                Thread.sleep(2)
            }
        }
        val begin = System.nanoTime()
        try {
            return action()
        } finally {
            val elapsed = System.nanoTime() - begin
            done.set(true)
            sampler.join()
            peak = maxOf(peak, used())
            println("$label ms=${elapsed / 1e6} baseMiB=${start shr 20} peakMiB=${peak shr 20}")
        }
    }
}
