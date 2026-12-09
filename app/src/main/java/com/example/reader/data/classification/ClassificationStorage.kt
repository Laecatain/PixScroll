package com.example.reader.data.classification

import java.io.File
import java.io.InputStream
import java.io.OutputStream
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

private fun writeState(output: OutputStream, state: ClassificationState) {
    if (state.classifications.size > MAX_ROWS || state.corrections.size > MAX_ROWS) {
        invalidClassification("Saved classification data exceeds 50,000 entries")
    }
    val writer = jsonWriter(output)
    writer.write("{\"schemaVersion\":1,\"classifications\":")
    writer.jsonArray(state.classifications.values) { classification ->
        write('{'.code)
        jsonIdentity(classification.identity)
        write(",\"labels\":")
        jsonArray(classification.labels) { jsonString(it.id) }
        write(",\"personGroups\":")
        jsonArray(classification.personGroups) { group ->
            write("{\"reportId\":"); jsonString(group.reportId.toString())
            write(",\"id\":"); jsonString(group.localId); write('}'.code)
        }
        write('}'.code)
    }
    writer.write(",\"corrections\":")
    writer.jsonArray(state.corrections.entries) { (identity, excluded) ->
        write('{'.code); jsonIdentity(identity)
        write(",\"labels\":"); jsonArray(excluded) { jsonString(it.id) }; write('}'.code)
    }
    writer.write("}\n")
    writer.flush()
}

private fun readState(input: InputStream): ClassificationState {
    val json = ClassificationJson(input)
    var version: Long? = null
    val classifications = linkedMapOf<String, VideoClassification>()
    val corrections = linkedMapOf<VideoIdentity, Set<ClassificationLabel>>()
    json.obj { field ->
        when (field) {
            "schemaVersion" -> version = json.long()
            "classifications" -> json.array(MAX_ROWS) {
                val entry = json.savedEntry(allowGroups = true)
                requireJson(classifications.put(entry.identity.mediaKey, entry) == null)
            }
            "corrections" -> json.array(MAX_ROWS) {
                val entry = json.savedEntry(allowGroups = false)
                requireJson(entry.labels.isNotEmpty() && corrections.put(entry.identity, entry.labels) == null)
            }
            else -> json.skip()
        }
    }
    json.finish()
    if (version != 1L) invalidClassification("Unsupported saved classification schema version")
    return ClassificationState(classifications, corrections)
}

private fun ClassificationJson.savedEntry(allowGroups: Boolean): VideoClassification {
    val identity = IdentityFields()
    var labels: Set<ClassificationLabel>? = null
    var groups = emptySet<PersonGroup>()
    obj { field ->
        when {
            identity.read(this, field) -> Unit
            field == "labels" -> labels = uniqueArray(ClassificationLabel.entries.size) {
                ClassificationLabel.fromId(string(64))
            }
            field == "personGroups" && allowGroups -> groups = uniqueArray(64) {
                var scope: String? = null
                var id: String? = null
                obj {
                    when (it) {
                        "reportId" -> scope = string(36)
                        "id" -> id = string(32)
                        else -> skip()
                    }
                }
                PersonGroup(reportUuid(scope ?: invalidClassification("Missing group scope")),
                    groupId(id ?: invalidClassification("Missing group ID")))
            }
            else -> skip()
        }
    }
    return VideoClassification(identity.verifiedIdentity(), labels ?: invalidClassification("Missing saved labels"), groups)
}
