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

    /** Clear imported labels and person groups, but keep the user's per-video label corrections. */
    suspend fun clearClassifications(resetCorrections: Boolean = false) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (resetCorrections) {
                val empty = ClassificationState()
                storage.save(empty)
                mutableState.value = empty
                loaded = true
            } else {
                loadLocked()
                updateLocked(ClassificationState(corrections = state.value.corrections))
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
                val retainedGroups = if (preview.report.personScope != null) currentPlan.matched else
                    currentPlan.matched.mapValues { (key, next) ->
                        val prior = current.classifications[key]?.takeIf { it.identity == next.identity }
                        if (prior == null) next else next.copy(personGroups = prior.personGroups)
                    }
                updateLocked(ClassificationState(
                    classifications = current.classifications + retainedGroups,
                    corrections = rekeyCorrections(current.corrections, index),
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
                updateLocked(ClassificationState(current.classifications, corrections))
            }
        }

    private fun loadLocked() {
        if (!loaded) {
            val saved = storage.load()
            if (saved.classifications.isNotEmpty() || saved.corrections.isNotEmpty()) mutableState.value = saved
            loaded = true
        }
    }

    private fun updateLocked(next: ClassificationState) {
        val previous = state.value
        if (previous.classifications == next.classifications && previous.corrections == next.corrections) return
        storage.save(next)
        mutableState.value = next
    }
}
