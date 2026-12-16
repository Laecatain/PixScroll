package com.example.reader.data.classification

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.Writer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption

internal class ClassificationStorage(private val file: File) {
    fun load(): ClassificationState {
        val stream = try {
            Files.newInputStream(file.toPath())
        } catch (_: NoSuchFileException) {
            return ClassificationState()
        }
        return stream.use(::readState)
    }

    fun save(state: ClassificationState) {
        val parent = file.absoluteFile.parentFile!!
        Files.createDirectories(parent.toPath())
        // Same-directory temporary file keeps the rename on one filesystem. Do not fall back
        // to a non-atomic replacement: failed writes must leave the previous state intact.
        val temporary = File(parent, "${file.name}.new")
        try {
            temporary.outputStream().use { output ->
                writeState(output, state)
                output.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}

/** Run the real v1 writer, including UTF-8 encoding and escaping, without copying or persisting its bytes. */
internal fun checkClassificationCapacity(state: ClassificationState) {
    writeState(object : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
    }, state)
}

/** Canonical v1 bytes, bounded by the same writer limits as the live store. Never persisting a copy. */
internal fun encodeClassificationState(state: ClassificationState): ByteArray {
    val output = ByteArrayOutputStream()
    writeState(output, state)
    return output.toByteArray()
}

private fun writeState(output: OutputStream, state: ClassificationState) {
    if (listOf(state.classifications, state.corrections, state.personCorrections, state.openLabelDecisions)
        .any { it.size > MAX_ROWS }
    ) {
        throw ClassificationCapacityException(ClassificationLimit.ROWS)
    }
    // Match the streaming reader's object budget so every successful save is reloadable.
    val objectCount = 1L + state.corrections.size +
        state.classifications.values.sumOf { 1L + it.personGroups.size + it.openTags.size } +
        state.personCorrections.values.sumOf { 1L + it.size } +
        state.openLabelDecisions.values.sumOf { 1L + it.size }
    if (objectCount > MAX_JSON_OBJECTS) throw ClassificationCapacityException(ClassificationLimit.OBJECTS)
    val writer = jsonWriter(output) { throw ClassificationCapacityException(ClassificationLimit.BYTES) }
    writer.write("{\"schemaVersion\":1,\"classifications\":")
    writer.jsonArray(state.classifications.values) { classification ->
        write('{'.code)
        jsonIdentity(classification.identity)
        write(",\"labels\":")
        jsonArray(classification.labels) { jsonString(it.id) }
        write(",\"personGroups\":")
        jsonArray(classification.personGroups, Writer::jsonGroup)
        if (classification.openTags.isNotEmpty()) {
            write(",\"openTags\":")
            jsonArray(classification.openTags) { tag ->
                write("{\"name\":"); jsonString(tag.name)
                write(",\"supportFrames\":${tag.supportFrames}}")
            }
        }
        write('}'.code)
    }
    writer.write(",\"corrections\":")
    writer.jsonArray(state.corrections.entries) { (identity, excluded) ->
        write('{'.code); jsonIdentity(identity)
        write(",\"labels\":"); jsonArray(excluded) { jsonString(it.id) }; write('}'.code)
    }
    if (state.personCorrections.isNotEmpty()) {
        writer.write(",\"personCorrections\":")
        writer.jsonArray(state.personCorrections.entries) { (identity, groups) ->
            write('{'.code); jsonIdentity(identity)
            write(",\"personGroups\":"); jsonArray(groups, Writer::jsonGroup); write('}'.code)
        }
    }
    if (state.openLabelDecisions.isNotEmpty()) {
        writer.write(",\"openLabelDecisions\":")
        writer.jsonArray(state.openLabelDecisions.entries) { (identity, decisions) ->
            write('{'.code); jsonIdentity(identity)
            write(",\"decisions\":")
            jsonArray(decisions) { decision ->
                write("{\"candidate\":"); jsonString(decision.candidate)
                decision.acceptedName?.let { write(",\"acceptedName\":"); jsonString(it) }
                write('}'.code)
            }
            write('}'.code)
        }
    }
    writer.write("}\n")
    writer.flush()
}

private fun Writer.jsonGroup(group: PersonGroup) {
    write("{\"reportId\":"); jsonString(group.reportId.toString())
    write(",\"id\":"); jsonString(group.localId); write('}'.code)
}

private fun readState(input: InputStream): ClassificationState {
    val json = ClassificationJson(input)
    var version: Long? = null
    var hasImports = false
    var hasCorrections = false
    val classifications = linkedMapOf<String, VideoClassification>()
    val corrections = linkedMapOf<VideoIdentity, Set<ClassificationLabel>>()
    val personCorrections = linkedMapOf<VideoIdentity, Set<PersonGroup>>()
    val openLabelDecisions = linkedMapOf<VideoIdentity, Set<OpenLabelDecision>>()
    json.obj { field ->
        when (field) {
            "schemaVersion" -> version = json.long()
            "classifications" -> {
                hasImports = true
                json.array(MAX_ROWS) {
                    val entry = json.savedEntry(allowGroups = true)
                    requireJson(classifications.put(entry.identity.mediaKey, entry) == null)
                }
            }
            "corrections" -> {
                hasCorrections = true
                json.array(MAX_ROWS) {
                    val entry = json.savedEntry(allowGroups = false)
                    requireJson(entry.labels.isNotEmpty() && corrections.put(entry.identity, entry.labels) == null)
                }
            }
            "personCorrections" -> json.array(MAX_ROWS) {
                val identity = IdentityFields()
                var groups: Set<PersonGroup>? = null
                json.obj { field ->
                    when {
                        identity.read(json, field) -> Unit
                        field == "personGroups" -> groups = json.savedGroups(allowLocal = true)
                        else -> json.skip()
                    }
                }
                val membership = groups ?: invalidClassification("Missing corrected person groups")
                requireJson(personCorrections.put(identity.verifiedIdentity(), membership) == null)
            }
            "openLabelDecisions" -> json.array(MAX_ROWS) {
                val identity = IdentityFields()
                var decisions = emptySet<OpenLabelDecision>()
                json.obj { field ->
                    when {
                        identity.read(json, field) -> Unit
                        field == "decisions" -> decisions = json.savedDecisions()
                        else -> json.skip()
                    }
                }
                requireJson(decisions.isNotEmpty() && openLabelDecisions.put(identity.verifiedIdentity(), decisions) == null)
            }
            else -> json.skip()
        }
    }
    json.finish()
    if (version != 1L) invalidClassification("Unsupported saved classification schema version")
    // Every v1 writer emits both arrays, even when empty. Only a missing file starts a new store.
    if (!hasImports || !hasCorrections) invalidClassification("Incomplete saved classification data")
    return ClassificationState(classifications, corrections, personCorrections, openLabelDecisions)
}

private fun ClassificationJson.savedEntry(allowGroups: Boolean): VideoClassification {
    val identity = IdentityFields()
    var labels: Set<ClassificationLabel>? = null
    var groups = emptySet<PersonGroup>()
    var tags = emptySet<OpenTag>()
    obj { field ->
        when {
            identity.read(this, field) -> Unit
            field == "labels" -> labels = uniqueArray(ClassificationLabel.entries.size) {
                ClassificationLabel.fromId(string(64))
            }
            field == "personGroups" && allowGroups -> groups = savedGroups(allowLocal = false)
            field == "openTags" && allowGroups -> tags = readOpenTags()
            else -> skip()
        }
    }
    return VideoClassification(identity.verifiedIdentity(), labels ?: invalidClassification("Missing saved labels"), groups, tags)
}

private fun ClassificationJson.savedGroups(allowLocal: Boolean): Set<PersonGroup> = uniqueArray(64) {
    var scope: String? = null
    var id: String? = null
    obj {
        when (it) {
            "reportId" -> scope = string(36)
            "id" -> id = string(32)
            else -> skip()
        }
    }
    val savedId = id ?: invalidClassification("Missing group ID")
    PersonGroup(reportUuid(scope ?: invalidClassification("Missing group scope")),
        if (allowLocal && savedId == PersonGroup.LOCAL_GROUP) savedId else groupId(savedId))
}

private fun ClassificationJson.savedDecisions(): Set<OpenLabelDecision> {
    val keys = hashSetOf<String>()
    return uniqueArray(MAX_OPEN_LABEL_DECISIONS) {
        var candidate: String? = null
        var acceptedName: String? = null
        obj { field ->
            when (field) {
                "candidate" -> candidate = readSavedOpenLabel()
                "acceptedName" -> acceptedName = readSavedOpenLabel()
                else -> skip()
            }
        }
        val name = candidate ?: invalidClassification("Missing saved open label candidate")
        requireJson(keys.add(openLabelKey(name)))
        OpenLabelDecision(name, acceptedName)
    }
}

private fun ClassificationJson.readSavedOpenLabel(): String {
    val name = string(32)
    requireJson(normalizeOpenLabel(name) == name)
    return name
}
