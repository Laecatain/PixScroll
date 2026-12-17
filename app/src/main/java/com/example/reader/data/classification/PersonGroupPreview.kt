package com.example.reader.data.classification

internal sealed interface PersonGroupEdit {
    val source: PersonGroup
    class Remove(override val source: PersonGroup, val video: VideoIdentity) : PersonGroupEdit
    class Split(override val source: PersonGroup, checked: Set<VideoIdentity>) : PersonGroupEdit {
        val selected = immutableSet(checked)
    }
    class Merge(override val source: PersonGroup, val target: PersonGroup) : PersonGroupEdit
}

/** A short-lived confirmation, tied to the displayed snapshot and the exact affected videos. */
internal class PersonGroupPreview private constructor(
    private val base: ClassificationState,
    val edit: PersonGroupEdit,
    private val members: Set<VideoIdentity>,
    val sourceCount: Int,
    val targetCount: Int,
    val hiddenCount: Int,
) {
    val totalCount get() = members.size
    val overlapCount get() = sourceCount + targetCount - totalCount

    companion object {
        fun prepare(
            base: ClassificationState,
            edit: PersonGroupEdit,
            inventory: List<InventoryRow>,
            shown: Set<VideoIdentity>,
        ): PersonGroupPreview? {
            val affected = base.affectedMembers(edit, inventory) ?: return null
            val target = (edit as? PersonGroupEdit.Merge)?.target
            val sourceCount = affected.count { edit.source in base.groups(it) }
            val targetCount = if (target == null) 0 else affected.count { target in base.groups(it) }
            if (sourceCount == 0) return null
            when (edit) {
                is PersonGroupEdit.Remove -> if (edit.video !in shown) return null
                is PersonGroupEdit.Merge -> if (edit.source == edit.target || targetCount == 0) return null
                is PersonGroupEdit.Split -> if (edit.selected.isEmpty() || edit.selected.size >= affected.size ||
                    !shown.containsAll(edit.selected) || !affected.containsAll(edit.selected)) return null
            }
            return PersonGroupPreview(base, edit, affected, sourceCount, targetCount, affected.count { it !in shown })
        }
    }

    /** Called under the repository write lock. A changed count alone cannot detect a substitution. */
    fun applyTo(current: ClassificationState, inventory: List<InventoryRow>): ClassificationState? {
        if (current !== base || current.affectedMembers(edit, inventory) != members) return null
        val corrections = current.personCorrections.toMutableMap()
        val first = if (edit is PersonGroupEdit.Remove) null else PersonGroup.local()
        val remaining = if (edit is PersonGroupEdit.Split) PersonGroup.local() else null
        for (id in members) {
            val others = current.groups(id) - edit.source
            corrections[id] = immutableSet(when (edit) {
                is PersonGroupEdit.Remove -> others
                is PersonGroupEdit.Merge -> others - edit.target + checkNotNull(first)
                is PersonGroupEdit.Split -> others + checkNotNull(if (id in edit.selected) first else remaining)
            })
        }
        return current.updated(personCorrections = corrections)
    }
}

private fun ClassificationState.groups(id: VideoIdentity) =
    personCorrections[id] ?: classifications.getValue(id.mediaKey).personGroups

private fun ClassificationState.affectedMembers(
    edit: PersonGroupEdit, inventory: List<InventoryRow>,
): Set<VideoIdentity>? {
    if (edit is PersonGroupEdit.Remove) {
        val id = edit.video
        if (id.verifiedItem(inventory) { it } == null || classifications[id.mediaKey]?.identity != id ||
            edit.source !in groups(id)) return null
        return setOf(id)
    }
    // Check every URI, even if one of its claims is malformed. Keep unrelated groups intact.
    val keys = hashSetOf<String>()
    val members = linkedSetOf<VideoIdentity>()
    for (row in inventory) {
        val key = row.mediaKey ?: continue
        if (!keys.add(key)) return null
        val id = classifications[key]?.identity ?: continue
        if (id != row.identity()) continue
        val groups = groups(id)
        if (edit.source in groups || (edit is PersonGroupEdit.Merge && edit.target in groups)) members += id
    }
    return members
}
