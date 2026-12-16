package com.example.reader.data.classification

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.DigestInputStream
import java.security.MessageDigest

/** Offline only. Caller owns an immutable v1 copy and an exclusive private scratch directory.
 * Produces a closed candidate, never an active store. No fallback if hard links are unavailable.
 */
internal class PrototypeMigration(
    private val initialize: (File, ClassificationState, String) -> Unit = { file, state, digest ->
        PrototypeStore.create(file).use { it.initialize(state, digest) }
    },
    private val reopen: (File, String) -> ClassificationState = { file, digest ->
        PrototypeStore.open(file).use {
            it.verify()
            check(it.sourceDigest() == digest)
            it.load()
        }
    },
) {
    fun migrate(source: File, target: File) {
        require(source.isAbsolute && Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS))
        require(target.isAbsolute && target.name.endsWith(".candidate.db") && target == target.canonicalFile)
        requireVacant(target)
        val size = Files.size(source.toPath())
        val hash = MessageDigest.getInstance("SHA-256")
        val state = Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use {
            ClassificationJson(DigestInputStream(it, hash)).readSnapshot()
        }
        val bytes = hash.digest()
        val digest = bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val directory = Files.createTempDirectory(target.parentFile!!.toPath(), "migration-").toFile()
        val staged = File(directory, "verified.candidate.db")
        try {
            initialize(staged, state, digest)
            check(state.matches(reopen(staged, digest))) { "Candidate differs from v1" }
            check(Files.isRegularFile(staged.toPath(), NOFOLLOW_LINKS))
            check(directory.listFiles()?.singleOrNull() == staged) { "Candidate is not standalone" }
            // Check the original bytes again, not just parsed values or timestamps.
            Files.newInputStream(source.toPath(), NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(8192)
                var remaining = size
                while (remaining > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    check(n > 0)
                    hash.update(buffer, 0, n)
                    remaining -= n
                }
                check(input.read() == -1 && bytes.contentEquals(hash.digest()))
            }
            requireVacant(target)
            // ATOMIC_MOVE may replace an existing file. link(2) fails if the name was taken.
            Files.createLink(target.toPath(), staged.toPath())
        } finally {
            // Only our fresh directory. Never delete target, source or any of their sidecars.
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    private fun requireVacant(file: File) {
        for (suffix in listOf("", "-journal", "-wal", "-shm")) {
            require(Files.notExists(File(file.path + suffix).toPath(), NOFOLLOW_LINKS))
        }
    }
}

// Set/Map.equals ignores order. Both map traversal and nested iteration must survive.
internal fun ClassificationState.matches(other: ClassificationState): Boolean =
    classifications.keys.toList() == other.classifications.keys.toList() &&
        classifications.all { (key, row) ->
            val actual = other.classifications.getValue(key)
            row.identity == actual.identity && row.labels.toList() == actual.labels.toList() &&
                row.personGroups.toList() == actual.personGroups.toList() &&
                row.openTags.toList() == actual.openTags.toList()
        } && corrections.matches(other.corrections) && personCorrections.matches(other.personCorrections) &&
        openLabelDecisions.matches(other.openLabelDecisions)

private fun <T> Map<VideoIdentity, Set<T>>.matches(other: Map<VideoIdentity, Set<T>>) =
    keys.toList() == other.keys.toList() && all { (key, values) -> values.toList() == other.getValue(key).toList() }

// The live reader skips extensions, coalesces tags and treats missing files as empty.
// Use the same bounded parser and field validators, but reject anything we could lose.
internal fun ClassificationJson.readSnapshot(): ClassificationState {
    val imported = linkedMapOf<String, VideoClassification>()
    val excluded = linkedMapOf<VideoIdentity, Set<ClassificationLabel>>()
    val overrides = linkedMapOf<VideoIdentity, Set<PersonGroup>>()
    val decisions = linkedMapOf<VideoIdentity, Set<OpenLabelDecision>>()
    var version: Long? = null
    var hasImports = false
    var hasCorrections = false
    obj { table ->
        when (table) {
            "schemaVersion" -> version = long()
            "classifications", "corrections", "personCorrections", "openLabelDecisions" -> {
                if (table == "classifications") hasImports = true
                if (table == "corrections") hasCorrections = true
                array(MAX_ROWS) {
                    val fields = IdentityFields()
                    var labels: Set<ClassificationLabel>? = null
                    var groups: Set<PersonGroup>? = null
                    var tags = emptySet<OpenTag>()
                    var choices = emptySet<OpenLabelDecision>()
                    obj { field ->
                        when {
                            fields.read(this, field) -> Unit
                            field == "labels" && table in listOf("classifications", "corrections") ->
                                labels = uniqueArray(ClassificationLabel.entries.size) { ClassificationLabel.fromId(string(64)) }
                            field == "personGroups" && table in listOf("classifications", "personCorrections") ->
                                groups = this.groups(table == "personCorrections")
                            field == "openTags" && table == "classifications" -> tags = this.tags()
                            field == "decisions" && table == "openLabelDecisions" -> choices = this.choices()
                            else -> unsupported()
                        }
                    }
                    val id = fields.verifiedIdentity()
                    when (table) {
                        "classifications" -> {
                            val row = VideoClassification(id, labels ?: unsupported(), groups.orEmpty(), tags)
                            requireJson(imported.put(id.mediaKey, row) == null)
                        }
                        "corrections" -> requireJson(!labels.isNullOrEmpty() && excluded.put(id, labels.orEmpty()) == null)
                        "personCorrections" -> requireJson(overrides.put(id, groups ?: unsupported()) == null)
                        "openLabelDecisions" -> requireJson(choices.isNotEmpty() && decisions.put(id, choices) == null)
                    }
                }
            }
            else -> unsupported()
        }
    }
    finish()
    requireJson(version == 1L && hasImports && hasCorrections)
    return ClassificationState(imported, excluded, overrides, decisions)
}

private fun unsupported(): Nothing = invalidClassification("Unsupported or incomplete v1 snapshot")

private fun ClassificationJson.groups(local: Boolean) = uniqueArray(64) {
    var scope: String? = null
    var id: String? = null
    obj {
        when (it) {
            "reportId" -> scope = string(36)
            "id" -> id = string(32)
            else -> unsupported()
        }
    }
    val member = id ?: unsupported()
    PersonGroup(reportUuid(scope ?: unsupported()), if (local && member == PersonGroup.LOCAL_GROUP) member else groupId(member))
}

private fun ClassificationJson.savedName() = string(32).also { requireJson(normalizeOpenLabel(it) == it) }

private fun ClassificationJson.tags(): Set<OpenTag> {
    val keys = hashSetOf<String>()
    return uniqueArray(MAX_OPEN_TAGS) {
        var name: String? = null
        var support: Long? = null
        obj {
            when (it) {
                "name" -> name = savedName()
                "supportFrames" -> support = long()
                else -> unsupported()
            }
        }
        val tag = name ?: unsupported()
        val frames = support ?: unsupported()
        requireJson(keys.add(openLabelKey(tag)) && frames in 1..MAX_OPEN_TAG_SUPPORT.toLong())
        OpenTag(tag, frames.toInt())
    }
}

private fun ClassificationJson.choices(): Set<OpenLabelDecision> {
    val keys = hashSetOf<String>()
    return uniqueArray(MAX_OPEN_LABEL_DECISIONS) {
        var name: String? = null
        var accepted: String? = null
        obj {
            when (it) {
                "candidate" -> name = savedName()
                "acceptedName" -> accepted = savedName()
                else -> unsupported()
            }
        }
        val candidate = name ?: unsupported()
        requireJson(keys.add(openLabelKey(candidate)))
        OpenLabelDecision(candidate, accepted)
    }
}
