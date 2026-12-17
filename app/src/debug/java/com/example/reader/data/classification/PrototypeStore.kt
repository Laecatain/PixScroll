package com.example.reader.data.classification

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The prototype's single exclusion table cannot round-trip v2, even after the last addition is removed. */
internal fun ClassificationState.requirePrototypeV1() {
    if (schemaVersion != 1 || corrections.values.any { it.added.isNotEmpty() }) {
        invalidClassification("The SQLite prototype only supports v1 snapshots")
    }
}

/** Debug only. Caller owns an exclusive, private, non-backed-up directory and serializes edits. */
internal class PrototypeStore private constructor(private val db: SQLiteDatabase) : Closeable {
    companion object {
        private val schema by lazy {
            checkNotNull(PrototypeStore::class.java.classLoader?.getResourceAsStream("classification/prototype.sql"))
                .bufferedReader().use { it.readText() }.replace("\r\n", "\n")
                .split(';').map { it.trim() }.filter { it.isNotEmpty() }
        }
        private val checkOrder by lazy {
            checkNotNull(PrototypeStore::class.java.classLoader?.getResourceAsStream("classification/check_order.sql"))
                .bufferedReader().use { it.readText() }
        }
        private val digest = Regex("[0-9a-f]{64}")

        fun create(file: File): PrototypeStore = connect(file, create = true)
        fun open(file: File): PrototypeStore = connect(file, create = false)

        private fun connect(file: File, create: Boolean): PrototypeStore {
            require(file.isAbsolute && file.name.endsWith(".candidate.db") && file == file.canonicalFile)
            for (suffix in listOf("-journal", "-wal", "-shm")) {
                require(Files.notExists(File(file.path + suffix).toPath(), NOFOLLOW_LINKS))
            }
            // Never let Android's default corruption handler delete the file or retry with a new DB.
            fun database(flags: Int) = SQLiteDatabase.openDatabase(
                file.path, null, flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                DatabaseErrorHandler { error("Corrupt classification candidate") },
            )
            if (create) {
                Files.createFile(file.toPath())
            } else {
                require(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() >= 100)
                // Reject WAL before even a read-only SQLite open could create sidecars.
                RandomAccessFile(file, "r").use {
                    it.seek(18)
                    require(it.readUnsignedShort() == 0x0101)
                    it.seek(68)
                    require(it.readInt() == schema.single { s -> s.startsWith("PRAGMA application_id ") }
                        .substringAfter(" = ").toInt())
                }
                database(SQLiteDatabase.OPEN_READONLY).use { checkSchema(it, initialized = true) }
            }
            val db = database(SQLiteDatabase.OPEN_READWRITE)
            try {
                db.disableWriteAheadLogging()
                db.setForeignKeyConstraintsEnabled(true)
                check(db.number("PRAGMA foreign_keys") == 1L)
                check(DatabaseUtils.stringForQuery(db, "PRAGMA journal_mode=DELETE", null) == "delete")
                val store = PrototypeStore(db)
                store.transaction {
                    if (create) schema.forEach { db.execSQL(it) }
                    checkSchema(db, initialized = !create)
                }
                return store
            } catch (failure: Throwable) {
                db.close()
                throw failure
            }
        }

        private fun checkSchema(db: SQLiteDatabase, initialized: Boolean) {
            for (pragma in schema.filter { it.startsWith("PRAGMA ") }) {
                check(db.number(pragma.substringBefore(" = ")) == pragma.substringAfter(" = ").toLong())
            }
            val actual = mutableSetOf<String>()
            db.rawQuery("SELECT sql FROM sqlite_master WHERE sql IS NOT NULL", null)
                .use { while (it.moveToNext()) actual += it.getString(0).replace("\r\n", "\n") }
            check(actual == schema.filter { it.startsWith("CREATE ") }.toSet())
            if (initialized) check(db.number("SELECT count(*) FROM meta WHERE singleton=1 AND generation>=baseline") == 1L)
        }

        private fun SQLiteDatabase.number(sql: String) = DatabaseUtils.longForQuery(this, sql, null)
    }

    override fun close() = db.close()

    private inline fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    fun sourceDigest(): String? = db.rawQuery("SELECT sourceDigest FROM meta", null).use {
        check(it.moveToFirst())
        it.getString(0)?.also { value -> check(digest.matches(value)) }
    }

    fun verify() = transaction {
        checkSchema(db, initialized = true)
        sourceDigest()
        check(db.number("PRAGMA foreign_keys") == 1L)
        db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
        db.rawQuery("PRAGMA integrity_check", null).use { check(it.count == 1 && it.moveToFirst() && it.getString(0) == "ok") }
        check(db.number(checkOrder) == 0L) { "Invalid classification ordering" }
    }

    fun initialize(state: ClassificationState) = initialize(state, null)

    fun initialize(state: ClassificationState, sourceDigest: String?) = transaction {
        state.requirePrototypeV1()
        require(sourceDigest == null || digest.matches(sourceDigest))
        // The singleton insertion fails even on a second initialization with an empty snapshot.
        insert("meta", 1, sourceDigest, 1, 1)
        val ids = hashMapOf<VideoIdentity, Long>()
        fun id(identity: VideoIdentity) = ids.getOrPut(identity) { addIdentity(identity) }
        state.classifications.entries.forEachIndexed { pos, (key, row) ->
            require(row.identity.mediaKey == key)
            imported(id(row.identity), pos.toLong(), row)
        }
        state.corrections.entries.forEachIndexed { pos, (key, row) -> excluded(id(key), pos.toLong(), row) }
        state.personCorrections.entries.forEachIndexed { pos, (key, groups) -> override(id(key), pos.toLong(), groups) }
        state.openLabelDecisions.entries.forEachIndexed { pos, (key, edits) -> decisions(id(key), pos.toLong(), edits) }
    }

    /** Already-resolved edits only. Missing keys are untouched, null deletes, empty overrides persist. */
    fun patch(
        classifications: Map<String, VideoClassification?> = emptyMap(),
        corrections: Map<VideoIdentity, FixedLabelCorrection?> = emptyMap(),
        personCorrections: Map<VideoIdentity, Set<PersonGroup>?> = emptyMap(),
        openLabelDecisions: Map<VideoIdentity, Set<OpenLabelDecision>?> = emptyMap(),
    ) = transaction {
        check(db.number("SELECT count(*) FROM meta") == 1L)
        for ((key, row) in classifications) {
            require(row == null || row.identity.mediaKey == key)
            val previous = db.rawQuery("SELECT i FROM imported WHERE mediaKey=?", arrayOf(key)).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            val pos = replaceAt("imported", previous, "pos")
            if (row != null) imported(id(row.identity) ?: addIdentity(row.identity), pos, row)
            if (previous != null) prune(previous)
        }
        fun <T : Any> edit(table: String, changes: Map<VideoIdentity, T?>, write: (Long, Long, T) -> Unit) {
            for ((key, value) in changes) {
                val i = id(key)
                val pos = replaceAt(table, i, if (table == "person_override") "pos" else "mapPos")
                if (value != null) write(i ?: addIdentity(key), pos, value)
                else if (i != null) prune(i)
            }
        }
        edit("excluded", corrections, ::excluded)
        edit("person_override", personCorrections, ::override)
        edit("decision", openLabelDecisions, ::decisions)
        db.execSQL("UPDATE meta SET generation=generation+1")
    }

    // Replace one family only. Keep its map position, or append a new key without renumbering others.
    private fun replaceAt(table: String, i: Long?, column: String): Long {
        if (i != null) {
            val args = arrayOf(i.toString())
            val pos = db.rawQuery("SELECT $column FROM $table WHERE i=? LIMIT 1", args).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            if (pos != null) {
                db.delete(table, "i=?", args)
                return pos
            }
        }
        return db.number("SELECT coalesce(max($column),-1) FROM $table") + 1
    }

    private fun prune(i: Long) {
        db.delete("identity", "i=?" + listOf("imported", "excluded", "person_override", "decision")
            .joinToString("") { " AND NOT EXISTS (SELECT 1 FROM $it WHERE $it.i=identity.i)" }, arrayOf(i.toString()))
    }

    private fun id(key: VideoIdentity): Long? = with(key.stamp) {
        db.rawQuery("SELECT i FROM identity WHERE mediaKey=? AND name=? AND path=? AND size=? AND dateModified=?",
            arrayOf(key.mediaKey, name, path, size.toString(), dateModified.toString())).use {
            if (it.moveToFirst()) it.getLong(0) else null
        }
    }

    private fun addIdentity(key: VideoIdentity): Long = with(key.stamp) {
        require(InventoryRow(key.mediaKey, this, true).identity() == key)
        insert("identity", null, key.mediaKey, name, path, size, dateModified)
        db.number("SELECT last_insert_rowid()")
    }

    private fun insert(table: String, vararg values: Any?) {
        db.execSQL("INSERT INTO $table VALUES (${values.joinToString(",") { "?" }})", values)
    }

    private fun imported(i: Long, pos: Long, row: VideoClassification) {
        insert("imported", i, row.identity.mediaKey, pos)
        row.labels.forEachIndexed { n, label -> insert("label", i, label.id, n) }
        groups(i, row.personGroups, local = false)
        row.openTags.forEachIndexed { n, tag -> insert("tag", i, keyOf(tag.name), tag.name, tag.supportFrames, n) }
    }

    private fun excluded(i: Long, pos: Long, row: FixedLabelCorrection) {
        require(row.added.isEmpty()) { "The SQLite prototype only supports exclusions" }
        row.validate()
        row.excluded.forEachIndexed { n, label -> insert("excluded", i, label.id, pos, n) }
    }

    private fun override(i: Long, pos: Long, groups: Set<PersonGroup>) {
        insert("person_override", i, pos)
        groups(i, groups, local = true)
    }

    private fun groups(i: Long, groups: Set<PersonGroup>, local: Boolean) {
        groups.forEachIndexed { n, group ->
            if (!local || group.localId != PersonGroup.LOCAL_GROUP) groupId(group.localId)
            insert(if (local) "override_group" else "reported_group", i, group.reportId.toString(), group.localId, n)
        }
    }

    private fun keyOf(name: String): String {
        require(normalizeOpenLabel(name) == name)
        return openLabelKey(name)
    }

    private fun decisions(i: Long, pos: Long, decisions: Set<OpenLabelDecision>) {
        require(decisions.isNotEmpty())
        decisions.forEachIndexed { n, edit ->
            insert("decision", i, keyOf(edit.candidate), edit.candidate, edit.acceptedName, edit.acceptedName?.let(::keyOf), pos, n)
        }
    }

    private val pagingOwner = Any()

    /** Background only. Discard previous pages and restart on stale continuation or visibility change. */
    fun page(
        visible: PrototypeVisibility,
        filter: PrototypeFilter = PrototypeFilter(),
        after: PrototypeContinuation? = null,
        size: Int = 100,
    ): PrototypePage = transaction {
        val generation = db.number("SELECT generation FROM meta WHERE singleton=1")
        prototypePage(pagingOwner, generation, visible, filter, after, size) { query, position, limit ->
            db.rawQuery(query.sql, query.args(position, limit)).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val stamp = VideoStamp(cursor.getString(2), cursor.getString(3), cursor.getLong(4), cursor.getLong(5))
                        val identity = checkNotNull(InventoryRow(cursor.getString(1), stamp, true).identity())
                        add(PrototypeCandidate(cursor.getLong(0), identity))
                    }
                }
            }
        }
    }

    fun load(): ClassificationState = transaction {
        sourceDigest()
        val ids = hashMapOf<Long, VideoIdentity>()
        rows("SELECT i,mediaKey,name,path,size,dateModified FROM identity") { i ->
            val stamp = VideoStamp(getString(2), getString(3), getLong(4), getLong(5))
            ids[i] = checkNotNull(InventoryRow(getString(1), stamp, true).identity())
        }
        val labels = children("id FROM label") { ClassificationLabel.fromId(getString(1)) }
        val reported = children("scope,localId FROM reported_group") { group(false) }
        val tags = children("key,name,supportFrames FROM tag") {
            check(getString(1) == keyOf(getString(2)))
            OpenTag(getString(2), getInt(3))
        }
        val imported = linkedMapOf<String, VideoClassification>()
        rows("SELECT i,mediaKey FROM imported ORDER BY pos") { i ->
            val identity = ids.getValue(i)
            check(identity.mediaKey == getString(1))
            imported[identity.mediaKey] = VideoClassification(identity, labels[i].orEmpty(), reported[i].orEmpty(), tags[i].orEmpty())
        }
        val excluded = children("id FROM excluded", "mapPos") { ClassificationLabel.fromId(getString(1)) }
        val groups = children("scope,localId FROM override_group") { group(true) }
        val overrides = linkedMapOf<VideoIdentity, Set<PersonGroup>>()
        rows("SELECT i FROM person_override ORDER BY pos") { i -> overrides[ids.getValue(i)] = groups[i].orEmpty() }
        val decisions = children("candidateKey,candidate,acceptedName,acceptedKey FROM decision", "mapPos") {
            check(getString(1) == keyOf(getString(2)) && getString(4) == getString(3)?.let(::keyOf))
            OpenLabelDecision(getString(2), getString(3))
        }
        ClassificationState(
            imported, excluded.entries.associate { (i, labels) -> ids.getValue(i) to FixedLabelCorrection(labels) },
            overrides, decisions.mapKeys { ids.getValue(it.key) }, schemaVersion = 1,
        )
    }

    private fun Cursor.group(local: Boolean): PersonGroup {
        val id = getString(2)
        return PersonGroup(reportUuid(getString(1)), if (local && id == PersonGroup.LOCAL_GROUP) id else groupId(id))
    }

    private fun rows(sql: String, read: Cursor.(Long) -> Unit) {
        db.rawQuery(sql, null).use { while (it.moveToNext()) it.read(it.getLong(0)) }
    }

    private fun <T> children(fields: String, order: String = "i", read: Cursor.() -> T): Map<Long, Set<T>> {
        val result = linkedMapOf<Long, MutableSet<T>>()
        rows("SELECT i,$fields ORDER BY $order,pos") { i -> check(result.getOrPut(i) { linkedSetOf() }.add(read())) }
        return result.mapValues { immutableSet(it.value) }
    }
}
