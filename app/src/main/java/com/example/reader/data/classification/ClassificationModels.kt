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

    internal companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: String) = byId[id] ?: invalidClassification("Unknown classification label ID")
    }
}

/** A report-local candidate, not a known person's identity. The pair is the identifier. */
data class PersonGroup internal constructor(val reportId: UUID, val localId: String) {
    val displayName: String get() = "匿名人物组 ${localId.removePrefix("face-group-")}"
}

data class VideoClassification internal constructor(
    internal val identity: VideoIdentity,
    val labels: Set<ClassificationLabel>,
    val personGroups: Set<PersonGroup>,
)

class ClassificationState internal constructor(
    classifications: Map<String, VideoClassification> = emptyMap(),
    corrections: Map<VideoIdentity, Set<ClassificationLabel>> = emptyMap(),
) {
    /** Indexed by current URI. Use [classificationFor] for fingerprint-checked display. */
    val classifications: Map<String, VideoClassification> = Collections.unmodifiableMap(LinkedHashMap(classifications))
    internal val corrections: Map<VideoIdentity, Set<ClassificationLabel>> =
        Collections.unmodifiableMap(LinkedHashMap(corrections))

    fun classificationFor(item: MediaItem): VideoClassification? =
        item.videoIdentity()?.let(::classificationFor)

    fun excludedLabelsFor(item: MediaItem): Set<ClassificationLabel> =
        item.videoIdentity()?.let { corrections[it] }.orEmpty()

    fun isExcluded(item: MediaItem): Boolean = excludedLabelsFor(item).isNotEmpty()

    internal fun classificationFor(identity: VideoIdentity): VideoClassification? {
        val result = classifications[identity.mediaKey]?.takeIf { it.identity == identity } ?: return null
        val excluded = corrections[identity].orEmpty()
        return if (excluded.isEmpty()) result else result.copy(labels = immutableSet(result.labels - excluded))
    }
}

class ClassificationImportPreview internal constructor(
    internal val owner: Any,
    internal val report: ClassificationReport,
    internal val plan: ImportPlan,
) {
    val reportId: UUID? get() = report.personScope
    val totalCount: Int get() = report.rows.size
    val matchedCount: Int get() = plan.matched.size
    val unmatchedCount: Int get() = plan.unmatchedCount
    val conflictCount: Int get() = plan.conflictCount
    val duplicateCount: Int get() = plan.duplicateCount
}

class ClassificationFormatException internal constructor(message: String) : IllegalArgumentException(message)

internal fun invalidClassification(message: String): Nothing = throw ClassificationFormatException(message)
internal fun <T> immutableSet(values: Collection<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(values))

internal data class VideoStamp(val name: String, val path: String, val size: Long, val dateModified: Long) {
    fun isVerifiable(): Boolean = size > 0 && dateModified > 0 && name.isNotEmpty() &&
        name.length <= 1024 && path.length <= 8192 && path.startsWith('/') && '\u0000' !in path &&
        path.substringAfterLast('/') == name && path.substring(1).split('/').none { it.isEmpty() || it == "." || it == ".." }
}

internal data class VideoIdentity(val mediaKey: String, val stamp: VideoStamp)
internal data class InventoryRow(val mediaKey: String?, val stamp: VideoStamp, val isVideo: Boolean) {
    fun identity(): VideoIdentity? = mediaKey?.takeIf { it.isNotBlank() && it.length <= 8192 && '\u0000' !in it }
        ?.takeIf { isVideo && stamp.isVerifiable() }?.let { VideoIdentity(it, stamp) }
}

internal fun MediaItem.inventoryRow() = InventoryRow(
    uri?.toString(), VideoStamp(name, folderPath, size, dateModified), isVideo,
)
internal fun MediaItem.videoIdentity(): VideoIdentity? = inventoryRow().identity()

internal data class ReportRow(
    val mediaKey: String?,
    val stamp: VideoStamp,
    val labels: Set<ClassificationLabel>,
    val groupIds: Set<String>,
)
internal data class ClassificationReport(val personScope: UUID?, val rows: List<ReportRow>)
