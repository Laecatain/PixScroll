package com.example.reader.data.classification

import android.content.Context
import com.example.reader.data.model.MediaItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val restoreOwner = Any()
    private val reviewOwner = Any()
    private var revision = 0L
    @Volatile private var loaded = false

    /** Use one repository instance per process. Explicit load is idempotent; writes also load first. */
    suspend fun load() = withContext(Dispatchers.IO) { mutex.withLock { loadLocked() } }

    /**
     * Encrypt a frozen snapshot of the canonical JSON store. The caller owns [output];
     * it is not closed. Validation happens before writing, but a write failure or
     * cancellation can leave a partial stream, so callers must stage before publishing it.
     */
    internal suspend fun exportBackup(output: OutputStream, password: CharArray): Unit =
        ClassificationBackupFormat.withPasswordSuspending(password) { cipher ->
            withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                val snapshot = mutex.withLock {
                    loadLocked()
                    state.value
                }
                context.ensureActive()
                cipher.encrypt(snapshot, output) { context.ensureActive() }
            }
        }

    /**
     * Authenticate, strictly decode and plan an add-only restore without writing storage,
     * changing state or even publishing a cold load. [input] is not closed. The returned
     * preview is bound to this repository's current revision and state.
     */
    internal suspend fun previewRestore(
        input: InputStream,
        password: CharArray,
    ): ClassificationRestorePreview = ClassificationBackupFormat.withPasswordSuspending(password) { cipher ->
        withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            val (snapshot, plan) = cipher.withDecrypted(input, { context.ensureActive() }) { plain ->
                val base = mutex.withLock {
                    (if (loaded) state.value else storage.load()) to revision
                }
                context.ensureActive()
                base to planClassificationRestore(base.first, ClassificationJson(plain)) {
                    context.ensureActive()
                }
            }
            context.ensureActive()
            checkClassificationCapacity(plan.state)
            context.ensureActive()
            ClassificationRestorePreview(
                owner = restoreOwner,
                base = snapshot.first,
                merged = plan.state,
                revision = snapshot.second,
                archiveSchemaVersion = plan.archiveSchemaVersion,
                addedLabelCount = plan.addedLabelCount,
                videoCount = plan.videoCount,
                correctionCount = plan.correctionCount,
                personCorrectionCount = plan.personCorrectionCount,
                decisionCount = plan.decisionCount,
                addedCount = plan.addedCount,
                conflictCount = plan.conflictCount,
                unchangedCount = plan.unchangedCount,
            )
        }
    }

    /**
     * Save the exact plan confirmed by [preview]. Returns false for a foreign repository,
     * a stale preview, or a confirmation with no additions. Capacity failures throw the
     * existing [ClassificationCapacityException]. The previous file and state are kept
     * if the atomic save fails, and the plan is never applied before it succeeds.
     */
    internal suspend fun applyRestore(preview: ClassificationRestorePreview): Boolean {
        if (preview.owner !== restoreOwner || preview.addedCount == 0) return false
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (preview.revision != revision) return@withLock false
                // A cold read must stay private even if the preview is stale or saving fails.
                val current = if (loaded) state.value else storage.load()
                if (current !== preview.base && !current.matches(preview.base)) return@withLock false
                currentCoroutineContext().ensureActive()
                checkClassificationCapacity(preview.merged)
                currentCoroutineContext().ensureActive()
                // Save and in-memory publication are synchronous with no suspension between them.
                storage.save(preview.merged)
                mutableState.value = preview.merged
                loaded = true
                revision++
                true
            }
        }
    }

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
    suspend fun applyImport(
        preview: ClassificationImportPreview,
        inventory: List<MediaItem>,
        refreshAfterVerification: (suspend () -> List<MediaItem>)? = null,
    ): Boolean {
        if (preview.owner !== previewOwner || preview.matchedCount == 0) return false
        preview.capacityLimit?.let { throw ClassificationCapacityException(it) }
        val latest = if (preview.contentChecks().isNotEmpty()) {
            withContext(Dispatchers.IO) { verifyImportContent(preview, inventory) }
            refreshAfterVerification?.invoke() ?: inventory
        } else inventory
        return withContext(Dispatchers.IO) { commitRows(preview, latest.map(MediaItem::inventoryRow)) }
    }

    internal suspend fun removePersonGroup(
        identity: VideoIdentity, group: PersonGroup, inventory: List<InventoryRow>,
    ): Boolean = editState { current ->
        if (!identity.visibleIn(inventory)) return@editState null
        val groups = current.classificationFor(identity)?.personGroups ?: return@editState null
        if (group !in groups) return@editState null
        current.updated(personCorrections = current.personCorrections + (identity to immutableSet(groups - group)))
    }

    // Never silently collapse duplicate URIs or let a malformed second row hide a collision.
    private fun uniqueMembers(inventory: List<InventoryRow>): Map<String, VideoIdentity?>? {
        val byKey = hashMapOf<String, VideoIdentity?>()
        for (row in inventory) {
            val key = row.mediaKey ?: continue
            if (key in byKey) return null
            byKey[key] = row.identity()
        }
        return byKey
    }

    /** Replace selected groups' current memberships with a device-local group. No future reports join it. */
    internal suspend fun mergePersonGroups(groups: Set<PersonGroup>, inventory: List<InventoryRow>): Boolean {
        val selected = groups.toSet()
        if (selected.size < 2) return false
        return editState { current ->
            val eligible = uniqueMembers(inventory) ?: return@editState null
            val found = hashSetOf<PersonGroup>()
            val local = PersonGroup.local()
            val corrections = current.personCorrections.toMutableMap()
            for (entry in current.classifications.values) {
                if (eligible[entry.identity.mediaKey] != entry.identity) continue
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
    internal suspend fun splitPersonGroup(
        group: PersonGroup, identities: Set<VideoIdentity>, inventory: List<InventoryRow>,
    ): Boolean {
        val moving = identities.toSet()
        if (moving.isEmpty()) return false
        return editState { current ->
            val eligible = uniqueMembers(inventory) ?: return@editState null
            val local = PersonGroup.local()
            val corrections = current.personCorrections.toMutableMap()
            for (identity in moving) {
                if (eligible[identity.mediaKey] != identity) return@editState null
                val groups = current.classificationFor(identity)?.personGroups ?: return@editState null
                if (group !in groups) return@editState null
                corrections[identity] = immutableSet(groups - group + local)
            }
            val remaining = PersonGroup.local()
            var hasRemaining = false
            for (entry in current.classifications.values) {
                if (entry.identity in moving || eligible[entry.identity.mediaKey] != entry.identity) continue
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

    /** A stale review must never fall back to editing an accepted label with the same name. */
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
    ): Boolean = editState { it.reviewedLabel(identity, candidate, acceptedName, acceptedOnly) }

    // Unlike import, review must never follow a stamp to a different URI.
    private fun VideoIdentity.visibleIn(inventory: List<InventoryRow>): Boolean =
        verifiedItem(inventory) { it } != null

    internal suspend fun fixedLabelReview(
        identity: VideoIdentity, inventory: List<InventoryRow>,
    ): FixedLabelReview? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!identity.visibleIn(inventory)) return@withLock null
            loadLocked()
            val current = state.value
            if (current.classifications[identity.mediaKey]?.identity != identity) return@withLock null
            FixedLabelReview(reviewOwner, revision, identity, current)
        }
    }

    internal suspend fun changeFixedLabel(
        review: FixedLabelReview, action: FixedLabelAction, inventory: List<InventoryRow>,
        confirmUpgrade: Boolean = false,
    ): FixedLabelReview? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!review.isCurrent(reviewOwner, revision, state.value)) return@withLock null
            if (!review.identity.visibleIn(inventory)) {
                review.close()
                return@withLock null
            }
            val (next, result) = review.plan(reviewOwner, revision, state.value, action, confirmUpgrade)
                ?: return@withLock null
            // Building the new maps can be expensive. Respect dismissal up to the synchronous save.
            currentCoroutineContext().ensureActive()
            if (!review.isCurrent(reviewOwner, revision, state.value)) return@withLock null
            saveLocked(next)
            result
        }
    }

    internal suspend fun openLabelReview(
        identity: VideoIdentity, inventory: List<InventoryRow>,
    ): OpenLabelReview? = withContext(Dispatchers.IO) {
        if (!identity.visibleIn(inventory)) return@withContext null
        mutex.withLock {
            loadLocked()
            val current = state.value
            if (current.classifications[identity.mediaKey]?.identity != identity) return@withLock null
            OpenLabelReview(reviewOwner, revision, identity, current)
        }
    }

    internal suspend fun lookupOpenLabel(
        review: OpenLabelReview, candidate: String, inventory: List<InventoryRow>,
    ): OpenLabelLookup? = withContext(Dispatchers.Default) {
        if (!review.identity.visibleIn(inventory)) {
            review.close()
            return@withContext null
        }
        val snapshot = mutex.withLock {
            if (!review.isCurrent(reviewOwner, revision, state.value)) return@withContext null
            state.value
        }
        // The state is immutable. Do not block edits while scanning a large inventory.
        val context = currentCoroutineContext()
        val reference = snapshot.openLabelReference(review.identity, candidate, inventory) { context.ensureActive() }
        context.ensureActive()
        val lookup = OpenLabelLookup(review, candidate, reference, inventory)
        mutex.withLock {
            lookup.takeIf { review.isCurrent(reviewOwner, revision, state.value) }
        }
    }

    internal suspend fun changeOpenLabel(
        review: OpenLabelReview, action: OpenLabelAction, inventory: List<InventoryRow>,
    ): OpenLabelReview? = withContext(Dispatchers.IO) {
        if (!review.identity.visibleIn(inventory)) {
            review.close()
            return@withContext null
        }
        if (action is OpenLabelAction.Review && action.lookup?.matches(review, action, inventory) == false) {
            return@withContext null
        }
        mutex.withLock {
            // The review can only originate from a successful load in this repository.
            val (next, result) = review.plan(reviewOwner, revision, state.value, action) ?: return@withLock null
            currentCoroutineContext().ensureActive()
            if (!review.isCurrent(reviewOwner, revision, state.value)) return@withLock null
            // A media notification can invalidate the reference during the scan or lock wait.
            if (action is OpenLabelAction.Review && action.lookup?.valid == false) return@withLock null
            if (result !== review) updateLocked(next)
            result
        }
    }

    private suspend fun editState(transform: (ClassificationState) -> ClassificationState?): Boolean =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                loadLocked()
                val next = transform(state.value) ?: return@withLock false
                currentCoroutineContext().ensureActive()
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
                revision++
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
        val index = InventoryIndex(inventory)
        val plan = planImport(report, index)
        if (plan.matched.isEmpty()) return ClassificationImportPreview(previewOwner, report, plan)
        // Read a cold snapshot without publishing it. Confirmation always recomputes under the write lock.
        val current = if (loaded) state.value else storage.load()
        val merged = merge(current, plan, index)
        val limit = try {
            checkClassificationCapacity(merged.state)
            null
        } catch (e: ClassificationCapacityException) { e.limit }
        return ClassificationImportPreview(previewOwner, report, plan, merged.protectedCount, limit)
    }

    /** Metadata-only callers have no authority to bypass content verification. */
    internal suspend fun applyRows(preview: ClassificationImportPreview, inventory: List<InventoryRow>): Boolean =
        preview.contentChecks().isEmpty() && commitRows(preview, inventory)

    private suspend fun commitRows(preview: ClassificationImportPreview, inventory: List<InventoryRow>): Boolean =
        withContext(Dispatchers.IO) {
            if (preview.owner !== previewOwner || preview.matchedCount == 0) return@withContext false
            preview.capacityLimit?.let { throw ClassificationCapacityException(it) }
            val index = InventoryIndex(inventory)
            val currentPlan = planImport(preview.report, index)
            if (currentPlan != preview.plan) return@withContext false
            mutex.withLock {
                loadLocked()
                val merged = merge(state.value, currentPlan, index)
                checkClassificationCapacity(merged.state)
                currentCoroutineContext().ensureActive()
                updateLocked(merged.state)
            }
            true
        }

    private data class Merge(val state: ClassificationState, val protectedCount: Int)

    private fun merge(
        current: ClassificationState, plan: ImportPlan, index: InventoryIndex,
    ): Merge {
        val priorByTarget = current.classifications.values.mapNotNull { prior ->
            val target = (index.resolve(prior.identity.mediaKey, prior.identity.stamp) as? InventoryIndex.Match.Found)
                ?.identity ?: return@mapNotNull null
            if (target == plan.matched[target.mediaKey]?.identity) target to prior else null
        }.groupBy({ it.first }, { it.second })
        val retiredKeys = hashSetOf<String>()
        var protectedCount = 0
        val updates = plan.matched.mapValues { (key, next) ->
            val prior = current.classifications[key]?.takeIf { it.identity == next.identity }
                ?: priorByTarget[next.identity]?.singleOrNull() ?: return@mapValues next
            if (prior.identity.mediaKey != key) retiredKeys += prior.identity.mediaKey
            val mode = plan.visualUpdates.getValue(key)
            val protectGroups = mode == VisualUpdate.PARTIAL && prior.personGroups.isNotEmpty()
            val groups = if (key !in plan.groupUpdates || protectGroups) prior.personGroups else next.personGroups
            // v1 does not persist provenance or frame quality. Only the independent visual IDs
            // and open candidates prove a prior visual result. Treat that result conservatively.
            val protectVisual = mode != VisualUpdate.REPLACE &&
                (prior.openTags.isNotEmpty() || prior.labels.any { it.isVisual })
            if (protectVisual || protectGroups) protectedCount++
            if (protectVisual) next.copy(
                labels = immutableSet(next.labels.filterNot { it.isVisual } + prior.labels.filter { it.isVisual }),
                openTags = prior.openTags,
                personGroups = groups,
            ) else next.copy(personGroups = groups)
        }
        return Merge(current.updated(
            classifications = current.classifications - retiredKeys + updates,
            corrections = rekeyCorrections(current.corrections, index, plan.matched),
            personCorrections = rekeyCorrections(current.personCorrections, index, plan.matched),
            openLabelDecisions = rekeyCorrections(current.openLabelDecisions, index, plan.matched),
        ), protectedCount)
    }

    internal suspend fun setExcluded(identity: VideoIdentity, label: ClassificationLabel, excluded: Boolean) =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                loadLocked()
                val current = state.value
                val row = current.corrections[identity]
                val added = row?.added.orEmpty()
                // The exclusion-only action cannot revoke an explicit manual choice.
                if (label in added) return@withLock
                val previous = row?.excluded.orEmpty()
                if (excluded == (label in previous)) return@withLock
                val corrections = current.corrections.toMutableMap()
                val updated = if (excluded) previous + label else previous - label
                if (updated.isEmpty() && added.isEmpty()) corrections.remove(identity)
                else corrections[identity] = FixedLabelCorrection(updated, added)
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
        if (previous.schemaVersion == next.schemaVersion &&
            previous.classifications == next.classifications && previous.corrections == next.corrections &&
            previous.personCorrections == next.personCorrections && previous.openLabelDecisions == next.openLabelDecisions
        ) return
        saveLocked(next)
    }

    private fun saveLocked(next: ClassificationState) {
        storage.save(next)
        mutableState.value = next
        revision++
    }
}
