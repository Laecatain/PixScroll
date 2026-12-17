package com.example.reader.data.classification

import com.example.reader.data.model.MediaItem
import java.util.Collections
import java.util.UUID

/** These IDs and display names are local constants, never supplied by a report. */
enum class ClassificationLabel(val displayName: String) {
    ANIMATION("动画"), LIVE_ACTION("真人"), GAMEPLAY("游戏实况"), CGI_3D("3D 动画"),
    SCREEN_RECORDING("录屏"), STREAM_CLIP("直播片段"), MUSIC_VIDEO("音乐视频"),
    ANIME_SERIES("番剧"), ANIME_MOVIE("剧场版"), MAD_AMV("MAD / AMV"), OP_ED_PV("片头 / 片尾 / 预告"),
    VTUBER("虚拟主播"), COSPLAY("Cosplay"), SUBTITLED("有字幕"), ACTION("动作"), FANTASY("奇幻"),
    SCI_FI("科幻"), TRAVEL("旅行"), TUTORIAL("教程"), PERFORMANCE("演出"), SPORTS("体育"),
    CAMERA("相机"), DOWNLOAD("下载"), MESSAGING_APP("聊天应用"), BILIBILI("哔哩哔哩"),
    YOUTUBE("YouTube"), SCREEN_CAPTURE("屏幕录制"), VERTICAL("竖屏"), HORIZONTAL("横屏"), HD("高清"),
    LARGE_FILE("大文件"), UNKNOWN("未分类"), WHITE_HAIR("白发造型"), CAT_EARS("猫耳造型"), ARMOR("盔甲"),
    STAGE_COSTUME("舞台装"), SCHOOL_UNIFORM("校服"), MASK("面具"), MECHA("机甲"), STAGE("舞台表演"),
    DANCE("舞蹈"), OUTDOOR("户外"), BEACH("海边"), SNOW("雪景"), CITY_NIGHT("城市夜景"),
    ANIMATED_FRAME("动画画面"), GAME_HUD("游戏界面"), ILLUSTRATION("插画");

    val id: String get() = name

    // Fixed IDs reserved for the desktop vision vocabulary, including legacy reports.
    internal val isVisual: Boolean get() = when (this) {
        WHITE_HAIR, CAT_EARS, ARMOR, STAGE_COSTUME, SCHOOL_UNIFORM, MASK, MECHA, STAGE,
        DANCE, OUTDOOR, BEACH, SNOW, CITY_NIGHT, ANIMATED_FRAME, GAME_HUD, ILLUSTRATION -> true
        else -> false
    }

    internal companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: String) = byId[id] ?: invalidClassification("Unknown classification label ID")
    }
}

/** An anonymous group, either report-scoped or created explicitly on this device. */
data class PersonGroup internal constructor(val reportId: UUID, val localId: String) {
    val displayName: String get() = if (localId == LOCAL_GROUP) "本地人物组 ${reportId.toString().take(8)}"
        else "匿名人物组 ${localId.removePrefix("face-group-")}"

    internal companion object {
        // Deliberately outside the report group-ID grammar.
        const val LOCAL_GROUP = "local-group"
        fun local() = PersonGroup(UUID.randomUUID(), LOCAL_GROUP)
    }
}

data class VideoClassification internal constructor(
    internal val identity: VideoIdentity,
    val labels: Set<ClassificationLabel>,
    val personGroups: Set<PersonGroup>,
    internal val openTags: Set<OpenTag> = emptySet(),
)

class ClassificationState internal constructor(
    classifications: Map<String, VideoClassification> = emptyMap(),
    corrections: Map<VideoIdentity, FixedLabelCorrection> = emptyMap(),
    personCorrections: Map<VideoIdentity, Set<PersonGroup>> = emptyMap(),
    openLabelDecisions: Map<VideoIdentity, Set<OpenLabelDecision>> = emptyMap(),
    internal val schemaVersion: Int = minimumSchema(corrections),
) {
    /** Indexed by current URI. Use [classificationFor] for fingerprint-checked display. */
    val classifications: Map<String, VideoClassification> = Collections.unmodifiableMap(LinkedHashMap(classifications))
    internal val corrections: Map<VideoIdentity, FixedLabelCorrection> =
        Collections.unmodifiableMap(LinkedHashMap(corrections))
    internal val personCorrections = Collections.unmodifiableMap(LinkedHashMap(personCorrections))
    internal val openLabelDecisions = Collections.unmodifiableMap(LinkedHashMap(openLabelDecisions))

    fun openLabelsFor(item: MediaItem): Set<String> =
        item.videoIdentity()?.let(::openLabelsFor).orEmpty()

    /** Suggestions are visible only to explicit review surfaces. */
    fun pendingOpenLabelsFor(item: MediaItem): Set<String> =
        item.videoIdentity()?.let(::pendingOpenLabelsFor).orEmpty()

    internal fun openLabelsFor(identity: VideoIdentity): Set<String> = immutableSet(
        openLabelDecisions[identity].orEmpty().mapNotNull { it.acceptedName }.distinctBy(::openLabelKey),
    )

    internal fun hasOpenLabels(identity: VideoIdentity, keys: Set<String>): Boolean {
        if (keys.isEmpty()) return true
        val decisions = openLabelDecisions[identity] ?: return false
        if (decisions.size < keys.size) return false
        val accepted = decisions.mapNotNullTo(hashSetOf()) { it.acceptedName?.let(::openLabelKey) }
        return accepted.containsAll(keys)
    }

    internal fun pendingOpenLabelsFor(identity: VideoIdentity): Set<String> {
        val decisions = openLabelDecisions[identity].orEmpty().mapTo(hashSetOf()) { openLabelKey(it.candidate) }
        val proposals = classifications[identity.mediaKey]?.takeIf { it.identity == identity }?.openTags.orEmpty()
        return immutableSet(proposals.map { it.name }.filterNot { openLabelKey(it) in decisions })
    }

    fun classificationFor(item: MediaItem): VideoClassification? =
        item.videoIdentity()?.let(::classificationFor)

    fun excludedLabelsFor(item: MediaItem): Set<ClassificationLabel> =
        item.videoIdentity()?.let { corrections[it]?.excluded }.orEmpty()

    internal fun addedLabelsFor(item: MediaItem): Set<ClassificationLabel> =
        item.videoIdentity()?.let { corrections[it]?.added }.orEmpty()

    fun isExcluded(item: MediaItem): Boolean = excludedLabelsFor(item).isNotEmpty()

    internal fun classificationFor(identity: VideoIdentity): VideoClassification? {
        val result = classifications[identity.mediaKey]?.takeIf { it.identity == identity } ?: return null
        val correction = corrections[identity]
        val groups = personCorrections[identity]
        return if (correction == null && groups == null) result else result.copy(
            labels = correction?.effective(result.labels) ?: result.labels,
            personGroups = groups ?: result.personGroups,
        )
    }

    internal fun updated(
        classifications: Map<String, VideoClassification> = this.classifications,
        corrections: Map<VideoIdentity, FixedLabelCorrection> = this.corrections,
        personCorrections: Map<VideoIdentity, Set<PersonGroup>> = this.personCorrections,
        openLabelDecisions: Map<VideoIdentity, Set<OpenLabelDecision>> = this.openLabelDecisions,
        schemaVersion: Int = if (this.schemaVersion == 2 || corrections === this.corrections) {
            this.schemaVersion
        } else minimumSchema(corrections),
    ) = ClassificationState(classifications, corrections, personCorrections, openLabelDecisions,
        maxOf(this.schemaVersion, schemaVersion))
}

class ClassificationImportPreview internal constructor(
    internal val owner: Any,
    internal val report: ClassificationReport,
    internal val plan: ImportPlan,
    val protectedVisualCount: Int = 0,
    val capacityLimit: ClassificationLimit? = null,
    /** Count adopted fixed visual tags marked REVIEW, not videos or pending open labels. */
    val reviewVisualLabelCount: Int = 0,
) {
    val reportId: UUID? get() = report.personScope
    val totalCount: Int get() = report.rows.size
    val matchedCount: Int get() = plan.matched.size
    val unmatchedCount: Int get() = plan.unmatchedCount
    val conflictCount: Int get() = plan.conflictCount
    val duplicateCount: Int get() = plan.duplicateCount
    val skippedCount: Int get() = plan.skippedCount
}

enum class ClassificationLimit(val description: String) {
    ROWS("任一类记录最多 50,000 条"),
    OBJECTS("总对象数最多 500,000 个"),
    BYTES("本机分类存档最多 32 MiB"),
    DECISIONS("单个视频最多 128 项开放标签决定"),
}

class ClassificationCapacityException internal constructor(val limit: ClassificationLimit) :
    ClassificationFormatException(limit.description)

open class ClassificationFormatException internal constructor(message: String) : IllegalArgumentException(message)

internal fun invalidClassification(message: String): Nothing = throw ClassificationFormatException(message)
internal fun <T> immutableSet(values: Collection<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(values))

internal data class VideoStamp(val name: String, val path: String, val size: Long, val dateModified: Long) {
    fun isVerifiable(): Boolean = size > 0 && dateModified > 0 && name.isNotEmpty() &&
        name.length <= 1024 && path.length <= 8192 && path.startsWith('/') && '\u0000' !in path &&
        path.substringAfterLast('/') == name && path.substring(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
}

internal data class VideoIdentity(val mediaKey: String, val stamp: VideoStamp)
internal data class InventoryRow(
    val mediaKey: String?,
    val stamp: VideoStamp,
    val isVideo: Boolean,
    val width: Int = 0,
    val height: Int = 0,
) {
    fun identity(): VideoIdentity? = mediaKey?.takeIf { it.isNotBlank() && it.length <= 8192 && '\u0000' !in it }
        ?.takeIf { isVideo && stamp.isVerifiable() }?.let { VideoIdentity(it, stamp) }
}

internal fun MediaItem.inventoryRow(): InventoryRow {
    val swap = orientation == 90 || orientation == 270
    return InventoryRow(
        uri?.toString(), VideoStamp(name, folderPath, size, dateModified), isVideo,
        width = if (swap) height else width,
        height = if (swap) width else height,
    )
}
internal fun MediaItem.videoIdentity(): VideoIdentity? = inventoryRow().identity()

// A user action must target the exact visible row. Never follow an import-style
// stamp fallback or ignore a second, even malformed, row claiming the same URI.
internal inline fun <T> VideoIdentity.verifiedItem(inventory: List<T>, row: (T) -> InventoryRow): T? =
    inventory.singleOrNull { row(it).mediaKey == mediaKey }?.takeIf { row(it).identity() == this }

internal enum class VisualUpdate { ABSENT, PARTIAL, REPLACE }

internal data class ReportRow(
    val mediaKey: String?,
    val stamp: VideoStamp,
    val labels: Set<ClassificationLabel>,
    val groupIds: Set<String>?, // Missing leaves previous groups alone. An explicit [] can clear them.
    val openTags: Set<OpenTag> = emptySet(),
    val noFrames: Boolean = false,
    val visualUpdate: VisualUpdate = VisualUpdate.ABSENT,
    val desktopSha256: String? = null,
    val phoneSha256: String? = null,
    val reviewVisualLabelCount: Int = 0,
)
internal data class ClassificationReport(val personScope: UUID?, val rows: List<ReportRow>)
