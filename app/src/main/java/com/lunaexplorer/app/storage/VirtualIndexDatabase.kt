package com.lunaexplorer.app.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.lunaexplorer.app.model.VirtualFolderSource
import com.lunaexplorer.core.Capability
import com.lunaexplorer.core.Entry
import com.lunaexplorer.core.NodeRef

internal const val VIRTUAL_TEXT = 1
internal const val VIRTUAL_OCR = 2
internal const val VIRTUAL_MEDIA = 4
internal const val VIRTUAL_INDEX_DATABASE_NAME = "virtual-folders.db"

internal data class VirtualIndexScope(val id: Long, val flags: Int, val full: Boolean, val phase: VirtualSourcePhase)
internal data class VirtualIndexDirectory(val node: String, val path: String)
internal data class VirtualDerivation(val entry: Entry, val id: Long, val have: Int)
internal data class VirtualTextHit(val snippet: String, val page: Int?)

internal class VirtualIndexHelper(context: Context) : SQLiteOpenHelper(context, VIRTUAL_INDEX_DATABASE_NAME, null, 2) {
    init { setWriteAheadLoggingEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) = VirtualIndexDatabase.create(db)
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            VirtualIndexDatabase.createFailureTable(db)
            db.execSQL("UPDATE directory SET dirty=1 WHERE failures>0 OR inaccessible=1")
        }
    }
}

internal class VirtualIndexDatabase(private val db: SQLiteDatabase) {
    fun close() = db.close()

    fun scope(ref: NodeRef): VirtualIndexScope? = db.rawQuery(
        "SELECT id,flags,full,phase FROM scope WHERE provider=? AND node=?", arrayOf(ref.provider, ref.key),
    ).use { cursor ->
        if (cursor.moveToFirst()) VirtualIndexScope(cursor.getLong(0), cursor.getInt(1), cursor.getInt(2) != 0,
            VirtualSourcePhase.entries[cursor.getInt(3)]) else null
    }

    fun begin(source: VirtualFolderSource, flags: Int, preferAffected: Boolean): VirtualIndexScope = db.transaction {
        val previous = scope(source.ref)
        if (previous != null && previous.flags == flags) {
            if (previous.phase == VirtualSourcePhase.SCANNING) {
                enqueueChanged(previous.id)
                return@transaction previous
            }
            if (preferAffected) startAffected(previous)?.let { return@transaction it }
        }
        val values = ContentValues().apply {
            put("flags", flags)
            put("full", true)
            put("phase", VirtualSourcePhase.SCANNING.ordinal)
        }
        val id = previous?.id?.also { db.update("scope", values, "id=?", args(it)) } ?: db.insertOrThrow("scope", null, values.apply {
            put("provider", source.ref.provider)
            put("node", source.ref.key)
        })
        db.execSQL("UPDATE directory SET pending=0,dirty=0 WHERE scope=?", args(id))
        enqueue(id, source.ref.key, null, "")
        if (previous != null && previous.flags and flags != previous.flags) prune()
        VirtualIndexScope(id, flags, true, VirtualSourcePhase.SCANNING)
    }

    fun beginAffected(ref: NodeRef): VirtualIndexScope? = db.transaction { scope(ref)?.let(::startAffected) }

    fun markChanged(refs: List<NodeRef>): Boolean = db.transaction {
        val dirty = ContentValues().apply { put("dirty", 1) }
        var count = 0
        for (ref in refs) {
            val keys = args(ref.provider, ref.key)
            count += db.update("directory", dirty, "dirty=0 AND scope IN (SELECT id FROM scope WHERE provider=?) AND node=?", keys)
            count += db.update("directory", dirty, "dirty=0 AND (scope,node) IN (SELECT m.scope,m.dir FROM file f " +
                "JOIN member m ON m.file=f.id WHERE f.provider=? AND f.node=? AND f.directory=0)", keys)
        }
        count > 0
    }

    private fun startAffected(scope: VirtualIndexScope): VirtualIndexScope? {
        if (enqueueChanged(scope.id) == 0) return null
        if (scope.phase == VirtualSourcePhase.SCANNING) return scope
        db.execSQL("UPDATE scope SET full=0,phase=? WHERE id=?", args(VirtualSourcePhase.SCANNING.ordinal, scope.id))
        return scope.copy(full = false, phase = VirtualSourcePhase.SCANNING)
    }

    private fun enqueueChanged(scope: Long): Int = db.update("directory", ContentValues().apply {
        put("pending", 1)
        put("dirty", 0)
    }, "scope=? AND dirty=1", args(scope))

    fun next(scope: VirtualIndexScope): VirtualIndexDirectory? = db.rawQuery(
        "SELECT node,path FROM directory WHERE scope=? AND pending=1 ORDER BY rowid LIMIT 1", args(scope.id),
    ).use { if (it.moveToFirst()) VirtualIndexDirectory(it.getString(0), it.getString(1)) else null }

    fun replaceListing(scope: VirtualIndexScope, directory: VirtualIndexDirectory, entries: List<Entry>, recurse: Boolean) {
        db.transaction {
            db.execSQL("UPDATE member SET wanted=0 WHERE scope=? AND dir=?", args(scope.id, directory.node))
            db.execSQL("UPDATE directory SET wanted=0 WHERE scope=? AND parent=?", args(scope.id, directory.node))
            for (entry in entries) {
                val id = storeEntry(entry)
                db.execSQL("INSERT OR REPLACE INTO member(scope,dir,file,wanted) VALUES (?,?,?,1)",
                    args(scope.id, directory.node, id))
                if (entry.directory && !entry.link && entry.ref.key != directory.node) {
                    val node = entry.ref.key
                    val path = if (directory.path.isEmpty()) entry.name else "${directory.path}/${entry.name}"
                    val previous = db.rawQuery("SELECT parent,pending,path FROM directory WHERE scope=? AND node=?",
                        args(scope.id, node)).use { cursor ->
                        if (!cursor.moveToFirst()) null else ExistingDirectory(cursor.getString(0),
                            cursor.getInt(1) != 0 || cursor.getString(2) != path)
                    }
                    if (previous == null) enqueue(scope.id, node, directory.node, path, entry.hidden)
                    else if (previous.parent == null || previous.parent != directory.node && containsAncestor(scope.id, directory.node, node)) continue
                    else db.execSQL(
                        "UPDATE directory SET wanted=1,pending=?,parent=?,path=?,hidden=? WHERE scope=? AND node=?",
                        args(if (recurse || previous.pending) 1 else 0, directory.node, path, if (entry.hidden) 1 else 0,
                            scope.id, node),
                    )
                }
            }
            val removedMembers = db.delete("member", "scope=? AND dir=? AND wanted=0", args(scope.id, directory.node))
            val lost = db.rawQuery("SELECT node FROM directory WHERE scope=? AND parent=? AND wanted=0",
                args(scope.id, directory.node)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
            for (node in lost) dropTree(scope.id, node)
            if (removedMembers > 0 || lost.isNotEmpty()) prune()
        }
    }

    private data class ExistingDirectory(val parent: String?, val pending: Boolean)

    private fun containsAncestor(scope: Long, directory: String, ancestor: String): Boolean = db.rawQuery(
        "WITH RECURSIVE ancestors(node) AS (SELECT ? UNION SELECT d.parent FROM directory d " +
            "JOIN ancestors a ON d.node=a.node WHERE d.scope=? AND d.parent IS NOT NULL) " +
            "SELECT 1 FROM ancestors WHERE node=? LIMIT 1", args(directory, scope, ancestor),
    ).use(Cursor::moveToFirst)

    fun derivations(scope: VirtualIndexScope, directory: VirtualIndexDirectory): List<VirtualDerivation> = db.rawQuery(
        "SELECT f.*,d.path,m.dir AS parent_node FROM member m JOIN file f ON f.id=m.file JOIN directory d ON d.scope=m.scope AND d.node=m.dir " +
            "WHERE m.scope=? AND m.dir=? AND (f.flags & ?) != CAST(? AS INTEGER) AND f.directory=0 AND f.link=0",
        args(scope.id, directory.node, scope.flags, scope.flags),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(VirtualDerivation(cursor.entry(), cursor.long("id"), cursor.int("flags")))
        }
    }

    fun storeDerived(id: Long, flags: Int, media: VirtualIndexMedia?, textKind: Int, text: List<VirtualIndexText>) {
        db.transaction {
            db.execSQL("UPDATE file SET flags=flags | ? WHERE id=?", args(flags, id))
            if (media != null) {
                db.update("file", ContentValues().apply {
                    put("width", media.width)
                    put("height", media.height)
                    put("duration", media.duration)
                    put("captured", media.captured)
                }, "id=?", args(id))
            }
            if (textKind != 0) {
                removeText("file=? AND kind=?", args(id, textKind))
                for ((value, page) in text) {
                    val document = db.insertOrThrow("body_ref", null, ContentValues().apply {
                        put("file", id)
                        put("kind", textKind)
                        put("page", page)
                    })
                    db.execSQL("INSERT INTO body(rowid,text) VALUES (?,?)", arrayOf<Any>(document, value))
                }
            }
        }
    }

    fun finishDirectory(scope: VirtualIndexScope, directory: VirtualIndexDirectory, failures: List<VirtualIndexFailure>,
        inaccessible: Boolean = false) = db.transaction {
        db.delete("scan_failure", "scope=? AND dir=?", args(scope.id, directory.node))
        for (failure in failures) {
            db.execSQL("INSERT INTO scan_failure(scope,dir,node,path,stage,reason) VALUES (?,?,?,?,?,?)",
                arrayOf<Any>(scope.id, directory.node, failure.ref.key, failure.path, failure.stage.name, failure.reason))
        }
        db.execSQL("UPDATE directory SET pending=0,failures=?,inaccessible=? WHERE scope=? AND node=?",
            args(if (inaccessible) 0 else failures.size, if (inaccessible) 1 else 0, scope.id, directory.node))
    }

    fun finishScope(source: NodeRef, scope: VirtualIndexScope) = db.transaction {
        val status = status(source, scope)
        val phase = when {
            status.rootUnavailable -> VirtualSourcePhase.UNAVAILABLE
            status.failures > 0 -> VirtualSourcePhase.PARTIAL
            else -> VirtualSourcePhase.READY
        }
        setPhase(scope.id, phase)
        if (phase == VirtualSourcePhase.READY && scope.full) db.execSQL("UPDATE scope SET last_scanned=? WHERE id=?",
            args(System.currentTimeMillis(), scope.id))
    }

    fun status(ref: NodeRef): VirtualSourceStatus = scope(ref)?.let { status(ref, it).status }
        ?: VirtualSourceStatus(ref, VirtualSourcePhase.NEW, null, 0, 0, 0)

    fun failures(ref: NodeRef, active: () -> Unit): List<VirtualIndexFailure> = db.rawQuery(
        "SELECT f.node,f.path,f.stage,f.reason FROM scan_failure f JOIN scope s ON f.scope=s.id " +
            "WHERE s.provider=? AND s.node=? ORDER BY f.path COLLATE NOCASE,f.stage,f.node",
        args(ref.provider, ref.key),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                active()
                add(VirtualIndexFailure(NodeRef(ref.provider, cursor.getString(0)), cursor.getString(1),
                    VirtualIndexFailureStage.valueOf(cursor.getString(2)), cursor.getString(3)))
            }
        }
    }

    fun remove(ref: NodeRef) {
        db.transaction {
            val scope = scope(ref) ?: return@transaction
            dropScope(scope.id)
            prune()
        }
    }

    fun removeMissing(keep: Set<NodeRef>): Boolean = db.transaction {
        val missing = db.rawQuery("SELECT id,provider,node FROM scope", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (NodeRef(cursor.getString(1), cursor.getString(2)) !in keep) add(cursor.getLong(0))
                }
            }
        }
        if (missing.isEmpty()) return@transaction false
        missing.forEach(::dropScope)
        prune()
        true
    }

    private fun dropScope(id: Long) {
        db.delete("scan_failure", "scope=?", args(id))
        db.delete("directory", "scope=?", args(id))
        db.delete("member", "scope=?", args(id))
        db.delete("scope", "id=?", args(id))
    }

    fun rows(source: VirtualFolderSource, exclusions: Set<NodeRef>, includeHidden: Boolean = true,
        visit: (VirtualIndexRow) -> Boolean,
    ) {
        val scope = scope(source.ref) ?: return
        val omitted = exclusions.filter { it.provider == source.ref.provider }.map { it.key }
        if (source.ref.key in omitted) return
        val omittedNodes = omitted.indices.joinToString(",") { "?${it + 2}" }
        val excludeFrom = buildList {
            if (omitted.isNotEmpty()) add("node IN ($omittedNodes)")
            if (!includeHidden) add("hidden=1")
        }
        val exclusionsQuery = if (excludeFrom.isEmpty()) "" else buildString {
            append("WITH RECURSIVE excluded(node) AS (SELECT node FROM directory WHERE scope=?1 AND (${excludeFrom.joinToString(" OR ")}) " +
                "UNION SELECT d.node FROM directory d JOIN excluded x ON d.parent=x.node WHERE d.scope=?1) ")
            if (omitted.isNotEmpty()) append(", ancestors(node) AS (SELECT node FROM scope WHERE id=?1 " +
                "UNION SELECT d.parent FROM directory d JOIN ancestors a ON a.node=d.node JOIN scope s ON s.id=d.scope " +
                "WHERE s.provider=(SELECT provider FROM scope WHERE id=?1) AND d.parent IS NOT NULL) ")
        }
        val exclusionsFilter = buildString {
            if (excludeFrom.isNotEmpty()) append(" AND m.dir NOT IN (SELECT node FROM excluded)")
            if (omitted.isNotEmpty()) append(" AND NOT EXISTS (SELECT 1 FROM ancestors WHERE node IN ($omittedNodes))" +
                " AND f.node NOT IN ($omittedNodes)")
            if (!includeHidden) append(" AND f.hidden=0")
        }
        val parameters = (listOf(scope.id.toString()) + omitted).toTypedArray()
        db.rawQuery(exclusionsQuery +
            "SELECT f.*,d.path,m.dir AS parent_node FROM member m JOIN file f ON f.id=m.file " +
            "JOIN directory d ON d.scope=m.scope AND d.node=m.dir WHERE m.scope=?1" + exclusionsFilter, parameters,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val entry = cursor.entry()
                val path = cursor.string("path")
                val location = if (path.isEmpty()) source.title else "${source.title}/$path"
                val match = VirtualFolderMatch(entry, NodeRef(entry.ref.provider, cursor.string("parent_node")), location)
                val media = VirtualIndexMedia(cursor.optionalLong("width"), cursor.optionalLong("height"),
                    cursor.optionalLong("duration"), cursor.optionalLong("captured"))
                if (!visit(VirtualIndexRow(cursor.long("id"), match, media, cursor.int("flags")))) break
            }
        }
    }

    fun textHits(phrase: String, flags: Int, active: () -> Unit): Map<Long, VirtualTextHit> {
        if (flags and (VIRTUAL_TEXT or VIRTUAL_OCR) == 0 || phrase.none(Char::isLetterOrDigit)) return emptyMap()
        val escaped = phrase.replace('"', ' ')
        return db.rawQuery("SELECT r.file,r.page,snippet(body,'','','…',0,20) FROM body JOIN body_ref r ON r.id=body.rowid " +
            "WHERE body MATCH ? AND (r.kind & ?) != 0",
            args("\"$escaped\"", flags)).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    active()
                    val id = cursor.getLong(0)
                    if (id !in this) put(id, VirtualTextHit(cursor.getString(2),
                        if (cursor.isNull(1)) null else cursor.getInt(1)))
                }
            }
        }
    }

    private data class Status(val status: VirtualSourceStatus, val rootUnavailable: Boolean) {
        val failures: Int get() = status.failures
    }

    private fun status(ref: NodeRef, scope: VirtualIndexScope): Status {
        val (last, count) = db.rawQuery(
            "SELECT last_scanned,(SELECT count(DISTINCT file) FROM member WHERE scope=s.id) FROM scope s WHERE id=?", args(scope.id),
        ).use { if (it.moveToFirst()) (if (it.isNull(0)) null else it.getLong(0)) to it.getInt(1) else null to 0 }
        return db.rawQuery(
            "SELECT count(CASE WHEN pending=1 OR dirty=1 THEN 1 END),coalesce(sum(failures),0),coalesce(sum(inaccessible),0)," +
                "coalesce(max(CASE WHEN parent IS NULL THEN inaccessible ELSE 0 END),0),coalesce(max(dirty),0) " +
                "FROM directory WHERE scope=?", args(scope.id),
        ).use { cursor ->
            cursor.moveToFirst()
            Status(VirtualSourceStatus(ref, scope.phase, last, count, cursor.getInt(0), cursor.getInt(1) + cursor.getInt(2),
                cursor.getInt(4) != 0),
                cursor.getInt(3) != 0)
        }
    }

    private fun setPhase(id: Long, phase: VirtualSourcePhase) =
        db.execSQL("UPDATE scope SET phase=? WHERE id=?", args(phase.ordinal, id))

    private fun enqueue(scope: Long, node: String, parent: String?, path: String, hidden: Boolean = false) {
        db.execSQL("INSERT OR IGNORE INTO directory(scope,node,parent,path,hidden,pending,wanted) VALUES (?,?,?,?,?,1,1)",
            arrayOf<Any?>(scope, node, parent, path, if (hidden) 1 else 0))
        db.execSQL("UPDATE directory SET pending=1,wanted=1 WHERE scope=? AND node=?", args(scope, node))
    }

    private fun dropTree(scope: Long, node: String) {
        val tree = "WITH RECURSIVE tree(node) AS (SELECT ? UNION SELECT child.node FROM directory child " +
            "JOIN tree ON child.parent=tree.node WHERE child.scope=?) "
        db.execSQL(tree + "DELETE FROM scan_failure WHERE scope=? AND dir IN (SELECT node FROM tree)", args(node, scope, scope))
        db.execSQL(tree + "DELETE FROM member WHERE scope=? AND dir IN (SELECT node FROM tree)", args(node, scope, scope))
        db.execSQL(tree + "DELETE FROM directory WHERE scope=? AND node IN (SELECT node FROM tree)", args(node, scope, scope))
    }

    private fun storeEntry(entry: Entry): Long {
        val previous = db.rawQuery("SELECT f.* FROM file f WHERE provider=? AND node=?",
            args(entry.ref.provider, entry.ref.key)).use { cursor ->
            if (cursor.moveToFirst()) cursor.long("id") to cursor.entry() else null
        }
        val change = previous?.second?.let {
            it.modified != entry.modified || it.size != entry.size || it.version != entry.version ||
                it.directory != entry.directory || it.link != entry.link || it.mimeType != entry.mimeType ||
                it.name != entry.name || entry.modified == null && entry.version == null
        } ?: true
        if (!change && previous.second == entry) return previous.first
        val values = ContentValues().apply {
            put("provider", entry.ref.provider)
            put("node", entry.ref.key)
            put("name", entry.name)
            put("directory", entry.directory)
            put("size", entry.size)
            put("modified", entry.modified)
            put("mime", entry.mimeType)
            put("capabilities", entry.capabilities.fold(0) { value, cap -> value or (1 shl cap.ordinal) })
            put("hidden", entry.hidden)
            put("link", entry.link)
            put("version", entry.version)
            if (change) {
                put("flags", 0)
                putNull("width")
                putNull("height")
                putNull("duration")
                putNull("captured")
            }
        }
        if (previous == null) return db.insertOrThrow("file", null, values)
        val (id, _) = previous
        db.update("file", values, "id=?", args(id))
        if (change) removeText("file=?", args(id))
        return id
    }

    private fun prune() {
        for (kind in listOf(VIRTUAL_TEXT, VIRTUAL_OCR)) {
            val unused = "NOT EXISTS (SELECT 1 FROM member m JOIN scope s ON s.id=m.scope WHERE m.file=file.id AND (s.flags & ?)!=0)"
            removeText("kind=? AND file IN (SELECT id FROM file WHERE $unused)", args(kind, kind))
            db.execSQL("UPDATE file SET flags=flags & ? WHERE (flags & ?)!=0 AND $unused", args(kind.inv(), kind, kind))
        }
        db.execSQL("DELETE FROM file WHERE NOT EXISTS (SELECT 1 FROM member WHERE file=file.id)")
    }

    private fun removeText(where: String, parameters: Array<String>) {
        db.execSQL("DELETE FROM body WHERE rowid IN (SELECT id FROM body_ref WHERE $where)", parameters)
        db.delete("body_ref", where, parameters)
    }

    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE scope(id INTEGER PRIMARY KEY, provider TEXT NOT NULL,node TEXT NOT NULL,flags INTEGER NOT NULL," +
                "full INTEGER NOT NULL,last_scanned INTEGER,phase INTEGER NOT NULL,UNIQUE(provider,node))")
            db.execSQL("CREATE TABLE directory(scope INTEGER NOT NULL,node TEXT NOT NULL,parent TEXT,path TEXT NOT NULL," +
                "hidden INTEGER NOT NULL,dirty INTEGER NOT NULL DEFAULT 0,pending INTEGER NOT NULL,wanted INTEGER NOT NULL,failures INTEGER NOT NULL DEFAULT 0," +
                "inaccessible INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(scope,node))")
            db.execSQL("CREATE INDEX directory_parent ON directory(scope,parent)")
            db.execSQL("CREATE INDEX directory_node ON directory(node)")
            db.execSQL("CREATE INDEX directory_pending ON directory(scope,pending)")
            db.execSQL("CREATE TABLE file(id INTEGER PRIMARY KEY,provider TEXT NOT NULL,node TEXT NOT NULL,name TEXT NOT NULL," +
                "directory INTEGER NOT NULL,size INTEGER,modified INTEGER,mime TEXT NOT NULL,capabilities INTEGER NOT NULL,hidden INTEGER NOT NULL," +
                "link INTEGER NOT NULL,version TEXT,flags INTEGER NOT NULL,width INTEGER,height INTEGER,duration INTEGER,captured INTEGER," +
                "UNIQUE(provider,node))")
            db.execSQL("CREATE TABLE member(scope INTEGER NOT NULL,dir TEXT NOT NULL,file INTEGER NOT NULL,wanted INTEGER NOT NULL," +
                "PRIMARY KEY(scope,dir,file))")
            db.execSQL("CREATE INDEX member_file ON member(file)")
            db.execSQL("CREATE TABLE body_ref(id INTEGER PRIMARY KEY,file INTEGER NOT NULL,kind INTEGER NOT NULL,page INTEGER)")
            db.execSQL("CREATE INDEX body_ref_file ON body_ref(file,kind)")
            db.execSQL("CREATE VIRTUAL TABLE body USING fts4(text,tokenize=unicode61)")
            createFailureTable(db)
        }

        fun createFailureTable(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE scan_failure(scope INTEGER NOT NULL,dir TEXT NOT NULL,node TEXT NOT NULL,path TEXT NOT NULL," +
                "stage TEXT NOT NULL,reason TEXT NOT NULL,PRIMARY KEY(scope,dir,node,stage))")
        }
    }
}

internal data class VirtualIndexRow(val id: Long, val match: VirtualFolderMatch, val media: VirtualIndexMedia, val flags: Int)

private fun Cursor.entry(): Entry {
    val caps = int("capabilities")
    return Entry(NodeRef(string("provider"), string("node")), string("name"), int("directory") != 0,
        optionalLong("size"), optionalLong("modified"), string("mime"),
        Capability.entries.filterTo(mutableSetOf()) { caps and (1 shl it.ordinal) != 0 },
        int("hidden") != 0, int("link") != 0, optionalString("version"))
}

private fun Cursor.optionalLong(column: String): Long? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getLong(it) }
private fun Cursor.optionalString(column: String): String? = getColumnIndexOrThrow(column).let { if (isNull(it)) null else getString(it) }
private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column))
private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))
private fun Cursor.int(column: String): Int = getInt(getColumnIndexOrThrow(column))
private fun args(vararg values: Any): Array<String> = values.map(Any::toString).toTypedArray()
private inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransactionNonExclusive()
    try {
        return block().also { setTransactionSuccessful() }
    } finally { endTransaction() }
}
