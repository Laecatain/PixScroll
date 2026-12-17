package com.example.reader.data.classification

import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

private val groupIdPattern = Regex("face-group-[0-9]{4,8}")
private val uuidPattern = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
private val compactUuidPattern = Regex("[0-9a-fA-F]{32}")

internal fun groupId(value: String): String = value.takeIf(groupIdPattern::matches)
    ?: invalidClassification("Invalid anonymous person group ID")

internal fun reportUuid(value: String): UUID {
    val canonical = when {
        uuidPattern.matches(value) -> value
        compactUuidPattern.matches(value) -> listOf(0..7, 8..11, 12..15, 16..19, 20..31)
            .joinToString("-") { value.substring(it) }
        else -> invalidClassification("Invalid person grouping report UUID")
    }
    return UUID.fromString(canonical)
}

internal fun readReport(input: InputStream): ClassificationReport {
    val json = ClassificationJson(input)
    var version: Long? = null
    var personScope: UUID? = null
    var reportId: UUID? = null
    var results: List<ReportRow>? = null
    json.obj { field ->
        when (field) {
            "schemaVersion" -> version = json.long()
            "results" -> results = buildList { json.array(MAX_ROWS) { add(json.reportRow()) } }
            "personGrouping" -> {
                json.obj { member ->
                    if (member == "scope") personScope = reportUuid(json.string(36)) else json.skip()
                }
                if (personScope == null) invalidClassification("Missing person grouping report UUID")
            }
            "reportId" -> reportId = reportUuid(json.string(36))
            else -> json.skip()
        }
    }
    json.finish()
    if (version != 1L) invalidClassification("Unsupported classification schema version")
    val rows = results ?: invalidClassification("Missing classification results")
    if (personScope != null && reportId != null && personScope != reportId) {
        invalidClassification("Conflicting report UUIDs")
    }
    val scope = personScope ?: reportId
    if (scope == null && rows.any { !it.groupIds.isNullOrEmpty() }) {
        invalidClassification("Person groups require a report UUID")
    }
    return ClassificationReport(scope, rows)
}

// A complete analysis can erase older evidence, even when its tag arrays are empty.
// Check supplied counts after reading the whole object, independent of field order.
private class VisualFrames {
    var sampled: Long? = null
    var requested: Long? = null
    var reviewVisualLabelCount = 0
    private var maxSupport = 0L

    fun support(count: Long) {
        requireJson(count in 1..MAX_OPEN_TAG_SUPPORT.toLong())
        maxSupport = maxOf(maxSupport, count)
    }

    fun validate(status: String?) {
        val target = requested
        if (target != null) {
            requireJson(target > 0 && maxSupport <= target)
            if (status == "LIMITED_SAMPLE") requireJson(target > maxOf(1L, maxSupport))
        }
        if (status == "NO_FRAMES") requireJson(maxSupport == 0L)
        val count = sampled ?: return // Legacy v1 reports may omit frame counts.
        requireJson(count >= maxSupport && (target == null || count <= target))
        when {
            status == "NO_FRAMES" -> requireJson(count == 0L)
            status == "LIMITED_SAMPLE" -> requireJson(count > 0 && (target == null || count < target))
            status == "ANALYZED" || (status == null && maxSupport > 0) ->
                requireJson(count > 0 && (target == null || count == target))
        }
    }
}

private fun ClassificationJson.reportRow(): ReportRow {
    val identity = IdentityFields()
    var labels: Set<ClassificationLabel>? = null
    var visualLabels = emptySet<ClassificationLabel>()
    var openTags = emptySet<OpenTag>()
    var groupIds: Set<String>? = null
    var visualStatus: String? = null
    val frames = VisualFrames()
    var desktopSha256: String? = null
    var phoneSha256: String? = null
    obj { field ->
        when {
            identity.read(this, field) -> Unit
            field == "labels" -> labels = labelObjects()
            field == "desktopSha256" -> desktopSha256 = reportSha256(string(64))
            field == "phoneSha256" -> phoneSha256 = reportSha256(string(64))
            field == "primaryLabel" -> ClassificationLabel.fromId(string(64))
            field == "visualAnalysis" -> obj { member ->
                when (member) {
                    "status" -> visualStatus = optionalString()
                    "sampledFrames" -> frames.sampled = long()
                    "requestedFrames" -> frames.requested = long()
                    "tags" -> visualLabels = labelObjects(frames)
                    "openTags" -> openTags = readOpenTags(frames::support)
                    else -> skip()
                }
            }
            field == "personGroupCandidates" -> groupIds = uniqueArray(64) { groupId(string(32)) }
            else -> skip()
        }
    }
    checkReportDigests(phoneSha256, desktopSha256)
    frames.validate(visualStatus)
    // Legacy v1 reports may carry real visual evidence without a status. An empty
    // or unknown-status analysis is not evidence that a previous suggestion was wrong.
    val update = when {
        visualStatus == "ANALYZED" -> VisualUpdate.REPLACE
        visualStatus != null -> VisualUpdate.PARTIAL
        visualLabels.isNotEmpty() || openTags.isNotEmpty() -> VisualUpdate.REPLACE
        else -> VisualUpdate.ABSENT
    }
    return ReportRow(identity.key(), identity.stamp(), immutableSet(
        (labels ?: invalidClassification("Missing classification labels")) + visualLabels,
    ), groupIds, openTags, noFrames = visualStatus == "NO_FRAMES", visualUpdate = update,
        desktopSha256 = desktopSha256, phoneSha256 = phoneSha256,
        reviewVisualLabelCount = frames.reviewVisualLabelCount)
}

internal fun ClassificationJson.readOpenTags(onSupport: (Long) -> Unit = {}): Set<OpenTag> {
    val tags = linkedMapOf<String, OpenTag>()
    array(MAX_OPEN_TAGS) {
        var name: String? = null
        var support: Long? = null
        obj { field ->
            when (field) {
                "name" -> name = string(MAX_RAW_OPEN_LABEL_LENGTH)
                "supportFrames" -> support = long()
                else -> skip()
            }
        }
        val normalized = normalizeOpenLabel(name ?: invalidClassification("Missing open tag name"))
        val frames = support ?: invalidClassification("Missing open tag support")
        requireJson(frames in 1..MAX_OPEN_TAG_SUPPORT.toLong())
        onSupport(frames)
        // Untrusted names with unsupported characters are not exposed for review.
        if (normalized != null) {
            val key = openLabelKey(normalized)
            if ((tags[key]?.supportFrames ?: 0) < frames) tags[key] = OpenTag(normalized, frames.toInt())
        }
    }
    return immutableSet(tags.values)
}

private fun ClassificationJson.labelObjects(
    frames: VisualFrames? = null,
): Set<ClassificationLabel> = uniqueArray(ClassificationLabel.entries.size) {
    var label: ClassificationLabel? = null
    var support = 1L // A visual tag implies at least one frame, even without an explicit count.
    var review = false
    obj { field ->
        when {
            field == "id" -> label = ClassificationLabel.fromId(string(64))
            field == "supportFrames" && frames != null -> support = long()
            field == "status" && frames != null -> review = matchesString("REVIEW")
            else -> skip()
        }
    }
    frames?.support(support)
    val fixed = label ?: invalidClassification("Missing label ID")
    if (frames != null && review && fixed.isVisual) frames.reviewVisualLabelCount++
    fixed
}

internal fun <T> ClassificationJson.uniqueArray(limit: Int, read: () -> T): Set<T> {
    val values = linkedSetOf<T>()
    array(limit) { if (!values.add(read())) invalidClassification("Duplicate classification array entry") }
    return immutableSet(values)
}

internal class IdentityFields {
    private var mediaKey: String? = null
    private var uri: String? = null
    private var name: String? = null
    private var path: String? = null
    private var folderPath: String? = null
    private var size: Long? = null
    private var dateModified: Long? = null

    fun read(json: ClassificationJson, field: String): Boolean {
        when (field) {
            "mediaKey" -> mediaKey = json.optionalString().also(::checkKey)
            "uri" -> uri = json.optionalString().also(::checkKey)
            "name" -> name = json.string(1024)
            "path" -> path = json.string(8192)
            "folderPath" -> folderPath = json.string(8192)
            "size" -> size = json.long().also { requireJson(it >= 0) }
            "dateModified" -> dateModified = json.long().also { requireJson(it >= 0) }
            else -> return false
        }
        return true
    }

    private fun checkKey(value: String?) {
        if (value != null) requireJson(value.isNotBlank() && value.length <= 8192 && '\u0000' !in value)
    }

    fun key(): String? {
        if (mediaKey != null && uri != null && mediaKey != uri) invalidClassification("Conflicting media keys")
        return mediaKey ?: uri
    }

    fun stamp(): VideoStamp {
        if (path != null && folderPath != null && path != folderPath) invalidClassification("Conflicting media paths")
        return VideoStamp(name ?: "", path ?: folderPath ?: "", size ?: 0, dateModified ?: 0)
    }

    fun verifiedIdentity(): VideoIdentity {
        val stamp = stamp()
        val key = key()
        if (key == null || !stamp.isVerifiable()) invalidClassification("Unverified saved media identity")
        return VideoIdentity(key, stamp)
    }
}

internal fun writeInventory(
    output: OutputStream,
    inventory: List<InventoryRow>,
    fingerprints: Map<VideoIdentity, VideoFingerprint> = emptyMap(),
): Int {
    val usable = inventory.mapNotNull { row -> row.identity()?.let { row to it } }
    if (usable.size > MAX_ROWS) invalidClassification("Inventory exceeds 50,000 videos")
    if (fingerprints.isNotEmpty()) {
        require(usable.size == inventory.size && usable.size == fingerprints.size &&
            usable.map { it.second }.toSet() == fingerprints.keys)
    }
    val writer = jsonWriter(output)
    writer.write("{\"schemaVersion\":1,\"videos\":")
    writer.jsonArray(usable) { (row, identity) ->
        write('{'.code)
        jsonIdentity(identity)
        fingerprints[identity]?.let { hashes ->
            write(",\"quickSha256\":\"${hashes.quickSha256}\",\"sha256\":\"${hashes.sha256}\"")
        }
        if (row.width > 0 && row.height > 0) {
            write(",\"width\":${row.width},\"height\":${row.height}")
        }
        write('}'.code)
    }
    writer.write("}\n")
    writer.flush()
    return usable.size
}
