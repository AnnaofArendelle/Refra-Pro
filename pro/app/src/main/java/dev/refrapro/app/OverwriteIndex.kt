// SPDX-License-Identifier: Apache-2.0
package dev.refrapro.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Derived metadata, never the authority for overwriting media or discarding a backup.
 * All access is serialized by OverwriteEngine in the app's sole process. Persist a dirty ID
 * BEFORE touching the filesystem. A crash can thus leave extra work but not hide a pending
 * receipt. Losing the entire DB only costs one streaming migration from the UUID directories. */
internal class OverwriteIndex(
    context: Context,
    val root: File,
    private val journal: (String) -> OverwriteJournal,
) : SQLiteOpenHelper(context, File(root.parentFile, "refra-overwrite-index.db").path, null, 1) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.execSQL("PRAGMA synchronous=FULL")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE receipts(id TEXT PRIMARY KEY, batch TEXT, uri TEXT, media TEXT, name TEXT, created INTEGER NOT NULL, state TEXT, pending INTEGER NOT NULL, exportable INTEGER, due INTEGER)")
        db.execSQL("CREATE INDEX receipt_pair ON receipts(uri,batch)")
        db.execSQL("CREATE INDEX receipt_pending ON receipts(pending,id)")
        db.execSQL("CREATE INDEX receipt_target ON receipts(uri,pending)")
        db.execSQL("CREATE INDEX receipt_batch ON receipts(batch,pending)")
        db.execSQL("CREATE INDEX receipt_media ON receipts(media,pending)")
        db.execSQL("CREATE INDEX receipt_page ON receipts(created,id)")
        db.execSQL("CREATE INDEX receipt_due ON receipts(due,id) WHERE due IS NOT NULL")
        if (Files.notExists(root.toPath(), NOFOLLOW_LINKS)) return
        Files.newDirectoryStream(root.toPath()).use { entries ->
            for (entry in entries) refresh(db, entry.fileName.toString())
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE receipts")
        onCreate(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        // Retry transient read failures once per open, without a full table scan or a retry loop.
        for (status in listOf("-2", "-1")) {
            var after = ""
            while (true) {
                val id = db.rawQuery("SELECT id FROM receipts WHERE pending=? AND id>? ORDER BY id LIMIT 1",
                    arrayOf(status, after)).use { if (it.moveToFirst()) it.getString(0) else null } ?: break
                refresh(db, id, allowEmpty = status == "-2")
                after = id
            }
        }
    }

    // -2 = interrupted mutation; -1 = unreadable, visible in history and blocks all decisions.
    private fun refresh(db: SQLiteDatabase, id: String, allowEmpty: Boolean = true) {
        val values = try {
            val j = journal(id)
            // Death before PREPARED leaves no recovery material. Never ignore an orphan backup.
            if (allowEmpty && j.empty()) {
                db.execSQL("DELETE FROM receipts WHERE id=?", arrayOf(id))
                return
            }
            val r = j.load()
            val exportable = r.state != OverwriteState.EXPIRED && j.original.isFile && j.original.length() == r.original.size
            val cleanup = r.state == OverwriteState.COMMITTED ||
                (r.state == OverwriteState.EXPIRED && !j.copiesAbsent())
            arrayOf<Any?>(id, r.batchId, r.uri, r.uri.substringAfterLast('/'), r.name, r.created,
                r.state.name, if (r.state.pending) 1 else 0, if (exportable) 1 else 0,
                r.committed.takeIf { cleanup && it > 0 })
        } catch (_: Exception) {
            db.execSQL("INSERT OR REPLACE INTO receipts(id,created,pending) VALUES(?,?,-1)",
                arrayOf<Any>(id, File(root, id).lastModified()))
            return
        }
        db.execSQL("INSERT OR REPLACE INTO receipts VALUES(?,?,?,?,?,?,?,?,?,?)", values)
    }

    fun markUnknown(id: String) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO receipts(id,created,pending) VALUES(?,?,-1)",
            arrayOf<Any>(id, File(root, id).lastModified()))
    }

    fun <T> mutate(id: String, action: () -> T): T {
        val db = writableDatabase
        db.execSQL("INSERT OR REPLACE INTO receipts(id,created,pending) VALUES(?,0,-2)", arrayOf(id))
        return try { action() } finally {
            try { refresh(db, id) } catch (e: Exception) {
                close() // replay the durable intent on the next open
                throw e
            }
        }
    }

    private fun exists(sql: String, vararg args: String) =
        writableDatabase.rawQuery(sql, args).use { it.moveToFirst() }

    fun unknown() = exists("SELECT 1 FROM receipts WHERE pending<0 LIMIT 1")

    fun pendingBatch(batch: String) = unknown() ||
        exists("SELECT 1 FROM receipts WHERE batch=? AND pending=1 LIMIT 1", batch)

    fun pending(uri: String, except: String = ""): Boolean {
        if (unknown()) return true
        return if (uri.startsWith("content://media/external/"))
            exists("SELECT 1 FROM receipts WHERE media=? AND pending=1 AND id<>? LIMIT 1", uri.substringAfterLast('/'), except)
        else exists("SELECT 1 FROM receipts WHERE uri=? AND pending=1 AND id<>? LIMIT 1", uri, except)
    }

    fun existing(uri: String, batch: String): String? {
        check(!pending(uri)) { "Unfinished or unreadable transaction" }
        return writableDatabase.rawQuery("SELECT id FROM receipts WHERE uri=? AND batch=? LIMIT 2", arrayOf(uri, batch)).use {
            check(it.count <= 1) { "Ambiguous replacement receipt" }
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    fun nextPending(after: String): String? = writableDatabase.rawQuery(
        "SELECT id FROM receipts WHERE pending=1 AND id>? ORDER BY id LIMIT 1", arrayOf(after)
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    fun page(limit: Int, before: OverwriteRecord?, dueBy: Long? = null): List<OverwriteRecord> {
        require(limit in 1..1000)
        val projection = "SELECT id,batch,uri,name,created,state,exportable,due FROM receipts"
        val size = limit.toString()
        val (suffix, args) = when {
            dueBy == null && before == null ->
                " ORDER BY created DESC,id DESC LIMIT ?" to arrayOf(size)
            dueBy == null && before != null ->
                " WHERE (created,id)<(?,?) ORDER BY created DESC,id DESC LIMIT ?" to
                    arrayOf(before.createdAt.toString(), before.id, size)
            before == null ->
                " WHERE due<=? ORDER BY due DESC,id DESC LIMIT ?" to arrayOf(dueBy.toString(), size)
            else ->
                " WHERE due IS NOT NULL AND (due,id)<(?,?) ORDER BY due DESC,id DESC LIMIT ?" to
                    arrayOf(requireNotNull(before.dueKey).toString(), before.id, size)
        }
        return writableDatabase.rawQuery(projection + suffix, args).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    add(if (c.isNull(5)) OverwriteRecord(id, "", "", "Unreadable journal · $id", c.getLong(4),
                        OverwriteState.RECOVERY_REQUIRED, false)
                    else OverwriteRecord(id, c.getString(1), c.getString(2), c.getString(3), c.getLong(4),
                        OverwriteState.valueOf(c.getString(5)), c.getInt(6) != 0, if (c.isNull(7)) null else c.getLong(7)))
                }
            }
        }
    }
}
