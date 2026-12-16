package com.example.reader.data.classification

import android.content.Context
import com.example.reader.data.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** App-private classification metadata. This repository never queries or mutates MediaStore. */
class ClassificationRepository internal constructor(private val storage: ClassificationStorage) {
    constructor(context: Context) : this(ClassificationStorage(File(context.noBackupFilesDir, "video-classification-v1.json")))

    private val mutableState = MutableStateFlow(ClassificationState())
    val state: StateFlow<ClassificationState> = mutableState.asStateFlow()
    private val mutex = Mutex()
    private val previewOwner = Any()
    private var loaded = false

    /** Use one repository instance per process. Explicit load is idempotent; writes also load first. */
    suspend fun load() = withContext(Dispatchers.IO) { mutex.withLock { loadLocked() } }

    /** The caller owns the stream. Only videos with verifiable path, name, size, mtime and URI are exported. */
    suspend fun exportInventory(output: OutputStream, inventory: List<MediaItem>): Int = withContext(Dispatchers.IO) {
        writeInventory(output, inventory.map(MediaItem::inventoryRow))
    }

    internal suspend fun inventoryBatches(inventory: List<MediaItem>) = withContext(Dispatchers.IO) {
        fingerprintBatches(inventory.map(MediaItem::inventoryRow))
    }

    /** Re-select from the current device inventory, not a report or a stale UI selection. */
    internal suspend fun prepareFingerprintExport(
        inventory: List<MediaItem>, batch: Int, confirmed: List<InventoryRow>,
    ): ByteArray = withContext(Dispatchers.IO) {
        val rows = inventoryBatches(inventory)[batch - 1]
        require(rows == confirmed)
        val hashes = fingerprintBatch(rows)
        val buffer = java.io.ByteArrayOutputStream()
        writeInventory(buffer, rows, hashes)
        buffer.toByteArray()
    }

    /** Parsing and matching make no persistent or observable state changes. The caller owns the stream. */
    suspend fun previewImport(input: InputStream, inventory: List<MediaItem>): ClassificationImportPreview =
        withContext(Dispatchers.IO) { previewRows(input, inventory.map(MediaItem::inventoryRow)) }

    /** Supply a fresh inventory; a changed preview must be shown to the user again. */
    suspend fun applyImport(preview: ClassificationImportPreview, inventory: List<MediaItem>): Boolean =
        withContext(Dispatchers.IO) { applyRows(preview, inventory.map(MediaItem::inventoryRow)) }

    suspend fun setLabelExcluded(item: MediaItem, label: ClassificationLabel, excluded: Boolean) {
        val identity = item.videoIdentity() ?: return
        setExcluded(identity, label, excluded)
    }

    suspend fun removePersonGroup(item: MediaItem, group: PersonGroup): Boolean =
        item.videoIdentity()?.let { removePersonGroup(it, group) } ?: false

    internal suspend fun removePersonGroup(identity: VideoIdentity, group: PersonGroup): Boolean = editState { current ->
        val groups = current.classificationFor(identity)?.personGroups ?: return@editState null
        if (group !in groups) return@editState null
        current.updated(personCorrections = current.personCorrections + (identity to immutableSet(groups - group)))
    }

    /** Replace selected groups' current memberships with a device-local group. No future reports join it. */
    suspend fun mergePersonGroups(groups: Set<PersonGroup>, inventory: List<MediaItem>): Boolean =
        mergePersonGroups(groups, inventory.mapNotNull(MediaItem::videoIdentity).toSet())

    internal suspend fun mergePersonGroups(groups: Set<PersonGroup>, eligible: Set<VideoIdentity>? = null): Boolean {
        val selected = groups.toSet()
        if (selected.size < 2) return false
        return editState { current ->
            val found = hashSetOf<PersonGroup>()
            val local = PersonGroup.local()
            val corrections = current.personCorrections.toMutableMap()
            for (entry in current.classifications.values) {
                if (eligible != null && entry.identity !in eligible) continue
                val effective = current.personCorrections[entry.identity] ?: entry.personGroups
                val removed = effective.filter { it in selected }
                if (removed.isNotEmpty()) {
                    found += removed
                    corrections[entry.identity] = immutableSet(effective - selected + local)
                }
            }
            if (found != selected) null else current.updated(personCorrections = corrections)
        }
    }

    /** Move the selected subset of a group's videos to a new device-local group. */
    suspend fun splitPersonGroup(group: PersonGroup, items: List<MediaItem>, inventory: List<MediaItem>): Boolean =
        splitPersonGroup(group, items.map { it.videoIdentity() ?: return false }.toSet(),
            inventory.mapNotNull(MediaItem::videoIdentity).toSet())

    internal suspend fun splitPersonGroup(group: PersonGroup, identities: Set<VideoIdentity>, eligible: Set<VideoIdentity>? = null): Boolean {
        val moving = identities.toSet()
        if (moving.isEmpty() || (eligible != null && !eligible.containsAll(moving))) return false
        return editState { current ->
            val local = PersonGroup.local()
            val corrections = current.personCorrections.toMutableMap()
            for (identity in moving) {
                val groups = current.classificationFor(identity)?.personGroups ?: return@editState null
                if (group !in groups) return@editState null
                corrections[identity] = immutableSet(groups - group + local)
            }
            val remaining = PersonGroup.local()
            var hasRemaining = false
            for (entry in current.classifications.values) {
                if (entry.identity in moving || (eligible != null && entry.identity !in eligible)) continue
                val groups = current.personCorrections[entry.identity] ?: entry.personGroups
                if (group in groups) {
                    // Both sides become local membership; neither can pick up future candidates.
                    corrections[entry.identity] = immutableSet(groups - group + remaining)
                    hasRemaining = true
                }
            }
            if (hasRemaining) current.updated(personCorrections = corrections) else null
        }
    }

    /** Accept or dismiss a pending suggestion, or edit an accepted label if there is no pending match. */
    suspend fun reviewOpenLabel(item: MediaItem, candidate: String, acceptedName: String?): Boolean =
        item.videoIdentity()?.let { reviewOpenLabel(it, candidate, acceptedName) } ?: false

    /** Rename/merge or remove an accepted label, even if a pending suggestion uses the same name. */
    suspend fun editOpenLabel(item: MediaItem, label: String, newName: String?): Boolean =
        item.videoIdentity()?.let { reviewOpenLabel(it, label, newName, acceptedOnly = true) } ?: false

    internal suspend fun reviewOpenLabel(
        identity: VideoIdentity,
        candidate: String,
        acceptedName: String?,
        acceptedOnly: Boolean = false,
    ): Boolean {
        val key = openLabelKey(normalizeOpenLabel(candidate) ?: return false)
        val normalized = acceptedName?.let { normalizeOpenLabel(it) ?: return false }
        return editState { current ->
            val prior = current.openLabelDecisions[identity].orEmpty()
            val pending = if (acceptedOnly) null else current.pendingOpenLabelsFor(identity)
                .firstOrNull { openLabelKey(it) == key }
            val edits = if (pending != null) {
                if (prior.size >= MAX_OPEN_LABEL_DECISIONS) return@editState null
                prior + OpenLabelDecision(pending, normalized)
            } else {
                val existing = prior.filter { it.acceptedName?.let(::openLabelKey) == key }
                if (existing.isEmpty()) return@editState null
                prior.map { if (it in existing) it.copy(acceptedName = normalized) else it }
            }
            current.updated(openLabelDecisions = current.openLabelDecisions + (identity to immutableSet(edits)))
        }
    }

    private suspend fun editState(transform: (ClassificationState) -> ClassificationState?): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                loadLocked()
                val next = transform(state.value) ?: return@withLock false
                updateLocked(next)
                true
            }
        }

    /** Clear imported metadata, but keep the user's per-video corrections unless explicitly reset. */
    suspend fun clearClassifications(resetCorrections: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (resetCorrections) {
                val empty = ClassificationState()
                storage.save(empty)
                mutableState.value = empty
                loaded = true
            } else {
                loadLocked()
                updateLocked(state.value.updated(classifications = emptyMap()))
            }
        }
    }

    internal fun previewRows(input: InputStream, inventory: List<InventoryRow>): ClassificationImportPreview {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val parsed = readReport(java.security.DigestInputStream(input, digest))
        val report = if (parsed.personScope == null) parsed else {
            val bytes = java.nio.ByteBuffer.wrap(digest.digest())
            parsed.copy(personScope = java.util.UUID(bytes.long, bytes.long))
        }
        return ClassificationImportPreview(previewOwner, report, planImport(report, InventoryIndex(inventory)))
    }

    internal suspend fun applyRows(preview: ClassificationImportPreview, inventory: List<InventoryRow>): Boolean =
        withContext(Dispatchers.IO) {
            if (preview.owner !== previewOwner || preview.matchedCount == 0) return@withContext false
            val index = InventoryIndex(inventory)
            val currentPlan = planImport(preview.report, index)
            if (currentPlan != preview.plan) return@withContext false
            mutex.withLock {
                loadLocked()
                val current = state.value
                val priorByTarget = current.classifications.values.mapNotNull { prior ->
                    val target = (index.resolve(prior.identity.mediaKey, prior.identity.stamp) as? InventoryIndex.Match.Found)
                        ?.identity ?: return@mapNotNull null
                    if (target == currentPlan.matched[target.mediaKey]?.identity) target to prior else null
                }.groupBy({ it.first }, { it.second })
                val retiredKeys = hashSetOf<String>()
                val retainedGroups = currentPlan.matched.mapValues { (key, next) ->
                    val prior = current.classifications[key]?.takeIf { it.identity == next.identity }
                        ?: priorByTarget[next.identity]?.singleOrNull()
                    if (prior != null && prior.identity.mediaKey != key) retiredKeys += prior.identity.mediaKey
                    if (preview.report.personScope == null && prior != null) next.copy(personGroups = prior.personGroups)
                    else next
                }
                updateLocked(current.updated(
                    classifications = current.classifications - retiredKeys + retainedGroups,
                    // Never migrate a skipped video's edits independently of its classification.
                    corrections = rekeyCorrections(current.corrections, index, currentPlan.matched),
                    personCorrections = rekeyCorrections(current.personCorrections, index, currentPlan.matched),
                    openLabelDecisions = rekeyCorrections(current.openLabelDecisions, index, currentPlan.matched),
                ))
            }
            true
        }

    internal suspend fun setExcluded(identity: VideoIdentity, label: ClassificationLabel, excluded: Boolean) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                loadLocked()
                val current = state.value
                val corrections = current.corrections.toMutableMap()
                val previous = corrections[identity].orEmpty()
                val updated = if (excluded) previous + label else previous - label
                if (updated.isEmpty()) corrections.remove(identity) else corrections[identity] = immutableSet(updated)
                updateLocked(current.updated(corrections = corrections))
            }
        }

    private fun loadLocked() {
        if (!loaded) {
            val saved = storage.load()
            mutableState.value = saved
            loaded = true
        }
    }

    private fun updateLocked(next: ClassificationState) {
        val previous = state.value
        if (previous.classifications == next.classifications && previous.corrections == next.corrections &&
            previous.personCorrections == next.personCorrections && previous.openLabelDecisions == next.openLabelDecisions
        ) return
        storage.save(next)
        mutableState.value = next
    }
}
